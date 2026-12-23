import struct

import pytest
from fakes import make_epub, png

from lorecue import epub
from lorecue.words import fold, sentence_spans, words


def sentences(text):
    return [text[a:b] for a, b in sentence_spans(text)]


def test_chapters_from_nav_and_ncx(tmp_path):
    chapters = [("The Door", "<p>One. Two.</p>"), ("The Window", "<p>Three.</p>")]
    for ncx in (False, True):
        book = epub.read_epub(make_epub(tmp_path / f"{ncx}.epub", chapters, ncx=ncx))
        assert book["chapters"] == [{"title": "The Door", "paragraph": 0}, {"title": "The Window", "paragraph": 1}]
        assert (book["title"], book["author"], book["language"]) == ("A Small Book", "Ann Example", "en")


def test_chapters_from_headings_without_table_of_contents(tmp_path):
    body = "".join(f"<h2>{n}</h2><h3>Name {n}</h3><p>Text {n}.</p>" for n in ("One", "Two", "Three"))
    book = epub.read_epub(make_epub(tmp_path / "b.epub", [("x", "<p>Before.</p>" + body)], toc=False))
    assert [c["title"] for c in book["chapters"]] == ["Beginning", "One, Name One", "Two, Name Two", "Three, Name Three"]


def test_styles_from_tags_and_classes_count_utf16(tmp_path):
    body = '<p>A 😀 <i>very <b>old</b></i> house. <span class="em">Not</span> new.</p>'
    book = epub.read_epub(make_epub(tmp_path / "b.epub", [("x", body)], css=".em { font-style: italic }"))
    p = book["paragraphs"][0]
    assert p["sentences"] == ["A 😀 very old house.", "Not new."]
    assert p["styles"] == [[0, 5, 9, "i"], [0, 10, 13, "bi"], [1, 0, 3, "i"]]


def test_images_and_paragraph_around_them(tmp_path):
    book = epub.read_epub(make_epub(tmp_path / "b.epub", [("x", '<p>Before <img src="pic.png"/> after.</p><p><img src="missing.png"/></p>')]))
    assert [i["w"] for i in book["images"]] == [20]
    assert book["paragraphs"][0] == {"heading": False, "sentences": [], "image": 0}
    assert book["paragraphs"][1]["sentences"] == ["Before after."]
    assert epub.read_image(tmp_path / "b.epub", book["images"][0]["name"]) == ("image/png", png())
    assert epub.read_image(tmp_path / "b.epub", "OEBPS/book.opf") is None


def test_hidden_text_and_page_numbers_are_left_out(tmp_path):
    body = '<p>Soft\u00adhyphen<span epub:type="pagebreak">12</span> text.</p><script>no</script><style>no</style>'
    assert epub.read_epub(make_epub(tmp_path / "b.epub", [("x", body)]))["paragraphs"][0]["sentences"] == ["Softhyphen text."]


ENCRYPTED = ('<encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><EncryptedData xmlns="http://www.w3.org/2001/04/xmlenc#">'
             '<EncryptionMethod Algorithm="{}"/></EncryptedData></encryption>')


@pytest.mark.parametrize("extra", [{"META-INF/encryption.xml": ENCRYPTED.format("http://www.w3.org/2001/04/xmlenc#aes128-cbc")},
                                   {"META-INF/license.lcpl": "{}"}, {"META-INF/encryption.xml": "broken"}])
def test_drm_is_recognised(tmp_path, extra):
    with pytest.raises(epub.DrmError, match="DRM"):
        epub.read_epub(make_epub(tmp_path / "b.epub", [("x", "<p>Hi.</p>")], extra=extra))


def test_obfuscated_fonts_are_no_drm(tmp_path):
    extra = {"META-INF/encryption.xml": ENCRYPTED.format("http://www.idpf.org/2008/embedding")}
    assert epub.read_epub(make_epub(tmp_path / "b.epub", [("x", "<p>Hi.</p>")], extra=extra))["paragraphs"]


