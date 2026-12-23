import pytest
from conftest import chapter_sentences
from fakes import entry, make_epub, person

from lorecue import checks
from lorecue.knowledge import Rejected


def known(**more):
    return checks.Known(**{"chapter": "Ann met Bob in Soho.", "so_far": "Ann met Bob in Soho.", "later": "Zelda came. Ann left. Then Bob Marsh met Zelda in the marshes and found out about the murder.",
                           "characters": [{"name": "Ann Lee", "aliases": ["the nurse"]}], **more})


def problems(value, **more):
    return [text for _, text in checks.check(value, 2, known(**more))]


GOOD = entry(2, characters=[person("Ann Lee"), person("Bob")], terms=[{"name": "Soho", "aliases": [], "kind": "place", "text": "A district."}],
             relations=[{"a": "Ann Lee", "kind": "friend of", "b": "Bob", "text": "They know each other."}])


def test_a_good_entry_has_no_problems():
    assert problems(GOOD) == []
    assert problems(entry(2)) == []


@pytest.mark.parametrize("change, words", [
    ({"index": 3}, "index must be 2"), ({"index": True}, "index"), ({"summary": " "}, "summary is missing"), ({"summary": "x" * 4001}, "4001"),
    ({"title": None}, "title"), ({"later": 1}, "unknown fields"), ({"characters": "none"}, "list"),
    ({"characters": [person("Bob"), person("BOB")]}, "twice"), ({"characters": [person("Bob", role="x" * 201)]}, "at most 200"),
    ({"characters": [person("Bob", events="x" * 1501)]}, "at most 1500"), ({"characters": [person("Bob", portrait="x" * 1201)]}, "at most 1200"),
    ({"characters": [person("B" * 121)]}, "at most 120"), ({"characters": [person("Bob", appears="yes")]}, "true or false"),
    ({"characters": [person("Bob", aliases="Bobby")]}, "aliases"), ({"characters": [person("Bob", mood="sad")]}, "unknown fields"),
    ({"characters": [person("the nurse")]}, "already known as Ann Lee"), ({"characters": [person("Zelda")]}, "up to this chapter"),
    ({"characters": [person("Bob", aliases=["Zelda"])]}, "up to this chapter"), ({"characters": [person("Bob Marsh")]}, "a part of it"),
    ({"terms": [{"name": "Soho Marsh", "kind": "place", "text": "x"}]}, "a part of it"),
    ({"terms": [{"name": "Soho", "kind": "city", "text": "x"}]}, "must be one of"), ({"terms": [{"name": "Soho", "kind": "place", "text": "x" * 801}]}, "at most 800"),
    ({"characters": [person("Soho")], "terms": [{"name": "Soho", "kind": "place", "text": "x"}]}, "as a character and as a term"),
    ({"relations": [{"a": "Ann Lee", "kind": "knows", "b": "Carl", "text": ""}]}, "not a character known"),
    ({"relations": [{"a": "Ann Lee", "kind": "is", "b": "Ann Lee", "text": ""}]}, "with itself"),
    ({"relations": [{"a": "Ann Lee", "kind": "knows", "b": "the nurse", "text": "x" * 501}]}, "at most 500"),
])
def test_every_rule(change, words):
    found = problems({**entry(2), **change})
    assert any(words in p for p in found), found


def test_own_words_in_a_name_are_fine():
    assert problems(entry(2, terms=[{"name": "Murder in Soho", "kind": "event", "text": "x"}])) == []
    assert problems(entry(2, characters=[person("Invented")])) == []                      # nowhere in the book, this is not noticed
    german = {"so_far": "Anna traf Bob.", "later": "Dann fand der Bote die Leiche am Hafen, und Anna Winter rief die Wache von Osten."}
    assert problems(entry(2, terms=[{"name": "Bobs Hafen", "kind": "place", "text": "x"}]), **german) == []
    assert "a part of it" in problems(entry(2, characters=[person("Anna Winter")]), **german)[0]


def test_long_copies_are_refused():
    text = " ".join(f"word{i}" for i in range(60))
    assert "own words" in problems(entry(2, summary=text), chapter=text)[0]
    assert problems(entry(2, summary=" ".join(text.split()[:20]) + " and so on"), chapter=text) == []


def test_mend_keeps_what_is_good():
    broken = {**GOOD, "characters": [*GOOD["characters"], person("Zelda"), person("Bob")], "summary": "Good. " * 900, "extra": 1,
              "relations": [*GOOD["relations"], {"a": "Zelda", "kind": "aunt of", "b": "Bob", "text": "x"}]}
    fixed = checks.mend(broken, 2, known())
    assert [c["name"] for c in fixed["characters"]] == ["Ann Lee", "Bob"] or [c["name"] for c in fixed["characters"]] == ["Ann Lee"]
    assert len(fixed["summary"]) <= 4000 and fixed["summary"].endswith("Good.") and len(fixed["relations"]) <= 1
    assert checks.mend(entry(2, summary=""), 2, known()) is None


