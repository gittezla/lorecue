"""Checks one chapter of knowledge before it is stored, whoever wrote it. The length limits are the ones of the plugin."""
import re

from .words import fold, proper_names, words

KINDS = ("place", "group", "object", "event", "concept")
LIMITS = {"summary": 4000, "role": 200, "events": 1500, "portrait": 1200, "term": 800, "relation": 500, "name": 120, "kind": 80}
MANY = {"characters": 80, "terms": 80, "relations": 80, "aliases": 20}
QUOTE = 25                   # so many words in a row from the chapter count as copied
FIELDS = {"characters": {"name", "aliases", "role", "appears", "events", "portrait"}, "terms": {"name", "aliases", "kind", "text"},
          "relations": {"a", "kind", "b", "text"}}
ENTRY = {"index", "title", "summary", "characters", "terms", "relations"}


class Known:
    """What the checks may know about the book. Everything comes from this chapter and the ones before it, apart from the
    set of later words, which is only used to recognise names that appear too early."""

    def __init__(self, chapter="", so_far="", later="", characters=()):
        self.chapter = " " + " ".join(words(chapter)) + " "
        self.so_far, self.later = set(words(so_far)), set(words(later))
        self.later_names = proper_names(later) - self.so_far
        # In German every noun has a capital letter. Then a term in own words looks like a name, and only people are checked by parts
        self.all_nouns = len(self.later_names) > 0.2 * len(self.later)
        self.main, self.alias = {}, {}
        for c in characters:
            self.main[fold(c["name"])] = c["name"]
        for c in characters:
            for a in c.get("aliases") or []:
                self.alias.setdefault(fold(a), c["name"])

    def too_early(self, name, person=True):
        """A name that is not in the text so far but in the text to come gives something away. One part is enough, such as the
        family name of somebody who has only been called by the first name. A name that is nowhere in the book is not noticed."""
        w = [x for x in words(name) if len(x) > 2]
        parts = self.later_names if person or not self.all_nouns else ()
        return any(x in parts for x in w) or bool(w) and not any(x in self.so_far for x in w) and all(x in self.later for x in w)


def canonical(entry, known):
    """Uses the spelling of a name that is already known, "mr. utterson" becomes "Mr. Utterson"."""
    def fix(row, field):
        if isinstance(row, dict) and isinstance(row.get(field), str):
            row[field] = known.main.get(fold(row[field].strip()), row[field].strip())
    for field, names in (("characters", ("name",)), ("relations", ("a", "b"))):
        for row in entry.get(field) if isinstance(entry.get(field), list) else []:
            for name in names:
                fix(row, name)
    return entry


def rename_aliases(entry, known):
    """If a character is listed under a name that so far was only an alias, use the main name. For answers of a model."""
    if any(not isinstance(entry.get(f, []), list) for f in ("characters", "relations")):
        return entry
    characters = [c for c in entry.get("characters", []) if isinstance(c, dict) and isinstance(c.get("name"), str)]
    listed = {fold(c["name"]) for c in characters}
    changes = {}
    for c in characters:
        name = fold(c["name"])
        main = known.alias.get(name)
        if main and name not in known.main and fold(main) not in listed:
            changes[name] = main
            aliases = c.get("aliases") if isinstance(c.get("aliases"), list) else []
            aliases = [a for a in aliases if isinstance(a, str) and fold(a) != fold(main)]
            c["name"], c["aliases"] = main, aliases + ([c["name"]] if name not in map(fold, aliases) else [])
            listed.add(fold(main))
    for r in entry.get("relations", []):
        for side in ("a", "b"):
            if isinstance(r, dict) and isinstance(r.get(side), str) and fold(r[side]) in changes:
                r[side] = changes[fold(r[side])]
    return entry


