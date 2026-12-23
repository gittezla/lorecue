"""Reads a book with an AI provider, strictly one chapter after the other.

The request for a chapter contains what is known from the chapters before it and the text up to this chapter. Later text is never
part of a request. Every finished chapter is stored at once, so a job can stop at any time and a new one goes on from there.
"""
import copy
import json
import math
import threading

from . import checks, net, prompts
from .knowledge import Rejected
from .providers import NAMES, SUGGESTED, ProviderError, most_tokens, no_usage, parse_json, tokens
from .store import dump, now_iso, random_token, read_json, say, write_json

REPAIRS = 2                         # rounds of corrections for one chapter
LONGEST = 24_000                    # output tokens for one chapter, reasoning included
NOVEL = [20_000] * 25               # characters of the chapters of a usual novel, to compare models without a certain book
SHORTEST = 5_000                    # with less than this left in the budget a chapter is not started
ACTIVE = ("waiting", "running")
KEPT = 50
SCHEMA = json.dumps(prompts.ENTRY_SCHEMA)


class JobError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def state_text(state, room):
    """What is known before a chapter as text for the model, at most about room characters. The latest entries go first."""
    if not state["summaries"]:
        return "Nothing is known yet, this is the first chapter."
    parts, left = [], room

    def add(line):
        nonlocal left
        if len(line) > left:
            return False
        parts.append(line)
        left -= len(line)
        return True
    parts.append("Known characters, always use these names")
    for c in sorted(state["characters"], key=lambda c: -c["chapter"]):
        also = f" (also {', '.join(c['aliases'])})" if c["aliases"] else ""
        if not (left > room * 0.45 and add(f"- {c['name']}{also}, {c['role']}. {c['portrait']}")):
            add(f"- {c['name']}{also}, {c['role']}")
    if state["terms"]:
        parts.append("Known terms")
        for t in sorted(state["terms"], key=lambda t: -t["chapter"]):
            if not (left > room * 0.3 and add(f"- {t['name']} ({t['kind']}). {t['text']}")):
                add(f"- {t['name']} ({t['kind']})")
    if state["relations"]:
        parts.append("Known relations")
        for r in sorted(state["relations"], key=lambda r: -r["chapter"]):
            add(f"- {r['a']}, {r['kind']} {r['b']}")
    recent = []
    for s in reversed(state["summaries"]):
        line = f"- {s['title']}. " + (s["summary"] if len(recent) < 8 else checks.shorten(s["summary"], 300))
        if len(line) > left:
            break
        recent.append(line)
        left -= len(line)
    return "\n".join([*parts, "What happened so far", *reversed(recent)])


def chapter_message(index, title, text):
    return (f"Chapter with index {index}, title {title}. Write its entry. The summary should have about "
            f"{prompts.summary_target(len(text))} characters.\n\n<chapter>\n{text}\n</chapter>")


