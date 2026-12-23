"""Command line. serve is the service itself, check, books and transcribe are for people and scripts."""
import argparse
import json
import os
import re
import sys
import time
from pathlib import Path

from . import VERSION, net
from .absapi import Abs, AbsDenied, AbsError
from .library import SPEECH, Folders, match
from .server import App, serve
from .store import Settings, read_json

PORT = 8674


def config():
    e = os.environ
    return {"data": Path(e.get("LORECUE_DATA") or "/data"), "library": Path(e.get("LORECUE_LIBRARY") or "/library"),
            "keys": Path(e.get("LORECUE_KEYS") or "/keys"), "abs": (e.get("AUDIOBOOKSHELF_URL") or "").strip(),
            "port": int(e.get("LORECUE_PORT") or PORT), "scan": float(e.get("SCAN_MINUTES") or 15), "model": e.get("WHISPER_MODEL") or "base"}


def writable(folder):
    probe = folder / f".check-{os.getpid()}"
    try:
        probe.write_text("x")
        probe.unlink()
        return True
    except OSError:
        return False


def check(c):
    """Looks at everything that is needed, one line each. Never prints a key. Returns the exit code."""
    bad = 0

    def line(state, text):
        nonlocal bad
        bad += state == "problem"
        print(f"{state:<8} {text}")
    who = f"user {os.getuid()} and group {os.getgid()}"
    data_ok = c["data"].is_dir() and writable(c["data"])
    if data_ok:
        line("ok", "The data folder is writable")
    else:
        line("problem", f"The data folder cannot be written by {who}. Change its owner or set PUID and PGID")
    speech = c["data"] / SPEECH
    if data_ok and speech.is_dir() and not all(writable(p) for p in (speech, *(p for p in speech.iterdir() if p.is_dir()))):
        line("problem", f"The folder {SPEECH} inside the data folder cannot be written by {who}. Change its owner as well")
    readable = os.access(c["data"] / "keys.json", os.R_OK) or not (c["data"] / "keys.json").exists()
    settings = Settings(c["data"], c["keys"]) if readable else None

    client, reached = Abs(c["abs"], timeout=15), False
    if not c["abs"]:
        line("problem", "The address of Audiobookshelf is missing. Set AUDIOBOOKSHELF_URL")
    else:
        try:
            client.ping()
            reached = True
            line("ok", "Audiobookshelf is reachable")
        except AbsError as error:
            line("problem", str(error))
            if re.match(r"https?://(localhost|127\.|\[::1\])", c["abs"]):
                line("note", "Inside a container localhost is the container itself. Use the address of the server in your network")
    token, libraries = settings.key("audiobookshelf_api_key") if settings else "", []
    if not settings:
        line("problem", f"The stored keys cannot be read by {who}")
    elif not token:
        line("problem", "The Audiobookshelf API key is missing. Enter it on the setup page or save it as keys/audiobookshelf_api_key")
    elif reached:
        try:
            libraries = client.libraries(token)
            line("ok" if libraries else "problem", f"The Audiobookshelf key works, its user sees {len(libraries) or 'no'} book librar{'y' if len(libraries) == 1 else 'ies'}")
        except AbsDenied:
            line("problem", "Audiobookshelf does not accept the API key")
        except AbsError as error:
            line("problem", str(error))
    else:
        line("skipped", "The Audiobookshelf key was not tried")

    places = [p for p in Folders(c["library"]).places()[1:]]
    seen = []
    for p in places:
        try:
            seen.append(any(p.iterdir()))
        except OSError:
            line("problem", f"The folder {p} cannot be read by {who}")
    if any(seen):
        line("ok", "The book folder is readable")
    elif len(seen) == len(places):
        line("problem", "The book folder is empty. Does LIBRARY_DIR point to the right place?")

    status = read_json(speech / "transcriber" / "status.json", {}) or {} if data_ok else {}
    alive = time.time() - (status.get("time") or 0) < 180
    if (speech / "models" / c["model"].replace("/", "_") / "complete").is_file():
        line("ok", f"The speech model {c['model']} is there")
    elif alive and status.get("state") == "downloading":
        line("waiting", f"The speech model {c['model']} is being downloaded. Run this check again in a few minutes")
        bad += 1
    else:
        line("problem", f"The speech model {c['model']} is not there yet. {status.get('message') or 'The log of the transcriber says why.'}")
    line("ok", "The transcriber is running") if alive else line("problem", "The transcriber is not running")

    stored = read_json(c["data"] / "library.json") if data_ok else None
    if not stored:
        line("problem", "No scan has finished yet. If everything above is ok, wait a minute and run this check again")
    else:
        items = stored["items"].values()
        both = {}
        if settings:
            both = match(stored["items"], settings.get("pairs"))[0]
        together = sum(1 for x in items if x["audio"] and x["epub"]) + len(both)
        paired = set(both.values())
        only_text = sum(1 for i, x in stored["items"].items() if x["epub"] and not x["audio"] and i not in paired)
        only_audio = sum(1 for i, x in stored["items"].items() if x["audio"] and not x["epub"] and i not in both)
        lost = sum(1 for x in items if "not in the mounted folder" in x["note"])
        line("ok" if together or only_text else "problem",
             f"Books found, {together} with audio and EPUB, {only_text} with an EPUB only, {only_audio} with audio only")
        if lost:
            line("problem", f"{lost} of the books in Audiobookshelf are not in the mounted folder")
    names = [n for n in ("anthropic", "openai", "openrouter") if settings and settings.key(f"{n}_api_key")]
    if settings and settings.get("customUrl"):
        names.append("a custom address")
    line("ok" if names else "note", f"AI key for {', '.join(names)}" if names else
         "No AI key. Reading along works without one, summaries can also come from a coding agent")
    print("Everything is fine" if not bad else "Something needs attention, see the lines above")
    return 1 if bad else 0


