"""Runs the client against a small fake server: python3 -m unittest discover plugin/tests"""
import contextlib
import importlib.util
import io
import json
import stat
import tempfile
import threading
import unittest
import unittest.mock
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

spec = importlib.util.spec_from_file_location("lorecue", Path(__file__).parents[1] / "skills" / "read-book" / "scripts" / "lorecue.py")
lorecue = importlib.util.module_from_spec(spec)
spec.loader.exec_module(lorecue)

ENTRY = {"index": 1, "title": "Story of the Door", "summary": "Two friends pass a door and talk about it.",
         "characters": [{"name": "Mr. Utterson", "aliases": [], "role": "lawyer", "appears": True, "events": "Listens.", "portrait": "A quiet lawyer."}],
         "terms": [{"name": "the door", "aliases": [], "kind": "object", "text": "A neglected door."}],
         "relations": [{"a": "Mr. Utterson", "kind": "friend of", "b": "Mr. Enfield", "text": "They walk on Sundays."}]}


class Fake(BaseHTTPRequestHandler):
    seen, done, version = [], set(), "1"

    def answer(self, code, body, headers=()):
        raw = json.dumps(body).encode()
        self.send_response(code)
        for k, v in headers:
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        Fake.seen.append(self.path)
        if self.headers["Authorization"] != "Bearer good":
            return self.answer(401, {"error": "unauthorized", "message": "The token is not valid."})
        if self.path == "/v1/books":
            return self.answer(200, {"books": [{"key": "abc", "title": "Jekyll and Hyde", "author": "R. L. Stevenson", "timed": True, "knowledgeVersion": ""}]})
        if self.path == "/v1/books/moved/chapters":
            return self.answer(302, {}, [("Location", "/v1/elsewhere")])
        if self.path == "/v1/books/abc/chapters":
            return self.answer(200, {"version": Fake.version, "chapters": [
                {"index": i, "title": t, "from": i, "until": i + 1, "characters": 10, "done": i in Fake.done, "skip": i == 0,
                 "reason": "" if i else "front or back matter"}
                for i, t in enumerate(("Title page", "Story of the Door", "Search for Mr. Hyde"))]})
        if self.path.startswith("/v1/books/abc/chapters/"):
            return self.answer(200, {"index": 1, "title": "Story of the Door", "version": Fake.version, "text": "Mr. Utterson the lawyer …"})
        if self.path.startswith("/v1/books/abc/state"):
            return self.answer(200, {"characters": [], "terms": [], "relations": [], "summaries": []})
        self.answer(404, {"error": "not_found", "message": "No such book."})

    def do_PUT(self):
        entry = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if entry.pop("version", None) != Fake.version:
            return self.answer(409, {"error": "stale", "message": "The text of this book has changed."})
        if entry["title"] == "refuse":
            return self.answer(400, {"error": "bad_request", "message": "The entry breaks the rules.", "problems": ["title does not match"]})
        Fake.done.add(entry["index"])
        self.answer(200, {})

    def log_message(self, *args):
        pass


