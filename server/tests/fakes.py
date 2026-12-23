"""Stand-ins for Audiobookshelf and the AI providers, and small books made up for the tests."""
import io
import json
import re
import struct
import threading
import zipfile
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CONTAINER = ('<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles>'
             '<rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')


def png(width=20, height=10):
    def part(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    rows = b"".join(b"\0" + b"\x80\x80\x80" * width for _ in range(height))
    return (b"\x89PNG\r\n\x1a\n" + part(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + part(b"IDAT", zlib.compress(rows)) + part(b"IEND", b""))


def make_epub(path, chapters, title="A Small Book", author="Ann Example", language="en", css="", ncx=False, extra=None, toc=True):
    """chapters are (title, html of the body)."""
    manifest, spine, links = [], [], []
    files = {"META-INF/container.xml": CONTAINER, "OEBPS/style.css": css, "OEBPS/pic.png": png()}
    for n, (name, body) in enumerate(chapters):
        files[f"OEBPS/c{n}.xhtml"] = (f'<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head>'
                                      f"<title>x</title></head><body>{body}</body></html>")
        manifest.append(f'<item id="c{n}" href="c{n}.xhtml" media-type="application/xhtml+xml"/>')
        spine.append(f'<itemref idref="c{n}"/>')
        links.append((name, f"c{n}.xhtml"))
    if toc and ncx:
        points = "".join(f'<navPoint><navLabel><text>{t}</text></navLabel><content src="{h}"/></navPoint>' for t, h in links)
        files["OEBPS/toc.ncx"] = f'<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>{points}</navMap></ncx>'
        manifest.append('<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>')
    elif toc:
        rows = "".join(f'<li><a href="{h}">{t}</a></li>' for t, h in links)
        files["OEBPS/nav.xhtml"] = ('<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>'
                                    f'<nav epub:type="toc"><ol>{rows}</ol></nav></body></html>')
        manifest.append('<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>')
    files["OEBPS/book.opf"] = (
        '<package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">'
        f"<dc:title>{title}</dc:title><dc:creator>{author}</dc:creator><dc:language>{language}</dc:language></metadata>"
        f"<manifest>{''.join(manifest)}</manifest><spine>{''.join(spine)}</spine></package>")
    files.update(extra or {})
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for name, value in files.items():
            z.writestr(name, value)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(out.getvalue())
    return path


class Server:
    """A small HTTP server on a free port. Subclasses answer in handle(method, path, headers, body)."""

    def __init__(self):
        self.calls = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def answer(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                try:
                    outer.calls.append((self.command, self.path, dict(self.headers), body))
                    status, headers, data = outer.handle(self.command, self.path, self.headers, body)
                    if isinstance(data, (dict, list)):
                        data = json.dumps(data).encode()
                        headers = {"Content-Type": "application/json", **headers}
                    self.send_response(status)
                    for k, v in headers.items():
                        self.send_header(k, v)
                    if isinstance(data, bytes):
                        self.send_header("Content-Length", str(len(data)))
                        self.end_headers()
                        self.wfile.write(data)
                    else:                                    # a generator is a stream
                        self.send_header("Connection", "close")
                        self.end_headers()
                        self.close_connection = True
                        for part in data:
                            self.wfile.write(part)
                            self.wfile.flush()
                except OSError:
                    self.close_connection = True
            do_GET = do_POST = do_PUT = do_DELETE = answer
        self.http = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.http.daemon_threads = True
        self.url = f"http://127.0.0.1:{self.http.server_port}"
        threading.Thread(target=self.http.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True).start()

    def close(self):
        self.http.shutdown()
        self.http.server_close()


class FakeAbs(Server):
    """Knows a few users, one library and the items the tests add. Paths look like in the Audiobookshelf container."""

    def __init__(self, folder):
        super().__init__()
        self.folder, self.items, self.covers, self.down = folder, {}, {}, False
        self.users = {"admin-token": {"id": "u-admin", "username": "ada", "type": "root", "isActive": True},
                      "reader-token": {"id": "u-reader", "username": "ben", "type": "user", "isActive": True},
                      "off-token": {"id": "u-off", "username": "eve", "type": "admin", "isActive": False}}
        self.passwords = {"ada": ("right", "admin-token"), "ben": ("right", "reader-token")}
        self.hidden = {"reader-token": set()}

    def add(self, item, title, author="Ann Example", epub=None, tracks=(), language="English", updated=1):
        """epub and the tracks are paths below the folder, tracks are (path, duration)."""
        def meta(rel):
            file = self.folder / rel
            return {"filename": file.name, "ext": file.suffix, "path": "/audiobooks/" + rel, "size": file.stat().st_size if file.exists() else 0}
        first = epub or tracks[0][0]
        rel, start, rows = first.rsplit("/", 1)[0], 0.0, []
        for name, duration in tracks:
            rows.append({"startOffset": start, "duration": duration, "metadata": meta(name)})
            start += duration
        self.items[item] = {"id": item, "libraryId": "lib", "path": "/audiobooks/" + rel, "relPath": rel, "updatedAt": updated, "isMissing": False,
                            "media": {"metadata": {"title": title, "authorName": author, "language": language}, "duration": start, "tracks": rows,
                                      "ebookFile": {"metadata": meta(epub)} if epub else None}, "libraryFiles": []}

    def handle(self, method, path, headers, body):
        if self.down:
            return 502, {}, {"error": "down"}
        if path == "/ping":
            return 200, {}, {"success": True}
        if path == "/login":
            sent = json.loads(body)
            password, token = self.passwords.get(sent["username"], ("", ""))
            if not password or sent["password"] != password:
                return 401, {}, b"Unauthorized"
            return 200, {}, {"user": {**self.users[token], "accessToken": token}}
        token = (headers.get("Authorization") or "").removeprefix("Bearer ")
        user = self.users.get(token)
        if not user:
            return 401, {}, b"Unauthorized"
        if path == "/api/me":
            return 200, {}, user
        if path == "/api/libraries":
            return 200, {}, {"libraries": [{"id": "lib", "mediaType": "book"}, {"id": "pod", "mediaType": "podcast"}]}
        seen = {k: v for k, v in self.items.items() if k not in self.hidden.get(token, set())}
        if path.startswith("/api/libraries/lib/items"):
            return 200, {}, {"results": [{"id": k, "updatedAt": v["updatedAt"], "isMissing": v["isMissing"]} for k, v in seen.items()]}
        m = re.fullmatch(r"/api/items/([\w-]+)\?expanded=1", path)
        if m and m.group(1) in seen:
            return 200, {}, seen[m.group(1)]
        m = re.fullmatch(r"/api/items/([\w-]+)/cover\?.*", path)
        if m and m.group(1) in seen and m.group(1) in self.covers:
            return 200, {"Content-Type": "image/jpeg"}, self.covers[m.group(1)]
        return 404, {}, b"Not Found"


def sse(*events):
    for e in events:
        yield b"data: " + (e if isinstance(e, bytes) else json.dumps(e).encode()) + b"\n\n"


class FakeAi(Server):
    """Speaks the formats of Anthropic (/v1/messages) and of chat completions. reply(body) returns the text of the answer or a
    ready (status, headers, data)."""

    def __init__(self, reply=lambda body: "An answer."):
        super().__init__()
        self.reply, self.usage, self.cost = reply, (1000, 200, 3000, 500), None      # input, cache write, cache read, output
        self.seen, self.refused = [], ""                     # refused is a key that does not work

    def handle(self, method, path, headers, body):
        if self.refused and self.refused in headers.get("Authorization", "") + headers.get("x-api-key", ""):
            return 401, {}, {"error": {"message": "invalid"}}
        if path.endswith("/models") or "/models?" in path:
            return 200, {}, {"data": [
                {"id": "big", "pricing": {"prompt": "0.000002", "completion": "0.00001", "input_cache_read": "0.0000001"}}, {"id": "small"}]}
        if path.endswith("/key"):
            return 200, {}, {"data": {}}
        body = json.loads(body)
        self.seen.append(body)
        text = self.reply(body)
        if isinstance(text, tuple):
            return text
        fresh, write, read, output = self.usage
        kind = {"Content-Type": "text/event-stream"}
        half = len(text) // 2
        if path.endswith("/messages"):
            return 200, kind, sse(
                {"type": "message_start", "message": {"usage": {"input_tokens": fresh, "cache_creation_input_tokens": write,
                                                                "cache_read_input_tokens": read, "output_tokens": 1}}},
                {"type": "ping"}, {"type": "something_new"},
                {"type": "content_block_start", "index": 0, "content_block": {"type": "thinking", "thinking": ""}},
                {"type": "content_block_delta", "index": 0, "delta": {"type": "thinking_delta", "thinking": "secret thoughts"}},
                {"type": "content_block_stop", "index": 0},
                {"type": "content_block_start", "index": 1, "content_block": {"type": "text", "text": ""}},
                {"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": text[:half]}},
                {"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": text[half:]}},
                {"type": "content_block_stop", "index": 1},
                {"type": "message_delta", "delta": {"stop_reason": "end_turn"}, "usage": {"output_tokens": output}}, {"type": "message_stop"})
        usage = {"prompt_tokens": fresh + write + read, "completion_tokens": output,
                 "prompt_tokens_details": {"cached_tokens": read, "cache_write_tokens": write}}
        if self.cost is not None:
            usage["cost"] = self.cost
        return 200, kind, sse({"choices": [{"delta": {"role": "assistant", "content": text[:half]}}]},
                              {"choices": [{"delta": {"content": text[half:]}, "finish_reason": "stop"}]}, {"choices": [], "usage": usage}, b"[DONE]")


def everything_sent(body):
    """All text of a request to a provider."""
    parts = [body["system"]] if isinstance(body.get("system"), str) else []
    for m in body["messages"]:
        parts += [m["content"]] if isinstance(m["content"], str) else [p["text"] for p in m["content"]]
    return "\n".join(parts)


def entry(index, title="x", summary="Something happens in this chapter.", **more):
    return {"index": index, "title": title, "summary": summary, "characters": [], "terms": [], "relations": [], **more}


def person(name, **more):
    return {"name": name, "aliases": [], "role": "a role", "appears": True, "events": "Does something.", "portrait": "Who this is.", **more}
