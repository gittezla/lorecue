"""Who is calling. Tokens of Audiobookshelf, the import token and the sessions of the setup page."""
import hashlib
import hmac
import threading
import time

from .absapi import AbsDenied, AbsError, is_admin
from .store import random_token

GOOD_FOR, BAD_FOR = 600, 30             # seconds an answer of Audiobookshelf is remembered
SESSION = 12 * 3600


class Unavailable(Exception):
    """Audiobookshelf cannot be asked at the moment."""


class User:
    def __init__(self, user_id, admin, importer=False, token=""):
        self.id, self.admin, self.importer, self.token = user_id, admin, importer, token


def digest(token):
    return hashlib.sha256(token.encode("utf-8", "replace")).hexdigest()


class Auth:
    def __init__(self, client, settings, clock=time.time):
        self.abs, self.settings, self.clock = client, settings, clock
        self.lock = threading.Lock()
        self.users, self.visible, self.sessions, self.failures = {}, {}, {}, []

    # -- calls of the app and the plugin

    def user(self, token):
        """The User of a bearer token, None if nobody accepts it."""
        if not token or len(token) > 8000:
            return None
        own = self.settings.key("import_token")
        if own and hmac.compare_digest(own.encode(), token.encode("utf-8", "replace")):
            return User("", False, importer=True)
        name, now = digest(token), self.clock()
        with self.lock:
            self.users = {k: v for k, v in self.users.items() if v[0] > now}
            if name in self.users:
                return self.users[name][1]
        try:
            raw = self.abs.me(token)
            found = User(str(raw["id"]), is_admin(raw), token=token)
        except AbsDenied:
            found = None
        except AbsError as error:
            raise Unavailable(str(error)) from None
        with self.lock:
            if len(self.users) > 5000:
                self.users.clear()
            self.users[name] = (now + (GOOD_FOR if found else BAD_FOR), found)
        return found

    def may_see(self, user, needs):
        """Whether Audiobookshelf shows this user all of these items."""
        if user.importer:
            return True
        name, now = digest(user.token), self.clock()
        with self.lock:
            self.visible = {k: v for k, v in self.visible.items() if v[0] + GOOD_FOR > now}
            known = self.visible.get(name)
        # A book that was added a minute ago should not stay hidden for ten
        if known and (needs <= known[1] or now - known[0] < 60):
            return needs <= known[1]
        try:
            seen = self.abs.visible(user.token)
        except AbsDenied:
            with self.lock:
                self.users.pop(name, None)
            return False
        except AbsError as error:
            raise Unavailable(str(error)) from None
        with self.lock:
            self.visible[name] = (now, seen)
        return needs <= seen

    # -- the setup page

    def blocked(self, address):
        """Five wrong sign-ins from one address or thirty in all within ten minutes, then nobody gets in for a while."""
        now = self.clock()
        with self.lock:
            self.failures = [f for f in self.failures if f[0] > now - 600]
            return len(self.failures) >= 30 or sum(1 for f in self.failures if f[1] == address) >= 5

    def failed(self, address):
        with self.lock:
            self.failures.append((self.clock(), address))

    def open_session(self):
        session = random_token()
        with self.lock:
            now = self.clock()
            self.sessions = {k: v for k, v in self.sessions.items() if v > now}
            self.sessions[digest(session)] = now + SESSION
        return session

    def session(self, value):
        with self.lock:
            return bool(value) and self.sessions.get(digest(value), 0) > self.clock()

    def close_session(self, value):
        with self.lock:
            self.sessions.pop(digest(value or ""), None)
