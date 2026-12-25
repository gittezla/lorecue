import json
import os
import re
import stat
import time

import pytest
from conftest import transcribe
from fakes import entry, make_epub, png

from lorecue import net
from lorecue.auth import Auth


def test_ping_needs_no_sign_in(http):
    assert http("GET", "/ping") == (200, {"service": "lorecue", "version": "0.7.3", "api": 1})


CALLS = [("GET", "/v1/books"), ("GET", "/v1/books/story/text"), ("GET", "/v1/books/story/images/0"), ("GET", "/v1/books/story/knowledge"),
         ("POST", "/v1/books/story/ask"), ("GET", "/v1/backup"), ("POST", "/v1/backup")]
WRITER = [("GET", "/v1/books/story/chapters"), ("GET", "/v1/books/story/chapters/0"), ("GET", "/v1/books/story/state?before=0"),
          ("PUT", "/v1/books/story/chapters/0/knowledge")]
OWNER = [("GET", "/v1/jobs"), ("POST", "/v1/jobs"), ("DELETE", "/v1/jobs/x"), ("GET", "/v1/jobs/estimate?key=story"),
         ("GET", "/v1/ai"), ("PUT", "/v1/ai"), ("PUT", "/v1/ai/key"), ("GET", "/v1/ai/models?provider=openai")]
COMMAND = [("GET", "/v1/status"), ("PUT", "/v1/books/story/transcript")]


@pytest.mark.parametrize("method, path", CALLS + WRITER + OWNER + COMMAND)
def test_nothing_without_a_valid_token(ready, http, method, path):
    for token in ("", "wrong", "off-token"):
        status, body = http(method, path, {} if method != "GET" else None, token=token)
        assert (status, body["error"]) == (401, "unauthorized") and body["message"]


@pytest.mark.parametrize("method, path", WRITER + OWNER + COMMAND)
def test_users_can_only_read(ready, http, method, path):
    assert http(method, path, {} if method != "GET" else None, token="reader-token")[0] == 403


def test_every_token_only_does_its_own_work(ready, http):
    importer, command = ready.settings.key("import_token"), ready.settings.key("command_token")
    assert importer and command and importer != command

    def forbidden(token, calls):
        return [http(m, p, {} if m != "GET" else None, token=token)[0] == 403 for m, p in calls]
    assert all(forbidden(importer, OWNER + COMMAND + CALLS[-3:])) and not any(forbidden(importer, WRITER))
    assert all(forbidden(command, OWNER + WRITER + CALLS)) and not any(forbidden(command, COMMAND))
    assert not any(forbidden("admin-token", OWNER + WRITER + COMMAND)) and ready.reader.list() == []


def test_somebody_who_is_no_admin_any_more(app, ready, http, abs_server):
    sign_in(http)
    assert http("GET", "/v1/jobs", token="admin-token")[0] == 200 and http.setup("GET", "state")[0] == 200
    abs_server.users["admin-token"]["type"] = "user"
    assert http("GET", "/v1/jobs", token="admin-token")[0] == 403
    assert http.setup("POST", "token", {})[0] == 401 and http.setup("GET", "state")[0] == 401


def test_a_page_that_is_only_looked_at_asks_once_a_minute(app, abs_server):
    now = [1000.0]
    auth = Auth(app.abs, app.settings, clock=lambda: now[0])
    session, calls = auth.open_session("admin-token"), len(abs_server.calls)
    assert auth.session(session) and auth.session(session) and len(abs_server.calls) == calls + 1
    now[0] += 61
    abs_server.users["admin-token"]["isActive"] = False
    assert not auth.session(session) and not auth.session("")


