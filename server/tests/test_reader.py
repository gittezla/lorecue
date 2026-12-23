import json
import re
import threading
import time

import pytest
from fakes import entry, everything_sent, person, sse

from lorecue import prompts
from lorecue.providers import most_tokens
from lorecue.reader import SCHEMA, JobError, Reader

ASKED = re.compile(r"Chapter with index (\d+)")


def index_of(body):
    return int(ASKED.findall(everything_sent(body))[-1])


@pytest.fixture
def reader(ready, ai):
    ready.settings.update(provider="anthropic")
    ready.settings.set_key("anthropic_api_key", "k")
    ai.reply = lambda body: json.dumps(entry(index_of(body), summary=f"Summary {index_of(body)}."))
    threading.Thread(target=ready.reader.run, daemon=True).start()
    return ready.reader


def wait(reader, state, seconds=10):
    end = time.time() + seconds
    while time.time() < end:
        job = reader.list()[-1]
        if job["state"] == state:
            return job
        time.sleep(0.02)
    raise AssertionError(reader.list()[-1])


def test_a_whole_book(reader, ready, ai):
    reader.start("story", budget=5)
    job = wait(reader, "done")
    assert [index_of(b) for b in ai.seen] == [0, 1, 2, 3, 4] and job["done"] == 5
    assert ready.knowledge.done("story") == {0, 1, 2, 3, 4}
    assert ready.knowledge.document("story")["madeWith"] == "anthropic" and ready.knowledge.document("story")["model"] == "claude-opus-5-6"
    assert job["spent"] == pytest.approx(5 * (1000 * 4 + 200 * 5 + 3000 * 0.2 + 500 * 20) / 1e6)
    assert job["usage"] == {"input": 5000, "write": 1000, "read": 15000, "output": 2500}
    # The conversation only grows, so the provider can use its cache
    for a, b in zip(ai.seen, ai.seen[1:]):
        assert b["messages"][:len(a["messages"])] == a["messages"]


def test_budget_stops_before_it_is_exceeded(reader, ready, ai):
    ai.usage = (0, 0, 0, 5000)                               # 0.10 dollars each
    reader.start("story", budget=0.35)
    job = wait(reader, "budget")
    assert job["spent"] == pytest.approx(0.3) and job["done"] == 3 and "limit" in job["message"]
    for spent, body in zip((0, 0.1, 0.2), ai.seen):               # even the longest possible answer would have fitted
        assert spent + body["max_tokens"] * 20 / 1e6 <= 0.35
    ai.usage = (0, 0, 0, 10)
    reader.start("story", budget=5)                          # a new job goes on where the last one stopped
    assert wait(reader, "done")["chapters"] == 2
    assert [index_of(b) for b in ai.seen] == [0, 1, 2, 3, 4]


