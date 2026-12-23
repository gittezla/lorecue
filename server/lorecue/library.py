"""Knows the books. Asks Audiobookshelf what there is, finds the files, pairs audiobooks with e-books and builds the texts."""
import gzip
import hashlib
import json
import os
import re
import threading
import time
from collections import OrderedDict
from pathlib import Path

from . import align, epub
from .absapi import AbsDenied, AbsError
from .store import dump, now_iso, read_json, say, write_gz, write_json
from .words import fold, words

SPEECH = "speech"
BUILD = 1                      # raise it to build all texts again after a change in the parser
ID = re.compile(r"[0-9A-Za-z_-]{1,64}")
LONG_CHAPTER, PART = 150_000, 60_000      # characters. Longer chapters are cut into parts of about PART
# Front and back matter. A single word only counts as the whole title, "Notes from Underground" is a story.
SKIP = re.compile(
    r"(cover|title ?page|half ?title|copyright|contents|dedication|epigraph|acknowledge?ments?|praise|colophon|imprint|newsletter|"
    r"advertisement|index|bibliography|endnotes|footnotes|notes|glossary|titelseite|titelblatt|impressum|inhalt|inhaltsverzeichnis|"
    r"widmung|danksagung|glossar|anmerkungen|couverture|sommaire|remerciements|dedicace|cubierta|portada|creditos|indice|"
    r"agradecimientos|dedicatoria|copertina|ringraziamenti|sommario|omslag|inhoud|inhoudsopgave|dankwoord|colofon"
    r"|(table of contents|copyright (page|notice)|about the authors?|also by|by the same author|praise for|(the full )?project gutenberg(tm)?|"
    r"transcriber.?s? note|uber (den autor|die autorin|das buch)|table des matieres|mentions legales|sobre el autor)\b.*)", re.I)
LANGUAGES = {"english": "en", "eng": "en", "german": "de", "deutsch": "de", "ger": "de", "deu": "de", "french": "fr", "francais": "fr",
             "fre": "fr", "fra": "fr", "spanish": "es", "espanol": "es", "spa": "es", "italian": "it", "italiano": "it", "ita": "it",
             "dutch": "nl", "nederlands": "nl", "nld": "nl", "dut": "nl", "portuguese": "pt", "portugues": "pt", "por": "pt",
             "swedish": "sv", "swe": "sv", "danish": "da", "dan": "da", "norwegian": "no", "nor": "no", "polish": "pl", "pol": "pl"}


def language_code(text):
    text = fold((text or "").strip())
    return LANGUAGES.get(text) or (text[:2] if re.fullmatch(r"[a-z]{2}([-_][a-z]+)?", text) else "")


# ---------------------------------------------------------------- pairing audiobook and e-book

_NOISE = re.compile(r"\b(unabridged|abridged|audiobook|audio book|a novel|ungekurzt|gekurzt|horbuch|roman|integrale|edition)\b")


def title_key(title):
    text = fold(re.sub(r"[(\[{][^)\]}]*[)\]}]", " ", title or ""))
    return " ".join(words(_NOISE.sub(" ", text))) or " ".join(words(title or ""))


def main_title(title):
    """The title in front of a colon or a dash, for suggestions only."""
    return title_key(re.split(r"[:–—]| - ", title or "")[0])


def author_keys(author):
    """One key per person from "First Last, First Last" or "Last, First"."""
    parts = [p for p in re.split(r",|;|&| and | und ", author or "") if p.strip()]
    if len(parts) == 2 and all(len(words(p)) == 1 for p in parts):       # Last, First
        parts = [parts[1] + " " + parts[0]]
    out = set()
    for p in parts:
        w = words(p)
        if w:
            out.add((w[-1], w[0][0]))
    return out