def test_book_list_and_text(ready, http):
    status, body = http("GET", "/v1/books", token="reader-token")
    assert status == 200 and body["features"] == {"ask": False, "summaries": ""}
    b = body["books"][0]
    assert b["ebookItemId"] == ""
    assert set(b) == {"key", "itemId", "ebookItemId", "title", "author", "timed", "version", "knowledgeVersion", "sentences", "size", "images", "imageBytes", "readAlong", "summaries"}
    assert b["readAlong"] == {"state": "off", "percent": 0, "secondsLeft": 0}
    assert (b["key"], b["itemId"], b["timed"], b["knowledgeVersion"], b["sentences"], b["images"]) == ("story", "story", False, "", 205, 0)
    status, text = http("GET", "/v1/books/story/text", token="reader-token")
    assert text["format"] == 1 and text["version"] == b["version"] and len(text["chapters"]) == 5
    assert all("times" not in p for p in text["paragraphs"]) and text["paragraphs"][0]["heading"] is True
    r = http("GET", "/v1/books/story/text", token="reader-token", headers={"Accept-Encoding": "gzip"}, raw=True)
    import gzip
    assert r.headers["Content-Encoding"] == "gzip" and json.loads(gzip.decompress(r.body)) == text and len(r.body) == b["size"]


def test_images(app, folder, abs_server, http):
    make_epub(folder / "A/Pic/p.epub", [("One", '<p><img src="pic.png"/>Text.</p>')])
    abs_server.add("pic", "Pic", epub="A/Pic/p.epub")
    app.library.scan_now()
    app.library.build_all()
    r = http("GET", "/v1/books/pic/images/0", token="reader-token", raw=True)
    assert r.status == 200 and r.headers["Content-Type"] == "image/png" and r.body == png()
    assert http("GET", "/v1/books/pic/images/1", token="reader-token")[0] == 404


def test_users_only_see_what_audiobookshelf_shows_them(ready, http, abs_server):
    ready.knowledge.put("story", 0, entry(0), "agent")
    abs_server.hidden["reader-token"] = {"story"}
    assert http("GET", "/v1/books", token="reader-token")[1]["books"] == []
    assert len(http("GET", "/v1/books", token="admin-token")[1]["books"]) == 1
    for method, path in CALLS[1:5]:
        status, body = http(method, path, {} if method == "POST" else None, token="reader-token")
        assert status == 404
    assert "A Small Book" not in json.dumps(body)


def test_a_pair_needs_both_items(app, folder, abs_server, http):
    make_epub(folder / "e/Door/d.epub", [("One", "<p>Hello there.</p>")])
    (folder / "a/Door").mkdir(parents=True)
    (folder / "a/Door/d.m4b").write_bytes(b"1")
    abs_server.add("aud", "Door", tracks=[("a/Door/d.m4b", 60.0)])
    abs_server.add("txt", "Door", epub="e/Door/d.epub")
    app.library.scan_now()
    app.library.build_all()
    abs_server.hidden["reader-token"] = {"txt"}
    assert http("GET", "/v1/books/aud/text", token="reader-token")[0] == 404
    assert http("GET", "/v1/books/aud/text", token="admin-token")[0] == 200
    row = http("GET", "/v1/books", token="admin-token")[1]["books"][0]
    assert (row["itemId"], row["ebookItemId"]) == ("aud", "txt")


def test_a_yes_is_remembered_for_ten_minutes(app, abs_server):
    now = [1000.0]
    auth = Auth(app.abs, app.settings, clock=lambda: now[0])
    assert auth.user("reader-token").id == "u-reader"
    calls = len(abs_server.calls)
    now[0] += 599
    assert auth.user("reader-token") and len(abs_server.calls) == calls
    now[0] += 2
    del abs_server.users["reader-token"]
    assert auth.user("reader-token") is None


def test_audiobookshelf_is_down(ready, http, abs_server):
    abs_server.down = True
    status, body = http("GET", "/v1/books", token="reader-token")
    assert (status, body["error"]) == (503, "busy") and "Audiobookshelf" in body["message"]


