import json

from conftest import chapter_sentences, transcribe
from fakes import make_epub

from lorecue.library import author_keys, match, outline, title_key
from lorecue.words import words


def item(title, author="Ann Example", audio=False, epub=False, language=""):
    return {"title": title, "author": author, "language": language, "audio": [1] if audio else [], "epub": "x" if epub else ""}


def test_names_and_titles():
    assert author_keys("Mary Shelley") == author_keys("Shelley, Mary") == {("shelley", "m")}
    assert author_keys("A. Bee, Cé Dee") == {("bee", "a"), ("dee", "c")}
    assert title_key("Frankenstein (Unabridged)") == title_key("Frankenstein: A Novel") == "frankenstein"


def test_only_clear_pairs_are_made():
    items = {"a1": item("The Door", audio=True), "e1": item("The Door [Illustrated]", epub=True),
             "a2": item("Book 1", audio=True), "e2": item("Book 2", epub=True),
             "a3": item("Twice", audio=True), "e3": item("Twice", epub=True), "e4": item("Twice", epub=True),
             "a5": item("Same Name", audio=True), "e5": item("Same Name", "Bob Other", epub=True),
             "a6": item("Tongue", audio=True, language="English"), "e6": item("Tongue", epub=True, language="de"),
             "a7": item("Dune", audio=True), "e7": item("Dune: The Sequel", epub=True)}
    pairs, maybe = match(items, {})
    assert pairs == {"a1": "e1"}
    assert sorted(maybe["a3"]) == ["e3", "e4"] and maybe["a7"] == ["e7"]


def test_the_admin_has_the_last_word():
    items = {"a1": item("The Door", audio=True), "e1": item("The Door", epub=True), "e2": item("Other", "Bob", epub=True)}
    assert match(items, {"a1": "e2"})[0] == {"a1": "e2"}
    assert match(items, {"a1": ""})[0] == {}
    assert match(items, {"a1": "gone"})[0] == {}


def test_scan_builds_texts_without_and_with_times(ready):
    meta = ready.library.ready("story")
    assert not meta["timed"] and meta["sentences"] == 205
    version = meta["version"]
    ready.library.set_transcribe("story", True)
    jobs = json.loads((ready.data / "speech/transcriber/jobs.json").read_text())
    assert [j["id"] for j in jobs["jobs"]] == ["story"] and jobs["jobs"][0]["tracks"][0][0].endswith("one.mp3")
    spoken = [w for n in range(5) for s in [f"Chapter {n}"] + chapter_sentences(n) for w in words(s)]
    transcribe(ready, "story", [(w, i * 0.05) for i, w in enumerate(spoken)])
    ready.library.build_all()
    meta = ready.library.ready("story")
    assert meta["timed"] and meta["version"] != version
    book = ready.library.load("story")
    assert min(book.times) >= 0 and book.times == sorted(book.times)


def test_wrong_audio_keeps_the_text_and_says_so(ready):
    ready.library.set_transcribe("story", True)
    transcribe(ready, "story", [(f"foreign{i}", i * 0.05) for i in range(3000)])
    ready.library.build_all()
    meta = ready.library.ready("story")
    assert not meta["timed"] and "does not fit" in meta["problem"]


def test_transcript_of_other_files_is_not_used(ready):
    ready.library.set_transcribe("story", True)
    transcribe(ready, "story", [("a", 1)])
    b = ready.library.books()["story"]
    assert ready.library.transcript("story", b)[0]
    ready.library.set_transcribe("story", True, again=True)
    assert ready.library.transcript("story", b) == (False, 0.0)


def test_separate_items_become_one_book(app, folder, abs_server):
    make_epub(folder / "ebooks/Door/door.epub", [("One", "<p>Hello there.</p>")])
    (folder / "audio/Door").mkdir(parents=True)
    (folder / "audio/Door/d.m4b").write_bytes(b"1")
    abs_server.add("aud", "The Door", tracks=[("audio/Door/d.m4b", 60.0)])
    abs_server.add("txt", "The Door", epub="ebooks/Door/door.epub")
    app.library.scan_now()
    assert set(app.library.books()) == {"aud"} and app.library.books()["aud"]["needs"] == {"aud", "txt"}
    app.library.set_pair("aud", "")
    assert set(app.library.books()) == {"txt"}
    app.library.set_pair("aud", "txt")
    assert set(app.library.books()) == {"aud"}


