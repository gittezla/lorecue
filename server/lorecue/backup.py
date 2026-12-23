"""Keeps bookmarks, reading positions and chats of each user, one version a day for 14 days."""
import gzip
import hashlib
import json
import re
import time

from .store import say, write_gz

DAYS = 14


class Backup:
    def __init__(self, data):
        self.root = data / "backups"

    def _folder(self, user):
        name = user if re.fullmatch(r"[0-9A-Za-z_-]{1,64}", user) else hashlib.sha256(user.encode()).hexdigest()
        return self.root / name

    def _files(self, user):
        return sorted(self._folder(user).glob("20??-??-??.json.gz"), reverse=True)

    def save(self, user, value):
        write_gz(self._folder(user) / f"{time.strftime('%Y-%m-%d')}.json.gz", json.dumps(value, ensure_ascii=False).encode())
        for old in self._files(user)[DAYS:]:
            old.unlink(missing_ok=True)

    def latest(self, user):
        """The newest version that can be read, None if there is none."""
        for path in self._files(user):
            try:
                return json.loads(gzip.decompress(path.read_bytes()))
            except (OSError, EOFError, ValueError):
                say(f"The backup {path.name} is damaged, the one before it is used")
        return None
