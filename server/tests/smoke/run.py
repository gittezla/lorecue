"""Builds and runs the real containers once, from an empty folder to a book that can be read along.

    python3 server/tests/smoke/run.py

Needs Docker, espeak-ng and ffmpeg. Audiobookshelf is a stand-in, the audiobook is spoken by espeak-ng, the speech model is
the smallest one and is really downloaded. The skill for coding agents saves one chapter at the end. Used by the CI.
"""
import json
import os
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve()
SERVER, ROOT = HERE.parents[2], HERE.parents[3]
sys.path.insert(0, str(HERE.parents[1]))
import fakes                                            # noqa: E402

PORT, HTTPS_PORT = "18674", "18443"
CHAPTERS = [
    ("The Harbour", ["Martha walked down to the harbour before the sun came up.", "The old lighthouse was dark, although the lamp should have been burning.",
                     "She counted eleven boats and wondered where the twelfth one had gone.", "A small dog was sitting on the wall and looked out to the sea."]),
    ("The Letter", ["In the afternoon the postman brought a yellow letter without a stamp.", "It smelled of salt and tobacco, and the paper was still a little wet.",
                    "Martha read it twice and put it into the drawer beneath the bread.", "Then she took her coat and went to see the captain."]),
    ("The Captain", ["The captain lived in a narrow house behind the church.", "He opened the door before she could knock and asked her to be quiet.",
                     "On his kitchen table lay the lamp of the lighthouse, broken into three pieces.", "Neither of them said a word until the kettle began to whistle."])]


def run(*args, **more):
    print("+", " ".join(args), flush=True)
    return subprocess.run(args, check=more.pop("check", True), text=True, **more)


def reachable_from_containers():
    """The stand-in listens on all addresses, because a container cannot reach the loopback address of the machine."""
    class Wide(ThreadingHTTPServer):
        def __init__(self, address, handler):
            super().__init__(("0.0.0.0", address[1]), handler)
    fakes.ThreadingHTTPServer = Wide