def test_drm_missing_files_and_other_formats(app, folder, abs_server):
    make_epub(folder / "A/Locked/l.epub", [("One", "<p>Hi.</p>")], extra={"META-INF/license.lcpl": "{}"})
    (folder / "A/Pdf").mkdir(parents=True)
    (folder / "A/Pdf/p.pdf").write_bytes(b"1")
    abs_server.add("locked", "Locked", epub="A/Locked/l.epub")
    abs_server.add("gone", "Gone", epub="A/Gone/g.epub")
    abs_server.add("pdf", "Pdf", epub="A/Pdf/p.pdf")
    app.library.scan_now()
    app.library.build_all()
    assert app.library.ready("locked") is None and "DRM" in app.library.meta("locked")["problem"]
    assert "not in the mounted folder" in app.library.items["gone"]["note"]
    assert "PDF" in app.library.items["pdf"]["note"]


def test_files_are_found_under_another_path_but_never_outside(app, folder):
    locate = app.library.folders.locate
    make_epub(folder / "A/Book/b.epub", [("One", "<p>Hi.</p>")])
    size = (folder / "A/Book/b.epub").stat().st_size
    assert locate("/audiobooks/A/Book/b.epub", "/audiobooks/A/Book", "A/Book", size) == str(folder / "A/Book/b.epub")
    assert locate("/audiobooks/A/Book/b.epub", "/audiobooks/A/Book", "A/Book", size + 1) == ""
    assert locate("/other/X/Book/b.epub", "/other/X/Book", "X/Book", size) == ""           # same name, other author
    assert locate("/audiobooks/A/../../b.epub", "/audiobooks/A", "A") == ""


def test_links_out_of_the_library_and_double_files_are_not_used(app, folder, tmp_path, abs_server):
    locate = app.library.folders.locate
    make_epub(tmp_path / "private/Book/b.epub", [("One", "<p>Hi.</p>")])
    (folder / "A").mkdir()
    (folder / "A/Book").symlink_to(tmp_path / "private/Book")
    assert locate("/audiobooks/A/Book/b.epub", "/audiobooks/A/Book", "A/Book") == ""
    second = folder.parent / "second"
    for place, text in ((folder, "One."), (second, "Two.")):
        (place / "B/Twin").mkdir(parents=True)
        (place / "B/Twin/t.epub").write_bytes(text.encode())
    abs_server.add("twin", "Twin", epub="B/Twin/t.epub")
    app.library.scan_now()
    assert app.library.items["twin"]["epub"] == "" and "Two different files" in app.library.items["twin"]["note"]
    (second / "B/Twin/t.epub").unlink()
    (second / "B/Twin/t.epub").hardlink_to(folder / "B/Twin/t.epub")         # the same folder mounted twice
    assert locate("/audiobooks/B/Twin/t.epub", "/audiobooks/B/Twin", "B/Twin", 4) == str(folder / "B/Twin/t.epub")


def test_scan_keeps_the_books_while_audiobookshelf_is_down(ready, abs_server):
    abs_server.down = True
    assert not ready.library.scan_now()
    assert ready.library.ready("story") and "502" in ready.library.scan["error"]


def test_nothing_is_written_into_the_library(ready, folder):
    assert [p.name for p in folder.iterdir()] == ["Ann Example"]
    assert sorted(p.name for p in (folder / "Ann Example/A Small Book").iterdir()) == ["book.epub", "one.mp3"]


def test_front_matter_is_suggested_to_skip():
    long = {"heading": False, "sentences": ["word " * 100]}
    titles = ["Copyright", "Danksagung", "Über den Autor", "The Copyright Lawyer", "Notes from Underground", "Chapter 1", "THE FULL PROJECT GUTENBERG™ LICENSE", "Part One"]
    rows = outline([long] * 7 + [{"heading": True, "sentences": ["Part One"]}], [{"title": t, "paragraph": i} for i, t in enumerate(titles)])
    assert [r["title"] for r in rows if r["skip"]] == ["Copyright", "Danksagung", "Über den Autor", "THE FULL PROJECT GUTENBERG™ LICENSE", "Part One"]
    assert rows[0]["skip"] == "front or back matter" and rows[-1]["skip"] == "only a heading"


def test_a_very_short_chapter_belongs_to_the_story():
    head, short = {"heading": True, "sentences": ["Nineteen"]}, {"heading": False, "sentences": ["She never came back."]}
    rows = outline([short, head, short, head, short], [{"title": "Beginning", "paragraph": 0}, {"title": "Nineteen", "paragraph": 1}, {"title": "Epilogue", "paragraph": 3}])
    assert [r["skip"] for r in rows] == ["text in front of the first chapter", "", ""]
