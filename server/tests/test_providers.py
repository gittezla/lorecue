import json
import threading
import time

import pytest
from fakes import everything_sent, sse

from lorecue import net
from lorecue.ask import AskError
from lorecue.prompts import ENTRY_SCHEMA
from lorecue.providers import ProviderError, explain, most_tokens, openrouter_price, parse_json, valid_address

STREAM = {"Content-Type": "text/event-stream"}


@pytest.fixture
def client(app, ai):
    for name in ("anthropic", "openai", "openrouter", "custom"):
        app.settings.set_key(f"{name}_api_key", f"key-of-{name}")
    app.settings.update(customUrl=ai.url + "/custom/v1")
    return app.client


def ask(client, provider, model="big", **more):
    return client.ask(provider, model, "Rules.", [{"role": "user", "content": "Hello"}], 1000, **more)


@pytest.mark.parametrize("provider, path", [("anthropic", "/v1/messages"), ("openai", "/v1/chat/completions"),
                                            ("openrouter", "/api/v1/chat/completions"), ("custom", "/custom/v1/chat/completions")])
def test_each_provider(client, ai, provider, path):
    answer = ask(client, provider, schema=ENTRY_SCHEMA, effort="low")
    assert (answer.text, answer.stop) == ("An answer.", "end")
    assert answer.usage == {"input": 1000, "write": 200, "read": 3000, "output": 500}
    method, called, headers, _ = ai.calls[-1]
    headers = {k.lower(): v for k, v in headers.items()}
    assert (method, called) == ("POST", path)
    assert headers["x-api-key" if provider == "anthropic" else "authorization"].endswith(f"key-of-{provider}")
    body = ai.seen[-1]
    assert body["stream"] is True and body["model"] == "big"
    if provider == "anthropic":
        assert headers["anthropic-version"] == "2026-10-21" and body["max_tokens"] == 1000 and body["cache_control"] == {"type": "ephemeral"}
        assert body["output_config"] == {"format": {"type": "json_schema", "schema": ENTRY_SCHEMA}, "effort": "low"}
        assert not {"temperature", "top_p", "tool_choice", "thinking"} & set(body)
    else:
        assert body["response_format"]["json_schema"]["strict"] is True and body["stream_options"] == {"include_usage": True}
        assert body.get("max_completion_tokens" if provider == "openai" else "max_tokens") == 1000
        assert (body.get("store") is False) == (provider == "openai")
        assert ("provider" in body) == (provider == "openrouter")


def test_stable_part_is_marked_for_the_cache(client, ai):
    message = [{"role": "user", "content": "Question", "stable": "Long text"}]
    client.ask("anthropic", "big", "Rules.", message, 1000)
    assert ai.seen[-1]["messages"][0]["content"][0] == {"type": "text", "text": "Long text", "cache_control": {"type": "ephemeral"}}
    assert "cache_control" not in ai.seen[-1]
    client.ask("openai", "big", "Rules.", message, 1000)
    assert ai.seen[-1]["messages"][1] == {"role": "user", "content": "Long text\n\nQuestion"}


def test_schemas_are_strict_everywhere():
    def walk(node):
        if node.get("type") == "object":
            assert node["additionalProperties"] is False and set(node["required"]) == set(node["properties"])
            for child in node["properties"].values():
                walk(child)
        elif node.get("type") == "array":
            walk(node["items"])
    walk(ENTRY_SCHEMA)


def test_openrouter_tells_the_cost(client, ai):
    ai.cost = 0.0123
    assert ask(client, "openrouter").usd == 0.0123
    assert ask(client, "openrouter", model="anthropic/x") and ai.seen[-1]["cache_control"] == {"type": "ephemeral"}


@pytest.mark.parametrize("status, body, words", [
    (401, {"error": {"message": "bad key sk-abcdefghijk"}}, "does not accept the API key"), (402, {}, "credit"),
    (400, {"error": {"message": "Your credit balance is too low"}}, "credit"), (429, {"error": {"code": "insufficient_quota"}}, "credit"),
    (404, {"error": {"message": "model x"}}, "does not know"), (400, {"error": {"message": "wrong field, key sk-ant-abcdefghijk"}}, "wrong field")])
def test_errors_for_people(client, ai, status, body, words):
    ai.reply = lambda _: (status, {}, body)
    for provider in ("anthropic", "openai", "openrouter"):
        with pytest.raises(ProviderError, match=words) as error:
            ask(client, provider)
        assert "abcdefghijk" not in str(error.value) and "key-of" not in str(error.value)
        assert not error.value.retry


