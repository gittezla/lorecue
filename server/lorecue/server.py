"""The HTTP service. Routes for the app and the plugin under /v1, the setup page under /setup."""
import gzip
import json
import re
import signal
import socket
import threading
import time
import urllib.parse
from http.cookies import CookieError, SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from . import API, VERSION, epub
from .absapi import Abs, AbsDenied, AbsError, is_admin
from .ask import QUESTION, AskError, Asker
from .auth import ADMIN_FOR, GOOD_FOR, SESSION, Auth, Unavailable
from .backup import Backup
from .knowledge import Knowledge, Rejected
from .library import SPEECH, Library
from .providers import EFFORTS, KEY_OF, NAMES, SUGGESTED, Client, Prices, ProviderError, valid_address
from .reader import JobError, Reader
from .store import Settings, dump, say

UI = Path(__file__).with_name("ui")
PAGES = {"/setup": ("index.html", "text/html"), "/setup/style.css": ("style.css", "text/css"), "/setup/app.js": ("app.js", "text/javascript"),
         "/setup/logo.svg": ("logo.svg", "image/svg+xml")}
STATUS = {"unauthorized": 401, "forbidden": 403, "not_found": 404, "stale": 409, "no_ai_key": 503, "budget_reached": 429,
          "provider_error": 502, "busy": 503, "bad_request": 400}
SMALL, LARGE = 1_000_000, 8_000_000                # bytes of a request, the large one for backups
CONNECTIONS = 100
HEADERS = {
    "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer", "X-Frame-Options": "DENY",
    "Cross-Origin-Resource-Policy": "same-origin", "Permissions-Policy": "camera=(), geolocation=(), microphone=()",
    "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; "
                               "form-action 'none'; base-uri 'none'; frame-ancestors 'none'"}


class Fail(Exception):
    def __init__(self, code, message, status=0, **more):
        super().__init__(message)
        self.code, self.status, self.more = code, status or STATUS[code], more