def test_broken_files_get_a_message_for_people(tmp_path):
    (tmp_path / "a.epub").write_bytes(b"no zip")
    bomb = '<?xml version="1.0"?><!DOCTYPE x [<!ENTITY a "aaaa">]><container/>'
    make_epub(tmp_path / "b.epub", [("x", "<p>Hi.</p>")], extra={"META-INF/container.xml": bomb})
    make_epub(tmp_path / "c.epub", [("x", "<p> </p>")])
    for name in ("a.epub", "b.epub", "c.epub", "missing.epub"):
        with pytest.raises(epub.EpubError):
            epub.read_epub(tmp_path / name)


def test_sentences():
    assert sentences("Mr. Utterson met Dr. J. K. Smith. He left! “Why?” she asked. No. 5 is empty.") == [
        "Mr. Utterson met Dr. J. K. Smith.", "He left!", "“Why?” she asked.", "No. 5 is empty."]
    assert sentences("Er kam z.B. Montag. „Ach so.“ Über Nacht … Dann ging er.") == ["Er kam z.B. Montag.", "„Ach so.“", "Über Nacht …", "Dann ging er."]
    assert sentences("¿Qué pasa? ¡Nada! Élodie arrive. Ça va.") == ["¿Qué pasa?", "¡Nada!", "Élodie arrive.", "Ça va."]


def test_folding():
    assert fold("Straße Œuvre Łódź Ærø") == "strasse oeuvre lodz aero"
    assert words("Don’t stop, l'été") == ["dont", "stop", "lete"]


def big(width, height):
    return png()[:16] + struct.pack(">II", width, height) + png()[24:]


@pytest.mark.parametrize("limit, extra", [
    ("MAX_FILE", {"OEBPS/c0.xhtml": "<html><body><p>" + "Word. " * 500 + "</p></body></html>"}),
    ("MAX_ABOUT", {"OEBPS/nav.xhtml": "<html>" + " " * 3000 + "</html>"}), ("MAX_ABOUT", {"META-INF/encryption.xml": "<encryption>" + " " * 3000 + "</encryption>"}),
    ("MAX_ALL", {}), ("MAX_MEMBERS", {f"x{n}": "" for n in range(2100)})])
def test_every_limit_counts(tmp_path, monkeypatch, limit, extra):
    path = make_epub(tmp_path / "b.epub", [("x", "<p>" + "Hi there. " * 100 + "</p>")] * 3, extra=extra)
    epub.read_epub(path)
    monkeypatch.setattr(epub, limit, 2000)
    with pytest.raises(epub.EpubError, match="unusually large"):
        epub.read_epub(path)


def test_stylesheets_count_together(tmp_path, monkeypatch):
    path = make_epub(tmp_path / "b.epub", [("x", "<p>Hi.</p>")], extra={f"OEBPS/{n}.css": ".a{color:red}" * 100 for n in range(20)})
    monkeypatch.setattr(epub, "MAX_ALL", 10_000)
    with pytest.raises(epub.EpubError, match="unusually large"):
        epub.read_epub(path)


def test_huge_images_are_left_out(tmp_path, monkeypatch):
    body = "".join(f'<p><img src="{n}.png"/></p>' for n in ("wide", "area", "good", "last")) + "<p>Hi.</p>"
    extra = {"OEBPS/wide.png": big(20_000, 10), "OEBPS/area.png": big(9000, 9000), "OEBPS/good.png": png(), "OEBPS/last.png": png()}
    path = make_epub(tmp_path / "b.epub", [("x", body)], extra=extra)
    assert [i["name"] for i in epub.read_epub(path)["images"]] == ["OEBPS/good.png", "OEBPS/last.png"]
    monkeypatch.setattr(epub, "MAX_IMAGES", 3 * len(png()) + 10)
    assert [i["name"] for i in epub.read_epub(path)["images"]] == ["OEBPS/good.png"]


@pytest.mark.parametrize("code", ["utf-8", "utf-16"])
def test_entities_are_refused_wherever_they_stand(tmp_path, code):
    text = f'<?xml version="1.0" encoding="{code}"?><!--{"x" * 30_000}--><!DOCTYPE a [<!ENTITY b "c">]><a>&b;</a>'
    with pytest.raises(epub.EpubError, match="unusual XML"):
        epub.read_epub(make_epub(tmp_path / "b.epub", [("x", "<p>Hi.</p>")], extra={"META-INF/container.xml": text.encode(code)}))
