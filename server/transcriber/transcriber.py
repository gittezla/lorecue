"""Transcribes audiobooks with Whisper on the CPU and writes down when every word is spoken.

There is no network port. The server and this program share the data folder.
  transcriber/jobs.json     written by the server, {"paused", "jobs": [{"id", "title", "duration", "generation", "tracks": [[path, start, duration]]}]}
  transcriber/status.json   written here every few seconds
  transcripts/<id>.jsonl    written here, a header and then one line for every 90 seconds. After a restart it goes on there.
The book folder is only read. The speech model is downloaded once into models/.
"""
import gc
import itertools
import json
import os
import re
import signal
import sys
import threading
import time
from pathlib import Path

DATA = Path(os.environ.get("LORECUE_DATA") or "/data")
LIBRARY = os.path.realpath(os.environ.get("LORECUE_LIBRARY") or "/library")
MODEL = os.environ.get("WHISPER_MODEL") or "base"
THREADS = int(os.environ.get("WHISPER_THREADS") or 2)
HOT = float(os.environ.get("PAUSE_AT_CELSIUS") or 85)
MAX_LOAD = float(os.environ.get("PAUSE_AT_LOAD") or 0) or (os.cpu_count() or 4) * 1.5      # load average of the whole machine
MIN_FREE = int(os.environ.get("KEEP_FREE_MB") or 700)            # memory left for everything else
CHUNK, PIECE, RATE = 90, 30, 16000                               # seconds per line, seconds per model run, sample rate
IDLE = 600                                                       # the model is unloaded after so many idle seconds
ID = re.compile(r"[0-9A-Za-z_-]{1,64}")
AUDIO = {".mp3", ".m4b", ".m4a", ".mp4", ".flac", ".ogg", ".oga", ".opus", ".aac", ".wav", ".wma", ".mka", ".webma"}
FILES = ["config.json", "preprocessor_config.json", "model.bin", "tokenizer.json", "vocabulary.*"]
# name -> repository on Hugging Face, fixed revision and size in megabytes
MODELS = {
    "tiny": ("Systran/faster-whisper-tiny", "d90ca5fe260221311c53c58e660288d3deb8d356", 78),
    "base": ("Systran/faster-whisper-base", "ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66", 148),
    "small": ("Systran/faster-whisper-small", "536b0662742c02347bc0e980a01041f333bce120", 486),
    "medium": ("Systran/faster-whisper-medium", "08e178d48790749d25932bbc082711ddcfdfbc4f", 1531),
    "large-v3": ("Systran/faster-whisper-large-v3", "edaa852ec7e145841d8ffdb056a99866b5f0a478", 3091),
}


def say(*parts):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *parts, flush=True)


class AudioError(Exception):
    """The message is shown on the setup page. again is the number of seconds until the next try."""

    def __init__(self, message, again=300):
        super().__init__(message)
        self.again = again


# ---------------------------------------------------------------- audio

def safe_path(path):
    """The real path below the book folder. Links must not lead out of it."""
    real = os.path.realpath(path)
    if not real.startswith(LIBRARY + os.sep):
        raise AudioError("An audio file is outside of the mounted folder.", 6 * 3600)
    if os.path.splitext(real)[1].lower() not in AUDIO:
        raise AudioError(f"Audio files of the type {os.path.splitext(real)[1] or 'unknown'} cannot be read.", 6 * 3600)
    if not os.path.isfile(real):
        raise AudioError("An audio file is not in the mounted folder.", 3600)
    return real


def load(path, start, duration):
    """A stretch of an audio file as 16 kHz mono float32."""
    import av                                                    # not above, the health check runs every minute and needs neither
    import numpy as np
    want, parts, have = int(duration * RATE), [], 0
    real = safe_path(path)
    try:
        with av.open(real) as f:
            stream = f.streams.audio[0]
            if start > 0.5:
                f.seek(int((start - 0.5) * av.time_base), backward=True)
            resampler, skip = av.AudioResampler(format="s16", layout="mono", rate=RATE, threads=1), None
            for frame in itertools.chain(f.decode(stream), [None]):      # None gets the rest out of the resampler
                at = float(frame.time or 0.0) if frame else 0.0
                for r in resampler.resample(frame):
                    if skip is None:
                        skip = int(round((start - at) * RATE))
                    a = r.to_ndarray().reshape(-1)
                    if skip > 0:
                        cut = min(skip, len(a))
                        a, skip = a[cut:], skip - cut
                    parts.append(a)
                    have += len(a)
                if have >= want:
                    break
    except PermissionError:
        raise AudioError(f"The audio files cannot be read by user {os.getuid()}. Check their rights or set PUID and PGID.") from None
    except Exception as error:
        raise AudioError(f"An audio file is damaged, protected or of an unknown kind ({type(error).__name__}).", 6 * 3600) from None
    resampler = None
    gc.collect()                                                 # the resampler refers to itself, and with it memory and threads would stay
    audio = np.concatenate(parts)[:want] if parts else np.zeros(0, dtype=np.int16)
    return audio.astype(np.float32) / 32768