def test_overload_is_tried_again_when_there_is_time(client, ai):
    answers = [(529, {"retry-after": "0"}, {"error": {"type": "overloaded_error"}}), "Now."]
    ai.reply = lambda _: answers.pop(0)
    stop = threading.Event()
    stop.wait = lambda pause: False                          # no real waiting in a test
    assert ask(client, "anthropic", stop=stop).text == "Now."
    ai.reply = lambda _: (503, {}, {})
    with pytest.raises(ProviderError, match="overloaded"):
        ask(client, "openai")
    assert explain("openai", 503, {}, {"Retry-After": "17"}).wait == 17


def test_broken_off_answers_carry_their_tokens(client, ai):
    ai.reply = lambda _: (200, STREAM, sse({"type": "message_start", "message": {"usage": {"input_tokens": 77}}},
                                           {"type": "error", "error": {"type": "overloaded_error"}}))
    with pytest.raises(ProviderError) as error:
        ask(client, "anthropic")
    assert error.value.retry and error.value.usage["input"] == 77 and len(ai.seen) == 1
    ai.reply = lambda _: (200, STREAM, sse({"choices": [{"delta": {"content": "Half an"}}]}))
    with pytest.raises(ProviderError) as error:
        ask(client, "openai")
    assert error.value.usage["output"] > 0
    ai.reply = lambda _: (200, STREAM, sse({"error": {"code": 502, "message": "upstream"}, "choices": [{"finish_reason": "error"}]}))
    with pytest.raises(ProviderError, match="502"):
        ask(client, "openrouter")


def test_stops_and_refusals(client, ai):
    def stream(reason):
        return lambda _: (200, STREAM, sse({"type": "message_start", "message": {}}, {"type": "message_delta", "delta": {"stop_reason": reason}, "usage": {}}))
    for reason, ours in (("max_tokens", "length"), ("refusal", "refusal"), ("model_context_window_exceeded", "length"), ("schema_enforcement_failed", "other")):
        ai.reply = stream(reason)
        assert ask(client, "anthropic").stop == ours
    ai.reply = lambda _: (200, STREAM, sse({"choices": [{"delta": {"refusal": "No"}, "finish_reason": "stop"}]}))
    assert ask(client, "openai").stop == "refusal"


def test_small_servers_without_structured_output_or_streams(client, ai):
    def reply(body):
        if "response_format" in body:
            return 400, {}, {"error": {"message": "unknown field"}}
        return 200, {"Content-Type": "application/json"}, {"choices": [{"message": {"content": '```json\n{"a": 1}\n```'}, "finish_reason": "stop"}]}
    ai.reply = reply
    answer = ask(client, "custom", schema=ENTRY_SCHEMA)
    assert parse_json(answer.text) == {"a": 1} and answer.usage["input"] > 0 and answer.usage["output"] > 0


def test_a_request_can_be_stopped(client, ai):
    def slow():
        yield b'data: {"type": "message_start", "message": {"usage": {"input_tokens": 5}}}\n\n'
        time.sleep(20)
        yield b""
    ai.reply = lambda _: (200, STREAM, slow())
    stop, started = threading.Event(), time.time()
    threading.Timer(0.3, stop.set).start()
    with pytest.raises(net.Cancelled) as error:
        ask(client, "anthropic", stop=stop)
    assert time.time() - started < 5 and error.value.usage["input"] == 5


def test_redirects_are_not_followed(client, ai):
    ai.reply = lambda _: (302, {"Location": "http://127.0.0.1:1/"}, {})
    with pytest.raises(ProviderError, match="redirect"):
        ask(client, "openai")
    assert len(ai.calls) == 1


def test_models_and_live_prices(client, app):
    assert client.models("anthropic") == ["big", "small"]
    assert app.prices.of("openrouter", "big") is None
    client.learn_prices("openrouter", "big")
    assert app.prices.of("openrouter", "big") == pytest.approx({"input": 2, "output": 10, "read": 0.1, "write": 2})
    long = openrouter_price({"prompt": "0.0000001", "completion": "0.0000005", "overrides": [{"min_prompt_tokens": 100000, "prompt": "0.0000005", "completion": "0.0000025"}]})
    assert long["above"] == 99_999 and long["input"] == pytest.approx(0.1) and long["long"]["output"] == pytest.approx(2.5)
    assert openrouter_price({"prompt": "-1", "completion": "-1"}) is None and openrouter_price(None) is None


def test_only_models_that_can_read_are_listed(client, ai):
    names = ["gpt-6.2-sol", "text-embedding-3-large", "whisper-1", "gpt-image-2", "gpt-realtime", "omni-moderation", "gpt-6.2-sol:batch"]
    ai.handle = lambda *_: (200, {}, {"data": [{"id": n} for n in names]})
    assert client.models("openai") == ["gpt-6.2-sol"]