def match(items, manual):
    """({audiobook id: e-book id}, {audiobook id: [e-book ids that might fit]}).

    A pair needs the same title and a common author, and nobody else on either side who fits as well.
    """
    pairs = {a: e for a, e in manual.items() if e and a in items and e in items and items[a]["audio"] and items[e]["epub"]}
    taken = set(pairs.values())
    audio = {i: x for i, x in items.items() if x["audio"] and not x["epub"] and i not in manual}
    books = {i: x for i, x in items.items() if x["epub"] and not x["audio"] and i not in taken}

    def person(x, y):
        return bool(author_keys(x["author"]) & author_keys(y["author"]))

    def tongue(x, y):
        a, b = language_code(x["language"]), language_code(y["language"])
        return not a or not b or a == b

    exact, maybe = {}, {}
    for a, x in audio.items():
        for e, y in books.items():
            if not person(x, y):
                continue
            if title_key(x["title"]) == title_key(y["title"]) and tongue(x, y):
                exact.setdefault(a, []).append(e)
            elif main_title(x["title"]) == main_title(y["title"]):
                maybe.setdefault(a, []).append(e)
    wanted = {}
    for a, found in exact.items():
        for e in found:
            wanted.setdefault(e, []).append(a)
    for a, found in exact.items():
        if len(found) == 1 and len(wanted[found[0]]) == 1:
            pairs[a] = found[0]
        else:
            maybe.setdefault(a, []).extend(found)
    used = set(pairs.values())
    return pairs, {a: [e for e in found if e not in used] for a, found in maybe.items() if a not in pairs}


# ---------------------------------------------------------------- finding files

class Folders:
    """Translates the paths Audiobookshelf reports into paths of this container.

    Audiobookshelf sees the library under another path than this service. The end of the path is the same on both sides, so
    the file is searched below every mounted folder by the longest ending that exists. The ending always contains the folder
    of the book itself, and the size has to fit, so that a file of the same name in another folder is not taken. Links that
    lead out of the mounted folders are not followed, and if two different files fit equally well, none is taken.
    """

    def __init__(self, root):
        self.root = Path(root)

    def places(self):
        try:
            inside = sorted(p for p in self.root.iterdir() if p.is_dir())
        except OSError:
            inside = []
        return [self.root, *inside]

    def locate(self, path, item_path, item_rel, size=0):
        """The path of the file, empty if there is none or no certain one."""
        found = self.candidates(path, item_path, item_rel, size)
        return found[0] if len(found) == 1 else ""

    def candidates(self, path, item_path, item_rel, size=0):
        """Different files that fit equally well. The same folder may be mounted twice, which does not count."""
        parts = [p for p in (path or "").replace("\\", "/").split("/") if p]
        if not parts or ".." in parts:
            return []
        inside = os.path.realpath(self.root) + os.sep
        item = [p for p in (item_path or "").replace("\\", "/").split("/") if p]
        rel = [p for p in (item_rel or "").replace("\\", "/").split("/") if p]
        before = len(item) - len(rel) if rel and item[-len(rel):] == rel else max(0, len(parts) - 2)
        for skip in range(0, min(before, len(parts) - 1) + 1):
            found = {}
            for place in self.places():
                candidate = place.joinpath(*parts[skip:])
                try:
                    stat = candidate.stat()
                    if candidate.is_file() and (not size or stat.st_size == size) and os.path.realpath(candidate).startswith(inside):
                        found.setdefault((stat.st_dev, stat.st_ino), str(candidate))
                except OSError:
                    continue
            if found:
                return list(found.values())
        return []