class Reader:
    def __init__(self, data, library, knowledge, settings, client):
        self.path = data / "jobs.json"
        self.library, self.knowledge, self.settings, self.client = library, knowledge, settings, client
        self.lock = threading.RLock()
        self.wake, self.stopping = threading.Event(), threading.Event()
        self.jobs = read_json(self.path, []) or []
        self.stops = {}
        for job in self.jobs:                                # the service was restarted while a job was running
            if job["state"] == "running":
                job["state"] = "waiting"
            self._charge(job)                                # the request that was running then may have to be paid for
        self.pause = 60                                      # seconds before a chapter is tried again after an overload

    # -- jobs

    def _save(self, job=None, **changes):
        with self.lock:
            if job is not None:
                job.update(changes, updatedAt=now_iso())
            write_json(self.path, self.jobs)

    def list(self):
        with self.lock:
            return copy.deepcopy(self.jobs)

    def _plan(self, key, include=()):
        """[(index, title, characters)] of the chapters that are still to be read. include are parts that are usually left out."""
        meta = self.library.ready(key)
        if not meta:
            raise JobError("not_found", "There is no text for this book.")
        done = self.knowledge.done(key)
        return [(i, c["title"], c["characters"]) for i, c in enumerate(meta["chapters"]) if i not in done and (not c["skip"] or i in include)]

    def _left_out(self, key):
        """Parts that are not read unless somebody asks for it, and why."""
        done = self.knowledge.done(key)
        return [{"index": i, "title": c["title"], "characters": c["characters"], "reason": c["skip"]}
                for i, c in enumerate(self.library.ready(key)["chapters"]) if c["skip"] and c["characters"] and i not in done]

    def _longest(self, provider, model):
        """How long a conversation may get. Some models cost several times as much above a certain length, and the number of
        tokens is only a guess, so it ends well before that."""
        above = (self.client.prices.of(provider, model) or {}).get("above")
        limit = self.settings.get("contextTokens")
        return min(limit, max(30_000, int(above * 0.6))) if above else limit

    def _simulate(self, provider, model, chapters, before=0):
        """(usage, US dollars or None) for reading chapters with so many characters, after some that are finished already."""
        limit, rules = self._longest(provider, model), tokens(provider, prompts.READER)
        state = tokens(provider, min(limit * 0.8, 3000 * before))
        usage, cost, conversation = no_usage(), 0.0, 0
        for characters in chapters:
            entry = tokens(provider, min(14_000, 1500 + characters * 0.25))
            new, output = tokens(provider, characters + 200), int(entry * 1.8) + 500
            if not conversation or conversation + new + LONGEST / 3 > limit:
                conversation, fresh = 0, rules + state + new
            else:
                fresh = new + entry
            # An entry often has to be corrected. The model then sees its own entry and writes the whole of it again
            step = {"input": 0, "write": fresh + entry, "read": 2 * conversation + fresh, "output": 2 * output}
            conversation += fresh
            state = min(state + tokens(provider, 2500), int(limit * 0.32))
            for k in usage:
                usage[k] += step[k]
            cost += self.client.prices.cost(provider, model, step) or 0
        return usage, cost if self.client.prices.of(provider, model) else None

    def models(self, provider, key=""):
        """The models of a provider that write text, each with a guess what it would cost to read this book, or a usual novel."""
        names = self.client.models(provider)
        chapters = [c for _, _, c in self._plan(key)] if key and self.library.ready(key) else []
        before = len(self.knowledge.entries(key)) if chapters else 0
        rows = []
        for name in names:
            cost = self._simulate(provider, name, chapters or NOVEL, before)[1] if self.client.prices.of(provider, name) else None
            rows.append({"id": name, "usd": None if cost is None else round(cost, 2)})
        return {"models": rows, "novel": not chapters, "suggested": SUGGESTED[provider]}

    def _limit(self, provider, model, usage, cost):
        """Where a job stops by itself. The guess can be half of what is needed, and the last chapter has to fit as well."""
        if cost is None:
            return 2 * sum(usage.values()) + 100_000
        return math.ceil(100 * max(2 * cost, cost + self.client.prices.most(provider, model, 40_000, LONGEST))) / 100

    def estimate(self, key, include=()):
        """Simulates the conversation. Reasoning cannot be known in advance, so this is a guess and says so."""
        plan = self._plan(key, include)
        provider, model = self.client.chosen("read")
        if not provider:
            raise JobError("no_ai_key", "No AI provider is set up. This is done on the setup page.")
        self.client.learn_prices(provider, model)
        usage, cost = self._simulate(provider, model, [c for _, _, c in plan], len(self.knowledge.entries(key)))
        priced = cost is not None
        date = "taken from OpenRouter just now" if provider == "openrouter" else f"as of {self.client.prices.date()}"
        note = (f"{len(plan)} chapters are left. This is a rough guess, real use can be half or twice as much." if plan
                else "There is nothing left to read in this book.")
        note += f" Prices {date}." if priced else " No price is known for this model, so only tokens are shown and the budget is counted in tokens."
        return {"inputTokens": usage["input"] + usage["write"] + usage["read"], "outputTokens": usage["output"],
                "usd": round(cost, 2) if priced else None, "limit": self._limit(provider, model, usage, cost), "model": model, "note": note, "provider": provider, "providerName": NAMES[provider], "chapters": len(plan),
                "leftOut": self._left_out(key)}

    def start(self, key, budget=None, budget_tokens=None, include=()):
        """budget is in US dollars. A model without a known price needs budget_tokens instead."""
        plan = self.estimate(key, include)
        if not plan["chapters"]:
            raise JobError("bad_request", "All chapters of this book are finished.")

        def amount(value):
            return isinstance(value, (int, float)) and not isinstance(value, bool) and 0 < value < 1e9
        if plan["usd"] is None:
            if not amount(budget_tokens):
                raise JobError("bad_request", "No price is known for this model. Set a limit in tokens with budgetTokens.")
            budget = None
        elif not amount(budget):
            raise JobError("bad_request", "budget must be an amount in US dollars above zero.")
        with self.lock:
            if any(j["key"] == key and j["state"] in ACTIVE for j in self.jobs):
                raise JobError("busy", "This book is already being read.")
            job = {"id": random_token(9), "key": key, "title": self.library.books()[key]["title"], "state": "waiting",
                   "provider": plan["provider"], "model": plan["model"], "budget": budget, "budgetTokens": budget_tokens if budget is None else None,
                   "spent": 0.0 if budget is not None else None, "usage": no_usage(), "aside": None, "include": sorted(include),
                   "chapters": plan["chapters"], "done": 0,
                   "current": "", "message": "", "createdAt": now_iso(), "updatedAt": now_iso(),
                   "estimate": {k: plan[k] for k in ("inputTokens", "outputTokens", "usd")}}
            old = [j for j in self.jobs if j["state"] not in ACTIVE]
            self.jobs = [j for j in self.jobs if j["state"] in ACTIVE or j in old[-KEPT:]] + [job]
            self._save()
        say(f"Reading of {job['title']} is planned with {NAMES[job['provider']]}, model {job['model']}")
        self.wake.set()
        return copy.deepcopy(job)

    def stop(self, job_id):
        with self.lock:
            job = next((j for j in self.jobs if j["id"] == job_id), None)
            if not job:
                raise JobError("not_found", "There is no such job.")
            if job["state"] in ACTIVE:
                if job_id in self.stops:
                    self.stops[job_id].set()
                self._save(job, state="stopped", message="Stopped. A new job goes on with the next open chapter.", current="")
            return copy.deepcopy(job)

    def run(self):
        """Background thread, one book at a time."""
        while not self.stopping.is_set():
            with self.lock:
                job = next((j for j in self.jobs if j["state"] == "waiting"), None)
                if job:
                    stop = self.stops[job["id"]] = threading.Event()
                    self._save(job, state="running", message="")
            if not job:
                self.wake.wait(5)
                self.wake.clear()
                continue
            try:
                state, message = self._read(job, stop)
            except net.Cancelled:
                state, message = "stopped", ""
            except (ProviderError, JobError) as error:
                state, message = "failed", str(error)
            except Exception as error:
                state, message = "failed", f"Something went wrong ({type(error).__name__})."
            with self.lock:
                self.stops.pop(job["id"], None)
                if self.stopping.is_set():
                    self._save(job, state="waiting")         # goes on after the restart
                elif job["state"] == "running":
                    self._save(job, state=state, message=message, current="")
            say(f"Reading of {job['title']} ended with {job['done']} of {job['chapters']} chapters, state {job['state']}")

    def shutdown(self):
        with self.lock:
            self.stopping.set()
            for stop in self.stops.values():
                stop.set()
        self.wake.set()

    # -- money

    def _count(self, job, usage, usd=None):
        with self.lock:
            for k in job["usage"]:
                job["usage"][k] += usage[k]
            if job["spent"] is not None:
                cost = usd if usd is not None else self.client.prices.cost(job["provider"], job["model"], usage)
                if cost is None:                             # the price list was changed while the job was running
                    raise JobError("budget_reached", "The price of this model is not known any more, so the budget cannot be watched.")
                job["spent"] = round(job["spent"] + cost, 6)
            job["aside"] = None
            self._save(job)

    @staticmethod
    def _charge(job):
        """Counts a request as if it had cost all that was set aside for it, because nobody can say what it did cost."""
        aside = job.get("aside")
        if aside:
            job["usage"]["input"] += aside["input"]
            job["usage"]["output"] += aside["output"]
            if job["spent"] is not None:
                job["spent"] = round(job["spent"] + aside["usd"], 6)
        job["aside"] = None

    def _affordable(self, job, prompt):
        """The number of output tokens the next request may use so that it still fits into the budget. 0 for none."""
        prices = self.client.prices
        if job["spent"] is None:
            left = job["budgetTokens"] - sum(job["usage"].values()) - prompt
        elif not prices.of(job["provider"], job["model"]):
            return 0
        else:
            base = prices.most(job["provider"], job["model"], prompt, 0)
            each = prices.most(job["provider"], job["model"], prompt, 1) - base
            money = job["budget"] - job["spent"] - base
            left = money / each if each else LONGEST if money > 0 else 0
        return min(LONGEST, int(left)) if left >= SHORTEST else 0

    # -- reading

    def _read(self, job, stop):
        key, provider = job["key"], job["provider"]
        self.client.learn_prices(provider, job["model"])
        meta = self.library.ready(key)
        if not meta:
            raise JobError("not_found", "The text of this book is not available any more.")
        language = self.settings.get("language") or meta["language"]
        system, limit = prompts.reader(language), self._longest(provider, job["model"])
        conversation = []
        for index, title, _ in self._plan(key, job.get("include") or ()):
            if stop.is_set():
                raise net.Cancelled()
            book = self.library.load(key)
            if not book or book.text["version"] != meta["version"]:
                raise JobError("stale", "The text of the book has changed while it was read. Please start again.")
            text = book.chapter(index)
            self._save(job, current=title)
            message = chapter_message(index, title, text)
            if conversation and tokens(provider, sum(len(m["content"]) for m in conversation) + len(message)) + LONGEST / 3 > limit:
                conversation = []
            if not conversation:
                room = max(8000, int(limit * 0.4 * 2.5))
                message = f"<known>\n{state_text(self.knowledge.before(key, index), room)}\n</known>\n\n{message}"
            conversation.append({"role": "user", "content": message})
            stored = self._chapter(job, stop, system, conversation, index, language)
            if stored is None:
                return "budget", "The limit was reached. You can go on with the next open chapter."
            # Only the final entry stays in the conversation, not the attempts before it
            conversation.append({"role": "assistant", "content": dump(stored).decode()})
            self._save(job, done=job["done"] + 1)
        return "done", ""

    def _request(self, job, stop, system, messages):
        """An Answer, or None if the budget does not allow another request."""
        for attempt in range(4):
            prompt = most_tokens(system, SCHEMA, *(m["content"] for m in messages))
            longest = self._affordable(job, prompt)
            if not longest:
                return None
            with self.lock:
                self._save(job, aside={"input": prompt, "output": longest, "usd": 0.0 if job["spent"] is None else
                                       self.client.prices.most(job["provider"], job["model"], prompt, longest)})
            try:
                answer = self.client.ask(job["provider"], job["model"], system, messages, longest, prompts.ENTRY_SCHEMA,
                                         self.settings.get("effort"), stop, job["id"])
            except (ProviderError, net.Cancelled) as error:
                if error.usage:                              # what was written before it broke off is not known for certain
                    self._count(job, {**error.usage, "output": longest} if error.unclear else error.usage)
                else:
                    with self.lock:
                        if error.unclear:
                            self._charge(job)
                        self._save(job, aside=None)
                if isinstance(error, net.Cancelled) or not error.retry or attempt == 3:
                    raise
                if stop.wait(self.pause):
                    raise net.Cancelled() from None
                continue
            self._count(job, answer.usage, answer.usd)
            if answer.stop == "length" and longest < LONGEST:
                return None
            return answer

    def _chapter(self, job, stop, system, conversation, index, language):
        """Reads one chapter and stores its entry. None means that the budget is used up."""
        known, messages, entry, broken = self.knowledge.known(job["key"], index), list(conversation), None, 0
        for repair in range(REPAIRS + 1):
            answer = self._request(job, stop, system, messages)
            if answer is None:
                if entry is None:
                    return None
                break                                        # this chapter is paid for, so it is kept without the corrections
            if answer.stop == "refusal":
                raise ProviderError("The model refused to write about this chapter. Another model may do it.")
            found = parse_json(answer.text) if answer.stop == "end" else None
            if found is None:                                # cut off or not JSON, ask again from the start
                broken += 1
                if broken > REPAIRS:
                    break
                continue
            entry = checks.rename_aliases(checks.canonical(found, known), known)
            entry["index"] = index
            problems = checks.check(entry, index, known)
            if not problems:
                break
            tidied, gone = checks.tidy(entry, known)
            if gone <= max(3, (len(entry.get("terms") or ()) + len(entry.get("relations") or ())) // 4) and not checks.check(tidied, index, known):
                entry = tidied
                break
            if repair < REPAIRS:
                fields = sorted({str(place[0]) if place else "entry" for place, _ in problems})
                say(f"Chapter {index} of {job['title']} is asked for again, {len(problems)} points in {', '.join(fields)}")
                listed = "\n".join(f"- {sentence}" for _, sentence in problems[:40])
                messages = [*conversation, {"role": "assistant", "content": json.dumps(found, ensure_ascii=False)},
                            {"role": "user", "content": f"The entry breaks these rules.\n{listed}\nSend the whole entry again with these points corrected."}]
        entry = checks.mend(entry, index, known) if entry else None
        if entry is None:
            raise ProviderError("The model did not deliver a usable entry for this chapter. A larger model usually helps.")
        try:
            return self.knowledge.put(job["key"], index, entry, job["provider"], job["model"], language)
        except Rejected as error:
            raise ProviderError(f"The entry could not be stored. {error.problems[0]}") from None