class App:
    """All parts of the service together."""

    def __init__(self, data, library_root, abs_url, key_folder="/keys", scan_minutes=15, provider_urls=None):
        self.data = Path(data)
        self.settings = Settings(self.data, key_folder)
        self.settings.ensure_tokens()
        for name in ("transcriber", "transcripts", "models"):
            (self.data / SPEECH / name).mkdir(parents=True, exist_ok=True)
        self.abs = Abs(abs_url)
        self.library = Library(self.data, library_root, self.settings, self.abs, scan_minutes)
        self.knowledge = Knowledge(self.library, self.settings)
        self.prices = Prices(self.data)
        self.client = Client(self.settings, self.prices, provider_urls)
        self.reader = Reader(self.data, self.library, self.knowledge, self.settings, self.client)
        self.asker = Asker(self.data, self.library, self.knowledge, self.settings, self.client)
        self.auth = Auth(self.abs, self.settings)
        self.backup = Backup(self.data)

    def start(self):
        for part in (self.library, self.reader):
            threading.Thread(target=part.run, daemon=True).start()

    def stop(self):
        self.library.stopping.set()
        self.library.poke()
        self.reader.shutdown()

    # -- what the setup page and the command line show

    def book_rows(self):
        choices, status = self.settings.get("transcribe"), self.library.transcriber()
        jobs, rows = {j["key"]: j for j in self.reader.list()}, []
        for key, b in self.library.books().items():
            meta = self.library.meta(key) or {}
            ready = bool(meta.get("version"))
            parts, done = meta.get("chapters") or [], self.knowledge.finished(key)
            row = {"key": key, "title": b["title"], "author": b["author"], "ready": ready, "problem": meta.get("problem") or "",
                   "audio": bool(b["audio"]), "timed": bool(meta.get("timed")), "transcript": "none", "progress": 0,
                   "chapters": self.story_parts(parts, done), "known": len(done), "leftOut": len([i for i, c in enumerate(parts) if c["skip"] and c["characters"] and i not in done]),
                   "paired": self.library.pairs.get(key) or "", "manual": key in self.settings.get("pairs")}
            if b["audio"]:
                row["transcript"], row["progress"], problem = self.transcript_state(key, b, status, choices)
                row["problem"] = problem or row["problem"]
            if key in jobs:
                row["job"] = jobs[key]["state"]
            rows.append(row)
        return sorted(rows, key=lambda r: r["title"].casefold())

    def transcript_state(self, key, b, status, choices):
        """(none, waiting, running, ready or failed, percent, what is wrong)"""
        complete, end = self.library.transcript(key, b)
        percent = round(100 * end / b["duration"], 1) if b["duration"] else 0
        if not self.library.wants_transcript(key, choices):
            return "ready" if complete else "none", percent, ""
        if any(not t["path"] for t in b["audio"]):
            return "failed", percent, "The audio files are not in the mounted folder."
        if complete:
            return "ready", percent, ""
        error = (status.get("errors") or {}).get(key)
        if error:
            return "failed", percent, error
        return "running" if (status.get("job") or {}).get("id") == key else "waiting", percent, ""

    def read_along(self, key, b, meta, status, choices):
        """How far reading along is, for the app. None without audio. It does not say why something failed, because that can
        name files and every user may ask."""
        if not b["audio"]:
            return None
        if meta["timed"]:
            return {"state": "ready", "percent": 100, "secondsLeft": 0}
        state, percent, _ = self.transcript_state(key, b, status, choices)
        left = 0
        if state == "ready":
            state = "failed" if meta.get("problem") else "building"
        elif state == "none":
            state = "off"
        elif state in ("running", "waiting"):
            if self.settings.get("transcriptionPaused"):
                state = "paused"
            elif not status.get("alive"):
                state = "stopped"
            elif state == "running" and status.get("state") == "working":
                left = int(status["job"].get("secondsLeft") or 0)
        return {"state": state, "percent": int(percent), "secondsLeft": left}

    @staticmethod
    def story_parts(parts, done):
        """The number of chapters that belong to the story. A part that looks like front matter counts once it has been read."""
        return sum(1 for i, c in enumerate(parts) if not c["skip"] or i in done)

    def summaries(self, key, meta, job, admin):
        """How far the summaries of a book are, for the app. Only an admin learns why something stopped."""
        done = self.knowledge.finished(key)
        chapters, known, state, message = self.story_parts(meta["chapters"], done), len(done), "", ""
        if job and job["state"] in ("waiting", "running"):
            state = job["state"]
        elif known >= chapters:
            state = "complete" if known else "none"
        elif job and job["state"] in ("failed", "budget"):
            state, message = job["state"], job["message"] if admin else ""
        else:
            state = "part" if known else "none"
        return {"state": state, "done": known, "chapters": chapters, "message": message, "job": job["id"] if job and admin else ""}

    def may_start(self, admin):
        """What this user can do about missing summaries. "start" them, "setup" a provider first, or nothing."""
        if not admin:
            return ""
        return "start" if self.client.chosen("read")[0] else "setup"

    def ai(self):
        """Which AI is chosen and what else could be, without any keys."""
        chosen, models = self.settings.get("provider"), self.settings.get("models")
        return {"provider": chosen if chosen in NAMES and self.client.ready(chosen) else "", "providers": [
            {"id": p, "name": name, "ready": self.client.ready(p), "model": (models.get(p) or {}).get("read") or SUGGESTED[p],
             "askModel": (models.get(p) or {}).get("ask") or SUGGESTED[p]} for p, name in NAMES.items()]}

    def state(self):
        library, settings = self.library, self.settings
        with library.lock:
            items, pairs, suggestions = dict(library.items), dict(library.pairs), dict(library.suggestions)
        used = set(pairs.values())

        def label(i):
            return {"id": i, "title": items[i]["title"], "author": items[i]["author"]}
        ignored = settings.get("pairs")
        alone = [{**label(i), "note": x["note"], "suggestions": [s for s in suggestions.get(i, []) if s in items], "never": ignored.get(i) == ""}
                 for i, x in items.items() if x["audio"] and not x["epub"] and i not in pairs]
        ebooks = [label(i) for i, x in items.items() if x["epub"] and not x["audio"] and i not in used]
        status = library.transcriber()
        return {
            "version": VERSION, "audiobookshelf": self.abs.url,
            "scan": {**library.scan, "building": library.building, "items": len(items),
                     "lost": sum(1 for x in items.values() if "not in the mounted folder" in x["note"])},
            "keys": {name: settings.key_source(name) for name in ("audiobookshelf_api_key", *KEY_OF.values())},
            "transcriber": {k: status.get(k) for k in ("alive", "state", "message", "model", "job")},
            "books": self.book_rows(), "alone": sorted(alone, key=lambda x: x["title"].casefold()),
            "ebooks": sorted(ebooks, key=lambda x: x["title"].casefold()),
            "jobs": list(reversed(self.reader.list()))[:20], "providers": NAMES, "suggested": SUGGESTED,
            "settings": {k: settings.get(k) for k in ("transcribeAll", "transcriptionPaused", "provider", "models", "customUrl", "effort",
                                                      "contextTokens", "language", "askEnabled", "askDailyUsd", "askDailyTokens")},
            "today": self.asker.spent(), "prices": self.prices.date()}

    def change_settings(self, body):
        """Takes only known settings with sensible values."""
        out = {}

        def number(name, low, high, whole=False):
            v = body[name]
            if isinstance(v, bool) or not isinstance(v, (int, float)) or not low <= v <= high:
                raise Fail("bad_request", f"{name} must be a number from {low} to {high}.")
            out[name] = int(v) if whole else v
        for name in body:
            v = body[name]
            if name in ("transcribeAll", "transcriptionPaused", "askEnabled"):
                if not isinstance(v, bool):
                    raise Fail("bad_request", f"{name} must be true or false.")
                out[name] = v
            elif name == "provider" and (v == "" or v in NAMES):
                out[name] = v
            elif name == "effort" and v in EFFORTS:
                out[name] = v
            elif name == "language" and isinstance(v, str) and re.fullmatch(r"([a-z]{2,3})?", v):
                out[name] = v
            elif name == "customUrl" and isinstance(v, str) and (v == "" or valid_address(v)):
                out[name] = v.rstrip("/")
            elif name == "models" and isinstance(v, dict) and all(
                    p in NAMES and isinstance(m, dict) and set(m) <= {"read", "ask"}
                    and all(isinstance(x, str) and len(x) <= 200 and x.isprintable() for x in m.values()) for p, m in v.items()):
                out[name] = {**self.settings.get("models"), **{p: {k: x.strip() for k, x in m.items()} for p, m in v.items()}}
            elif name == "contextTokens":
                number(name, 30_000, 900_000, whole=True)
            elif name == "askDailyUsd":
                number(name, 0, 1000)
            elif name == "askDailyTokens":
                number(name, 0, 1_000_000_000, whole=True)
            else:
                raise Fail("bad_request", f"The value for {str(name)[:40]} is not possible.")
        if out.get("customUrl", self.settings.get("customUrl")) != self.settings.get("customUrl"):
            self.settings.set_key("custom_api_key", "")       # a key must not go to another address than the one it was entered for
        self.settings.update(**out)
        self.library.poke()

    def set_key(self, name, value):
        value = value.strip() if isinstance(value, str) else ""
        if name not in ("audiobookshelf_api_key", *KEY_OF.values()):
            raise Fail("bad_request", "There is no such key.")
        if len(value) > 4000 or not value.isascii() or not value.isprintable() or " " in value:
            raise Fail("bad_request", "This does not look like a key.")
        if value and name == "audiobookshelf_api_key":
            try:
                self.abs.me(value)
                libraries = self.abs.libraries(value)
            except AbsError as error:
                raise Fail("bad_request", str(error)) from None
            if not libraries:
                raise Fail("bad_request", "This key works, but its user sees no book library.")
        provider = next((p for p, k in KEY_OF.items() if k == name), "")
        if value and provider and self.client.refuses(provider, value):
            raise Fail("bad_request", f"{NAMES[provider]} does not accept this key.")
        self.settings.set_key(name, value)
        if name == "audiobookshelf_api_key":
            self.library.poke(scan=True)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version, sys_version = "lorecue", ""
    timeout = 60
    app = None                                          # set by make_server

    def log_message(self, *args):                       # no access log, it would show who reads what
        pass

    # -- plumbing

    def do_GET(self):
        self.handle_call("GET")

    def do_POST(self):
        self.handle_call("POST")

    def do_PUT(self):
        self.handle_call("PUT")

    def do_DELETE(self):
        self.handle_call("DELETE")

    def handle_call(self, method):
        try:
            self.read_body()                            # before any answer, otherwise the connection breaks on some clients
            url = urllib.parse.urlsplit(self.path)
            self.query = dict(urllib.parse.parse_qsl(url.query))
            path = url.path.rstrip("/") or "/"
            for wanted, pattern, name in ROUTES:
                m = re.fullmatch(pattern, path)
                if m and wanted == method:
                    getattr(self, name)(*m.groups())
                    return
            if any(re.fullmatch(pattern, path) for _, pattern, _ in ROUTES):
                raise Fail("bad_request", "This method is not possible here.", 405)
            raise Fail("not_found", "There is nothing at this address.")
        except Fail as error:
            self.reply({"error": error.code, "message": str(error), **error.more}, error.status)
        except Unavailable as error:
            self.reply({"error": "busy", "message": str(error)}, 503)
        except (JobError, AskError) as error:
            self.reply({"error": error.code, "message": str(error)}, STATUS[error.code])
        except (ConnectionError, TimeoutError, socket.timeout):
            self.close_connection = True
        except Exception as error:
            say(f"A request failed, {type(error).__name__} in {method} {self.path.split('/')[1][:20] if '/' in self.path else ''}")
            try:
                self.reply({"error": "busy", "message": "Something went wrong on the server. Its log says more."}, 500)
            except OSError:
                self.close_connection = True

    def read_body(self):
        self.body = b""
        if self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            raise Fail("bad_request", "Please send a Content-Length.", 411)
        try:
            size = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            size = -1
        most = LARGE if self.path.split("?")[0].rstrip("/") == "/v1/backup" else SMALL
        if not 0 <= size <= most:
            self.close_connection = True
            left = min(max(size, 0), 4 * LARGE)             # otherwise the client sees a broken connection and no answer
            while left > 0 and (part := self.rfile.read(min(left, 65536))):
                left -= len(part)
            raise Fail("bad_request", "The request is too large.", 413)
        self.body = self.rfile.read(size)

    def json_body(self):
        try:
            value = json.loads(self.body)
        except ValueError:
            value = None
        if not isinstance(value, dict):
            raise Fail("bad_request", "The request must be a JSON object.")
        return value

    def send(self, status, kind, data, headers=()):
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        names = {k.lower() for k, _ in headers}
        for name, value in [*HEADERS.items(), *headers]:
            self.send_header(name, value)
        if "cache-control" not in names:
            self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def accepts_gzip(self):
        return "gzip" in (self.headers.get("Accept-Encoding") or "").lower()

    def reply(self, value, status=200, headers=()):
        data, headers = dump(value), [("Vary", "Accept-Encoding"), *headers]
        if len(data) > 1000 and self.accepts_gzip():
            data = gzip.compress(data, 5)
            headers.append(("Content-Encoding", "gzip"))
        self.send(status, "application/json; charset=utf-8", data, headers)

    # -- who is calling

    def user(self, longest=GOOD_FOR):
        kind, _, token = (self.headers.get("Authorization") or "").partition(" ")
        found = self.app.auth.user(token.strip(), longest) if kind.lower() == "bearer" else None
        if not found:
            raise Fail("unauthorized", "The sign-in is not valid or has expired.")
        return found

    def writer(self):
        """An admin or the holder of the import token. For reading texts and writing knowledge."""
        found = self.user(ADMIN_FOR)
        if not (found.admin or found.importer):
            raise Fail("forbidden", "This needs an Audiobookshelf admin or the import token.")
        return found

    def owner(self):
        """An admin, asked just now. For everything that costs money."""
        if not self.user(0).admin:
            raise Fail("forbidden", "This needs an Audiobookshelf admin.")

    def operator(self):
        """The command line inside the container, or an admin."""
        found = self.user(ADMIN_FOR)
        if not (found.admin or found.command):
            raise Fail("forbidden", "This needs an Audiobookshelf admin.")

    def book(self, key, user):
        """meta of a book the user may see. A hidden book looks like one that does not exist."""
        b = self.app.library.books().get(key)
        if not b or not self.app.auth.may_see(user, b["needs"]):
            raise Fail("not_found", "This book does not exist or has no EPUB.")
        meta = self.app.library.ready(key)
        if not meta:
            raise Fail("not_found", (self.app.library.meta(key) or {}).get("problem") or "The text of this book is still being prepared.")
        return meta

    # -- app calls

    def ping(self):
        self.reply({"service": "lorecue", "version": VERSION, "api": API})

    def icon(self):
        self.page("/setup/logo.svg")

    def reader(self):
        """Somebody who signs in with Audiobookshelf, or the import token. The command line does not need any texts."""
        found = self.user()
        if found.command:
            raise Fail("forbidden", "This needs the sign-in of a user.")
        return found

    def books(self):
        user, app, out = self.reader(), self.app, []
        status, choices = app.library.transcriber(), app.settings.get("transcribe")
        jobs = {j["key"]: j for j in app.reader.list()}
        for key, b in app.library.books().items():
            meta = app.library.ready(key)
            if meta and app.auth.may_see(user, b["needs"]):
                out.append({"key": key, "itemId": key, "ebookItemId": next(iter(b["needs"] - {key}), ""), "title": b["title"], "author": b["author"], "timed": meta["timed"],
                            "version": meta["version"], "knowledgeVersion": app.knowledge.version(key), "sentences": meta["sentences"],
                            "size": meta["size"], "images": len(meta["images"]), "imageBytes": meta["imageBytes"],
                            "readAlong": app.read_along(key, b, meta, status, choices),
                            "summaries": app.summaries(key, meta, jobs.get(key), user.admin)})
        out.sort(key=lambda b: b["title"].casefold())
        self.reply({"books": out, "features": {"ask": app.asker.available(), "summaries": app.may_start(user.admin)}})

    def text(self, key):
        self.book(key, self.reader())
        packed = self.app.library.text_file(key).read_bytes()
        headers = [("Vary", "Accept-Encoding")]
        if self.accepts_gzip():
            self.send(200, "application/json; charset=utf-8", packed, [*headers, ("Content-Encoding", "gzip")])
        else:
            self.send(200, "application/json; charset=utf-8", gzip.decompress(packed), headers)

    def image(self, key, number):
        meta = self.book(key, self.reader())
        names = meta["images"]
        found = epub.read_image(meta["epub"], names[int(number)]) if int(number) < len(names) else None
        if not found:
            raise Fail("not_found", "This image does not exist.")
        self.send(200, *found, [("Cache-Control", "private, max-age=86400")])

    def get_knowledge(self, key):
        self.book(key, self.reader())
        document = self.app.knowledge.document(key)
        if not document:
            raise Fail("not_found", "There is no knowledge about this book yet.")
        self.reply(document)

    def ask(self, key):
        user = self.user()
        if not user.id:
            raise Fail("forbidden", "Questions need the sign-in of a user.")
        meta, body = self.book(key, user), self.json_body()
        if body.get("version") != meta["version"]:
            raise Fail("stale", "The text of this book has changed. Please load it again.")
        question = body.get("question")
        if not isinstance(question, str) or not question.strip() or len(question) > QUESTION:
            raise Fail("bad_request", f"question must be a text with at most {QUESTION} characters.")
        until = body.get("until")
        if not isinstance(until, int) or isinstance(until, bool) or until < 0:
            raise Fail("bad_request", "until must be the number of sentences the reader knows.")
        history = body.get("history") or []
        if not isinstance(history, list) or any(not isinstance(h, dict) or not isinstance(h.get("question"), str)
                                                or not isinstance(h.get("answer"), str) for h in history):
            raise Fail("bad_request", "history must be a list of question and answer.")
        # An answer that was given further on in the book may contain what is still to come, and one without a position may as well
        history = [h for h in history if h["question"].strip() and h["answer"].strip()
                   and isinstance(h.get("until"), int) and h["until"] <= until]
        answer, chapter = self.app.asker.ask(key, question.strip(), until, history)
        self.reply({"answer": answer, "chapter": chapter})

    def get_backup(self):
        user = self.user()
        if not user.id:
            raise Fail("forbidden", "A backup needs the sign-in of a user.")
        found = self.app.backup.latest(user.id)
        if not found:
            raise Fail("not_found", "There is no backup yet.")
        self.reply(found)

    def post_backup(self):
        user, body = self.user(), self.json_body()
        if not user.id:
            raise Fail("forbidden", "A backup needs the sign-in of a user.")
        if not isinstance(body.get("device"), str) or len(body["device"]) > 200 or "data" not in body:
            raise Fail("bad_request", "The backup needs device and data.")
        self.app.backup.save(user.id, {"device": body["device"], "data": body["data"]})
        self.reply({"saved": True})

    # -- making knowledge

    def index(self, meta, text):
        number = int(text)
        if number >= len(meta["chapters"]):
            raise Fail("not_found", "This chapter does not exist.")
        return number

    def chapters(self, key):
        meta = self.book(key, self.writer())
        done = self.app.knowledge.done(key)
        self.reply({"version": meta["version"], "chapters": [
            {"index": i, "title": c["title"], "from": c["from"], "until": c["until"], "characters": c["characters"], "done": i in done,
             "skip": bool(c["skip"]), "reason": c["skip"]} for i, c in enumerate(meta["chapters"])]})

    def chapter(self, key, number):
        meta = self.book(key, self.writer())
        i = self.index(meta, number)
        self.reply({"index": i, "title": meta["chapters"][i]["title"], "version": meta["version"], "text": self.app.library.load(key).chapter(i)})

    def before(self, key):
        self.book(key, self.writer())
        number = self.query.get("before") or ""
        if not re.fullmatch(r"\d{1,6}", number):
            raise Fail("bad_request", "before must be the index of a chapter.")
        self.reply({"before": int(number), **self.app.knowledge.before(key, int(number))})

    def put_knowledge(self, key, number):
        meta, body = self.book(key, self.writer()), self.json_body()
        i = self.index(meta, number)
        version = body.pop("version", None)
        if not isinstance(version, str) or not version:
            raise Fail("bad_request", "version is missing. Send the version of the text the entry was written for.")
        if version != meta["version"]:
            raise Fail("stale", "The text of this book has changed. Please load the chapter again.")
        model, language = body.pop("model", ""), body.pop("language", "")
        if not isinstance(model, str) or len(model) > 200 or not isinstance(language, str) or not re.fullmatch(r"([a-z]{2,3})?", language):
            raise Fail("bad_request", "model or language is not valid.")
        try:
            self.app.knowledge.put(key, i, body, "agent", model, language)
        except Rejected as error:
            raise Fail("bad_request", "The entry breaks some rules.", problems=error.problems) from None
        self.reply({"saved": True, "index": i, "knowledgeVersion": self.app.knowledge.version(key)})

    def jobs(self):
        self.owner()
        self.reply({"jobs": self.app.reader.list()})

    def post_job(self):
        self.owner()
        self.start_job(self.json_body())

    def start_job(self, body):
        key = body.get("key")
        if not isinstance(key, str) or not self.app.library.ready(key):
            raise Fail("not_found", "This book does not exist or has no EPUB.")
        include = body.get("include") or []
        if not isinstance(include, list) or any(not isinstance(i, int) or isinstance(i, bool) for i in include):
            raise Fail("bad_request", "include must be a list of chapter numbers.")
        self.reply(self.app.reader.start(key, body.get("budget"), body.get("budgetTokens"), include))

    # -- choosing the AI, for the app of an admin

    def get_ai(self):
        self.owner()
        self.reply(self.app.ai())

    def put_ai(self):
        """Takes provider, model and askModel. A provider without a key cannot be chosen, the app asks for the key first."""
        self.owner()
        app, body = self.app, self.json_body()
        provider = body.get("provider", app.settings.get("provider"))
        if provider not in NAMES:
            raise Fail("bad_request", "There is no such provider.")
        if not app.client.ready(provider):
            raise Fail("bad_request", "There is no key for this provider yet.")
        models = {ours: body[theirs] for ours, theirs in (("read", "model"), ("ask", "askModel")) if theirs in body}
        kept = app.settings.get("models").get(provider) or {}
        app.change_settings({"provider": provider, "models": {provider: {**kept, **models}}})
        self.reply(app.ai())

    def put_ai_key(self):
        """The key goes in here and never out again."""
        self.owner()
        app, body = self.app, self.json_body()
        provider = body.get("provider")
        if provider not in KEY_OF or provider == "custom":
            raise Fail("bad_request", "The key of this provider can only be entered on the setup page.")
        if app.settings.key_source(KEY_OF[provider]) == "file":
            raise Fail("bad_request", "This key comes from the keys folder of the server and is changed there.")
        if not isinstance(body.get("key"), str) or not body["key"].strip():
            raise Fail("bad_request", "The key is missing.")
        app.set_key(KEY_OF[provider], body["key"])
        app.change_settings({"provider": provider})
        self.reply(app.ai())

    def ai_models(self):
        self.owner()
        self.models()

    def models(self):
        provider, app = self.query.get("provider"), self.app
        if provider not in NAMES or not app.client.ready(provider):
            raise Fail("bad_request", "There is no key for this provider yet.")
        try:
            self.reply(app.reader.models(provider, self.query.get("key") or ""))
        except ProviderError as error:
            raise Fail("provider_error", str(error)) from None

    def delete_job(self, job):
        self.owner()
        self.reply(self.app.reader.stop(job))

    def estimate(self):
        self.owner()
        self.reply(self.app.reader.estimate(self.query.get("key") or ""))

    # -- additions for the command line, not part of the contract with the app

    def status(self):
        self.operator()
        self.reply({"books": self.app.book_rows(), "scan": self.app.library.scan})

    def put_transcript(self, key):
        self.operator()
        self.transcribe(key, self.json_body())

    def transcribe(self, key, body):
        try:
            self.app.library.set_transcribe(key, body.get("on") is True, body.get("again") is True)
        except ValueError as error:
            raise Fail("not_found", str(error)) from None
        self.reply({"saved": True})

    # -- setup page

    def home(self):
        self.send(303, "text/plain", b"", [("Location", "/setup")])

    def page(self, path):
        name, kind = PAGES[path]
        self.send(200, kind + "; charset=utf-8", (UI / name).read_bytes())

    def cookie(self):
        try:
            found = SimpleCookie(self.headers.get("Cookie") or "").get("lorecue")
        except CookieError:
            return ""
        return found.value if found else ""

    def same_site(self):
        """Other pages cannot send this header without asking first, and they never get a yes. The cookie is strict as well."""
        if self.headers.get("X-Lorecue") != "setup" or self.headers.get("Sec-Fetch-Site") in ("cross-site", "same-site"):
            raise Fail("forbidden", "This call is only possible from the setup page.")

    def admin(self, longest=ADMIN_FOR):
        self.same_site()
        if not self.app.auth.session(self.cookie(), longest):
            raise Fail("unauthorized", "Please sign in again.")

    def session_cookie(self, value, age):
        secure = "; Secure" if self.headers.get("X-Forwarded-Proto") == "https" else ""
        return [("Set-Cookie", f"lorecue={value}; Path=/setup; HttpOnly; SameSite=Strict; Max-Age={age}{secure}")]

    def sign_in(self):
        self.same_site()
        body, auth, address = self.json_body(), self.app.auth, self.client_address[0]
        if auth.blocked(address):
            raise Fail("busy", "Too many wrong sign-ins. Please wait ten minutes.", 429)
        name, password, key = body.get("username"), body.get("password"), body.get("key")
        try:
            if isinstance(key, str) and key.strip():
                token = key.strip()
                user = self.app.abs.me(token)
            elif isinstance(name, str) and name and isinstance(password, str):
                user = self.app.abs.login(name, password)
                token = str(user.get("accessToken") or user.get("token") or "")
            else:
                raise Fail("bad_request", "Please enter name and password.")
        except AbsDenied as error:
            auth.failed(address)
            raise Fail("forbidden", str(error)) from None
        except AbsError as error:
            raise Fail("busy", str(error)) from None
        if not is_admin(user):
            auth.failed(address)
            raise Fail("forbidden", "This Audiobookshelf account is not an admin.")
        self.reply({"signedIn": True}, headers=self.session_cookie(auth.open_session(token), SESSION))

    def sign_out(self):
        self.same_site()
        self.app.auth.close_session(self.cookie())
        self.reply({"signedIn": False}, headers=self.session_cookie("", 0))

    def setup_get(self, what):
        self.admin(ADMIN_FOR if what in ("state", "estimate") else 0)
        app = self.app
        if what == "state":
            self.reply(app.state())
        elif what == "token":
            self.reply({"token": app.settings.key("import_token"), "source": app.settings.key_source("import_token")})
        elif what == "estimate":
            include = [int(i) for i in (self.query.get("include") or "").split(",") if re.fullmatch(r"\d{1,6}", i)]
            self.reply(app.reader.estimate(self.query.get("key") or "", include))
        elif what == "models":
            self.models()

    def cover(self, key):
        """An image element cannot send the header of the other calls, so the cookie and the origin have to do."""
        if self.headers.get("Sec-Fetch-Site") in ("cross-site", "same-site") or not self.app.auth.session(self.cookie(), ADMIN_FOR):
            raise Fail("forbidden", "This call is only possible from the setup page.")
        try:
            if key not in self.app.library.items:
                raise AbsError("There is no such book.")
            found = self.app.abs.cover(self.app.settings.key("audiobookshelf_api_key"), key)
        except AbsError as error:
            raise Fail("not_found", str(error)) from None
        self.send(200, *found, [("Cache-Control", "private, max-age=86400")])

    def setup_post(self, what):
        self.admin(0)
        app, body = self.app, self.json_body()
        key = body.get("key") if isinstance(body.get("key"), str) else ""
        if what == "settings":
            app.change_settings(body)
        elif what == "key":
            app.set_key(body.get("name"), body.get("value"))
        elif what == "scan":
            app.library.poke(scan=True)
        elif what == "transcribe":
            return self.transcribe(key, body)
        elif what == "pair":
            ebook = body.get("ebook")
            try:
                app.library.set_pair(key, ebook if isinstance(ebook, str) else None)
            except ValueError as error:
                raise Fail("bad_request", str(error)) from None
        elif what == "token":
            app.settings.new_import_token()
            return self.setup_get("token")
        elif what == "job":
            return self.start_job(body)
        elif what == "stop":
            return self.reply(app.reader.stop(body.get("id")))
        elif what == "forget":
            if any(j["key"] == key and j["state"] in ("waiting", "running") for j in app.reader.list()):
                raise Fail("busy", "This book is being read at the moment. Stop that first.")
            if key not in app.library.books() or not app.knowledge.delete(key):
                raise Fail("not_found", "There is no knowledge about this book.")
        self.reply({"saved": True})