class ClientTest(unittest.TestCase):
    def setUp(self):
        Fake.seen, Fake.done, Fake.version = [], set(), "1"
        self.server = HTTPServer(("127.0.0.1", 0), Fake)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.folder = tempfile.TemporaryDirectory()
        lorecue.CONFIG, lorecue.WORK = Path(self.folder.name) / "config.json", Path(self.folder.name) / "work"
        self.config("good")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.folder.cleanup()

    def config(self, token):
        lorecue.CONFIG.write_text(json.dumps({"server": f"http://127.0.0.1:{self.server.server_port}", "token": token}))

    def run_tool(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = lorecue.main(list(args))
        return code, out.getvalue(), err.getvalue()

    def entry(self, **changes):
        self.run_tool("next", "abc", "--skip", "0")
        lorecue.files("abc", 1, Fake.version)[2].write_text(json.dumps({**ENTRY, **changes}), "utf-8")

    def test_books(self):
        self.assertIn("abc  Jekyll and Hyde (R. L. Stevenson), read along, no knowledge", self.run_tool("books")[1])

    def test_not_set_up(self):
        lorecue.CONFIG.unlink()
        code, _, err = self.run_tool("books")
        self.assertEqual(1, code)
        self.assertIn("setup", err)

    def test_wrong_token_shows_message_but_not_the_token(self):
        self.config("very-secret")
        code, out, err = self.run_tool("books")
        self.assertEqual(1, code)
        self.assertIn("not valid", err)
        self.assertNotIn("very-secret", out + err)

    def test_setup_needs_a_terminal(self):
        with unittest.mock.patch("sys.stdin", io.StringIO("http://x\n")):
            self.assertEqual(1, self.run_tool("setup")[0])

    def test_next_skips_front_matter_and_never_fetches_a_later_chapter(self):
        self.assertIn("index: 1", self.run_tool("next", "abc")[1])
        self.assertIn("/v1/books/abc/state?before=1", Fake.seen)
        self.assertNotIn("/v1/books/abc/chapters/2", Fake.seen)

    def test_save_then_next_moves_on_until_finished(self):
        self.entry()
        self.assertEqual((0, ""), self.run_tool("save", "abc", "1")[::2])
        self.assertIn("index: 2", self.run_tool("next", "abc")[1])
        Fake.done.add(2)
        self.assertIn("finished", self.run_tool("next", "abc")[1])

    def test_own_skip_list_replaces_the_suggestion(self):
        self.assertIn("index: 0", self.run_tool("next", "abc", "--skip", "1")[1])
        self.assertIn("index: 0", self.run_tool("next", "abc", "--skip", "none")[1])
        self.assertIn("index: 0", self.run_tool("next", "abc", "--skip", "")[1])
        self.assertEqual(1, self.run_tool("next", "abc", "--skip", "one")[0])

    def test_a_finished_book_names_what_was_left_out(self):
        Fake.done.update((1, 2))
        self.assertIn("Left out: 0.", self.run_tool("next", "abc")[1])

    def test_titles_of_later_chapters_are_not_shown(self):
        Fake.done.add(1)
        out = self.run_tool("chapters", "abc")[1]
        self.assertIn("Title page (front or back matter)", out)
        self.assertIn("Story of the Door", out)
        self.assertNotIn("Search for Mr. Hyde", out)

    def test_an_entry_never_moves_to_another_text(self):
        self.entry()
        Fake.version = "2"
        code, _, err = self.run_tool("save", "abc", "1")
        self.assertEqual(1, code)
        self.assertIn("draft is still in", err)
        self.run_tool("next", "abc")
        self.assertIn("There is no entry yet", self.run_tool("save", "abc", "1")[2])
        self.assertEqual(set(), Fake.done)

    def test_save_needs_a_chapter_that_was_read_here(self):
        self.assertIn("Run 'next' first", self.run_tool("save", "abc", "1")[2])

    def test_nobody_else_can_read_the_files(self):
        self.entry()
        for path in lorecue.WORK.rglob("*"):
            if path.name.endswith(".entry.json"):               # written by the agent, the folder protects it
                continue
            self.assertEqual(0o700 if path.is_dir() else 0o600, stat.S_IMODE(path.stat().st_mode), path)

    def test_clean_deletes_only_this_book(self):
        self.entry()
        other = lorecue.book_folder("other")
        self.assertEqual(0, self.run_tool("clean", "abc")[0])
        self.assertEqual([other.name], [p.name for p in other.parent.iterdir()])
        self.assertEqual(1, self.run_tool("clean", "../x")[0])

    def test_bad_entries_are_not_sent(self):
        for changes in ({"index": 2}, {"summary": ""}, {"summary": "x" * 4001}, {"characters": "none"},
                        {"characters": ENTRY["characters"] * 2}, {"terms": [{"name": "Soho", "kind": "city", "text": "A district."}]}):
            with self.subTest(changes=str(changes)[:60]):
                self.entry(**changes)
                self.assertEqual(1, self.run_tool("save", "abc", "1")[0])
        self.assertEqual(set(), Fake.done)

    def test_server_problems_are_listed(self):
        self.entry(title="refuse")
        self.assertIn("- title does not match", self.run_tool("save", "abc", "1")[2])

    def test_key_cannot_leave_the_path(self):
        self.assertEqual(1, self.run_tool("chapters", "../jobs")[0])
        self.assertEqual([], Fake.seen)

    def test_redirects_are_not_followed(self):
        self.assertEqual(1, self.run_tool("chapters", "moved")[0])
        self.assertNotIn("/v1/elsewhere", Fake.seen)


if __name__ == "__main__":
    unittest.main()
