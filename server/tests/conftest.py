import json
import sys
import threading
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parent))
sys.path.insert(0, str(Path(__file__).parents[1]))
sys.path.insert(0, str(Path(__file__).parents[1] / "transcriber"))

from fakes import FakeAbs, FakeAi, make_epub          # noqa: E402

from lorecue import net                               # noqa: E402
from lorecue.server import App, make_server           # noqa: E402

NUMBERS = "zero one two three four five six seven eight nine ten eleven".split()


def chapter_sentences(n, count=40):
    """Sentences that occur nowhere else. Every one carries a mark that says where it belongs."""
    return [f"Mark{n:02d}x{i:03d} walked past house {NUMBERS[i % 12]} near river {n} with {i * 7 + n} coins and lamp{n * 100 + i}." for i in range(count)]


@pytest.fixture
def folder(tmp_path):
    path = tmp_path / "library" / "main"
    path.mkdir(parents=True)
    return path


@pytest.fixture
def abs_server(folder):
    server = FakeAbs(folder)
    yield server
    server.close()


@pytest.fixture
def ai():
    server = FakeAi()
    yield server
    server.close()


@pytest.fixture
def story(folder, abs_server):
    """One book with five chapters, audio of 200 seconds and an EPUB in the same item."""
    chapters = [(f"Chapter {n}", f"<h1>Chapter {n}</h1>" + "".join(f"<p>{s}</p>" for s in chapter_sentences(n))) for n in range(5)]
    make_epub(folder / "Ann Example/A Small Book/book.epub", chapters)
    (folder / "Ann Example/A Small Book/one.mp3").write_bytes(b"x" * 10)
    abs_server.add("story", "A Small Book", epub="Ann Example/A Small Book/book.epub", tracks=[("Ann Example/A Small Book/one.mp3", 200.0)])
    return chapters


@pytest.fixture
def app(tmp_path, abs_server, ai):
    a = App(tmp_path / "data", tmp_path / "library", abs_server.url, tmp_path / "keys",
            provider_urls={"anthropic": ai.url, "openai": ai.url + "/v1", "openrouter": ai.url + "/api/v1"})
    a.settings.set_key("audiobookshelf_api_key", "admin-token")
    a.reader.pause = 0.01
    yield a
    a.stop()


@pytest.fixture
def ready(app, story):
    """The app after the first scan, with the text of the story."""
    assert app.library.scan_now()
    app.library.build_all()
    return app


class Http:
    def __init__(self, url):
        self.url, self.cookie = url, ""

    def __call__(self, method, path, body=None, token="", headers=None, raw=False):
        h = {"Authorization": "Bearer " + token} if token else {}
        if self.cookie:
            h["Cookie"] = self.cookie
        r = net.Request(method, self.url + path, {**h, **(headers or {})}, body, 20).read()
        return r if raw else (r.status, json.loads(r.body))

    def setup(self, method, path, body=None, **headers):
        return self(method, "/setup/api/" + path, body, headers={"X-Lorecue": "setup", **headers})


@pytest.fixture
def http(app):
    server = make_server(app, "127.0.0.1", 0)
    threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True).start()
    yield Http(f"http://127.0.0.1:{server.server_port}")
    server.shutdown()
    server.server_close()


def transcribe(app, key, words, duration=200.0):
    """Writes a finished transcript the way the transcriber does. words are (word, second)."""
    b = app.library.books()[key]
    path = app.library.transcript_file(key)
    path.parent.mkdir(parents=True, exist_ok=True)
    header = {"format": 1, "id": key, "language": "en", "model": "base", "duration": duration, "generation": app.library.generation(key),
              "tracks": app.library.tracks(b)}
    path.write_text(json.dumps(header) + "\n" + json.dumps({"s": 0, "e": duration, "w": [[w, s, s + 0.1] for w, s in words]}) + "\n", "utf-8")