KEY = r"([0-9A-Za-z_-]{1,64})"
ROUTES = [
    ("GET", r"/ping", "ping"),
    ("GET", r"/favicon.ico", "icon"),
    ("GET", r"/v1/books", "books"),
    ("GET", rf"/v1/books/{KEY}/text", "text"),
    ("GET", rf"/v1/books/{KEY}/images/(\d{{1,6}})", "image"),
    ("GET", rf"/v1/books/{KEY}/knowledge", "get_knowledge"),
    ("POST", rf"/v1/books/{KEY}/ask", "ask"),
    ("GET", r"/v1/backup", "get_backup"),
    ("POST", r"/v1/backup", "post_backup"),
    ("GET", rf"/v1/books/{KEY}/chapters", "chapters"),
    ("GET", rf"/v1/books/{KEY}/chapters/(\d{{1,6}})", "chapter"),
    ("GET", rf"/v1/books/{KEY}/state", "before"),
    ("PUT", rf"/v1/books/{KEY}/chapters/(\d{{1,6}})/knowledge", "put_knowledge"),
    ("GET", r"/v1/jobs", "jobs"),
    ("POST", r"/v1/jobs", "post_job"),
    ("GET", r"/v1/jobs/estimate", "estimate"),
    ("DELETE", rf"/v1/jobs/{KEY}", "delete_job"),
    ("GET", r"/v1/ai", "get_ai"),
    ("PUT", r"/v1/ai", "put_ai"),
    ("PUT", r"/v1/ai/key", "put_ai_key"),
    ("GET", r"/v1/ai/models", "ai_models"),
    ("GET", r"/v1/status", "status"),
    ("PUT", rf"/v1/books/{KEY}/transcript", "put_transcript"),
    ("GET", r"/", "home"),
    ("GET", r"(/setup|/setup/style\.css|/setup/app\.js|/setup/logo\.svg)", "page"),
    ("GET", rf"/setup/api/cover/{KEY}", "cover"),
    ("POST", r"/setup/api/login", "sign_in"),
    ("POST", r"/setup/api/logout", "sign_out"),
    ("GET", r"/setup/api/(state|token|estimate|models)", "setup_get"),
    ("POST", r"/setup/api/(settings|key|scan|transcribe|pair|token|job|stop|forget)", "setup_post"),
]


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, *args):
        self.places = threading.BoundedSemaphore(CONNECTIONS)
        super().__init__(*args)

    def process_request(self, request, address):
        if not self.places.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except Exception:
            self.places.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.places.release()

    def handle_error(self, request, address):
        pass                                                # broken connections are normal, everything else is caught above


def make_server(app, host="0.0.0.0", port=8674):
    return Server((host, port), type("AppHandler", (Handler,), {"app": app}))


def serve(app, host, port):
    server = make_server(app, host, port)
    app.start()
    say(f"Lorecue {VERSION} is listening on port {port}. The setup page is at /setup")
    if not app.abs.url:
        say("The address of Audiobookshelf is not set. It belongs into AUDIOBOOKSHELF_URL")
    if not app.settings.key("audiobookshelf_api_key"):
        say("The Audiobookshelf API key is missing. Enter it on the setup page or put it into the keys folder")

    def end(*_):
        threading.Thread(target=server.shutdown, daemon=True).start()
    signal.signal(signal.SIGTERM, end)
    signal.signal(signal.SIGINT, end)
    server.serve_forever()
    app.stop()
    time.sleep(0.5)                                         # running jobs write down where they are
    say("Stopped")