def check(entry, index, known):
    """[(place, sentence)]. place is ("characters", 3) for a row, ("summary",) for a field and () for the entry."""
    if not isinstance(entry, dict):
        return [((), "The entry must be a JSON object.")]
    out = []

    def text(place, what, value, longest, needed=True):
        if value is None and not needed:
            return
        if not isinstance(value, str) or (needed and not value.strip()):
            out.append((place, f"{what} is missing or not text"))
            return
        if len(value) > longest:
            out.append((place, f"{what} has {len(value)} characters, at most {longest} are allowed"))
        elif copied(value, known.chapter):
            out.append((place, f"{what} copies a long passage from the book, use your own words"))

    def names(place, row, what):
        name = row.get("name")
        text(place, f"The name of a {what}", name, LIMITS["name"])
        if not isinstance(name, str) or not name.strip():
            return None
        early = "does not occur in the book up to this chapter, or a part of it does not"
        if known.too_early(name, what == "character"):
            out.append((place, f"The name {name} {early}"))
        aliases = row.get("aliases", [])
        if not isinstance(aliases, list) or any(not isinstance(a, str) or not a.strip() or len(a) > LIMITS["name"] for a in aliases):
            out.append((place, f"The aliases of {name} must be a list of names with at most {LIMITS['name']} characters"))
        elif len(aliases) > MANY["aliases"]:
            out.append((place, f"{name} has more than {MANY['aliases']} aliases"))
        else:
            for a in aliases:
                if known.too_early(a, what == "character"):
                    out.append((place, f"The alias {a} of {name} {early}"))
        return name

    def rows(field):
        value = entry.get(field, [])
        if not isinstance(value, list) or any(not isinstance(r, dict) for r in value):
            out.append(((field,), f"{field} must be a list of objects"))
            return []
        if len(value) > MANY[field]:
            out.append(((field,), f"{field} has {len(value)} rows, at most {MANY[field]} are allowed"))
        for n, r in enumerate(value):
            extra = sorted(str(k) for k in set(r) - FIELDS[field])
            if extra:
                out.append(((field, n), f"{field} row {n + 1} has unknown fields, {', '.join(extra)[:200]}"))
        return value

    extra = sorted(str(k) for k in set(entry) - ENTRY)
    if extra:
        out.append(((), f"The entry has unknown fields, {', '.join(extra)[:200]}"))
    if entry.get("index") != index or isinstance(entry.get("index"), bool):
        out.append((("index",), f"index must be {index}"))
    text(("title",), "The title", entry.get("title"), 300)
    text(("summary",), "The summary", entry.get("summary"), LIMITS["summary"])

    listed = {}
    for n, c in enumerate(rows("characters")):
        name = names(("characters", n), c, "character")
        who = name or f"character {n + 1}"
        if name:
            if fold(name) in listed:
                out.append((("characters", n), f"{name} is listed twice"))
            listed.setdefault(fold(name), n)
            main = known.alias.get(fold(name))
            if main and fold(name) not in known.main:
                out.append((("characters", n), f"{name} is already known as {main}, use that name and put {name} into aliases"))
        text(("characters", n), f"The role of {who}", c.get("role"), LIMITS["role"])
        text(("characters", n), f"The events of {who}", c.get("events", ""), LIMITS["events"], needed=False)
        text(("characters", n), f"The portrait of {who}", c.get("portrait"), LIMITS["portrait"])
        if not isinstance(c.get("appears"), bool):
            out.append((("characters", n), f"appears of {who} must be true or false"))
    characters = {fold(a) for c in rows_of(entry, "characters") for a in rows_of(c, "aliases", str)}
    characters |= set(listed) | set(known.main) | set(known.alias)

    seen = set()
    for n, t in enumerate(rows("terms")):
        name = names(("terms", n), t, "term")
        if name:
            if fold(name) in seen:
                out.append((("terms", n), f"The term {name} is listed twice"))
            elif fold(name) in listed:
                out.append((("terms", n), f"{name} is listed as a character and as a term"))
            seen.add(fold(name))
        text(("terms", n), f"The text of {name or 'a term'}", t.get("text"), LIMITS["term"])
        if t.get("kind") not in KINDS:
            out.append((("terms", n), f"The kind of {name or 'a term'} must be one of {', '.join(KINDS)}"))

    pairs = set()
    for n, r in enumerate(rows("relations")):
        place = ("relations", n)
        text(place, "a of a relation", r.get("a"), LIMITS["name"])
        text(place, "kind of a relation", r.get("kind"), LIMITS["kind"])
        text(place, "b of a relation", r.get("b"), LIMITS["name"])
        text(place, "The text of a relation", r.get("text", ""), LIMITS["relation"], needed=False)
        a, b = r.get("a"), r.get("b")
        if not isinstance(a, str) or not isinstance(b, str):
            continue
        for side in (a, b):
            if side.strip() and fold(side.strip()) not in characters:
                out.append((place, f"{side} in a relation is not a character known so far"))
        if fold(a) == fold(b):
            out.append((place, f"{a} has a relation with itself"))
        pair = (fold(a), fold(str(r.get("kind"))), fold(b))
        if pair in pairs:
            out.append((place, f"The relation between {a} and {b} is listed twice"))
        pairs.add(pair)
    return out


