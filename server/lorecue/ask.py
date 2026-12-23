"""Answers questions about a book. What the provider gets is put together here and ends at the position of the reader."""
import math
import re
import threading
import time

from . import prompts
from .knowledge import merge
from .providers import NAMES, ProviderError
from .reader import state_text
from .store import read_json, say, write_json
from .words import words

QUESTION = 1000                     # characters
HISTORY, HISTORY_TEXT = 6, 2000     # turns and characters of each part
RECENT = 60_000                     # characters of running text in front of the position
KNOWN = 120_000                     # characters of summaries, portraits, terms and relations
FOUND = 16_000                      # characters of passages found by words of the question
ANSWER = 6000                       # output tokens, reasoning included
COMMON = set("""the and was were his her hers she him they them that this these those with what who whom whose why how when where which does did
has have had not for from are but you your about into out over been said tell
der die das und ist war was wer wie wo warum wann wen wem welche welcher welches hat haben nicht mit von den dem des ein eine einer eines
les des une est que qui quoi dans pour pas los las una con por del che chi sono per non het een van dat wat""".split())


class AskError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def finished(entries, sentence, count):
    """Entries of the chapters the reader has passed. At the very last sentence the last chapter counts as well."""
    return [e for e in entries if e["until"] <= sentence or e["until"] == count and sentence >= count - 1]


def passages(book, end, question):
    """Paragraph parts in front of sentence number end that share rare words with the question, in the order of the book."""
    wanted = {w for w in words(question) if len(w) > 2 and w not in COMMON}
    if not wanted or end <= 0:
        return ""
    hits, seen = [], {}
    for i in range(end):
        shared = wanted & set(words(book.sentences[i]))
        if shared:
            hits.append((i, shared))
            for w in shared:
                seen[w] = seen.get(w, 0) + 1
    weight = {w: math.log(1 + end / n) for w, n in seen.items()}
    hits.sort(key=lambda h: (-sum(weight[w] for w in h[1]), -h[0]))
    chosen, size = set(), 0
    for i, _ in hits:
        for n in range(max(0, i - 1), min(end, i + 3)):       # never beyond end
            if n not in chosen:
                chosen.add(n)
                size += len(book.sentences[n])
        if size > FOUND:
            break
    parts, last = [], None
    for n in sorted(chosen):
        parts.append(("" if last is None else " " if n == last + 1 else "\n[…]\n") + book.sentences[n])
        last = n
    return "".join(parts)


def material(book, entries, sentence, question):
    """(stable part, part for this question). Nothing in either comes from behind the sentence."""
    count = len(book.sentences)
    entries = finished(entries, sentence, count)
    chapter = next((c for c in reversed(book.chapters) if c["from"] <= sentence), book.chapters[0])
    covered = {e["index"] for e in entries}
    start = chapter["from"]
    for i in range(len(book.chapters) - 1, -1, -1):           # chapters without an entry go in as text, as far as there is room
        c = book.chapters[i]
        if c["from"] <= sentence:
            if i in covered:
                break
            start = c["from"]
    text = book.between(start, sentence + 1)
    if len(text) < 3000 and start:
        start = max(0, start - 40)
        text = book.between(start, sentence + 1)
    if len(text) > RECENT:
        size, start = 0, sentence + 1
        while start > 0 and size < RECENT:
            start -= 1
            size += len(book.sentences[start]) + 1
        text = book.between(start, sentence + 1)
    known = state_text(merge(entries), KNOWN) if entries else "There are no notes about the chapters so far."
    stable = (f"<notes>\n{known}\n</notes>\n\nThe reader is in the chapter {chapter['title']}. The text up to the last sentence "
              f"they have reached\n\n<text>\n{text}\n</text>")
    found = passages(book, start, question)
    return stable, f"Passages from further back that share words with the question\n\n<passages>\n{found}\n</passages>\n\n" if found else ""


class Asker:
    def __init__(self, data, library, knowledge, settings, client):
        self.path = data / "spending.json"
        self.library, self.knowledge, self.settings, self.client = library, knowledge, settings, client
        self.lock, self.places = threading.Lock(), threading.BoundedSemaphore(2)

    def available(self):
        return bool(self.settings.get("askEnabled") and self.client.chosen("ask")[0])

    def spent(self):
        """{"date", "usd", "tokens"} of today."""
        today = time.strftime("%Y-%m-%d")
        stored = read_json(self.path, {}) or {}
        return stored if stored.get("date") == today else {"date": today, "usd": 0.0, "tokens": 0}

    def _count(self, provider, model, usage, usd=None):
        cost = usd if usd is not None else self.client.prices.cost(provider, model, usage)
        with self.lock:
            now = self.spent()
            now["usd"] = round(now["usd"] + (cost or 0), 6)
            now["tokens"] += sum(usage.values())
            write_json(self.path, now)

    def ask(self, key, question, sentence, history):
        """(answer, title of the chapter the reader is in)"""
        if not self.settings.get("askEnabled"):
            raise AskError("no_ai_key", "Questions are switched off on this server.")
        provider, model = self.client.chosen("ask")
        if not provider:
            raise AskError("no_ai_key", "The server has no key for an AI provider, so it cannot answer questions.")
        self.client.learn_prices(provider, model)
        now, priced = self.spent(), self.client.prices.of(provider, model) is not None
        if now["usd"] >= self.settings.get("askDailyUsd") if priced else now["tokens"] >= self.settings.get("askDailyTokens"):
            raise AskError("budget_reached", "The daily budget for questions is used up. Tomorrow it goes on.")
        book = self.library.load(key)
        sentence = min(sentence, len(book.sentences) - 1)
        stable, found = material(book, self.knowledge.entries(key), sentence, question)
        turns = []
        for h in history[-HISTORY:]:
            turns += [{"role": "user", "content": h["question"][:HISTORY_TEXT]}, {"role": "assistant", "content": h["answer"][:HISTORY_TEXT]}]
        turns.append({"role": "user", "content": f"{found}Question\n{question}"})
        turns[0]["stable"] = stable
        if not self.places.acquire(timeout=20):
            raise AskError("busy", "Too many questions at the same time. Please try again in a moment.")
        try:
            answer = self.client.ask(provider, model, prompts.ASK, turns, ANSWER, effort=self.settings.get("effort"))
        except ProviderError as error:
            if error.usage:
                self._count(provider, model, error.usage)
            say(f"A question failed. {error}")
            raise AskError("provider_error", str(error)) from None
        finally:
            self.places.release()
        self._count(provider, model, answer.usage, answer.usd)
        say(f"A question was answered by {NAMES[provider]}, {sum(answer.usage.values())} tokens")
        text = re.sub(r"\n{3,}", "\n\n", answer.text).strip()
        if answer.stop == "refusal" or not text:
            raise AskError("provider_error", "The model gave no answer to this question. Please ask it in another way.")
        title = next((c["title"] for c in reversed(book.chapters) if c["from"] <= sentence), "")
        return text, title