def read_item(raw, folders):
    """The part of an Audiobookshelf item this service needs. Never contains more than paths and titles."""
    media, path, rel = raw.get("media") or {}, raw.get("path") or "", raw.get("relPath") or ""
    data = media.get("metadata") or {}
    out = {"id": raw["id"], "library": raw.get("libraryId") or "", "title": data.get("title") or "Untitled",
           "author": data.get("authorName") or "", "language": data.get("language") or "",
           "duration": float(media.get("duration") or 0), "updated": raw.get("updatedAt") or 0,
           "audio": [], "epub": "", "note": ""}

    def find(about, what):
        found = folders.candidates(about.get("path"), path, rel, about.get("size") or 0)
        if len(found) != 1:
            out["note"] = f"The {what} not in the mounted folder." if not found else f"Two different files fit equally well, so the {what} left out."
        return found[0] if len(found) == 1 else ""
    for t in media.get("tracks") or []:
        out["audio"].append({"path": find(t.get("metadata") or {}, "audio files are"), "start": float(t.get("startOffset") or 0), "duration": float(t.get("duration") or 0)})
    book = (media.get("ebookFile") or {}).get("metadata") or {}
    candidates = [book] if (book.get("ext") or "").lower() == ".epub" else []
    if not candidates:
        files = [f.get("metadata") or {} for f in raw.get("libraryFiles") or [] if f.get("fileType") == "ebook"]
        epubs = [f for f in files if (f.get("ext") or "").lower() == ".epub"]
        candidates = epubs if len(epubs) == 1 else []
    if candidates:
        out["epub"] = find(candidates[0], "EPUB file is")
    elif book:
        out["note"] = f"The e-book is a {(book.get('ext') or 'file').lstrip('.').upper()}, only EPUB can be read."
    return out


# ---------------------------------------------------------------- texts

def split_long(paragraphs, chapters):
    """Cuts chapters that are far too long, which happens in books without a table of contents."""
    out = []
    for n, c in enumerate(chapters):
        end = chapters[n + 1]["paragraph"] if n + 1 < len(chapters) else len(paragraphs)
        sizes = [sum(len(s) + 1 for s in p["sentences"]) for p in paragraphs[c["paragraph"]:end]]
        if sum(sizes) <= LONG_CHAPTER:
            out.append(c)
            continue
        starts, run = [c["paragraph"]], 0
        for i, size in enumerate(sizes):
            if run >= PART and sum(sizes[i:]) >= PART / 2:
                starts.append(c["paragraph"] + i)
                run = 0
            run += size
        out += [{"title": f"{c['title']} ({k + 1} of {len(starts)})", "paragraph": at} for k, at in enumerate(starts)]
    return out


def outline(paragraphs, chapters):
    """[{"title", "from", "until", "characters", "skip", "hash", "past"}] of the chapters, counted in sentences.

    skip says why a part is probably not worth an entry and is empty for the story itself. A short chapter alone is no reason,
    some are only a sentence long. hash belongs to the text of the chapter and past to everything of the story before it.
    """
    first, n = [], 0
    for p in paragraphs:
        first.append(n)
        n += len(p["sentences"])
    first.append(n)
    out, past = [], ""
    for i, c in enumerate(chapters):
        end = chapters[i + 1]["paragraph"] if i + 1 < len(chapters) else len(paragraphs)
        text = chapter_text(paragraphs[c["paragraph"]:end])
        if not text:
            skip = "no text"
        elif SKIP.fullmatch(fold(c["title"]).strip()):
            skip = "front or back matter"
        elif all(p["heading"] or not p["sentences"] for p in paragraphs[c["paragraph"]:end]):
            skip = "only a heading"
        elif i == 0 and c["title"] == "Beginning" and len(text) < 3000:
            skip = "text in front of the first chapter"
        else:
            skip = ""
        own = hashlib.sha256(text.encode()).hexdigest()[:16]
        out.append({"title": c["title"], "from": first[c["paragraph"]], "until": first[end], "characters": len(text),
                    "skip": skip, "hash": own, "past": past})
        if not skip:
            past = hashlib.sha256((past + own).encode()).hexdigest()[:16]
    return out


def chapter_text(paragraphs):
    return "\n\n".join(" ".join(p["sentences"]) for p in paragraphs if p["sentences"])


