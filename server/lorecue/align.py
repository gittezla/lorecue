"""Finds out when each sentence of a book is spoken, by laying the text over the word transcript of the audiobook."""
import bisect
import json
from collections import Counter

from .words import words

GROUP = 4              # words in an anchor
EDGE = 40              # words at both ends that are filled in without an anchor
MIN_DENSITY = 0.12     # share of the spoken words that start an anchor, below this the text belongs to another book


def book_words(paragraphs):
    """([(word, sentence number)], number of sentences)."""
    out, n = [], 0
    for p in paragraphs:
        for s in p["sentences"]:
            out += [(w, n) for w in words(s)]
            n += 1
    return out, n


def _groups(ids):
    return [(ids[i], ids[i + 1], ids[i + 2], ids[i + 3]) for i in range(len(ids) - GROUP + 1)]


def anchors(book, sound):
    """Pairs (book word, spoken word) of word groups that occur exactly once on both sides, rising on both sides."""
    known = {}
    a = _groups([known.setdefault(w, len(known)) for w, _ in book])
    b = _groups([known.setdefault(w, len(known)) for w, _ in sound])
    ca, cb = Counter(a), Counter(b)
    place = {g: i for i, g in enumerate(b) if cb[g] == 1}
    pairs = [(i, place[g]) for i, g in enumerate(a) if ca[g] == 1 and g in place]
    # Longest rising chain, everything outside of it is a coincidence
    ends, last, before = [], [], [-1] * len(pairs)
    for p, (_, t) in enumerate(pairs):
        j = bisect.bisect_left(ends, t)
        if j == len(ends):
            ends.append(t)
            last.append(p)
        else:
            ends[j], last[j] = t, p
        before[p] = last[j - 1] if j else -1
    chain, p = [], last[-1] if last else -1
    while p >= 0:
        chain.append(pairs[p])
        p = before[p]
    chain.reverse()
    return chain


def word_times(book, sound, chain):
    times = [-1.0] * len(book)
    for b, t in chain:
        for d in range(GROUP):
            times[b + d] = sound[t + d][1]
    for (b1, t1), (b2, t2) in zip(chain, chain[1:]):
        gap_book, gap_sound = b2 - b1, t2 - t1
        if gap_book > 40 and gap_sound < gap_book * 0.2:
            continue                                        # the narrator leaves this part out
        for b in range(b1 + GROUP, b2):
            if times[b] >= 0:
                continue
            if gap_sound > gap_book * 3 + 20:               # the audio has more than the text, stay close to the anchors
                t = t1 + (b - b1) if b - b1 <= b2 - b else t2 - (b2 - b)
            else:
                t = t1 + round((b - b1) * gap_sound / gap_book)
            times[b] = sound[min(t2, t)][1]
    if chain:
        _edge(book, sound, times, chain[-1][0] + GROUP, chain[-1][1] + GROUP, 1)
        _edge(book, sound, times, chain[0][0] - 1, chain[0][1] - 1, -1)
    return times


def _edge(book, sound, times, b, t, step):
    """The few words in front of the first anchor and behind the last one, as long as at least half of them were heard."""
    places = [(b + i * step, t + i * step) for i in range(EDGE)]
    places = [(x, y) for x, y in places if 0 <= x < len(book) and 0 <= y < len(sound)]
    sentences = []
    for x, _ in places:
        if book[x][1] not in sentences:
            sentences.append(book[x][1])
    for sentence in sentences:                              # sentence by sentence, the first one that does not fit ends it
        part = [(x, y) for x, y in places if book[x][1] == sentence]
        heard = {sound[y][0] for _, y in part}
        if sum(book[x][0] in heard for x, _ in part) * 2 < len(part):
            return
        for x, y in part:
            times[x] = sound[y][1]


def sentence_times(book, count, sound, chain):
    """Start of every sentence in seconds, -1 for sentences that are not spoken. Never runs backwards."""
    by_word = word_times(book, sound, chain)
    out, first = [-1.0] * count, {}
    for i, (_, s) in enumerate(book):
        first.setdefault(s, i)
        if out[s] < 0 <= by_word[i] and i - first[s] <= 12:
            out[s] = max(0.0, by_word[i] - 0.35 * (i - first[s]))    # a few missed words at the start of a sentence
    latest = 0.0
    for i, t in enumerate(out):
        if t >= 0:
            latest = max(latest, t)
            out[i] = round(latest, 2)
    return out


def align(paragraphs, sound):
    """(times, density). times is None if text and audiobook do not belong together."""
    book, count = book_words(paragraphs)
    if len(sound) < 30 or len(book) < 30:
        return None, 0.0
    chain = anchors(book, sound)
    density = len(chain) / len(sound)
    if density < MIN_DENSITY:
        return None, density
    return sentence_times(book, count, sound, chain), density


# ---------------------------------------------------------------- transcript files

def transcript_state(path, duration):
    """(header, finished up to this second) without reading the whole file, (None, 0) if there is none."""
    try:
        with open(path, "rb") as f:
            header = json.loads(f.readline())
            start = f.tell()
            f.seek(0, 2)
            f.seek(max(start, f.tell() - 200_000))
            lines = f.read().split(b"\n")[:-1]
        end = 0.0
        for line in reversed(lines):
            try:
                end = float(json.loads(line)["e"])
                break
            except (ValueError, KeyError, TypeError):
                continue
        return header, min(end, duration)
    except (OSError, ValueError):
        return None, 0.0


def spoken_words(path):
    """[(word, second)] of a transcript."""
    out = []
    with open(path, encoding="utf-8") as f:
        f.readline()
        for line in f:
            try:
                row = json.loads(line)["w"]
            except (ValueError, KeyError):
                continue
            for text, start, *_ in row:
                out += [(w, float(start)) for w in words(text)]
    return out