def call(c, method, path, body=None):
    """A call to the running service. Its token never leaves the container and is good for these commands only."""
    headers = {"Authorization": "Bearer " + Settings(c["data"], c["keys"]).key("command_token")}
    try:
        r = net.Request(method, f"http://127.0.0.1:{c['port']}{path}", headers, body, 60).read()
    except net.NetError as error:
        sys.exit(f"The service does not answer, {error}")
    value = r.json() or {}
    if r.status != 200:
        sys.exit(value.get("message") or f"The service answered with status {r.status}")
    return value


def books(c):
    rows = call(c, "GET", "/v1/status")["books"]
    for r in rows:
        name = f"{r['key']}  {r['title']} ({r['author'] or 'unknown author'})"
        if not r["ready"] and r["problem"]:
            print(f"{name}, not usable. {r['problem']}")
            continue
        text = "text ready" if r["ready"] else "text is being prepared"
        if r["audio"]:
            text += {"none": ", not transcribed", "waiting": ", waiting for transcription", "ready": ", transcribed",
                     "running": f", transcribing, {r['progress']} %", "failed": f", transcription failed. {r['problem']}"}[r["transcript"]]
            text += ", read along ready" if r["timed"] else ""
        else:
            text += ", no audio"
        print(f"{name}, {text}, knowledge for {r['known']} of {r['chapters']} chapters")
    if not rows:
        print("No books with an EPUB were found yet.")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(prog="lorecue", description="Lorecue server " + VERSION)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("serve", help="run the service")
    commands.add_parser("check", help="test the installation, exit code 0 if everything is fine")
    commands.add_parser("books", help="list the books and their state")
    t = commands.add_parser("transcribe", help="put a book into the queue of the transcriber")
    t.add_argument("key", help="as shown by books")
    t.add_argument("--stop", action="store_true", help="take it out of the queue again")
    commands.add_parser("health", help="used by the health check of the container")
    a = parser.parse_args(argv)
    c = config()
    if a.command == "serve":
        if not c["data"].is_dir() or not writable(c["data"]):
            sys.exit(f"The data folder cannot be written by user {os.getuid()} and group {os.getgid()}. Change its owner or set PUID and PGID.")
        if (c["data"] / SPEECH).is_dir() and not writable(c["data"] / SPEECH):
            sys.exit(f"The folder {SPEECH} inside the data folder cannot be written by user {os.getuid()} and group {os.getgid()}. Change its owner.")
        serve(App(c["data"], c["library"], c["abs"], c["keys"], c["scan"]), "0.0.0.0", c["port"])
        return 0
    if a.command == "check":
        return check(c)
    if a.command == "books":
        return books(c)
    if a.command == "transcribe":
        if not re.fullmatch(r"[0-9A-Za-z_-]{1,64}", a.key):
            sys.exit("This is not the key of a book.")
        call(c, "PUT", f"/v1/books/{a.key}/transcript", {"on": not a.stop})
        print("Taken out of the queue" if a.stop else "Added to the queue")
        return 0
    try:
        r = net.get(f"http://127.0.0.1:{c['port']}/ping", timeout=5)
        return 0 if json.loads(r.body).get("service") == "lorecue" else 1
    except (net.NetError, ValueError):
        return 1


if __name__ == "__main__":
    sys.exit(main())