def test_names_stay_the_same():
    value = entry(2, characters=[person("ann lee"), person("Bob")], relations=[{"a": "ANN LEE", "kind": "x", "b": "Bob", "text": ""}])
    assert checks.canonical(value, known())["characters"][0]["name"] == "Ann Lee" and value["relations"][0]["a"] == "Ann Lee"
    value = entry(2, characters=[person("The Nurse")], relations=[{"a": "The Nurse", "kind": "x", "b": "Bob", "text": ""}])
    checks.rename_aliases(value, known())
    assert value["characters"][0]["name"] == "Ann Lee" and value["characters"][0]["aliases"] == ["The Nurse"] and value["relations"][0]["a"] == "Ann Lee"


def put(app, n, **more):
    return app.knowledge.put("story", n, entry(n, **more), "agent")


def test_document_and_state(ready):
    put(ready, 1, characters=[person("River", portrait="old", aliases=["the stream"])])
    put(ready, 2, characters=[person("River", portrait="new"), person("Lamp")], relations=[{"a": "River", "kind": "near", "b": "Lamp", "text": ""}])
    document = ready.knowledge.document("story")
    assert [(c["index"], c["from"], c["until"], c["title"]) for c in document["chapters"]] == [(1, 41, 82, "Chapter 1"), (2, 82, 123, "Chapter 2")]
    assert document["textVersion"] == ready.library.ready("story")["version"] and document["language"] == "en"
    state = ready.knowledge.before("story", 3)
    river = next(c for c in state["characters"] if c["name"] == "River")
    assert river["portrait"] == "new" and river["aliases"] == ["the stream"]
    assert ready.knowledge.before("story", 2)["characters"][0]["portrait"] == "old"


def test_two_names_become_one_person(ready):
    put(ready, 0, characters=[person("Lamp"), person("House")])
    put(ready, 1, characters=[person("House", aliases=["Lamp"])])
    assert [c["name"] for c in ready.knowledge.before("story", 1)["characters"]] == ["Lamp", "House"]
    assert [c["name"] for c in ready.knowledge.before("story", 2)["characters"]] == ["House"]


def test_relations_follow_when_two_names_become_one_person(ready):
    put(ready, 0, characters=[person("Lamp", aliases=["the light"]), person("House"), person("River")], relations=[
        {"a": "Lamp", "kind": "protege of", "b": "House", "text": ""}, {"a": "the light", "kind": "enemy of", "b": "River", "text": "old"}])
    put(ready, 1, characters=[person("House", aliases=["Lamp"])], relations=[{"a": "House", "kind": "feared by", "b": "River", "text": "new"}])
    assert [(r["a"], r["b"]) for r in ready.knowledge.before("story", 1)["relations"]] == [("Lamp", "House"), ("Lamp", "River")]
    state = ready.knowledge.before("story", 2)
    assert next(c for c in state["characters"] if c["name"] == "House")["aliases"] == ["Lamp", "the light"]
    assert [(r["a"], r["kind"], r["b"]) for r in state["relations"]] == [("House", "feared by", "River")]


def test_rejected_entries_are_not_stored(ready):
    with pytest.raises(Rejected) as error:
        put(ready, 1, summary="")
    assert error.value.problems and ready.knowledge.document("story") is None


def rebuild(app, folder, chapters):
    make_epub(folder / "Ann Example/A Small Book/book.epub", chapters)
    app.library.build_all()


def test_a_new_epub_keeps_entries_only_up_to_the_first_change(ready, folder, story):
    for n in range(5):
        put(ready, n, summary=f"Summary {n}.")
    version = ready.knowledge.version("story")
    copyright = ("Copyright", "<p>" + "All rights reserved. " * 20 + "</p>")
    rebuild(ready, folder, [copyright, *story])              # front matter moves the entries and changes nothing else
    assert [(c["index"], c["summary"]) for c in ready.knowledge.document("story")["chapters"]] == [(n + 1, f"Summary {n}.") for n in range(5)]
    assert ready.knowledge.version("story") != version
    rebuild(ready, folder, [copyright, story[0], story[1], ("Chapter 2", story[2][1] + "<p>More.</p>"), story[3], story[4]])
    assert ready.knowledge.done("story") == {1, 2}
    put(ready, 3, summary="Again.")
    assert ready.knowledge.done("story") == {1, 2, 3} and (ready.library.folder("story") / "knowledge.old.json").exists()


def test_chapters_in_another_order_give_nothing_away(ready, folder, story):
    put(ready, 0, summary="A.")
    put(ready, 1, summary="B, which takes A for granted.")
    rebuild(ready, folder, [story[1], story[0], *story[2:]])
    assert ready.knowledge.entries("story") == []


def test_version_changes_with_every_entry_and_is_empty_without(ready):
    assert ready.knowledge.version("story") == ""
    seen = set()
    for n in range(3):
        put(ready, n)
        seen.add(ready.knowledge.version("story"))
    assert len(seen) == 3 and "" not in seen