@pytest.mark.parametrize("budget", [0.12, 0.3, 0.77])
def test_the_worst_answer_never_breaks_the_budget(reader, ai, budget):
    def reply(body):
        ai.usage = (0, len(everything_sent(body)) // 2, 0, body["max_tokens"])         # uses all it may
        return "not json"
    ai.reply = reply
    reader.start("story", budget=budget)
    end = time.time() + 10
    while reader.list()[-1]["state"] in ("waiting", "running") and time.time() < end:
        time.sleep(0.02)
    assert 0 <= reader.list()[-1]["spent"] <= budget


def test_unknown_price_needs_a_limit_in_tokens(reader, ready, ai):
    ready.settings.update(models={"anthropic": {"read": "brand-new"}})
    first = most_tokens(prompts.reader("en"), SCHEMA, ready.library.load("story").chapter(0))
    unknown = reader.estimate("story")
    assert unknown["usd"] is None and unknown["limit"] > 2 * unknown["inputTokens"]
    with pytest.raises(JobError, match="budgetTokens"):
        reader.start("story", budget=5)
    ai.usage = (0, 0, 0, 5000)
    reader.start("story", budget_tokens=first + 15_000)
    job = wait(reader, "budget")
    assert job["spent"] is None and 0 < sum(job["usage"].values()) <= first + 15_000


def test_a_request_nobody_knows_the_price_of_counts_in_full(reader, ready, ai):
    def cut_off(body):
        if len(ai.seen) == 1:
            return 200, {"Content-Type": "text/event-stream"}, sse()                    # breaks off before the usage is known
        return json.dumps(entry(index_of(body)))
    ai.reply, ai.usage = cut_off, (0, 0, 0, 0)
    reader.start("story", budget=5)
    job, first = wait(reader, "done"), ai.seen[0]
    assert job["usage"]["output"] == first["max_tokens"] and job["spent"] >= first["max_tokens"] * 20 / 1e6 and job["aside"] is None


def test_a_refused_request_costs_nothing(reader, ai):
    ai.reply = lambda body: (400, {}, {"error": {"message": "no"}})
    reader.start("story", budget=5)
    job = wait(reader, "failed")
    assert job["spent"] == 0 and sum(job["usage"].values()) == 0


def test_a_killed_service_counts_the_request_that_was_running(reader, ready):
    with reader.lock:
        reader.jobs.append({"id": "x", "state": "running", "key": "story", "spent": 1.0, "usage": {"input": 5, "write": 0, "read": 0, "output": 5},
                            "aside": {"input": 100, "output": 50, "usd": 0.25}})
        reader._save()
    job = Reader(ready.data, ready.library, ready.knowledge, ready.settings, ready.client).jobs[-1]
    assert (job["spent"], job["usage"]["input"], job["usage"]["output"], job["aside"]) == (1.25, 105, 55, None)


def test_parts_that_are_left_out_can_be_read_as_well(reader, ready, ai, folder, story):
    from fakes import make_epub
    make_epub(folder / "Ann Example/A Small Book/book.epub", [("Glossary", "<p>" + "Words of the harbour. " * 20 + "</p>"), story[0]])
    ready.library.build_all()
    assert [(c["index"], c["reason"]) for c in reader.estimate("story")["leftOut"]] == [(0, "front or back matter")]
    reader.start("story", budget=5)
    assert wait(reader, "done")["chapters"] == 1 and ready.knowledge.done("story") == {1}
    row = ready.book_rows()[0]
    assert (row["known"], row["chapters"], row["leftOut"]) == (1, 1, 1)                 # finished, but the rest can still be added
    reader.start("story", budget=5, include=[0])
    wait(reader, "done")
    row = ready.book_rows()[0]
    assert ready.knowledge.done("story") == {0, 1} and (row["known"], row["chapters"], row["leftOut"]) == (2, 2, 0)


def test_estimate(reader, ready):
    first = reader.estimate("story")
    assert first["usd"] > 0 and first["inputTokens"] > 0 and first["outputTokens"] > 0 and "2026" in first["note"]
    assert first["limit"] >= 2 * first["usd"]
    ready.knowledge.put("story", 0, entry(0), "agent")
    assert reader.estimate("story")["usd"] < first["usd"]
    ready.settings.update(provider="")
    with pytest.raises(JobError) as error:
        reader.estimate("story")
    assert error.value.code == "no_ai_key"


def test_mistakes_are_corrected(reader, ready, ai):
    def reply(body):
        n, tries = index_of(body), sum("breaks these rules" in m["content"] for m in body["messages"])
        return json.dumps(entry(n, summary="Fine." if n or tries else "x" * 5000))
    ai.reply = reply
    reader.start("story", budget=5)
    wait(reader, "done")
    assert "5000 characters" in everything_sent(ai.seen[1]) and len(ai.seen) == 6
    assert "breaks these rules" not in everything_sent(ai.seen[2])         # the attempt does not stay in the conversation


def test_small_things_are_put_right_without_another_request(reader, ready, ai):
    def reply(body):
        e = entry(index_of(body), characters=[person("River")])
        e["relations"] = [{"a": "River", "kind": "friend of", "b": "Nobody we know", "text": "They met once."}]
        return json.dumps(e)
    ai.reply = reply
    reader.start("story", budget=5)
    wait(reader, "done")
    assert len(ai.seen) == 5 and not ready.knowledge.entries("story")[0]["relations"]
    assert [c["name"] for c in ready.knowledge.entries("story")[0]["characters"]] == ["River"]


def test_a_paid_chapter_is_kept_when_the_money_ends_during_a_correction(reader, ready, ai):
    ai.usage = (0, 0, 0, 5000)                               # 0.10 dollars each
    ai.reply = lambda body: json.dumps(entry(index_of(body), characters=[person("River"), person("Lamp", role="")]))
    reader.start("story", budget=0.13)
    assert wait(reader, "budget")["done"] == 1 and len(ai.seen) == 1
    assert [c["name"] for c in ready.knowledge.entries("story")[0]["characters"]] == ["River"]


def test_a_conversation_ends_before_the_price_goes_up(ready):
    ready.settings.update(contextTokens=200_000)
    assert ready.reader._longest("anthropic", "claude-haiku-5-5") == 60_000
    assert ready.reader._longest("anthropic", "claude-opus-5-6") == 200_000


def test_what_cannot_be_corrected_is_cut_out(reader, ready, ai):
    ai.reply = lambda body: json.dumps(entry(index_of(body), characters=[person("River"), person("Lamp", role="")]))
    reader.start("story", budget=5)
    wait(reader, "done")
    assert [c["name"] for c in ready.knowledge.entries("story")[0]["characters"]] == ["River"]


def test_useless_answers_end_the_job_with_a_reason(reader, ai):
    ai.reply = lambda body: "I would rather talk about something else."
    reader.start("story", budget=5)
    assert "usable" in wait(reader, "failed")["message"] and len(ai.seen) == 3


def test_overload_in_the_middle_counts_and_goes_on(reader, ai):
    broken = [True]

    def reply(body):
        if broken:
            broken.pop()
            return 200, {"Content-Type": "text/event-stream"}, sse({"type": "message_start", "message": {"usage": {"input_tokens": 100_000}}},
                                                                   {"type": "error", "error": {"type": "overloaded_error"}})
        return json.dumps(entry(index_of(body)))
    ai.reply = reply
    ai.usage = (0, 0, 0, 0)
    reader.start("story", budget=5)
    assert wait(reader, "done")["usage"]["input"] == 100_000


def test_stop_and_only_one_job_for_a_book(reader, ready, ai):
    gate = threading.Event()

    def reply(body):
        if index_of(body) == 2:
            gate.wait(10)
        return json.dumps(entry(index_of(body)))
    ai.reply = reply
    job = reader.start("story", budget=5)
    with pytest.raises(JobError) as error:
        reader.start("story", budget=5)
    assert error.value.code == "busy"
    while len(ai.seen) < 3:
        time.sleep(0.02)
    assert reader.stop(job["id"])["state"] == "stopped"
    time.sleep(0.6)
    gate.set()
    time.sleep(0.3)
    assert reader.list()[-1]["state"] == "stopped" and ready.knowledge.done("story") == {0, 1} and len(ai.seen) == 3


def test_a_job_goes_on_after_a_restart(reader, ready, ai):
    gate = threading.Event()

    def reply(body):
        if index_of(body) == 3 and not gate.is_set():
            gate.wait(10)
        return json.dumps(entry(index_of(body)))
    ai.reply = reply
    reader.start("story", budget=5)
    while len(ai.seen) < 4:
        time.sleep(0.02)
    reader.shutdown()
    time.sleep(0.8)
    assert json.loads(reader.path.read_text())[-1]["state"] == "waiting"
    gate.set()
    again = Reader(ready.data, ready.library, ready.knowledge, ready.settings, ready.client)
    again.pause = 0.01
    threading.Thread(target=again.run, daemon=True).start()
    assert wait(again, "done")["done"] == 5
    asked = [index_of(b) for b in ai.seen]
    assert asked == [0, 1, 2, 3, 3, 4] and "Known characters" in everything_sent(ai.seen[4])
    again.shutdown()


def test_a_killed_service_leaves_a_job_that_goes_on(reader, ready):
    with reader.lock:
        reader.jobs.append({"id": "x", "state": "running", "key": "story"})
        reader._save()
    assert Reader(ready.data, ready.library, ready.knowledge, ready.settings, ready.client).jobs[-1]["state"] == "waiting"


def test_small_context_starts_new_conversations(reader, ready, ai):
    ready.settings.update(contextTokens=1000)
    reader.start("story", budget=5)
    wait(reader, "done")
    assert all(len(b["messages"]) == 1 for b in ai.seen) and "Summary 3." in everything_sent(ai.seen[4])
