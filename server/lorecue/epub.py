"""Reads an EPUB into paragraphs, sentences, chapters, images and italic or bold runs. The file is never changed."""
import posixpath
import re
import struct
import urllib.parse
import zipfile
import zlib
from html.parser import HTMLParser
from xml.etree import ElementTree as ET

from .words import sentence_spans, utf16

ITALIC, BOLD = 1, 2
IMAGE_TYPES = {".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".gif": "image/gif", ".webp": "image/webp"}
# Unpacked bytes. A large novel has about two million characters, so there is plenty of room
MAX_FILE = 25_000_000          # one text file
MAX_ABOUT = 8_000_000          # one file that describes the book, such as the table of contents
MAX_STYLE = 2_000_000          # one stylesheet, larger ones are ignored
MAX_ALL = 80_000_000           # everything together, apart from images
MAX_IMAGE, MAX_IMAGES = 12_000_000, 600_000_000        # one image and all of them, further ones are left out
MAX_SIDE, MAX_AREA = 12_000, 50_000_000                # pixels, a larger image could fill the memory of a phone
MAX_MEMBERS = 20_000           # files in the archive
LARGE = "The EPUB is unusually large and was left out."

BLOCK = {"p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "td", "th", "dt", "dd", "section", "article", "body",
         "br", "hr", "tr", "table", "ul", "ol", "dl", "figure", "figcaption", "pre", "aside", "header", "footer", "main", "nav"}
HEAD = {"h1", "h2", "h3", "h4", "h5", "h6"}
SILENT = {"head", "script", "style", "title", "svg", "math", "template"}
NO_END = {"img", "image", "br", "hr", "meta", "link", "input", "col", "area", "base", "wbr", "source"}
HEAD_CLASS = re.compile(r"chapter|heading|subtitle|(^|[_\- ])title", re.I)
TAG_STYLE = {"i": ITALIC, "em": ITALIC, "cite": ITALIC, "dfn": ITALIC, "var": ITALIC, "b": BOLD, "strong": BOLD}
STYLE_NAMES = {ITALIC: "i", BOLD: "b", ITALIC | BOLD: "bi"}
FONT_OBFUSCATION = {"http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC"}
DRM = "The EPUB is protected with DRM and cannot be read."


class EpubError(Exception):
    """The file cannot be used. The message is meant for people."""


class DrmError(EpubError):
    pass


# ---------------------------------------------------------------- styles

def style_of(rules):
    """(set, clear) from CSS declarations."""
    on = off = 0
    m = re.search(r"font-style\s*:\s*([a-z]+)", rules)
    if m:
        if m.group(1) in ("italic", "oblique"):
            on |= ITALIC
        elif m.group(1) == "normal":
            off |= ITALIC
    m = re.search(r"font-weight\s*:\s*([a-z0-9]+)", rules)
    if m:
        if m.group(1) in ("bold", "bolder", "600", "700", "800", "900"):
            on |= BOLD
        elif m.group(1) in ("normal", "lighter", "100", "200", "300", "400", "500"):
            off |= BOLD
    return on, off


def css_classes(sheets):
    """Classes that a stylesheet makes italic or bold. Many books use a class on a span instead of <i>."""
    out = {}
    for css in sheets:
        css = re.sub(r"/\*.*?\*/", "", css, flags=re.S)
        for m in re.finditer(r"([^{}]+)\{([^{}]*)\}", css):
            on, off = style_of(m.group(2).lower())
            if not on and not off:
                continue
            for selector in m.group(1).split(","):
                parts = re.split(r"[\s>+~]+", selector.strip())
                for name in re.findall(r"\.([\w-]+)", parts[-1] if parts else ""):
                    a, b = out.get(name, (0, 0))
                    out[name] = ((a | on) & ~off, (b | off) & ~on)
    return {k: v for k, v in out.items() if v != (0, 0)}


# ---------------------------------------------------------------- one XHTML file

class _Page(HTMLParser):
    """Collects blocks (heading, text, runs, image number) and the block at which each id starts."""

    def __init__(self, classes, image):
        super().__init__(convert_charrefs=True)
        self.classes, self.image = classes, image
        self.blocks, self.anchors, self.parts, self.open = [], {}, [], []
        self.head = self.silent = self.style = 0
        self.is_head = False

    def flush(self):
        chars, styles = [], []
        for piece, style in self.parts:
            for c in piece:
                if c in "\u00ad\u200b\ufeff":
                    continue
                if c.isspace():
                    if chars and chars[-1] != " ":
                        chars.append(" ")
                        styles.append(style)
                else:
                    chars.append(c)
                    styles.append(style)
        self.parts = []
        while chars and chars[-1] == " ":
            chars.pop()
            styles.pop()
        if not chars:
            return
        text, runs, i = "".join(chars), [], 0
        while i < len(styles):
            if not styles[i] or chars[i] == " ":
                i += 1
                continue
            j = i
            while j < len(styles) and styles[j] == styles[i]:
                j += 1
            end = j
            while end > i and chars[end - 1] == " ":
                end -= 1
            runs.append((i, end, styles[i]))
            i = j
        self.blocks.append((self.is_head and len(text) <= 120, text, runs, None))

    def handle_starttag(self, tag, attrs):
        a = {k: v or "" for k, v in attrs}
        if tag in BLOCK:
            self.flush()
        for name in (a.get("id"), a.get("name") if tag == "a" else None):
            if name:
                self.anchors.setdefault(name, len(self.blocks))
        if tag in ("img", "image"):
            n = self.image(a.get("src") or a.get("xlink:href") or a.get("href") or "")
            if n is not None:
                # The image goes in front of the paragraph it sits in, whose text stays in one piece
                self.blocks.append((False, "", [], n))
            return
        style = self.style | TAG_STYLE.get(tag, 0)
        for name in a.get("class", "").split():
            on, off = self.classes.get(name, (0, 0))
            style = (style | on) & ~off
        if a.get("style"):
            on, off = style_of(a["style"].lower())
            style = (style | on) & ~off
        if tag in NO_END:
            return
        kind = a.get("epub:type", "") + " " + a.get("role", "")
        mute = tag in SILENT or "pagebreak" in kind
        self.open.append((tag, self.style, mute))
        self.silent += mute
        if tag in BLOCK:
            self.head += tag in HEAD
            # Many books set chapter names as an ordinary paragraph with a class such as chapter-title
            named = tag not in ("body", "section", "article") and HEAD_CLASS.search(a.get("class", ""))
            self.is_head = self.head > 0 or bool(named)
        self.style = style

    def handle_endtag(self, tag):
        if tag in BLOCK and tag not in NO_END:
            self.flush()
            if tag in HEAD:
                self.head = max(0, self.head - 1)
            self.is_head = self.head > 0
        for i in range(len(self.open) - 1, -1, -1):
            if self.open[i][0] == tag:
                self.style = self.open[i][1]
                self.silent -= sum(m for _, _, m in self.open[i:])
                del self.open[i:]
                break

    def handle_data(self, data):
        if not self.silent:
            self.parts.append((data, self.style))


def image_size(d):
    """Width and height from the header of a PNG, JPEG, GIF or WebP, (0, 0) if unknown."""
    try:
        if d[:8] == b"\x89PNG\r\n\x1a\n":
            return struct.unpack(">II", d[16:24])
        if d[:6] in (b"GIF87a", b"GIF89a"):
            return struct.unpack("<HH", d[6:10])
        if d[:4] == b"RIFF" and d[8:12] == b"WEBP":
            if d[12:16] == b"VP8X":
                return 1 + int.from_bytes(d[24:27], "little"), 1 + int.from_bytes(d[27:30], "little")
            if d[12:16] == b"VP8 ":
                return struct.unpack("<H", d[26:28])[0] & 0x3FFF, struct.unpack("<H", d[28:30])[0] & 0x3FFF
            if d[12:16] == b"VP8L":
                b = d[21:25]
                return 1 + (((b[1] & 0x3F) << 8) | b[0]), 1 + (((b[3] & 0x0F) << 10) | (b[2] << 2) | (b[1] >> 6))
        if d[:2] == b"\xff\xd8":
            i = 2
            while i + 9 < len(d):
                if d[i] != 0xFF:
                    i += 1
                    continue
                m = d[i + 1]
                if m == 0xFF:
                    i += 1
                elif 0xC0 <= m <= 0xCF and m not in (0xC4, 0xC8, 0xCC):
                    h, w = struct.unpack(">HH", d[i + 5:i + 9])
                    return w, h
                elif m in (0x00, 0x01) or 0xD0 <= m <= 0xD8:
                    i += 2
                else:
                    i += 2 + struct.unpack(">H", d[i + 2:i + 4])[0]
    except (struct.error, IndexError):
        pass
    return 0, 0


# ---------------------------------------------------------------- the whole book

def _decode(raw):
    if raw[:2] in (b"\xff\xfe", b"\xfe\xff"):
        return raw.decode("utf-16", "replace")
    m = re.match(rb"\s*<\?xml[^>]*encoding=[\"']([\w.-]+)", raw[:200].removeprefix(b"\xef\xbb\xbf"))
    try:
        return raw.decode(m.group(1).decode() if m else "utf-8-sig", "replace").lstrip("\ufeff")
    except LookupError:
        return raw.decode("utf-8-sig", "replace")


def _xml(raw):
    # Entity definitions are never needed here and can be used to blow up the memory
    if re.search(rb"<!ENTITY", raw.replace(b"\0", b""), re.I):
        raise EpubError("The EPUB contains unusual XML and was left out.")
    try:
        return ET.fromstring(raw)
    except ET.ParseError:
        # HTML entities such as &nbsp; are not defined in plain XML but common in tables of contents
        text = re.sub(r"&(?!(?:amp|lt|gt|quot|apos|#\d+|#x[0-9a-fA-F]+);)\w*;?", " ", _decode(raw))
        return ET.fromstring(re.sub(r"^\s*<\?xml[^>]*\?>", "", text))


def _clean(text):
    return " ".join(text.replace("\u00ad", "").split())


class _Files:
    """The files of the archive. Everything is read here, so that no file and no book gets around the limits."""

    def __init__(self, z):
        self.z, self.left, self.left_images = z, MAX_ALL, MAX_IMAGES
        if len(z.infolist()) > MAX_MEMBERS:
            raise EpubError(LARGE)
        self.names = set(z.namelist())

    def _bytes(self, name, most):
        """None if the file is larger. What the archive says about the size is not trusted."""
        if self.z.getinfo(name).file_size > most:
            return None
        with self.z.open(name) as f:
            raw = f.read(most + 1)
        return raw if len(raw) <= most else None

    def text(self, name, most=MAX_FILE):
        raw = self._bytes(name, min(most, self.left))
        if raw is None:
            raise EpubError(LARGE)
        self.left -= len(raw)
        return raw

    def style(self, name):
        raw = self._bytes(name, min(MAX_STYLE, self.left))
        self.left -= len(raw or b"")
        return raw or b""

    def image(self, name):
        raw = self._bytes(name, min(MAX_IMAGE, self.left_images))
        self.left_images -= len(raw or b"")
        return raw


def _check_drm(z, names):
    if "META-INF/sinf.xml" in names or "META-INF/license.lcpl" in names:
        raise DrmError(DRM)
    if "META-INF/encryption.xml" in names:
        try:
            tree = _xml(z.text("META-INF/encryption.xml", MAX_ABOUT))
        except ET.ParseError:
            raise DrmError(DRM) from None
        for data in tree.findall(".//{*}EncryptedData"):
            method = data.find("{*}EncryptionMethod")
            if method is None or method.get("Algorithm") not in FONT_OBFUSCATION:
                raise DrmError(DRM)


def _toc(manifest, read):
    """[(title, file, anchor)] in the order of the table of contents, from the EPUB 3 nav or the older NCX."""
    for want_nav in (True, False):
        for href, kind, props in manifest.values():
            is_nav = "nav" in props.split()
            if is_nav != want_nav or not (is_nav or kind == "application/x-dtbncx+xml"):
                continue
            raw = read(href, MAX_ABOUT)
            if not raw:
                continue
            try:
                tree = _xml(raw)
            except ET.ParseError:
                continue
            folder, found = posixpath.dirname(href), []
            if is_nav:
                navs = tree.findall(".//{*}nav")
                types = {n: n.get("{http://www.idpf.org/2007/ops}type") or "" for n in navs}
                best = [n for n in navs if "toc" in types[n].split()] or [n for n in navs if not types[n]]
                links = [(a.get("href"), "".join(a.itertext())) for n in best[:1] for a in n.findall(".//{*}a")]
            else:
                links = []
                for point in tree.findall(".//{*}navPoint"):
                    target, label = point.find("{*}content"), point.find("{*}navLabel")
                    if target is not None and label is not None:
                        links.append((target.get("src"), "".join(label.itertext())))
            for target, title in links:
                title = _clean(title or "")
                if target and title:
                    path, _, anchor = target.partition("#")
                    path = posixpath.normpath(posixpath.join(folder, urllib.parse.unquote(path))) if path else href
                    found.append((title[:300], path, urllib.parse.unquote(anchor)))
            if found:
                return found
    return []


def read_epub(path):
    """Returns {"title", "author", "language", "paragraphs", "chapters", "images"}.

    paragraphs: {"heading", "sentences", "styles"?, "image"?}, styles as in docs/api.md.
    chapters: {"title", "paragraph"}, the first one always starts at paragraph 0.
    images: {"name", "w", "h", "bytes"} in the order of their first appearance.
    """
    try:
        with zipfile.ZipFile(path) as z:
            return _read(_Files(z))
    except EpubError:
        raise
    except PermissionError:
        raise EpubError("The EPUB file cannot be opened, the container user has no right to read it.") from None
    except FileNotFoundError:
        raise EpubError("The EPUB file is not in the mounted folder.") from None
    except (zipfile.BadZipFile, zlib.error, ET.ParseError, KeyError, AttributeError, TypeError, RuntimeError, OSError) as error:
        raise EpubError(f"The EPUB file is damaged or not an EPUB ({type(error).__name__}).") from None


def _read(z):
    names = z.names
    _check_drm(z, names)
    opf_path = _xml(z.text("META-INF/container.xml", MAX_ABOUT)).find(".//{*}rootfile").get("full-path")
    opf, base = _xml(z.text(opf_path, MAX_ABOUT)), posixpath.dirname(opf_path)

    def full(href):
        return posixpath.normpath(posixpath.join(base, href))

    def read(href, most=MAX_FILE):
        name = full(href)
        return z.text(name, most) if name in names else None

    manifest = {}
    for item in opf.findall(".//{*}manifest/{*}item"):
        href = posixpath.normpath(urllib.parse.unquote(item.get("href") or ""))
        manifest[item.get("id")] = (href, item.get("media-type") or "", item.get("properties") or "")
    classes = css_classes(_decode(z.style(n)) for n in sorted(names) if n.lower().endswith(".css"))

    images, numbers = [], {}

    def image_in(folder):
        def number(address):
            name = posixpath.normpath(posixpath.join(folder, urllib.parse.unquote(address.split("#")[0])))
            if name not in numbers:
                numbers[name] = None
                raw = z.image(name) if name in names and posixpath.splitext(name)[1].lower() in IMAGE_TYPES else None
                if raw:
                    w, h = image_size(raw)
                    if min(w, h) >= 8 and max(w, h) <= MAX_SIDE and w * h <= MAX_AREA:       # no spacer images and no giants
                        numbers[name] = len(images)
                        images.append({"name": name, "w": int(w), "h": int(h), "bytes": len(raw)})
            return numbers[name]
        return number

    refs = [r for r in opf.findall(".//{*}spine/{*}itemref") if r.get("idref") in manifest]
    main = [r for r in refs if (r.get("linear") or "yes").lower() != "no"] or refs
    paragraphs, file_start, anchors = [], {}, {}
    for ref in main:
        href, kind, props = manifest[ref.get("idref")]
        if "nav" in props.split() or href in file_start:   # the printed table of contents lists chapters still to come
            continue
        raw = read(href)
        if raw is None or (kind and "html" not in kind and "xml" not in kind):
            continue
        page = _Page(classes, image_in(posixpath.dirname(full(href))))
        page.feed(_decode(raw))
        page.close()
        page.flush()
        file_start[href], moved = len(paragraphs), []
        for heading, text, runs, image in page.blocks:
            moved.append(len(paragraphs))
            if image is not None:
                paragraphs.append({"heading": False, "sentences": [], "image": image})
                continue
            spans = sentence_spans(text)
            if not spans:
                continue
            p = {"heading": heading, "sentences": [text[a:b] for a, b in spans]}
            styles = _split_runs(text, spans, runs)
            if styles:
                p["styles"] = styles
            paragraphs.append(p)
        moved.append(len(paragraphs))
        anchors[href] = {name: moved[at] for name, at in page.anchors.items()}
    if not any(p["sentences"] for p in paragraphs):
        raise EpubError("The EPUB has no readable text.")

    language = (opf.findtext(".//{*}metadata/{*}language") or "").strip().lower().replace("_", "-").split("-")[0]
    author = [_clean(c.text or "") for c in opf.findall(".//{*}metadata/{*}creator")]
    return {"title": _clean(opf.findtext(".//{*}metadata/{*}title") or ""), "author": ", ".join(a for a in author if a),
            "language": language if re.fullmatch(r"[a-z]{2,3}", language) and language != "und" else "",
            "paragraphs": paragraphs, "chapters": _chapters(paragraphs, _toc(manifest, read), file_start, anchors), "images": images}


def _split_runs(text, spans, runs):
    out = []
    for start, end, style in runs:
        for n, (a, b) in enumerate(spans):
            s, e = max(start, a), min(end, b)
            if s < e:
                sentence = text[a:b]
                out.append([n, utf16(sentence, s - a), utf16(sentence, e - a), STYLE_NAMES[style]])
    return out


def _chapters(paragraphs, toc, file_start, anchors):
    starts = {}
    for title, path, anchor in toc:
        if path in file_start:
            at = anchors[path].get(anchor, file_start[path]) if anchor else file_start[path]
            if at < len(paragraphs):
                titles = starts.setdefault(at, [])
                if title not in titles:
                    titles.append(title)
    heads, last_head, previous = {}, None, -2
    for i, p in enumerate(paragraphs):
        if p["heading"] and p["sentences"]:
            text = " ".join(p["sentences"])
            if previous == i - 1:                          # number and name of a chapter on two lines
                heads[last_head].append(text)
            else:
                heads[i], last_head = [text], i
            previous = i
    if len(starts) < 3 and len(heads) >= 3 and len(heads) > len(starts):
        starts = heads
    if not starts:
        files = sorted(at for at in set(file_start.values()) if at < len(paragraphs))
        starts = {at: [f"Part {n + 1}"] for n, at in enumerate(files)}
    if 0 not in starts:
        first = min(starts)
        if any(p["sentences"] for p in paragraphs[:first]):
            starts[0] = ["Beginning"]
        else:                                              # only images before the first chapter
            starts[0] = starts.pop(first)
    return [{"title": ", ".join(starts[at])[:300], "paragraph": at} for at in sorted(starts)]


def read_image(path, name):
    """(content type, bytes) of one image, None if it is not there."""
    kind = IMAGE_TYPES.get(posixpath.splitext(name)[1].lower())
    try:
        with zipfile.ZipFile(path) as z:
            raw = _Files(z).image(name) if kind else None
            if raw:
                return kind, raw
    except (OSError, KeyError, zipfile.BadZipFile, zlib.error, RuntimeError, EpubError):
        pass
    return None