def ask(path, token="reader-token"):
    request = urllib.request.Request(f"http://127.0.0.1:{PORT}{path}", headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(request, timeout=20) as answer:
        return json.loads(answer.read())


def over_https(path):
    """Status and answer through Caddy, with a certificate it has made for itself."""
    trusting = ssl.create_default_context()
    trusting.check_hostname, trusting.verify_mode = False, ssl.CERT_NONE
    try:
        with urllib.request.urlopen(f"https://localhost:{HTTPS_PORT}{path}", timeout=20, context=trusting) as answer:
            return answer.status, answer.read()
    except urllib.error.HTTPError as error:
        return error.code, b""


def main():
    folder = Path(tempfile.mkdtemp(prefix="lorecue-smoke-"))
    library, data, keys = folder / "library", folder / "data", folder / "keys"
    for d in (library / "Harbour", data / "speech", keys):
        d.mkdir(parents=True)
    fakes.make_epub(library / "Harbour/harbour.epub", [(t, f"<h1>{t}</h1>" + "".join(f"<p>{s}</p>" for s in rows)) for t, rows in CHAPTERS], title="The Harbour")
    spoken = "\n\n".join(f"{t}.\n\n" + " ".join(rows) for t, rows in CHAPTERS)
    run("espeak-ng", "-v", "en-us", "-s", "140", "-w", str(folder / "speech.wav"), spoken)
    audio = library / "Harbour/harbour.mp3"
    run("ffmpeg", "-v", "error", "-i", str(folder / "speech.wav"), "-b:a", "64k", str(audio))
    length = float(run("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", str(audio), capture_output=True).stdout)

    reachable_from_containers()
    abs_server = fakes.FakeAbs(library)
    abs_server.add("harbour", "The Harbour", epub="Harbour/harbour.epub", tracks=[("Harbour/harbour.mp3", length)])
    (keys / "audiobookshelf_api_key").write_text("admin-token")
    (keys / "import_token").write_text("smoke-import-token-0123456789")
    env = {**os.environ, "AUDIOBOOKSHELF_URL": f"http://host.docker.internal:{abs_server.http.server_port}", "LIBRARY_DIR": str(library),
           "DATA_DIR": str(data), "KEYS_DIR": str(keys), "PUID": str(os.getuid()), "PGID": str(os.getgid()), "PORT": PORT,
           "WHISPER_MODEL": "tiny", "KEEP_FREE_MB": "100", "PAUSE_AT_LOAD": "100", "COMPOSE_PROJECT_NAME": "lorecue-smoke",
           "COMPOSE_FILE": "docker-compose.yaml:docker-compose.https.yaml", "LORECUE_DOMAIN": "localhost", "LORECUE_TLS": "tls internal",
           "HTTP_PORT": "18080", "HTTPS_PORT": HTTPS_PORT}

    def compose(*args, **more):
        return run("docker", "compose", *args, cwd=SERVER, env=env, **more)

    def wait(what, test, seconds):
        end = time.time() + seconds
        while time.time() < end:
            try:
                if test():
                    print("ok,", what, flush=True)
                    return
            except (urllib.error.URLError, OSError, KeyError, StopIteration):
                pass
            time.sleep(5)
        raise SystemExit(f"Gave up waiting for this. {what}")

    try:
        compose("build")
        compose("up", "-d")
        wait("the check says that everything is fine", lambda: compose("exec", "-T", "server", "lorecue", "check", check=False).returncode == 0, 600)
        wait("the server answers over HTTPS", lambda: json.loads(over_https("/ping")[1])["service"] == "lorecue", 120)
        assert [over_https(p)[0] for p in ("/setup", "/setup/app.js", "/setup/api/state", "/v1/books")] == [404, 404, 404, 401]
        compose("exec", "-T", "server", "lorecue", "transcribe", "harbour")
        wait("the book can be read along", lambda: next(b for b in ask("/v1/books")["books"] if b["key"] == "harbour")["timed"], 600)
        text = ask("/v1/books/harbour/text")
        times = [t for p in text["paragraphs"] for t in p.get("times", [])]
        heard = [t for t in times if t >= 0]
        print(f"{len(heard)} of {len(times)} sentences have a time, the last one starts at {max(heard)} of {length:.0f} seconds")
        assert len(heard) >= 0.8 * len(times), "too few sentences have a time"
        assert heard == sorted(heard) and max(heard) > 0.8 * length, "the times are not plausible"

        inside = compose("exec", "-T", "transcriber", "ls", "/data", capture_output=True).stdout.split()
        assert set(inside) <= {"transcriber", "transcripts", "models"}, f"the transcriber sees more than it needs, {inside}"

        config = folder / "config"
        (config / "lorecue").mkdir(parents=True)
        (config / "lorecue/config.json").write_text(json.dumps({"server": f"http://127.0.0.1:{PORT}", "token": "smoke-import-token-0123456789"}))
        home = {**os.environ, "XDG_CONFIG_HOME": str(config), "XDG_CACHE_HOME": str(folder / "cache")}

        def plugin(*args):
            return run(sys.executable, str(ROOT / "plugin/skills/read-book/scripts/lorecue.py"), *args, env=home, capture_output=True).stdout
        step = dict(line.split(": ", 1) for line in plugin("next", "harbour").splitlines() if ": " in line)
        number = int(step["index"])
        Path(step["entry"]).write_text(json.dumps({
            "index": number, "title": step["title"], "summary": "Martha goes to the harbour early and notices that the lighthouse is dark. One boat is missing.",
            "characters": [{"name": "Martha", "aliases": [], "role": "a woman from the harbour town", "appears": True, "events": "She counts the boats.",
                            "portrait": "Martha knows the harbour well and notices what is wrong."}], "terms": [], "relations": []}))
        print(plugin("save", "harbour", str(number)))
        assert ask("/v1/books/harbour/knowledge")["chapters"][0]["characters"][0]["name"] == "Martha"

        # The steps for a backup from server/README.md, with the folders of this test
        compose("stop")
        archive = str(folder / "lorecue-backup.tar.gz")
        run("tar", "--exclude=data/speech/models", "-czf", archive, "data", "keys", cwd=folder)
        data.rename(folder / "lost-data")
        keys.rename(folder / "lost-keys")
        run("tar", "-xzf", archive, cwd=folder)
        compose("up", "-d", "--force-recreate")
        wait("the check is fine after the backup was put back", lambda: ask("/v1/books")["books"] and compose("exec", "-T", "server", "lorecue", "check", check=False).returncode == 0, 600)
        assert ask("/v1/books/harbour/knowledge")["chapters"][0]["characters"][0]["name"] == "Martha"
        assert next(b for b in ask("/v1/books")["books"] if b["key"] == "harbour")["timed"], "the transcript is gone"
        states = json.loads("[" + ",".join(compose("ps", "--format", "json", capture_output=True).stdout.strip().splitlines()) + "]")
        for s in states:
            print(s["Service"], s["State"], s.get("Health"))
            assert s["State"] == "running" and s.get("Health") in ("healthy", "")
        print("The smoke test passed")
    except BaseException:
        compose("logs", "--tail", "80", check=False)
        raise
    finally:
        compose("down", "--rmi", "local", check=False)
        abs_server.close()


if __name__ == "__main__":
    main()