def test_stale_and_bad_questions(ready, http):
    ready.settings.set_key("anthropic_api_key", "k")
    ready.settings.update(provider="anthropic")
    version = ready.library.ready("story")["version"]
    good = {"question": "Who?", "until": 3, "version": version}
    status, body = http("POST", "/v1/books/story/ask", {**good, "version": "old"}, token="reader-token")
    assert (status, body["error"]) == (409, "stale")
    for change in ({"question": ""}, {"question": "x" * 1001}, {"until": -1}, {"until": "3"}, {"until": None}, {"until": True}, {"until": 0},
                   {"history": "x"}, {"history": [{"question": 1, "answer": "x"}]}):
        assert http("POST", "/v1/books/story/ask", {**good, **change}, token="reader-token")[1]["error"] == "bad_request", change
    assert http("POST", "/v1/books/story/ask", good, token=ready.settings.key("import_token"))[0] == 403
    assert http("GET", "/v1/books", token="reader-token")[1]["features"] == {"ask": True, "summaries": ""}
    ready.settings.set_key("anthropic_api_key", "")
    status, body = http("POST", "/v1/books/story/ask", good, token="reader-token")
    assert (status, body["error"]) == (503, "no_ai_key")


def test_provider_errors_are_never_a_sign_in_error(ready, http, ai):
    ready.settings.set_key("anthropic_api_key", "k")
    ready.settings.update(provider="anthropic")
    ai.reply = lambda _: (401, {}, {"error": {"message": "invalid"}})
    status, body = http("POST", "/v1/books/story/ask", {"question": "Who?", "until": 3, "version": ready.library.ready("story")["version"]},
                        token="reader-token")
    assert (status, body["error"]) == (502, "provider_error")


def test_import_calls(ready, http):
    token = ready.settings.key("import_token")
    assert len(http("GET", "/v1/books", token=token)[1]["books"]) == 1
    status, body = http("GET", "/v1/books/story/chapters", token=token)
    assert body["chapters"][1] == {"index": 1, "title": "Chapter 1", "from": 41, "until": 82, "characters": body["chapters"][1]["characters"],
                                   "done": False, "skip": False, "reason": ""}
    status, chapter = http("GET", "/v1/books/story/chapters/1", token=token)
    assert len(chapter["text"]) == body["chapters"][1]["characters"] and "Mark01x039" in chapter["text"] and "Mark02" not in chapter["text"]
    assert http("GET", "/v1/books/story/chapters/9", token=token)[0] == 404
    path = "/v1/books/story/chapters/1/knowledge"
    version = {"version": chapter["version"]}
    assert http("PUT", path, entry(1), token=token)[1]["message"].startswith("version is missing")
    status, body = http("PUT", path, {**entry(1, summary=""), **version}, token=token)
    assert (status, body["error"]) == (400, "bad_request") and body["problems"] == ["The summary is missing or not text"]
    assert http("PUT", path, {**entry(1), "version": "old"}, token=token)[1]["error"] == "stale"
    status, body = http("PUT", path, {**entry(1), **version}, token=token)
    assert status == 200 and body["knowledgeVersion"]
    assert http("GET", "/v1/books/story/chapters", token=token)[1]["chapters"][1]["done"] is True
    status, state = http("GET", "/v1/books/story/state?before=2", token=token)
    assert set(state) == {"before", "characters", "terms", "relations", "summaries"} and len(state["summaries"]) == 1
    assert http("GET", "/v1/books/story/state?before=1", token=token)[1]["summaries"] == []
    assert http("GET", "/v1/books/story/state", token=token)[0] == 400
    status, knowledge = http("GET", "/v1/books/story/knowledge", token="reader-token")
    assert set(knowledge) == {"format", "key", "textVersion", "language", "madeWith", "model", "createdAt", "chapters"}
    assert knowledge["madeWith"] == "agent" and set(knowledge["chapters"][0]) == {"index", "title", "from", "until", "summary", "characters", "terms", "relations"}


