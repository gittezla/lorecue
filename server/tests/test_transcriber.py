"""The audio is decoded for real, only the speech model is a stand-in."""
import json
import math
import os
import struct
import subprocess
import sys
import time
import types
import wave
from pathlib import Path

import pytest

pytest.importorskip("numpy")
pytest.importorskip("av")

import transcriber as t       # noqa: E402

from lorecue import align     # noqa: E402


def tone(path, seconds):
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as f:
        f.setparams((1, 2, 8000, 0, "NONE", ""))
        f.writeframes(b"".join(struct.pack("<h", int(8000 * math.sin(i / 5))) for i in range(int(8000 * seconds))))
    return str(path)


class Whisper:
    """Hears the word "second" at every full second."""

    def __init__(self):
        self.pieces, self.fail = 0, None

    def detect_language(self, audio):
        return "en", 0.9, [("en", 0.4), ("de", 0.6)]

    def transcribe(self, audio, **settings):
        if self.fail:
            raise self.fail
        assert settings["language"] == "de" and settings["word_timestamps"] is True
        self.pieces += 1
        seconds = range(int(len(audio) / t.RATE))
        return [types.SimpleNamespace(words=[types.SimpleNamespace(word=" second", start=s, end=s + 0.5) for s in seconds])], None


@pytest.fixture
def worker(tmp_path, monkeypatch):
    monkeypatch.setattr(t, "DATA", tmp_path / "data")
    monkeypatch.setattr(t, "LIBRARY", str(tmp_path / "library"))
    monkeypatch.setattr(t, "shortage", lambda resume=False: None)
    w = t.Worker()
    w.model = Whisper()
    w.used = time.monotonic() + 1e6
    return w


def jobs(worker, *rows, paused=False):
    path = t.DATA / "transcriber" / "jobs.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"paused": paused, "jobs": list(rows)}))


def job(tmp_path, name="book", lengths=(100, 35), generation=0):
    tracks, start = [], 0.0
    for n, seconds in enumerate(lengths):
        tracks.append([tone(tmp_path / "library" / name / f"{n}.wav", seconds), start, float(seconds)])
        start += seconds
    return {"id": name, "title": name, "duration": start, "generation": generation, "tracks": tracks}


def run(worker, most=50):
    for _ in range(most):
        if worker.step() == 5:
            return
    raise AssertionError("never finished")


def test_a_book_of_two_files(worker, tmp_path):
    j = job(tmp_path)
    jobs(worker, j)
    run(worker)
    header, end = align.transcript_state(t.transcript(j), j["duration"])
    assert end == 135 and header["language"] == "de" and header["tracks"] == j["tracks"]
    heard = [s for _, s in align.spoken_words(t.transcript(j))]
    assert heard == sorted(heard) and len(heard) == 135 and heard[100] == 100.0
    assert worker.status()["state"] == "idle"


def test_it_goes_on_after_a_crash_in_the_middle_of_a_line(worker, tmp_path):
    j = job(tmp_path)
    jobs(worker, j)
    worker.step()
    before = t.transcript(j).read_text()
    with open(t.transcript(j), "a") as f:
        f.write('{"s": 90.0, "e": 10')
    again = t.Worker()
    again.model, again.used = Whisper(), time.monotonic() + 1e6
    run(again)
    assert t.transcript(j).read_text().startswith(before)
    assert len(align.spoken_words(t.transcript(j))) == 135 and again.model.pieces < 5


def test_new_files_or_a_new_generation_start_again(worker, tmp_path):
    jobs(worker, job(tmp_path))
    run(worker)
    pieces = worker.model.pieces
    run(worker)
    assert worker.model.pieces == pieces                     # nothing is done twice
    jobs(worker, job(tmp_path, generation=1))
    run(worker)
    assert worker.model.pieces == 2 * pieces and (t.DATA / "transcripts/book.old").exists()


def test_pause_and_order(worker, tmp_path):
    a, b = job(tmp_path, "a", (30,)), job(tmp_path, "b", (30,))
    jobs(worker, b, a, paused=True)
    assert worker.step() == 5 and worker.state == "paused"
    jobs(worker, b, a)
    worker.step()
    assert t.transcript(b).exists() and not t.transcript(a).exists()


def test_one_broken_book_does_not_stop_the_others(worker, tmp_path):
    bad, good = job(tmp_path, "bad", (30,)), job(tmp_path, "good", (30,))
    Path(bad["tracks"][0][0]).write_bytes(b"no audio at all")
    outside = {**good, "id": "outside", "tracks": [["/etc/hostname", 0.0, 30.0]]}
    jobs(worker, bad, outside, good)
    run(worker)
    assert "damaged" in worker.errors["bad"] and "outside" in worker.errors["outside"] and "good" not in worker.errors
    assert align.transcript_state(t.transcript(good), 30)[1] == 30


def test_a_crash_of_the_model_is_reported(worker, tmp_path):
    jobs(worker, job(tmp_path, lengths=(30,)))
    worker.model.fail = RuntimeError("x")
    worker.step()
    assert "RuntimeError" in worker.status()["errors"]["book"]


def test_a_link_must_not_lead_out_of_the_library(worker, tmp_path):
    secret = tone(tmp_path / "elsewhere/x.wav", 1)
    (tmp_path / "library").mkdir()
    os.symlink(secret, tmp_path / "library/x.wav")
    with pytest.raises(t.AudioError, match="outside"):
        t.load(str(tmp_path / "library/x.wav"), 0, 1)


def test_the_model_is_downloaded_once(worker, tmp_path, monkeypatch, capsys):
    calls = []

    def download(name, revision, local_dir, allow_patterns):
        calls.append((name, revision))
        Path(local_dir).mkdir(parents=True)
        (Path(local_dir) / "model.bin").write_bytes(b"x")
    monkeypatch.setitem(sys.modules, "huggingface_hub", types.SimpleNamespace(snapshot_download=download))
    assert worker.fetch_model() and worker.fetch_model()
    assert calls == [t.MODELS["base"][:2]] and "downloaded once" in capsys.readouterr().out


def test_a_failed_download_is_explained(worker, monkeypatch):
    def download(*args, **more):
        raise ConnectionError()
    monkeypatch.setitem(sys.modules, "huggingface_hub", types.SimpleNamespace(snapshot_download=download))
    assert not worker.fetch_model() and "tried again" in worker.status()["message"]


def test_health(worker, tmp_path):
    def health():
        env = {**os.environ, "LORECUE_DATA": str(t.DATA)}
        return subprocess.run([sys.executable, "-B", t.__file__, "health"], env=env).returncode
    assert health() == 1
    worker.write_status()
    assert health() == 0


def test_the_health_check_stays_small():
    code = "import sys, transcriber; sys.exit(any(m in sys.modules for m in ('numpy', 'av', 'faster_whisper')))"
    assert subprocess.run([sys.executable, "-B", "-c", code], cwd=Path(t.__file__).parent).returncode == 0


@pytest.mark.skipif(not os.path.isdir("/proc/self/task"), reason="needs Linux")
def test_reading_audio_leaves_no_threads_behind(tmp_path, monkeypatch):
    monkeypatch.setattr(t, "LIBRARY", str(tmp_path))
    path = tone(tmp_path / "a.wav", 20)
    t.load(path, 0, 5)
    before = len(os.listdir("/proc/self/task"))
    for at in range(10):
        assert len(t.load(path, at, 5)) == 5 * t.RATE
    assert len(os.listdir("/proc/self/task")) <= before
