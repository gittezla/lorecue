"""The command line, and the client of the skill for coding agents against the running service. Both run as real processes."""
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

import pytest
from fakes import entry, person

ROOT = Path(__file__).parents[1]
PLUGIN = ROOT.parent / "plugin" / "skills" / "read-book" / "scripts" / "lorecue.py"


def lorecue(app, *args, port=1, **more):
    env = {**os.environ, "LORECUE_DATA": str(app.data), "LORECUE_LIBRARY": str(app.data.parent / "library"), "LORECUE_KEYS": str(app.data.parent / "keys"),
           "AUDIOBOOKSHELF_URL": app.abs.url, "LORECUE_PORT": str(port), "PYTHONDONTWRITEBYTECODE": "1", **more}
    r = subprocess.run([sys.executable, "-m", "lorecue", *args], cwd=ROOT, env=env, capture_output=True, text=True, timeout=60)
    assert "admin-token" not in r.stdout + r.stderr and app.settings.key("import_token") not in r.stdout + r.stderr
    return r


def model_and_transcriber(app):
    (app.data / "speech/models/base").mkdir(parents=True)
    (app.data / "speech/models/base/complete").write_text("x")
    (app.data / "speech/transcriber").mkdir(exist_ok=True)
    (app.data / "speech/transcriber/status.json").write_text(json.dumps({"time": time.time(), "state": "idle"}))


def test_check_when_everything_is_fine(ready):
    model_and_transcriber(ready)
    r = lorecue(ready, "check")
    assert r.returncode == 0, r.stdout
    assert "Books found, 1 with audio and EPUB, 0 with an EPUB only" in r.stdout and "problem" not in r.stdout and "Everything is fine" in r.stdout


def test_check_names_each_problem(ready, abs_server, tmp_path):
    r = lorecue(ready, "check")
    assert r.returncode == 1 and "speech model base is not there yet" in r.stdout and "transcriber is not running" in r.stdout
    model_and_transcriber(ready)
    assert "Set AUDIOBOOKSHELF_URL" in lorecue(ready, "check", AUDIOBOOKSHELF_URL="").stdout
    assert "connection refused" in lorecue(ready, "check", AUDIOBOOKSHELF_URL="http://127.0.0.1:1").stdout
    (tmp_path / "nothing/main").mkdir(parents=True)
    assert "book folder is empty" in lorecue(ready, "check", LORECUE_LIBRARY=str(tmp_path / "nothing")).stdout
    del abs_server.users["admin-token"]
    r = lorecue(ready, "check")
    assert r.returncode == 1 and "does not accept the API key" in r.stdout
    ready.settings.set_key("audiobookshelf_api_key", "")
    r = lorecue(ready, "check")
    assert r.returncode == 1 and "API key is missing" in r.stdout


def test_check_without_rights_on_the_data_folder(ready):
    if os.getuid() == 0:
        pytest.skip("root may write everywhere")
    ready.data.chmod(0o500)
    try:
        r = lorecue(ready, "check")
        assert r.returncode == 1 and "cannot be written" in r.stdout and "Traceback" not in r.stderr
        assert "PUID" in lorecue(ready, "serve").stderr
    finally:
        ready.data.chmod(0o700)


def test_books_and_transcribe(ready, http):
    port = http.url.rsplit(":", 1)[1]
    assert "A Small Book (Ann Example), text ready, not transcribed" in lorecue(ready, "books", port=port).stdout
    assert lorecue(ready, "transcribe", "story", port=port).returncode == 0
    assert "waiting for transcription" in lorecue(ready, "books", port=port).stdout
    assert lorecue(ready, "transcribe", "story", "--stop", port=port).returncode == 0
    assert not ready.library.wants_transcript("story")
    assert lorecue(ready, "transcribe", "nothing", port=port).returncode == 1
    assert lorecue(ready, "health", port=port).returncode == 0 and lorecue(ready, "health").returncode == 1


@pytest.mark.skipif(not PLUGIN.is_file(), reason="the plugin is not next to the server")
def test_the_plugin_reads_a_book(ready, http, tmp_path):
    config = tmp_path / "config" / "lorecue"
    config.mkdir(parents=True)
    (config / "config.json").write_text(json.dumps({"server": http.url, "token": ready.settings.key("import_token")}))

    def plugin(*args):
        env = {**os.environ, "XDG_CONFIG_HOME": str(tmp_path / "config"), "XDG_CACHE_HOME": str(tmp_path / "cache"), "PYTHONDONTWRITEBYTECODE": "1"}
        return subprocess.run([sys.executable, str(PLUGIN), *args], env=env, capture_output=True, text=True, timeout=60)
    assert "story  A Small Book (Ann Example), text only, no knowledge" in plugin("books").stdout
    assert "Open: 5 chapters" in plugin("chapters", "story").stdout
    for n in range(5):
        out = plugin("next", "story").stdout
        assert f"index: {n}\n" in out
        paths = dict(re.findall(r"^(state|chapter|entry): (.+)$", out, re.M))
        assert f"Mark{n:02d}x000" in Path(paths["chapter"]).read_text() and f"Mark{n + 1:02d}" not in Path(paths["chapter"]).read_text()
        state = json.loads(Path(paths["state"]).read_text())
        assert [s["index"] for s in state["summaries"]] == list(range(n))
        if n == 1:                                           # passes the check of the client, but not the one of the server
            Path(paths["entry"]).write_text(json.dumps(entry(n, relations=[{"a": "Nobody", "kind": "knows", "b": "River", "text": ""}])))
            r = plugin("save", "story", "1")
            assert r.returncode == 1 and "- Nobody in a relation is not a character known so far" in r.stderr
        Path(paths["entry"]).write_text(json.dumps(entry(n, characters=[person("River")], terms=[{"name": "House", "kind": "place", "text": "A house."}])))
        r = plugin("save", "story", str(n))
        assert r.returncode == 0, r.stderr
    assert "The book is finished" in plugin("next", "story").stdout and "has knowledge" in plugin("books").stdout
    assert http("GET", "/v1/books/story/knowledge", token="reader-token")[1]["madeWith"] == "agent"


def test_words_people_see_follow_the_style_of_the_project():
    """No dashes and no emoji anywhere, no colons in the text of the setup page."""
    odd = re.compile("[\u2013\u2014\u2600-\u27bf\U0001f000-\U0001faff]")
    for path in [*(ROOT / "lorecue").glob("*.py"), *(ROOT / "lorecue/ui").iterdir(), *(ROOT / "transcriber").glob("*.py"), *ROOT.glob("*.y*ml")]:
        for n, line in enumerate(path.read_text("utf-8").splitlines(), 1):
            if path.name not in ("words.py",) and "re.split" not in line:
                assert not odd.search(line), f"{path.name} {n}"
    page = re.sub(r"<[^>]*>", "\n", (ROOT / "lorecue/ui/index.html").read_text("utf-8"))
    assert ":" not in page
    script = (ROOT / "lorecue/ui/app.js").read_text("utf-8")
    assert not [s for s in re.findall(r'"([^"\n]*)"', script) if re.search(r"\w: |\w:$", s)]
