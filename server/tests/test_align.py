import random

import pytest

from lorecue import align
from lorecue.library import split_long
from lorecue.words import words

TEXTS = {
    "en": "The old captain {a} looked at the {b} harbour and counted {c} ships before the storm. Nobody believed {a} when the {b} bell rang {c} times.",
    "de": "Der müde Wächter {a} öffnete das große {b} Tor und zählte {c} Kühe. Niemand hörte {a}, als die {b} Glocke {c} Mal läutete.",
    "fr": "L’été où {a} quitta la forêt, le château {b} abritait {c} élèves. Personne n’écoutait {a} quand la cloche {b} sonna {c} fois.",
    "pl": "Stary żeglarz {a} spojrzał na łódź {b} i policzył {c} gwiazd. Nikt nie wierzył, że {a} usłyszy dzwon {b} przez {c} nocy.",
}


def book(language, count=60, seed=1):
    r = random.Random(seed)
    name = lambda: "".join(r.choice("bdfgklmnprstvz") + r.choice("aeiou") for _ in range(3))      # noqa: E731
    out = []
    for _ in range(count):
        text = TEXTS[language].format(a=name(), b=name(), c=name())
        out.append({"heading": False, "sentences": [text[:text.index(". ") + 1], text[text.index(". ") + 2:]]})
    return out


def speak(paragraphs, seed=2, wrong=0.0, start=5.0):
    """Reads the text aloud, 0.4 seconds a word, and mishears some words. Returns (heard words, true start of each sentence)."""
    r, t, heard, true = random.Random(seed), start, [], []
    for p in paragraphs:
        for s in p["sentences"]:
            true.append(t)
            for w in words(s):
                heard.append(("noise" + str(r.random())[2:6] if r.random() < wrong else w, t))
                t += 0.4
            t += 0.6
    return heard, true


@pytest.mark.parametrize("language", TEXTS)
def test_every_sentence_gets_its_time_despite_wrong_words(language):
    paragraphs = book(language)
    heard, true = speak(paragraphs, wrong=0.15)
    times, _ = align.align(paragraphs, heard)
    assert len(times) == len(true)
    assert all(abs(t - w) < 2.5 for t, w in zip(times, true)), max(abs(t - w) for t, w in zip(times, true))
    assert times == sorted(times)


def test_part_that_is_not_read_aloud_gets_no_time():
    paragraphs = book("en")
    heard, _ = speak(paragraphs[:20] + paragraphs[40:])
    times, _ = align.align(paragraphs, heard)
    assert all(t == -1 for t in times[42:78])
    assert all(t >= 0 for t in times[:39] + times[82:])


def test_another_book_is_refused():
    heard, _ = speak(book("de"))
    assert align.align(book("en"), heard)[0] is None
    assert align.align(book("en"), [])[0] is None


def test_times_never_run_backwards_for_any_mixture():
    for seed in range(25):
        r = random.Random(seed)
        paragraphs = book("en", 40, seed)
        heard, _ = speak(paragraphs, seed, wrong=r.random() * 0.4)
        cut = r.randrange(len(heard))
        heard = heard[:cut] + heard[min(len(heard), cut + r.randrange(200)):]
        times = align.align(paragraphs, heard)[0] or []
        spoken = [t for t in times if t >= 0]
        assert spoken == sorted(spoken)


def test_long_chapters_are_cut_and_nothing_is_lost():
    paragraphs = [{"heading": False, "sentences": ["x" * 999]} for _ in range(400)]
    parts = split_long(paragraphs, [{"title": "All", "paragraph": 0}])
    assert parts[0] == {"title": "All (1 of 7)", "paragraph": 0} and len(parts) == 7
    assert [p["paragraph"] for p in parts] == sorted({p["paragraph"] for p in parts})
    short = [{"title": "All", "paragraph": 0}]
    assert split_long(paragraphs[:100], short) == short
