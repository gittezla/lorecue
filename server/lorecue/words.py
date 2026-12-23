"""Words and sentences of texts in Latin script. Other alphabets work as far as they put spaces between words."""
import re
import unicodedata

_EXTRA = str.maketrans({"æ": "ae", "œ": "oe", "ø": "o", "ł": "l", "đ": "d", "ð": "d", "þ": "th", "ı": "i"})
_APOSTROPHES = re.compile(r"['’‘ʼ`´]")
_WORD = re.compile(r"[^\W_]+")


def fold(text):
    """Lower case without accents and apostrophes, so that text and transcript agree on the spelling."""
    text = _APOSTROPHES.sub("", text).casefold()
    if text.isascii():
        return text
    text = unicodedata.normalize("NFKD", text)
    return "".join(c for c in text if not unicodedata.combining(c)).translate(_EXTRA)


def words(text):
    return _WORD.findall(fold(text))


def proper_names(text):
    """Folded words that are always written with a capital letter and not only at the beginning of a sentence."""
    small, large = set(), set()
    for m in _WORD.finditer(_APOSTROPHES.sub("", text)):
        word = m.group()
        if not word[0].isupper():
            small.add(fold(word))
        elif len(word) > 2 and m.start() > 1 and text_goes_on(m.string, m.start()):
            large.add(fold(word))
    return large - small


def text_goes_on(text, start):
    """Whether a word stands in the middle of a sentence, which means after a small letter, a number or a comma."""
    before = text[max(0, start - 3):start].rstrip()
    return bool(before) and (before[-1].isalnum() or before[-1] == ",")


# ---------------------------------------------------------------- sentences

_END = re.compile(r"([.!?…]+)([»«\"”“’')\]]*)(\s+)")
_OPENING = "«»„“”\"‚‘'’([¿¡—–- "
# Never the end of a sentence, whatever follows
_TITLES = {"mr", "mrs", "ms", "dr", "st", "ste", "prof", "rev", "hon", "capt", "col", "gen", "lt", "sgt", "maj", "cpl", "gov",
           "sen", "messrs", "mme", "mlle", "hr", "fr", "frl", "hrn", "sr", "sra", "srta", "dna", "ud", "uds", "sig", "dott",
           "vs", "bzw", "ca", "vgl", "evtl", "z.b", "d.h", "u.a", "e.g", "i.e", "mt", "ft"}
# Only before a number
_NUMBERED = {"no", "nr", "vol", "ch", "chap", "p", "pp", "fig", "art", "bd", "kap", "op", "núm", "num"}


def _splits(text, start, match):
    after = match.end()
    while after < len(text) and text[after] in _OPENING:
        after += 1
    if after >= len(text):
        return True
    follow = text[after]
    if not (follow.isupper() or follow.istitle() or follow.isdigit()):
        return False
    if match.group(1) == "." and not match.group(2):
        token = re.search(r"([^\s«»„“”\"‚‘'(\[—–-]+)$", text[start:match.start()])
        if token:
            word = token.group(1).lower()
            if word in _TITLES:
                return False
            if follow.isdigit() and word in _NUMBERED:
                return False
            if len(word) == 1 and token.group(1).isupper() and token.group(1) != "I":     # initials, J. K. Smith
                return False
    return True


def sentence_spans(text):
    """[(start, end)] of the sentences, without the white space between them."""
    spans, start = [], 0
    for m in _END.finditer(text):
        end = m.end(2)
        if end - start >= 2 and _splits(text, start, m):
            spans.append((start, end))
            start = m.end()
    spans.append((start, len(text)))
    out = []
    for a, b in spans:
        while a < b and text[a].isspace():
            a += 1
        while b > a and text[b - 1].isspace():
            b -= 1
        if b > a:
            out.append((a, b))
    return out


def utf16(text, offset):
    """The position of a character counted in UTF-16 units, the way Kotlin and Java count."""
    return offset + sum(1 for c in text[:offset] if ord(c) > 0xFFFF)