def test_jobs_calls(ready, http, ai):
    ready.settings.set_key("anthropic_api_key", "k")
    ready.settings.update(provider="anthropic")
    status, body = http("GET", "/v1/jobs/estimate?key=story", token="admin-token")
    assert status == 200 and {"inputTokens", "outputTokens", "usd", "model", "note"} <= set(body) and body["providerName"] == "Anthropic"
    assert http("POST", "/v1/jobs", {"key": "story"}, token="admin-token")[0] == 400
    status, job = http("POST", "/v1/jobs", {"key": "story", "budget": 1}, token="admin-token")
    assert status == 200 and http("GET", "/v1/jobs", token="admin-token")[1]["jobs"][0]["id"] == job["id"]
    assert http("DELETE", f"/v1/jobs/{job['id']}", token="admin-token")[1]["state"] == "stopped"
    assert http("DELETE", "/v1/jobs/nothing", token="admin-token")[0] == 404


def test_an_admin_chooses_the_ai_in_the_app(ready, http, ai):
    def put(path, body):
        return http("PUT", path, body, token="admin-token")
    status, body = http("GET", "/v1/ai", token="admin-token")
    assert status == 200 and body["provider"] == "" and [p["id"] for p in body["providers"]] == ["anthropic", "openai", "openrouter", "custom"]
    assert put("/v1/ai", {"provider": "openrouter"})[0] == 400 and put("/v1/ai", {"provider": "me"})[0] == 400
    assert put("/v1/ai/key", {"provider": "custom", "key": "x"})[0] == 400 and put("/v1/ai/key", {"provider": "openai", "key": " "})[0] == 400
    ai.refused = "wrong-key"
    for provider in ("openrouter", "openai", "anthropic"):
        status, body = put("/v1/ai/key", {"provider": provider, "key": "wrong-key"})
        assert status == 400 and "does not accept" in body["message"] and not ready.settings.key(provider + "_api_key")
    status, body = put("/v1/ai/key", {"provider": "openrouter", "key": "very-hidden"})
    assert status == 200 and body["provider"] == "openrouter" and "very-hidden" not in json.dumps(body)
    put("/v1/ai/key", {"provider": "openai", "key": "other"})
    assert put("/v1/ai", {"provider": "openrouter", "model": "big"})[1]["providers"][2]["model"] == "big"
    assert put("/v1/ai", {"askModel": "small"})[1]["providers"][2]["model"] == "big"                    # the other choice stays
    assert ready.settings.get("models")["openrouter"] == {"read": "big", "ask": "small"}
    for path in ("/v1/ai/models?provider=openrouter", "/v1/ai/models?provider=openrouter&key=story"):
        status, body = http("GET", path, token="admin-token")
        assert [m["id"] for m in body["models"]] == ["big", "small"] and body["models"][0]["usd"] is not None and body["models"][1]["usd"] is None
        assert body["novel"] == ("story" not in path)
    assert http("GET", "/v1/ai/models?provider=anthropic", token="admin-token")[0] == 400


def test_backup_per_user(app, http):
    assert http("GET", "/v1/backup", token="reader-token")[0] == 404
    assert http("POST", "/v1/backup", {"device": "phone", "data": {"marks": [1, "ä"]}}, token="reader-token")[0] == 200
    assert http("GET", "/v1/backup", token="reader-token") == (200, {"device": "phone", "data": {"marks": [1, "ä"]}})
    assert http("GET", "/v1/backup", token="admin-token")[0] == 404
    assert http("POST", "/v1/backup", {"device": "phone"}, token="reader-token")[0] == 400
    folder = app.data / "backups" / "u-reader"
    for day in range(1, 20):
        (folder / f"2020-01-{day:02d}.json.gz").write_bytes(b"old")
    http("POST", "/v1/backup", {"device": "phone", "data": 2}, token="reader-token")
    assert len(list(folder.iterdir())) == 14
    newest = max(folder.iterdir())
    newest.write_bytes(b"broken")
    assert app.backup.latest("u-reader") is None              # the older ones here are broken as well, no crash


def test_odd_requests(ready, http):
    assert http("GET", "/nothing")[0] == 404 and http("PUT", "/v1/books")[0] == 405
    assert http("GET", "/v1/books/..%2f..%2fkeys.json/text", token="admin-token")[0] == 404
    assert http("GET", "/setup/../keys.json")[0] == 404
    r = net.Request("POST", http.url + "/v1/backup", {"Authorization": "Bearer reader-token"}, b"[]").read()
    assert r.status == 400
    assert http("POST", "/v1/jobs", b"x" * 1_000_001, token="admin-token", raw=True).status == 413