class Book:
    """A finished text in memory."""

    def __init__(self, text, chapters):
        self.text, self.chapters = text, chapters
        self.sentences, self.times, self.paragraph_of = [], [], []
        for n, p in enumerate(text["paragraphs"]):
            self.sentences += p["sentences"]
            self.times += p.get("times") or [-1.0] * len(p["sentences"])
            self.paragraph_of += [n] * len(p["sentences"])

    def between(self, start, end):
        """The text of the sentences start to end (end not included), with paragraph breaks."""
        out, last = [], None
        for i in range(max(0, start), min(end, len(self.sentences))):
            if last is not None:
                out.append(" " if self.paragraph_of[i] == last else "\n\n")
            out.append(self.sentences[i])
            last = self.paragraph_of[i]
        return "".join(out)

    def chapter(self, index):
        c = self.chapters[index]
        return self.between(c["from"], c["until"])


class Library:
    def __init__(self, data, root, settings, client, scan_minutes=15):
        self.data, self.folders, self.settings, self.abs = Path(data), Folders(root), settings, client
        self.speech = self.data / SPEECH                    # the only part of the data folder the transcriber can see
        self.scan_seconds = max(1, scan_minutes) * 60
        self.lock = threading.RLock()
        self.wake, self.stopping = threading.Event(), threading.Event()
        self.scan_wanted = True
        stored = read_json(self.data / "library.json", {}) or {}
        self.items = stored.get("items") or {}
        self.scan = {"at": stored.get("at") or "", "error": "", "running": False}
        self.building = ""
        self.pairs, self.suggestions = {}, {}
        self.metas = {}
        self.cache = OrderedDict()
        self.on_change = lambda: None
        self._pair_up()

    # -- scanning

    def run(self):
        """Background thread. Scans now and then and builds what has changed."""
        next_scan, everything = 0, True
        while not self.stopping.is_set():
            if self.scan_wanted or time.time() >= next_scan:
                self.scan_wanted, everything = False, True
                self.scan_now()
                next_scan = time.time() + (self.scan_seconds if not self.scan["error"] else 60)
            try:
                waiting = self.write_jobs()
                self.build_all(None if everything else waiting)      # between two scans only transcripts can change
                everything = False
            except Exception as error:                      # one broken book must not stop the thread
                say(f"Building texts failed, {type(error).__name__}")
            if self.wake.wait(20):
                everything = True
            self.wake.clear()

    def poke(self, scan=False):
        self.scan_wanted = self.scan_wanted or scan
        self.wake.set()

    def scan_now(self):
        token = self.settings.key("audiobookshelf_api_key")
        if not token:
            self.scan["error"] = "The Audiobookshelf API key is missing."
            return False
        self.scan["running"] = True
        try:
            found = {}
            for library in self.abs.libraries(token):
                for small in self.abs.items(token, library["id"]):
                    key = small.get("id") or ""
                    if not ID.fullmatch(key) or small.get("isMissing") or small.get("isInvalid"):
                        continue
                    old = self.items.get(key)
                    fresh = old and old["updated"] == (small.get("updatedAt") or 0) and not old["note"]
                    if fresh and all(os.path.exists(p) for p in [old["epub"], *(t["path"] for t in old["audio"])] if p):
                        found[key] = old
                    else:
                        found[key] = read_item(self.abs.item(token, key), self.folders)
                    if self.stopping.is_set():
                        return False
            with self.lock:
                self.items = found
                self._pair_up()
            self.scan.update(at=now_iso(), error="")
            write_json(self.data / "library.json", {"at": self.scan["at"], "items": found})
            both = sum(1 for b in self.books().values() if b["audio"])
            say(f"Scan finished, {len(found)} items, {both} with audio and EPUB, {len(self.books()) - both} with an EPUB only")
            return True
        except AbsDenied:
            self.scan["error"] = "Audiobookshelf does not accept the API key."
        except AbsError as error:
            self.scan["error"] = str(error)
        except (KeyError, TypeError, ValueError) as error:
            self.scan["error"] = f"Audiobookshelf sent something unexpected ({type(error).__name__})."
        finally:
            self.scan["running"] = False
        say(f"Scan failed. {self.scan['error']}")
        return False

    def _pair_up(self):
        self.pairs, self.suggestions = match(self.items, self.settings.get("pairs"))
        self._books = self._find_books()

    def set_pair(self, audio, ebook):
        """ebook is an item id, an empty string for no e-book at all or None for automatic pairing."""
        with self.lock:
            if audio not in self.items or not self.items[audio]["audio"]:
                raise ValueError("This audiobook does not exist.")
            if ebook and (ebook not in self.items or not self.items[ebook]["epub"] or self.items[ebook]["audio"]):
                raise ValueError("This e-book does not exist or has no EPUB.")
            pairs = self.settings.get("pairs")
            if ebook is None:
                pairs.pop(audio, None)
            else:
                pairs = {a: e for a, e in pairs.items() if not e or e != ebook}
                pairs[audio] = ebook
            self.settings.update(pairs=pairs)
            self._pair_up()
        self.poke()

    # -- books

    def books(self):
        with self.lock:
            return self._books

    def _find_books(self):
        """{key: {"key", "item", "needs", "title", "author", "epub", "audio", "duration"}}. needs are all items a user must see."""
        out, used = {}, set(self.pairs.values())
        for key, x in self.items.items():
            other = self.pairs.get(key) if x["audio"] else None
            source = self.items[other]["epub"] if other else x["epub"]
            if source and key not in used:
                out[key] = {"key": key, "needs": {key, other} if other else {key}, "epub": source, "title": x["title"],
                            "author": x["author"], "audio": x["audio"], "duration": x["duration"],
                            "language": language_code(x["language"])}
        return out

    def folder(self, key):
        if not ID.fullmatch(key):
            raise KeyError(key)
        return self.data / "books" / key

    def meta(self, key):
        """What is known about the finished text of a book, None before it is built."""
        with self.lock:
            if key not in self.metas:
                self.metas[key] = read_json(self.folder(key) / "meta.json")
            return self.metas[key]

    def ready(self, key):
        """meta of a book whose text can be served, None otherwise."""
        meta = self.meta(key) if ID.fullmatch(key) and key in self.books() else None
        return meta if meta and meta.get("version") else None

    def text_file(self, key):
        return self.folder(key) / "text.json.gz"

    def load(self, key):
        """The Book, from a small cache."""
        meta = self.ready(key)
        if not meta:
            return None
        with self.lock:
            if (key, meta["version"]) in self.cache:
                self.cache.move_to_end((key, meta["version"]))
                return self.cache[key, meta["version"]]
        text = json.loads(gzip.decompress(self.text_file(key).read_bytes()))
        book = Book(text, meta["chapters"])
        with self.lock:
            self.cache[key, meta["version"]] = book
            while len(self.cache) > 2:
                self.cache.popitem(last=False)
        return book

    # -- transcripts

    def transcript_file(self, key):
        return self.speech / "transcripts" / f"{key}.jsonl"

    def tracks(self, b):
        return [[t["path"], t["start"], t["duration"]] for t in b["audio"]]

    def wants_transcript(self, key, choices=None):
        choice = (choices if choices is not None else self.settings.get("transcribe")).get(key)
        return choice["on"] if choice else self.settings.get("transcribeAll")

    def generation(self, key):
        return (self.settings.get("transcribe").get(key) or {}).get("generation", 0)

    def set_transcribe(self, key, on, again=False):
        with self.lock:
            b = self.books().get(key)
            if not b or not b["audio"]:
                raise ValueError("This book has no audio together with an EPUB.")
            choice = self.settings.get("transcribe")
            old = choice.get(key) or {}
            choice[key] = {"on": bool(on), "since": old.get("since") if old.get("on") and on and not again else time.time(),
                           "generation": old.get("generation", 0) + (1 if again else 0)}
            self.settings.update(transcribe=choice)
            self.write_jobs()
        self.poke()

    def transcript(self, key, b):
        """(complete, seconds done)"""
        header, end = align.transcript_state(self.transcript_file(key), b["duration"])
        if not header or header.get("tracks") != self.tracks(b) or header.get("generation", 0) != self.generation(key):
            return False, 0.0
        return end >= b["duration"] - 0.5 and b["duration"] > 0, end

    def write_jobs(self):
        """The list for the transcriber, in the order in which the books were chosen. Returns the keys in it."""
        with self.lock:
            choice, jobs = self.settings.get("transcribe"), []
            for key, b in self.books().items():
                if b["audio"] and self.wants_transcript(key, choice) and all(t["path"] for t in b["audio"]):
                    jobs.append({"id": key, "title": b["title"], "duration": b["duration"], "generation": self.generation(key),
                                 "tracks": self.tracks(b), "since": (choice.get(key) or {}).get("since") or 9e12})
            jobs.sort(key=lambda j: (j["since"], j["title"].casefold()))
            value = {"paused": self.settings.get("transcriptionPaused"), "jobs": jobs}
            path = self.speech / "transcriber" / "jobs.json"
            if value != read_json(path):
                write_json(path, value)
            return {j["id"] for j in jobs}

    def transcriber(self):
        """The last status of the transcriber, with "alive" telling whether it is recent."""
        status = read_json(self.speech / "transcriber" / "status.json", {}) or {}
        status["alive"] = time.time() - (status.get("time") or 0) < 180
        return status

    # -- building

    def fingerprint(self, key, b):
        stat = os.stat(b["epub"])
        complete, _ = self.transcript(key, b) if b["audio"] else (False, 0)
        spoken = [self.tracks(b), self.generation(key)] if complete else None
        return [BUILD, b["epub"], stat.st_size, stat.st_mtime_ns, spoken, b["title"], b["author"], b["duration"]]

    def build_all(self, only=None):
        changed = False
        for key, b in self.books().items():
            if self.stopping.is_set():
                return
            if only is not None and key not in only:
                continue
            try:
                print_ = json.loads(json.dumps(self.fingerprint(key, b)))
            except OSError:
                continue                                    # the folder is not mounted at the moment, keep the text
            meta = self.meta(key)
            if meta and meta.get("fingerprint") == print_:
                continue
            self.building = b["title"]
            try:
                self.build(key, b, print_)
                changed = True
            finally:
                self.building = ""
        if changed:
            self.on_change()

    def build(self, key, b, print_):
        folder = self.folder(key)
        try:
            read = epub.read_epub(b["epub"])
        except epub.EpubError as error:
            meta = {"key": key, "fingerprint": print_, "version": "", "problem": str(error), "drm": isinstance(error, epub.DrmError)}
            say(f"{b['title']} was left out. {error}")
        else:
            paragraphs, problem, times = read["paragraphs"], "", None
            if print_[4]:
                times, density = align.align(paragraphs, align.spoken_words(self.transcript_file(key)))
                if times is None:
                    problem = "The text does not fit the audiobook, so it is served without audio times. Is it the same edition and language?"
            if times:
                n = 0
                for p in paragraphs:
                    if p["sentences"]:
                        p["times"] = times[n:n + len(p["sentences"])]
                        n += len(p["sentences"])
            chapters = split_long(paragraphs, read["chapters"])
            text = {"format": 1, "key": key, "itemId": key, "title": b["title"], "duration": round(b["duration"], 1),
                    "chapters": chapters, "images": [{"w": i["w"], "h": i["h"]} for i in read["images"]], "paragraphs": paragraphs}
            text["version"] = hashlib.sha256(dump([BUILD, text])).hexdigest()[:16]
            size = write_gz(self.text_file(key), dump(text))
            meta = {"key": key, "fingerprint": print_, "version": text["version"], "timed": bool(times), "problem": problem,
                    "sentences": sum(len(p["sentences"]) for p in paragraphs), "size": size,
                    "images": [i["name"] for i in read["images"]], "imageBytes": sum(i["bytes"] for i in read["images"]),
                    "language": read["language"] or b["language"] or "en", "epub": b["epub"], "chapters": outline(paragraphs, chapters)}
            say(f"{b['title']} is ready, {meta['sentences']} sentences, {'with' if times else 'without'} audio times")
        write_json(folder / "meta.json", meta)
        with self.lock:
            self.metas[key] = meta
