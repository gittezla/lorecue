"""Stores the knowledge about a book, one entry per chapter, and answers what is known before a chapter."""
import hashlib
import threading

from . import checks
from .store import dump, now_iso, read_json, write_json
from .words import fold

WRITERS = {"agent": "agent", "anthropic": "anthropic", "openai": "openai", "openrouter": "openrouter",
           "custom": "openai"}               # the format knows four names, a custom address speaks the OpenAI format


class Rejected(Exception):
    def __init__(self, problems):
        super().__init__("The entry breaks some rules.")
        self.problems = problems


def merge(entries):
    """The latest portrait, terms and relations of a list of entries, plus their summaries."""
    characters, terms, relations = {}, {}, {}
    for e in entries:
        for c in e["characters"]:
            old = characters.pop(fold(c["name"]), None) or {}
            aliases = list(old.get("aliases") or [])
            known = {fold(a) for a in aliases}
            aliases += [a for a in c.get("aliases") or [] if fold(a) not in known]
            for a in c.get("aliases") or []:                 # two names turned out to be one person
                if fold(a) != fold(c["name"]):
                    joined = characters.pop(fold(a), None) or {}
                    known = {fold(x) for x in [c["name"], *aliases]}
                    aliases += [x for x in joined.get("aliases") or [] if fold(x) not in known]
            characters[fold(c["name"])] = {"name": c["name"], "aliases": aliases, "role": c["role"], "portrait": c["portrait"],
                                           "chapter": e["index"]}
        for t in e["terms"]:
            terms.pop(fold(t["name"]), None)
            terms[fold(t["name"])] = {**t, "chapter": e["index"]}
    main = {}
    for c in characters.values():
        for a in c["aliases"]:
            main.setdefault(fold(a), set()).add(c["name"])

    def now(name):
        """The name a character goes by at the end, unless two share the old one."""
        found = main.get(fold(name), ())
        return next(iter(found)) if fold(name) not in characters and len(found) == 1 else name
    for e in entries:
        for r in e["relations"]:
            a, b = now(r["a"]), now(r["b"])
            relations.pop((fold(a), fold(b)), None)
            if fold(a) != fold(b):                           # nobody is related to himself
                relations[fold(a), fold(b)] = {**r, "a": a, "b": b, "chapter": e["index"]}
    return {"characters": list(characters.values()), "terms": list(terms.values()), "relations": list(relations.values()),
            "summaries": [{"index": e["index"], "title": e["title"], "summary": e["summary"]} for e in entries]}