# ---------------------------------------------------------------- the machine

def celsius():
    """Temperature of the processor, None if the machine does not tell."""
    best = None
    try:
        for zone in sorted(Path("/sys/class/thermal").glob("thermal_zone*")):
            if (zone / "type").read_text().strip() in ("x86_pkg_temp", "cpu-thermal", "cpu_thermal", "soc_thermal", "k10temp"):
                t = int((zone / "temp").read_text()) / 1000
                best = t if best is None else max(best, t)
    except (OSError, ValueError):
        pass
    return best


def shortage(resume=False):
    """Why to pause, or None. The limits to go on are lower, so that it does not switch all the time."""
    t = celsius()
    if t is not None and t >= (HOT - 8 if resume else HOT):
        return "The processor is hot"
    try:
        if float(Path("/proc/loadavg").read_text().split()[0]) >= (MAX_LOAD * 2 / 3 if resume else MAX_LOAD):
            return "The machine is busy with other work"
        with open("/proc/meminfo") as f:
            free = next(int(x.split()[1]) // 1024 for x in f if x.startswith("MemAvailable"))
        if free < (MIN_FREE + 200 if resume else MIN_FREE):
            return "The machine is short of memory"
    except (OSError, ValueError, StopIteration):
        pass
    return None


# ---------------------------------------------------------------- transcript files

def transcript(job):
    return DATA / "transcripts" / f"{job['id']}.jsonl"


def finished_until(job):
    """(second up to which the transcript reaches, its language). Cuts off a broken last line. If the audio files have changed
    or the admin wants a new transcript, the old one is kept as .old and it starts again. The language is None at the start."""
    path = transcript(job)
    try:
        with open(path, "rb+") as f:
            raw = f.read()
            good = raw.rfind(b"\n") + 1
            if good != len(raw):
                f.truncate(good)
        lines = raw[:good].split(b"\n")[:-1]
        have = json.loads(lines[0])
        if have.get("tracks") == job["tracks"] and have.get("generation", 0) == job["generation"]:
            return (float(json.loads(lines[-1])["e"]) if len(lines) > 1 else 0.0), have["language"]
    except FileNotFoundError:
        return 0.0, None
    except (ValueError, KeyError, IndexError, TypeError):
        pass
    os.replace(path, path.with_suffix(".old"))
    return 0.0, None


def write_line(job, value, first=False):
    path = transcript(job)
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w" if first else "a", encoding="utf-8") as f:
        f.write(json.dumps(value, ensure_ascii=False) + "\n")


# ---------------------------------------------------------------- work

class Worker:
    def __init__(self):
        self.state, self.message, self.job, self.errors, self.retry = "starting", "", None, {}, {}
        self.model, self.used, self.speed = None, 0.0, []
        self.places = {}                                 # id -> (what the job looked like, second, language)

    # -- model

    def model_folder(self):
        return DATA / "models" / MODEL.replace("/", "_")

    def fetch_model(self):
        """Downloads the model at the first start. True if it is there."""
        folder = self.model_folder()
        if (folder / "complete").is_file():
            return True
        if MODEL in MODELS:
            name, revision, size = MODELS[MODEL]
        elif re.fullmatch(r"[\w.-]+/[\w.-]+", MODEL):
            name, revision, size = MODEL, None, 0
        else:
            self.state, self.message = "failed", f"The model {MODEL} is unknown. Possible are {', '.join(MODELS)}."
            say(self.message)
            return False
        self.state, self.message = "downloading", f"The speech model {MODEL} is being downloaded"
        say(f"The speech model {MODEL} is downloaded once from Hugging Face into the data folder" + (f", about {size} MB" if size else ""))
        try:
            from huggingface_hub import snapshot_download
            snapshot_download(name, revision=revision, local_dir=str(folder), allow_patterns=FILES)
            if not (folder / "model.bin").is_file():
                raise OSError("model.bin is missing")
            (folder / "complete").write_text(f"{name} {revision or ''}\n")
        except Exception as error:
            self.state, self.message = "failed", f"The speech model could not be downloaded ({type(error).__name__}). It is tried again in five minutes."
            say(self.message)
            return False
        self.state, self.message = "idle", ""
        say("The speech model is complete, from now on nothing is downloaded any more")
        return True

    def whisper(self):
        if self.model is None:
            from faster_whisper import WhisperModel
            started = time.time()
            self.model = WhisperModel(str(self.model_folder()), device="cpu", compute_type="int8", cpu_threads=THREADS, num_workers=1,
                                      local_files_only=True)
            say(f"Model {MODEL} loaded in {time.time() - started:.1f} s")
        self.used = time.monotonic()
        return self.model

    def language(self, job):
        """Listens to three places of the book, because the beginning is often music or an announcement in another language."""
        if MODEL.endswith(".en"):
            return "en"
        votes = {}
        for part in (0.12, 0.4, 0.7):
            path, start, duration = self.track(job, job["duration"] * part)
            audio = load(path, min(job["duration"] * part - start, max(0, duration - PIECE)), PIECE)
            if len(audio) >= RATE:
                for code, share in self.whisper().detect_language(audio)[2]:
                    votes[code] = votes.get(code, 0) + share
        return max(votes, key=votes.get) if votes else "en"

    def words(self, audio, language, offset):
        """[[word, start, end]]. One pass without retries, a wrong word does not disturb the comparison with the text."""
        segments, _ = self.whisper().transcribe(audio, language=language, beam_size=1, temperature=0.0, word_timestamps=True,
                                                condition_on_previous_text=False)
        return [[w.word.strip(), round(offset + float(w.start), 2), round(offset + float(w.end), 2)]
                for s in segments for w in s.words or () if w.word.strip()]

    # -- jobs

    def wanted(self):
        """(paused, jobs) as the server wants it. Anything that looks wrong is left out."""
        try:
            value = json.loads((DATA / "transcriber" / "jobs.json").read_text("utf-8"))
            jobs = [j for j in value["jobs"] if ID.fullmatch(j["id"]) and j["tracks"] and j["duration"] > 0]
            return bool(value.get("paused")), jobs
        except (OSError, ValueError, KeyError, TypeError):
            return False, []

    @staticmethod
    def track(job, at):
        return next(t for t in reversed(job["tracks"]) if t[1] <= at + 0.01 or t is job["tracks"][0])

    def place(self, job):
        look = json.dumps([job["tracks"], job["generation"], job["duration"]])
        if self.places.get(job["id"], ("",))[0] != look:
            self.places[job["id"]] = (look, *finished_until(job))
            self.errors.pop(job["id"], None)
            self.retry.pop(job["id"], None)
        return self.places[job["id"]]

    def next_job(self, jobs):
        for job in jobs:
            _, second, _ = self.place(job)
            if second < job["duration"] - 0.5 and self.retry.get(job["id"], 0) <= time.monotonic():
                return job
        return None

    def chunk(self, job):
        """Transcribes the next stretch of a book."""
        look, at, language = self.place(job)
        if language is None:
            language = self.language(job)
            write_line(job, {"format": 1, "id": job["id"], "language": language, "model": MODEL, "duration": job["duration"],
                             "generation": job["generation"], "tracks": job["tracks"]}, first=True)
            say(f"The language of {job['title']} is {language}")
        path, start, length = self.track(job, at)
        inside = max(0.0, at - start)
        left = length - inside
        if left < 1:                                     # the rest of this file, go on with the next one
            end = min([t[1] for t in job["tracks"] if t[1] > at + 0.01] or [job["duration"]])
            write_line(job, {"s": at, "e": end, "w": []})
        else:
            size = min(CHUNK, left)
            if 0 < left - size < 5:
                size = CHUNK - 10                        # no tiny rest at the end of a file
            started, audio, found = time.time(), load(path, inside, size), []
            if len(audio) < RATE and left > 180:
                raise AudioError("An audio file is shorter than Audiobookshelf says.", 6 * 3600)
            for n in range(0, len(audio), PIECE * RATE):
                piece = audio[n:n + PIECE * RATE]
                if len(piece) < RATE // 2:
                    break
                self.breathe()
                found += self.words(piece, language, at + n / RATE)
            end = round(at + size, 2)
            if job["duration"] - end < 1:
                end = job["duration"]
            write_line(job, {"s": round(at, 2), "e": end, "w": found})
            self.speed = [*self.speed[-39:], (size, time.time() - started)]
        self.places[job["id"]] = (look, end, language)
        return end

    def breathe(self):
        """Pauses while the machine is hot, busy or short of memory, at most half an hour at a time."""
        reason, started = shortage(), time.time()
        if reason:
            self.state, self.message = "resting", reason
            while shortage(True) and time.time() - started < 1800:
                time.sleep(3)
            self.state, self.message = "working", ""

    def step(self):
        """One stretch of one book. Returns the number of seconds to wait before the next step."""
        paused, jobs = self.wanted()
        job = None if paused else self.next_job(jobs)
        if job is None:
            self.job, self.state, self.message = None, "paused" if paused else "idle", ""
            if self.model is not None and time.monotonic() - self.used > IDLE:
                self.model = None
                gc.collect()
                say("Nothing to do, the model is unloaded")
            return 5
        _, at, _ = self.place(job)
        if not self.job or self.job["id"] != job["id"]:
            say(f"Transcribing {job['title']}, {at / 3600:.2f} of {job['duration'] / 3600:.2f} hours are done")
        self.job, self.state, self.message = {"id": job["id"], "title": job["title"], "done": at, "duration": job["duration"]}, "working", ""
        try:
            at = self.chunk(job)
            self.job = {**self.job, "done": at}
            self.errors.pop(job["id"], None)
            if at >= job["duration"] - 0.5:
                say(f"{job['title']} is transcribed")
            return 0
        except AudioError as error:
            self.errors[job["id"]], self.retry[job["id"]] = str(error), time.monotonic() + error.again
            say(f"{job['title']} cannot be transcribed. {error}")
        except Exception as error:
            self.errors[job["id"]], self.retry[job["id"]] = f"The transcription failed ({type(error).__name__}).", time.monotonic() + 3600
            say(f"{job['title']} cannot be transcribed, {type(error).__name__}")
        return 2

    def status(self):
        audio, spent = sum(a for a, _ in self.speed), sum(b for _, b in self.speed)
        speed = round(audio / spent, 2) if spent else None
        job = dict(self.job) if self.job else None
        if job and speed:
            job["secondsLeft"] = round((job["duration"] - job["done"]) / speed)
        return {"time": time.time(), "state": self.state, "message": self.message, "model": MODEL, "speed": speed, "job": job,
                "errors": dict(self.errors)}

    def write_status(self):
        path = DATA / "transcriber" / "status.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        fresh = path.with_suffix(".new")
        fresh.write_text(json.dumps(self.status(), ensure_ascii=False), "utf-8")
        os.replace(fresh, path)

    def run(self):
        while not self.fetch_model():
            time.sleep(300)
        while True:
            time.sleep(self.step())


def healthy():
    """The status is written by the main thread as long as the worker lives."""
    try:
        return time.time() - (DATA / "transcriber" / "status.json").stat().st_mtime < 90
    except OSError:
        return False


def main():
    if sys.argv[1:] == ["health"]:
        return 0 if healthy() else 1
    signal.signal(signal.SIGTERM, lambda *_: os._exit(0))        # a line that is cut off is repaired at the next start
    worker = Worker()
    try:
        worker.write_status()
    except OSError:
        sys.exit(f"The data folder cannot be written by user {os.getuid()} and group {os.getgid()}. Change its owner or set PUID and PGID.")
    say(f"Transcriber with model {MODEL} and {THREADS} threads. It rests at {HOT:.0f} degrees, load {MAX_LOAD:g} or less than {MIN_FREE} MB of free memory")
    thread = threading.Thread(target=worker.run, daemon=True)
    thread.start()
    while thread.is_alive():
        time.sleep(5)
        try:
            worker.write_status()
        except OSError as error:
            say(f"The status cannot be written, {type(error).__name__}")
    say("The worker has stopped, the container starts again")
    return 1


if __name__ == "__main__":
    sys.exit(main())
