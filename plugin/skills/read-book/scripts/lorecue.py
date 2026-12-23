#!/usr/bin/env python3
"""Small client for the knowledge calls of a Lorecue server. Standard library only.

  lorecue.py setup                    ask for server address and import token (run this yourself in a terminal)
  lorecue.py books                    list books
  lorecue.py chapters KEY             list the chapters of a book, without the titles of later ones
  lorecue.py next KEY [--skip 0,1]    write the next open chapter and the state before it into files
  lorecue.py save KEY INDEX           check the entry file and store it on the server
  lorecue.py clean KEY                delete the files of a book from this computer
"""
import argparse
import getpass
import hashlib
import json
import os
import re
import shutil
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

CONFIG = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "lorecue" / "config.json"
WORK = Path(os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache") / "lorecue"
KINDS = ("place", "group", "object", "event", "concept")
KEY = re.compile(r"[0-9A-Za-z_-]{1,64}")


class Problem(Exception):
    """Something the user or the agent can act on; shown without a traceback."""


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """The token must not travel to another address."""

    def redirect_request(self, *args):
        return None


OPENER = urllib.request.build_opener(NoRedirect)


def load_config():
    try:
        config = json.loads(CONFIG.read_text("utf-8"))
        return config["server"], config["token"]
    except (OSError, ValueError, KeyError):
        raise Problem(f'No Lorecue server is set up. Run this in your own terminal:\n  python3 "{Path(__file__).resolve()}" setup')


class Stale(Problem):
    """The text of the book has changed on the server."""


def write_private(path, text):
    """The files hold the token or the text of a book, so only this user may read them."""
    fresh = path.with_name(path.name + ".new")
    fresh.unlink(missing_ok=True)
    with os.fdopen(os.open(fresh, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as f:
        f.write(text)
    fresh.replace(path)


def private_folder(path):
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    path.chmod(0o700)
    return path


def call(method, path, body=None, config=None):
    server, token = config or load_config()
    data = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
    request = urllib.request.Request(server + path, data=data, method=method)
    request.add_header("Authorization", "Bearer " + token)
    request.add_header("Accept", "application/json")
    if data is not None:
        request.add_header("Content-Type", "application/json")
    try:
        with OPENER.open(request, timeout=120) as response:
            raw = response.read()
    except urllib.error.HTTPError as error:
        raw = error.read()
        try:
            answer = json.loads(raw)
            text = answer.get("message") or answer.get("error") or "no message"
            problems = answer.get("problems") or []
        except (ValueError, AttributeError):
            text, problems = "unexpected answer, is this the address of the Lorecue server?", []
        lines = [f"The server answered {error.code}: {text}"] + [f"- {p}" for p in problems]
        raise (Stale if error.code == 409 else Problem)("\n".join(lines))
    except (urllib.error.URLError, OSError) as error:
        raise Problem(f"The server cannot be reached: {getattr(error, 'reason', error)}")
    try:
        return json.loads(raw) if raw else {}
    except ValueError:
        raise Problem("The server sent something that is not JSON. Is this the address of the Lorecue server?")


def book_path(key, rest=""):
    if not KEY.fullmatch(key):
        raise Problem(f"Not a book key: {key!r}. Run 'books' to see the keys.")
    return f"/v1/books/{key}{rest}"


def setup():
    if not sys.stdin.isatty():
        raise Problem("Run 'setup' yourself in a terminal, so that the token stays out of the chat.")
    server = input("Address of your Lorecue server, for example http://homeserver.lan:8674: ").strip().rstrip("/")
    parts = urllib.parse.urlsplit(server)
    if parts.scheme not in ("http", "https") or not parts.netloc or parts.username:
        raise Problem("The address must start with http:// or https://")
    token = getpass.getpass("Import token from the setup page (not shown): ").strip()
    if not token:
        raise Problem("No token entered.")
    books = call("GET", "/v1/books", config=(server, token)).get("books", [])
    private_folder(CONFIG.parent)
    write_private(CONFIG, json.dumps({"server": server, "token": token}))
    print(f"Connected, {len(books)} books found. You can go back to your agent.")


def books():
    found = call("GET", "/v1/books").get("books", [])
    for b in found:
        state = "has knowledge" if b.get("knowledgeVersion") else "no knowledge"
        kind = "read along" if b.get("timed") else "text only"
        print(f"{b['key']}  {b['title']} ({b.get('author') or 'unknown author'}), {kind}, {state}")
    if not found:
        print("The server has no books yet.")


def chapters(key):
    rows = call("GET", book_path(key, "/chapters"))["chapters"]
    for c in rows:
        mark = "done" if c["done"] else "skip" if c.get("skip") else "open"
        # The title of a chapter that is still to come can give something away
        about = c["title"] if mark == "done" else f"{c['title']} ({c.get('reason') or 'left out'})" if mark == "skip" else ""
        print(f"{c['index']:>4}  {mark}  {c['characters']:>7}  {about}".rstrip())
    left = [c for c in rows if not c["done"] and not c.get("skip")]
    print(f"Open: {len(left)} chapter{'' if len(left) == 1 else 's'}, {sum(c['characters'] for c in left)} characters of text")


def book_folder(key):
    """One folder for each server and book, because two servers may use the same key."""
    book_path(key)
    name = hashlib.sha256(load_config()[0].encode()).hexdigest()[:12]
    return private_folder(private_folder(private_folder(WORK) / name) / key)


def files(key, index, version):
    """The three files of a chapter. Every version of the text has its own folder, so that no draft ends up at another text."""
    if not KEY.fullmatch(version):
        raise Problem("The server sent a version that cannot be right.")
    folder = private_folder(book_folder(key) / version)
    return folder / f"{index:04d}.txt", folder / f"{index:04d}.state.json", folder / f"{index:04d}.entry.json"


def versions(key):
    """Chapter number -> version of the text this computer has read."""
    try:
        return json.loads((book_folder(key) / "versions.json").read_text("utf-8"))
    except (OSError, ValueError):
        return {}


def next_chapter(key, skip):
    """skip is None for the suggestion of the server, otherwise the complete set of chapters to leave out."""
    about = call("GET", book_path(key, "/chapters"))
    left = [c for c in about["chapters"] if not c["done"]]
    todo = [c for c in left if (not c.get("skip") if skip is None else c["index"] not in skip)]
    if not todo:
        print("The book is finished: no open chapters.")
        if left:
            print(f"Left out: {', '.join(str(c['index']) for c in left)}. Run 'chapters' to see why.")
        return
    index = todo[0]["index"]
    chapter = call("GET", book_path(key, f"/chapters/{index}"))
    if chapter["version"] != about["version"]:
        raise Problem("The text of the book has changed just now. Please run 'next' again.")
    state = call("GET", book_path(key, f"/state?before={index}"))
    text_file, state_file, entry_file = files(key, index, chapter["version"])
    write_private(text_file, chapter["text"])
    write_private(state_file, json.dumps(state, ensure_ascii=False, indent=1))
    write_private(book_folder(key) / "versions.json", json.dumps({**versions(key), str(index): chapter["version"]}))
    print(f"index: {index}\ntitle: {chapter['title']}\ncharacters: {len(chapter['text'])}\n"
          f"state: {state_file}\nchapter: {text_file}\nentry: {entry_file}\nopen after this one: {len(todo) - 1}")


def check(entry, index):
    """Everything that can be found out without the server, as a list of sentences."""
    if not isinstance(entry, dict):
        return ["The entry must be a JSON object."]
    out = []

    def text(where, value, longest, needed=True):
        if not isinstance(value, str) or (needed and not value.strip()):
            out.append(f"{where} is missing or not text")
        elif len(value) > longest:
            out.append(f"{where} has {len(value)} characters, at most {longest} are allowed")

    def rows(name):
        value = entry.get(name, [])
        if not isinstance(value, list) or any(not isinstance(r, dict) for r in value):
            out.append(f"{name} must be a list of objects")
            return []
        return value

    if entry.get("index") != index:
        out.append(f"index must be {index}")
    text("title", entry.get("title"), 300)
    text("summary", entry.get("summary"), 4000)
    names = set()
    for c in rows("characters"):
        name = c.get("name")
        text("name of a character", name, 120)
        if isinstance(name, str):
            if name.casefold() in names:
                out.append(f"{name} is listed twice")
            names.add(name.casefold())
        text(f"role of {name}", c.get("role"), 200)
        text(f"events of {name}", c.get("events", ""), 1500, needed=False)
        text(f"portrait of {name}", c.get("portrait"), 1200)
        if not isinstance(c.get("appears"), bool):
            out.append(f"appears of {name} must be true or false")
    for t in rows("terms"):
        text("name of a term", t.get("name"), 120)
        text(f"text of {t.get('name')}", t.get("text"), 800)
        if t.get("kind") not in KINDS:
            out.append(f"kind of {t.get('name')} must be one of {', '.join(KINDS)}")
    for r in rows("relations"):
        for part, longest in (("a", 120), ("kind", 80), ("b", 120)):
            text(f"'{part}' of a relation", r.get(part), longest)
        text("text of a relation", r.get("text", ""), 500, needed=False)
    return out


def save(key, index):
    version = versions(key).get(str(index))
    if not version:
        raise Problem(f"Chapter {index} has not been read on this computer yet. Run 'next' first.")
    entry_file = files(key, index, version)[2]
    try:
        entry = json.loads(entry_file.read_text("utf-8"))
    except OSError:
        raise Problem(f"There is no entry yet. Write it to {entry_file}")
    except ValueError as error:
        raise Problem(f"{entry_file} is not valid JSON: {error}")
    problems = check(entry, index)
    if problems:
        raise Problem("Not saved:\n" + "\n".join(f"- {p}" for p in problems))
    try:
        call("PUT", book_path(key, f"/chapters/{index}/knowledge"), {**entry, "version": version})
    except Stale:
        raise Problem("Not saved. The book has another text on the server now, so this entry may belong to a different chapter. "
                      f"Run 'next' and read the chapter again. Your draft is still in {entry_file}")
    print(f"Saved chapter {index}: {entry['title']}")


def clean(key):
    folder = book_folder(key)
    shutil.rmtree(folder)
    print(f"Deleted {folder}. Entries that were saved are on the server.")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("setup")
    commands.add_parser("books")
    commands.add_parser("chapters").add_argument("key")
    n = commands.add_parser("next")
    n.add_argument("key")
    n.add_argument("--skip", help="chapter numbers to leave out, separated by commas, or none; replaces the server's suggestion")
    s = commands.add_parser("save")
    s.add_argument("key")
    s.add_argument("index", type=int)
    commands.add_parser("clean").add_argument("key")
    a = parser.parse_args(argv)
    try:
        if a.command == "setup":
            setup()
        elif a.command == "books":
            books()
        elif a.command == "chapters":
            chapters(a.key)
        elif a.command == "next":
            try:
                skip = None if a.skip is None else set() if a.skip.strip() == "none" else {int(x) for x in a.skip.split(",") if x.strip()}
            except ValueError:
                raise Problem("--skip takes chapter numbers, for example --skip 0,1,2, or the word none")
            next_chapter(a.key, skip)
        elif a.command == "clean":
            clean(a.key)
        else:
            save(a.key, a.index)
    except Problem as problem:
        print(problem, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
