"""Settings, API keys and other small files in the data folder. Every write is atomic."""
import base64
import copy
import gzip
import json
import os
import threading
import time
from pathlib import Path

KEY_NAMES = ("audiobookshelf_api_key", "anthropic_api_key", "openai_api_key", "openrouter_api_key", "custom_api_key",
             "import_token", "command_token")

DEFAULTS = {
    "transcribeAll": False,
    "transcriptionPaused": False,
    "transcribe": {},          # item id -> {"on": bool, "since": time, "generation": int}
    "pairs": {},               # audiobook item id -> e-book item id, "" means never pair
    "provider": "",            # anthropic, openai, openrouter or custom
    "models": {},              # provider -> {"read": model, "ask": model}
    "customUrl": "",
    "effort": "",              # empty means the default of the model
    "contextTokens": 100_000,
    "language": "",            # empty means the language of the book
    "askEnabled": True,
    "askDailyUsd": 1.0,
    "askDailyTokens": 2_000_000,
}


def say(*parts):
    """One log line. Callers never pass tokens, keys, book text, questions or answers."""
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *parts, flush=True)


def now_iso():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def random_token(size=32):
    return base64.urlsafe_b64encode(os.urandom(size)).decode().rstrip("=")


def write_bytes(path, data, mode=0o600):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    fresh = path.with_name(f"{path.name}.{os.getpid()}.{threading.get_ident()}.new")
    fd = os.open(fresh, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.chmod(fresh, mode)
    os.replace(fresh, path)


def dump(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def write_json(path, value):
    write_bytes(path, dump(value))


def read_json(path, default=None):
    """The content of a file, default if it does not exist. A damaged file is kept aside and reported."""
    path = Path(path)
    try:
        return json.loads(path.read_text("utf-8"))
    except FileNotFoundError:
        return default
    except ValueError:
        aside = path.with_name(path.name + ".damaged")
        try:
            os.replace(path, aside)
        except OSError:
            pass
        say(f"{path.name} is damaged and was put aside as {aside.name}")
        return default


def write_gz(path, data):
    packed = gzip.compress(data, 6, mtime=0)
    write_bytes(path, packed)
    return len(packed)


class Settings:
    """settings.json holds the plain settings, keys.json the API keys, the import token and the token of the command line.

    A key file in key_folder wins over a value entered on the setup page. Values are never logged and leave this class
    only through key().
    """

    def __init__(self, data, key_folder="/keys"):
        self.path, self.key_path = Path(data) / "settings.json", Path(data) / "keys.json"
        self.key_folder = Path(key_folder)
        self.lock = threading.RLock()
        stored = read_json(self.path, {}) or {}
        self.values = {**copy.deepcopy(DEFAULTS), **{k: v for k, v in stored.items() if k in DEFAULTS}}
        self._keys = read_json(self.key_path, {}) or {}

    def get(self, name):
        with self.lock:
            return copy.deepcopy(self.values[name])

    def update(self, **changes):
        with self.lock:
            self.values.update(changes)
            write_json(self.path, self.values)

    def _from_file(self, name):
        try:
            return (self.key_folder / name).read_text("utf-8-sig").strip()
        except (OSError, UnicodeDecodeError):
            return ""

    def key(self, name):
        assert name in KEY_NAMES
        with self.lock:
            return self._from_file(name) or self._keys.get(name, "")

    def key_source(self, name):
        """file, page or an empty string if there is none."""
        if self._from_file(name):
            return "file"
        return "page" if self._keys.get(name) else ""

    def set_key(self, name, value):
        assert name in KEY_NAMES
        with self.lock:
            if value:
                self._keys[name] = value
            else:
                self._keys.pop(name, None)
            write_json(self.key_path, self._keys)

    def new_import_token(self):
        self.set_key("import_token", "lct_" + random_token())

    def ensure_tokens(self):
        if not self.key("import_token"):
            self.new_import_token()
        if not self.key("command_token"):
            self.set_key("command_token", random_token())