def rows_of(value, field, kind=dict):
    found = value.get(field)
    return [x for x in found if isinstance(x, kind)] if isinstance(found, list) else []


def copied(value, chapter):
    w = words(value)
    return any(f" {' '.join(w[i:i + QUOTE])} " in chapter for i in range(len(w) - QUOTE + 1))


def shorten(text, longest):
    """Cuts at the end of a sentence."""
    if len(text) <= longest:
        return text
    cut = text[:longest]
    ends = [m.end() for m in re.finditer(r"[.!?…][\"”“»’')]*(?=\s)", cut)]
    return cut[:ends[-1]] if ends and ends[-1] > longest * 0.5 else cut[:longest - 1].rstrip() + "…"


def tidy(entry, known):
    """(entry, rows that were taken out). Puts small things right that are not worth paying for another answer, such as an
    alias that gives something away or a relation to somebody who is not in the list. The original stays as it is."""
    if not isinstance(entry, dict) or any(not isinstance(entry.get(f, []), list) for f in MANY if f != "aliases"):
        return entry, 0
    entry = {k: v for k, v in entry.items() if k in ENTRY}
    for field in ("characters", "terms", "relations"):
        entry[field] = [{k: v for k, v in r.items() if k in FIELDS[field]} for r in entry.get(field, []) if isinstance(r, dict)]
    for field, name, limit in (("characters", "role", "role"), ("characters", "events", "events"), ("characters", "portrait", "portrait"),
                               ("terms", "text", "term"), ("relations", "text", "relation")):
        for row in entry[field]:
            if isinstance(row.get(name), str):
                row[name] = shorten(row[name], LIMITS[limit])
    for field in ("characters", "terms"):
        for row in entry[field]:
            if isinstance(row.get("aliases"), list):
                row["aliases"] = [a for a in row["aliases"] if isinstance(a, str) and a.strip() and len(a) <= LIMITS["name"]
                                  and not known.too_early(a, field == "characters")][:MANY["aliases"]]
    people = {fold(c["name"]) for c in entry["characters"] if isinstance(c.get("name"), str)}
    aliases = {fold(a) for c in entry["characters"] for a in rows_of(c, "aliases", str)}
    known_people = people | aliases | set(known.main) | set(known.alias)
    before = len(entry["terms"]) + len(entry["relations"])
    terms, seen = [], set()
    for t in entry["terms"]:
        name = t.get("name")
        if isinstance(name, str) and (fold(name) in seen or fold(name) in people or known.too_early(name, False)):
            continue
        seen.add(fold(name) if isinstance(name, str) else None)
        terms.append(t)
    relations, pairs = [], set()
    for r in entry["relations"]:
        a, b = r.get("a"), r.get("b")
        if isinstance(a, str) and isinstance(b, str):
            pair = (fold(a), fold(str(r.get("kind"))), fold(b))
            if fold(a) == fold(b) or pair in pairs or fold(a) not in known_people or fold(b) not in known_people:
                continue
            pairs.add(pair)
        relations.append(r)
    entry["terms"], entry["relations"] = terms, relations
    return entry, before - len(terms) - len(relations)


def mend(entry, index, known):
    """Removes what still breaks a rule after all repairs. Returns None if the summary itself cannot be used."""
    if not isinstance(entry, dict):
        return None
    entry = {k: v for k, v in entry.items() if k in ENTRY}
    entry["index"] = index
    for field in ("characters", "terms", "relations"):
        value = entry.get(field)
        entry[field] = [{k: v for k, v in r.items() if k in FIELDS[field]} for r in value if isinstance(r, dict)][:MANY[field]] \
            if isinstance(value, list) else []
    if isinstance(entry.get("summary"), str):
        entry["summary"] = shorten(entry["summary"], LIMITS["summary"])
    for field, name, limit in (("characters", "role", "role"), ("characters", "events", "events"), ("characters", "portrait", "portrait"),
                               ("terms", "text", "term"), ("relations", "text", "relation")):
        for row in entry[field]:
            if isinstance(row.get(name), str):
                row[name] = shorten(row[name], LIMITS[limit])
    for _ in range(4):                                       # without a character its relations go as well
        problems = check(entry, index, known)
        if not problems:
            return entry
        if any(len(place) < 2 for place, _ in problems):
            return None
        bad = {place for place, _ in problems}
        for field in ("characters", "terms", "relations"):
            entry[field] = [r for n, r in enumerate(entry[field]) if (field, n) not in bad]
    return None