class Knowledge:
    def __init__(self, library, settings):
        self.library, self.settings = library, settings
        self.lock = threading.RLock()
        self.versions = {}                                  # key -> (stamp of text and file, knowledge version, finished chapters)

    def _path(self, key):
        return self.library.folder(key) / "knowledge.json"

    def entries(self, key):
        """[entry with from and until] for the current text, in order.

        An entry belongs to the text of its chapter and to the story before it, because it takes for granted what the reader
        knows by then. If a new EPUB changes, adds or moves a chapter, the entries from there on are left out until they are
        written again. New front matter and new audio times change nothing.
        """
        meta = self.library.ready(key)
        stored = read_json(self._path(key)) if meta else None
        if not stored:
            return []
        chapters, out = meta["chapters"], {}
        for row in stored["entries"]:
            same = [i for i, c in enumerate(chapters) if c["hash"] == row["hash"] and c["past"] == row.get("past")]
            i = row["entry"]["index"]
            if i not in same:
                if len(same) != 1:
                    continue
                i = same[0]
            c, e = chapters[i], row["entry"]
            out[i] = {"index": i, "title": e["title"], "from": c["from"], "until": c["until"],
                      **{k: e[k] for k in ("summary", "characters", "terms", "relations")}}
        return [out[i] for i in sorted(out)]

    def version(self, key):
        """Empty if there is no knowledge."""
        return self._summary(key)[0]

    def finished(self, key):
        """Like done, for the book list."""
        return self._summary(key)[1]

    def _summary(self, key):
        """(version, finished chapters). Kept in memory because the book list asks for it all the time."""
        meta = self.library.ready(key)
        try:
            stat = self._path(key).stat()
        except OSError:
            return "", frozenset()
        if not meta:
            return "", frozenset()
        stamp = (meta["version"], stat.st_mtime_ns, stat.st_size)
        with self.lock:
            if self.versions.get(key, ("",))[0] != stamp:
                found = self.entries(key)
                version = hashlib.sha256(dump([meta["version"], found])).hexdigest()[:16] if found else ""
                self.versions[key] = (stamp, version, frozenset(e["index"] for e in found))
            return self.versions[key][1:]

    def document(self, key):
        """The knowledge file as described in docs/api.md, None if there is none."""
        found, stored = self.entries(key), read_json(self._path(key)) or {}
        if not found:
            return None
        return {"format": 1, "key": key, "textVersion": self.library.ready(key)["version"], "language": stored["language"],
                "madeWith": stored["madeWith"], "model": stored["model"], "createdAt": stored["createdAt"], "chapters": found}

    def done(self, key):
        return {e["index"] for e in self.entries(key)}

    def before(self, key, index):
        """Everything known before a chapter. Entries of this chapter and later ones never go in."""
        return merge([e for e in self.entries(key) if e["index"] < index])

    def known(self, key, index):
        """What the checks compare an entry with."""
        book = self.library.load(key)
        c = book.chapters[index]
        end = len(book.sentences)
        return checks.Known(book.chapter(index), book.between(0, c["until"]), book.between(c["until"], end),
                            self.before(key, index)["characters"])

    def put(self, key, index, entry, writer, model="", language=""):
        """Checks and stores an entry. Raises Rejected with the list of problems."""
        book = self.library.load(key)
        known = self.known(key, index)
        if isinstance(entry, dict):
            entry = {k: v for k, v in entry.items() if k not in ("from", "until")}
        problems = checks.check(entry, index, known)
        if problems and isinstance(entry, dict):
            entry = checks.canonical(entry, known)
            problems = checks.check(entry, index, known)
        if problems:
            raise Rejected([sentence for _, sentence in problems])
        clean = {"index": index, "title": book.chapters[index]["title"], "summary": entry["summary"].strip(),
                 "characters": [{"name": c["name"], "aliases": [a.strip() for a in c.get("aliases") or [] if fold(a) != fold(c["name"])],
                                 "role": c["role"].strip(), "appears": c["appears"], "events": (c.get("events") or "").strip(),
                                 "portrait": c["portrait"].strip()} for c in entry.get("characters") or []],
                 "terms": [{"name": t["name"].strip(), "aliases": [a.strip() for a in t.get("aliases") or []], "kind": t["kind"],
                            "text": t["text"].strip()} for t in entry.get("terms") or []],
                 "relations": [{"a": r["a"], "kind": r["kind"].strip(), "b": r["b"], "text": (r.get("text") or "").strip()}
                               for r in entry.get("relations") or []]}
        with self.lock:
            stored = read_json(self._path(key)) or {"entries": []}
            meta = self.library.ready(key)
            current = {e["index"]: {k: v for k, v in e.items() if k not in ("from", "until")} for e in self.entries(key)}
            if len(current) < len(stored["entries"]):        # some chapters have another text now
                write_json(self._path(key).with_name("knowledge.old.json"), stored)
            current[index] = clean
            stored["entries"] = [{"hash": meta["chapters"][i]["hash"], "past": meta["chapters"][i]["past"], "entry": current[i]}
                                 for i in sorted(current)]
            stored.update(language=language or stored.get("language") or self.settings.get("language") or meta["language"],
                          madeWith=WRITERS[writer], model=model, createdAt=now_iso())
            write_json(self._path(key), stored)
        return clean

    def delete(self, key):
        """Puts the knowledge of a book aside. The last deleted one stays in the folder as knowledge.old.json."""
        with self.lock:
            try:
                self._path(key).replace(self._path(key).with_name("knowledge.old.json"))
            except FileNotFoundError:
                return False
            return True