# ---------------------------------------------------------------- setup page

def sign_in(http, **body):
    r = http("POST", "/setup/api/login", body or {"username": "ada", "password": "right"}, headers={"X-Lorecue": "setup"}, raw=True)
    if r.status == 200:
        http.cookie = r.headers["Set-Cookie"].split(";")[0]
    return r


def test_sign_in(app, http):
    r = sign_in(http)
    cookie = r.headers["Set-Cookie"]
    assert r.status == 200 and "HttpOnly" in cookie and "SameSite=Strict" in cookie and "Path=/setup" in cookie
    assert http.setup("GET", "state")[0] == 200
    assert http.setup("POST", "logout", {})[0] == 200 and http.setup("GET", "state")[0] == 401


def test_only_admins_get_in(app, http):
    assert sign_in(http, username="ben", password="right").status == 403
    assert sign_in(http, username="ada", password="wrong").status == 403
    assert sign_in(http, key="reader-token").status == 403
    assert sign_in(http, key="admin-token").status == 200


def test_too_many_wrong_sign_ins(app, http):
    for _ in range(5):
        assert sign_in(http, username="ada", password="wrong").status == 403
    assert sign_in(http).status == 429
    app.auth.failures = [(t - 601, a) for t, a in app.auth.failures]
    assert sign_in(http).status == 200


def test_other_pages_cannot_use_the_session(app, http):
    sign_in(http)
    assert http("GET", "/setup/api/state")[0] == 403
    assert http("POST", "/setup/api/token", {})[0] == 403
    assert http.setup("POST", "scan", {}, **{"Sec-Fetch-Site": "cross-site"})[0] == 403
    assert http.setup("POST", "scan", {}, **{"Sec-Fetch-Site": "same-origin"})[0] == 200


def test_security_headers_and_no_inline_code(app, http):
    r = http("GET", "/setup", raw=True)
    policy = r.headers["Content-Security-Policy"]
    assert "default-src 'none'" in policy and "unsafe" not in policy and "frame-ancestors 'none'" in policy
    assert r.headers["X-Content-Type-Options"] == "nosniff" and r.headers["Cache-Control"] == "no-store"
    page = r.body.decode()
    assert not re.search(r"<style|style=|\son\w+=|https?://(?!192\.0\.2\.)", page) and "<script src=" in page
    script = http("GET", "/setup/app.js", raw=True).body.decode()
    assert "innerHTML" not in script and "http://" not in script and "https://" not in script
    assert http("GET", "/", raw=True).status == 303


KEYS = ("anthropic_api_key", "openai_api_key", "openrouter_api_key", "custom_api_key")


def test_keys_go_in_but_never_out(app, http, capsys):
    sign_in(http)
    for name in KEYS:
        assert http.setup("POST", "key", {"name": name, "value": f"very-hidden-{name}"})[0] == 200
    assert http.setup("POST", "key", {"name": "audiobookshelf_api_key", "value": "admin-token"})[0] == 200
    for path in ("state", "estimate?key=x", "models?provider=anthropic"):
        body = json.dumps(http.setup("GET", path)[1])
        assert "very-hidden" not in body and "admin-token" not in body and app.settings.key("import_token") not in body
    assert http.setup("GET", "state")[1]["keys"]["openai_api_key"] == "page"
    assert stat.S_IMODE(os.stat(app.data / "keys.json").st_mode) == 0o600
    assert [p.name for p in (app.data / "speech").rglob("*") if p.is_file()] == []           # the transcriber sees nothing of this
    assert "very-hidden" not in (app.data / "settings.json").read_text() if (app.data / "settings.json").exists() else True
    out = capsys.readouterr()
    assert "very-hidden" not in out.out + out.err and "admin-token" not in out.out + out.err


