"""The most important promise. Nothing from behind the position of the reader ever reaches a provider."""
import json
import random
import re

import pytest
from fakes import entry, everything_sent, person

from lorecue.ask import finished, passages

MARK = re.compile(r"Mark(\d\d)x(\d\d\d)|lamp(\d+)|Secret(\d)|Chapter (\d)")


def highest(text):
    """The furthest sentence of the story that can be recognised in a text, sentences count from 0."""
    best = -1
    for a, b, lamp, secret, heading in MARK.findall(text):
        if heading:
            best = max(best, int(heading) * 41)
        elif secret:                                         # stands only in the knowledge entry of a chapter
            best = max(best, int(secret) * 41 + 40)
        elif lamp:
            best = max(best, int(lamp) // 100 * 41 + 1 + int(lamp) % 100)
        else:
            best = max(best, int(a) * 41 + 1 + int(b))
    return best


def know(app, chapters=range(5)):
    for n in chapters:
        app.knowledge.put("story", n, entry(n, summary=f"Secret{n} came out.", characters=[person("River", portrait=f"Secret{n} of the river.")],
                                            terms=[{"name": f"House {n}", "aliases": [], "kind": "place", "text": f"Secret{n} in the house."}]), "claude-code")


@pytest.fixture
def asking(ready, ai):
    ready.settings.update(provider="anthropic")
    ready.settings.set_key("anthropic_api_key", "k")
    ready.settings.update(askDailyUsd=1000)
    return ready


QUESTIONS = ["Who walked past house seven?", "What about lamp and coins near river 4?", "Mark04x039", "Secret4 river house", "", "?"]


@pytest.mark.parametrize("known", [[], [0, 1], range(5)])
def test_ask_sends_nothing_behind_the_position(asking, ai, known):
    know(asking, known)
    r = random.Random(7)
    places = [0, 1, 39, 40, 41, 42, 81, 82, 203, 204] + [r.randrange(205) for _ in range(40)]
    for sentence in places:
        asking.asker.ask("story", r.choice(QUESTIONS) or "Who?", sentence, [])
        sent = everything_sent(ai.seen[-1]).split("Question\n")[0]
        assert highest(sent) <= sentence
        assert f"Mark{(sentence - 1) // 41:02d}" in sent or sentence % 41 == 0      # and what was just read is there


def test_ask_uses_knowledge_only_of_finished_chapters(asking, ai):
    know(asking)
    asking.asker.ask("story", "Who?", 82, [])                 # first sentence of the third chapter
    sent = everything_sent(ai.seen[-1])
    assert "Secret0" in sent and "Secret1" in sent and "Secret2" not in sent
    asking.asker.ask("story", "Who?", 81, [])                 # last sentence of the second chapter, not passed yet
    assert "Secret1" not in everything_sent(ai.seen[-1])


def test_passages_for_random_questions(ready):
    book, r = ready.library.load("story"), random.Random(3)
    for _ in range(150):
        end = r.randrange(205)
        question = " ".join(r.choice(book.sentences) for _ in range(2))
        assert highest(passages(book, end, question)) < max(end, 0) or end == 0


def test_finished_chapters():
    rows = [{"until": 10}, {"until": 20}]
    assert finished(rows, 9, 20) == []
    assert finished(rows, 10, 20) == rows[:1]
    assert finished(rows, 18, 20) == rows[:1]
    assert finished(rows, 19, 20) == rows


def test_reading_never_shows_a_later_chapter(asking, ai):
    reached = []

    def reply(body):
        n = int(re.findall(r"Chapter with index (\d+)", everything_sent(body))[-1])
        reached.append((n, highest(everything_sent(body))))
        return json.dumps(entry(n, summary=f"Secret{n} came out."))
    ai.reply = reply
    for limit in (100_000, 30_000):
        asking.settings.update(contextTokens=limit)
        asking.knowledge.delete("story")
        asking.reader.start("story", budget=50)
        job = asking.reader.jobs[-1]
        import threading
        assert asking.reader._read(job, threading.Event()) == ("done", "")
        job["state"] = "done"
    assert [n for n, _ in reached] == [0, 1, 2, 3, 4] * 2
    assert all(n * 41 < far <= n * 41 + 40 for n, far in reached)


def test_state_before_a_chapter(ready):
    know(ready)
    for n in range(6):
        state = json.dumps(ready.knowledge.before("story", n))
        assert re.findall(r"Secret(\d) came", state) == [str(k) for k in range(n)]
        assert highest(state) < n * 41


def test_position_by_time(asking, ai, http, abs_server):
    from conftest import chapter_sentences, transcribe

    from lorecue.words import words
    asking.library.set_transcribe("story", True)
    spoken = [w for n in range(5) for s in [f"Chapter {n}"] + chapter_sentences(n) for w in words(s)]
    transcribe(asking, "story", [(w, i * 0.05) for i, w in enumerate(spoken)])
    asking.library.build_all()
    book = asking.library.load("story")
    for sentence in (3, 50, 120):
        status, _ = http("POST", "/v1/books/story/ask", {"question": "Who?", "time": book.times[sentence] + 0.01, "version": book.text["version"]},
                         token="reader-token")
        assert status == 200 and highest(everything_sent(ai.seen[-1])) == sentence


def test_later_answers_do_not_come_back_through_the_history(asking, ai, http):
    version = asking.library.ready("story")["version"]
    body = {"question": "Who?", "sentence": 50, "version": version,
            "history": [{"question": "early?", "answer": "early!", "sentence": 20}, {"question": "late?", "answer": "late!", "sentence": 90}]}
    assert http("POST", "/v1/books/story/ask", body, token="reader-token")[0] == 200
    sent = everything_sent(ai.seen[-1])
    assert "early!" in sent and "late!" not in sent