def test_prices(app):
    usage = {"input": 1_000_000, "write": 0, "read": 0, "output": 1_000_000}
    assert app.prices.cost("anthropic", "claude-opus-5-6", usage) == 24
    assert app.prices.cost("anthropic", "claude-haiku-5-5", usage) == 3.0                       # above 100,000 tokens
    assert app.prices.cost("anthropic", "claude-haiku-5-5", {**usage, "input": 1000}) == pytest.approx(0.5001)
    assert app.prices.cost("openai", "brand-new", usage) is None and app.prices.cost("custom", "claude-opus-5-6", usage) is None
    (app.data / "prices.json").write_text(json.dumps({"date": "2030-01-01", "models": {"brand-new": {"input": 1, "output": 1}}}))
    assert app.prices.cost("openai", "brand-new", usage) == 2 and app.prices.date() == "2030-01-01"


def test_parsing_and_addresses():
    assert parse_json('Sure! {"a": 1} Done.') == {"a": 1} and parse_json("[1]") is None and parse_json("no") is None
    assert valid_address("http://192.0.2.1:8000/v1") and not valid_address("ftp://x") and not valid_address("http://a:b@x/")
    assert not valid_address("http://x:99999/")


def test_no_sign_in_with_a_subscription_is_possible():
    import re
    from pathlib import Path
    code = "\n".join(p.read_text() for p in (Path(__file__).parents[1] / "lorecue").glob("*.py")).lower()
    assert not re.search(r"oauth|credentials\.json|claude\.ai|setup-token|refresh_token", code)


def test_questions_need_a_user_and_count_the_daily_budget(client, app, ready, ai, http):
    app.settings.update(provider="anthropic", askDailyUsd=0.06)
    body = {"question": "Who?", "until": 5, "version": ready.library.ready("story")["version"]}
    status, answer = http("POST", "/v1/books/story/ask", body, token="reader-token")
    assert (status, answer) == (200, {"answer": "An answer.", "chapter": "Chapter 0"})
    assert app.asker.spent()["usd"] == pytest.approx((1000 * 4 + 200 * 5 + 3000 * 0.2 + 500 * 20) / 1e6)
    for _ in range(2):
        assert http("POST", "/v1/books/story/ask", body, token="reader-token")[0] == 200
    status, answer = http("POST", "/v1/books/story/ask", body, token="reader-token")
    assert (status, answer["error"]) == (429, "budget_reached") and len(ai.seen) == 3
    assert all(n * 0.0156 + b["max_tokens"] * 20 / 1e6 <= 0.06 for n, b in enumerate(ai.seen))
    assert "Question\nWho?" in everything_sent(ai.seen[-1])


@pytest.fixture
def asker(app, ready, ai):
    app.settings.set_key("anthropic_api_key", "k")
    app.settings.update(provider="anthropic")
    return app.asker


def test_two_questions_cannot_use_the_same_rest(asker, app, ai):
    app.settings.update(askDailyUsd=0.06)
    gate, results = threading.Event(), []

    def reply(body):
        gate.wait(10)
        return "An answer."
    ai.reply, ai.usage = reply, (0, 0, 0, 2000)

    def ask():
        try:
            results.append(asker.ask("story", "Who?", 5, [])[0])
        except AskError as error:
            results.append(error.code)
    both = [threading.Thread(target=ask) for _ in range(2)]
    for thread in both:
        thread.start()
    while not results:                                       # one of them is refused while the other one is still waiting
        time.sleep(0.01)
    assert results == ["budget_reached"]
    gate.set()
    for thread in both:
        thread.join()
    assert sorted(results) == ["An answer.", "budget_reached"] and len(ai.seen) == 1 and asker.spent()["usd"] == pytest.approx(0.04)


def test_a_question_that_breaks_off_is_not_free(asker, ai):
    ai.reply = lambda body: (200, {"Content-Type": "text/event-stream"}, sse())
    with pytest.raises(AskError):
        asker.ask("story", "Who?", 5, [])
    assert asker.spent()["usd"] > ai.seen[0]["max_tokens"] * 20 / 1e6
    before = asker.spent()
    ai.reply = lambda body: (400, {}, {"error": {"message": "no"}})                 # refused, so nothing has to be paid
    with pytest.raises(AskError):
        asker.ask("story", "Who?", 5, [])
    assert asker.spent() == before


def test_dense_texts_get_a_higher_estimate():
    assert most_tokens("word " * 300) >= 1000 and most_tokens("\u6f22" * 1000) >= 3000