def test_bad_keys_are_refused(app, http):
    sign_in(http)
    status, body = http.setup("POST", "key", {"name": "audiobookshelf_api_key", "value": "wrong"})
    assert status == 400 and "does not accept" in body["message"] and app.settings.key("audiobookshelf_api_key") == "admin-token"
    for value in ("a b", "ü", "x" * 4001, "a\nb"):
        assert http.setup("POST", "key", {"name": "openai_api_key", "value": value})[0] == 400
    assert http.setup("POST", "key", {"name": "import_token", "value": "x"})[0] == 400


def test_a_key_file_wins(app, tmp_path):
    (tmp_path / "keys").mkdir()
    (tmp_path / "keys/openai_api_key").write_text("from-file\n")
    app.settings.set_key("openai_api_key", "from-page")
    assert app.settings.key("openai_api_key") == "from-file" and app.settings.key_source("openai_api_key") == "file"


def test_settings_are_checked(app, http):
    sign_in(http)
    good = {"provider": "openai", "effort": "low", "language": "de", "contextTokens": 50000, "models": {"openai": {"read": "x"}}, "askDailyUsd": 2.5}
    assert http.setup("POST", "settings", good)[0] == 200 and app.settings.get("models")["openai"]["read"] == "x"
    for bad in ({"provider": "me"}, {"effort": "huge"}, {"language": "Deutsch!"}, {"contextTokens": 5}, {"customUrl": "file:///etc"}, {"pairs": {}},
                {"askEnabled": 1}, {"models": {"openai": {"other": "x"}}}, {"askDailyUsd": -1}):
        assert http.setup("POST", "settings", bad)[0] == 400, bad


def test_a_key_does_not_follow_to_another_address(app, http):
    sign_in(http)
    http.setup("POST", "settings", {"customUrl": "http://192.0.2.1/v1"})
    http.setup("POST", "key", {"name": "custom_api_key", "value": "k"})
    http.setup("POST", "settings", {"customUrl": "http://192.0.2.1/v1/"})
    assert app.settings.key("custom_api_key") == "k"
    http.setup("POST", "settings", {"customUrl": "http://192.0.2.2/v1"})
    assert app.settings.key("custom_api_key") == ""


def test_new_import_token(ready, http):
    sign_in(http)
    old = http.setup("GET", "token")[1]["token"]
    new = http.setup("POST", "token", {})[1]["token"]
    assert old != new and http("GET", "/v1/books", token=old)[0] == 401 and http("GET", "/v1/books", token=new)[0] == 200


def test_books_on_the_setup_page(ready, http):
    sign_in(http)
    assert http.setup("POST", "transcribe", {"key": "story", "on": True})[0] == 200
    row = http.setup("GET", "state")[1]["books"][0]
    assert row["transcript"] == "waiting" and row["chapters"] == 5 and row["known"] == 0
    (ready.data / "speech/transcriber/status.json").write_text(json.dumps({"time": time.time(), "state": "idle", "errors": {"story": "Broken file."}}))
    row = http.setup("GET", "state")[1]["books"][0]
    assert (row["transcript"], row["problem"]) == ("failed", "Broken file.")
    ready.knowledge.put("story", 0, entry(0), "agent")
    assert http.setup("GET", "state")[1]["books"][0]["known"] == 1
    assert http.setup("POST", "forget", {"key": "story"})[0] == 200 and http.setup("POST", "forget", {"key": "story"})[0] == 404


def test_the_app_learns_how_long_reading_along_takes(ready, http):
    def now():
        return http("GET", "/v1/books", token="reader-token")[1]["books"][0]["readAlong"]

    def status(**more):
        (ready.data / "speech/transcriber/status.json").write_text(json.dumps({"time": time.time(), "state": "working", "errors": {}, **more}))
    ready.library.set_transcribe("story", True)
    assert now() == {"state": "stopped", "percent": 0, "secondsLeft": 0}
    status(job={"id": "another", "secondsLeft": 90})
    assert now() == {"state": "waiting", "percent": 0, "secondsLeft": 0}

    b = ready.library.books()["story"]
    transcribe(ready, "story", [("Once", 1.0)], duration=b["duration"] / 2)
    status(job={"id": "story", "secondsLeft": 1136})
    assert now() == {"state": "running", "percent": 50, "secondsLeft": 1136}
    status(state="resting", job={"id": "story", "secondsLeft": 1136})
    assert now() == {"state": "running", "percent": 50, "secondsLeft": 0}
    ready.settings.update(transcriptionPaused=True)
    assert now()["state"] == "paused"
    ready.settings.update(transcriptionPaused=False)
    status(errors={"story": "The file /library/main/secret.mp3 is broken."})
    assert now() == {"state": "failed", "percent": 50, "secondsLeft": 0}

    transcribe(ready, "story", [("Once", 1.0)], duration=b["duration"])
    status()
    assert now() == {"state": "building", "percent": 100, "secondsLeft": 0}
    ready.library.build_all()
    assert now()["state"] == "failed"                                            # a single word does not fit the text


def test_the_app_learns_about_summaries(ready, http):
    def now(token="reader-token"):
        body = http("GET", "/v1/books", token=token)[1]
        return body["books"][0]["summaries"], body["features"]["summaries"]
    nothing = {"state": "none", "done": 0, "chapters": 5, "message": "", "job": ""}
    assert now() == (nothing, "") and now("admin-token") == (nothing, "setup")
    assert now(ready.settings.key("import_token")) == (nothing, "")              # an agent cannot start paid reading
    ready.settings.set_key("anthropic_api_key", "k")
    ready.settings.update(provider="anthropic")
    assert now()[1] == "" and now("admin-token")[1] == "start"

    job = http("POST", "/v1/jobs", {"key": "story", "budget": 1}, token="admin-token")[1]
    assert now()[0] == {**nothing, "state": "waiting"} and now("admin-token")[0]["job"] == job["id"]
    ready.reader.jobs[-1].update(state="running")
    ready.knowledge.put("story", 0, entry(0), "agent")
    assert now()[0] == {**nothing, "state": "running", "done": 1}
    ready.reader.jobs[-1].update(state="failed", message="The key was refused.")
    assert now()[0] == {**nothing, "state": "failed", "done": 1}
    assert now("admin-token")[0]["message"] == "The key was refused."
    ready.reader.jobs[-1].update(state="stopped")
    assert now()[0]["state"] == "part"
    for i in range(1, 5):
        ready.knowledge.put("story", i, entry(i), "agent")
    assert now()[0] == {**nothing, "state": "complete", "done": 5}
    ready.knowledge.delete("story")
    assert now()[0] == nothing


def test_covers_need_the_session_and_are_pictures(ready, http, abs_server):
    assert http("GET", "/setup/api/cover/story")[0] == 403
    sign_in(http)
    assert http("GET", "/setup/api/cover/story")[0] == 404                       # the book has no cover
    abs_server.covers["story"] = b"\xff\xd8\xff picture"
    r = http("GET", "/setup/api/cover/story", raw=True)
    assert r.status == 200 and r.headers["Content-Type"] == "image/jpeg" and r.body == b"\xff\xd8\xff picture"
    assert http("GET", "/setup/api/cover/story", headers={"Sec-Fetch-Site": "cross-site"})[0] == 403
    abs_server.covers["story"] = b"<svg onload='x'/>"
    assert http("GET", "/setup/api/cover/story")[0] == 404
    assert http("GET", "/setup/api/cover/unknown")[0] == 404


def test_logo_and_lost_books(ready, http):
    for path in ("/setup/logo.svg", "/favicon.ico"):
        r = http("GET", path, raw=True)
        assert r.status == 200 and r.headers["Content-Type"].startswith("image/svg+xml") and r.body.startswith(b"<svg")
    sign_in(http)
    assert http.setup("GET", "state")[1]["scan"]["lost"] == 0
    ready.library.items["story"]["note"] = "The audio files are not in the mounted folder."
    assert http.setup("GET", "state")[1]["scan"]["lost"] == 1
