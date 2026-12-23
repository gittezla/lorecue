"""The few Audiobookshelf calls this service needs. It only reads."""
import urllib.parse

from . import net

ADMINS = ("root", "admin")


class AbsError(Exception):
    """Audiobookshelf cannot be reached or answers something unexpected. The message is meant for people."""


class AbsDenied(AbsError):
    """Audiobookshelf refuses the token or the password."""


class Abs:
    def __init__(self, url, timeout=30):
        self.url, self.timeout = (url or "").rstrip("/"), timeout

    def _call(self, method, path, token="", body=None, headers=None, timeout=None):
        if not self.url:
            raise AbsError("The address of Audiobookshelf is not set. It belongs into AUDIOBOOKSHELF_URL.")
        headers = {"Accept": "application/json", **(headers or {})}
        if token:
            headers["Authorization"] = "Bearer " + token
        try:
            r = net.Request(method, self.url + path, headers, body, timeout or self.timeout).read()
        except net.NetError as error:
            raise AbsError(f"Audiobookshelf cannot be reached, {error}.") from None
        except UnicodeEncodeError:
            raise AbsDenied("Audiobookshelf does not accept this key.") from None
        if r.status in (401, 403):
            raise AbsDenied(f"Audiobookshelf does not accept this {'key' if token else 'sign-in'}.")
        if 300 <= r.status < 400:
            raise AbsError("Audiobookshelf answers with a redirect. Set AUDIOBOOKSHELF_URL to the final address.")
        if r.status != 200:
            raise AbsError(f"Audiobookshelf answered with status {r.status}.")
        return r

    def _json(self, *args, **more):
        value = self._call(*args, **more).json()
        if not isinstance(value, dict):
            raise AbsError("The answer does not look like Audiobookshelf. Is the address right?")
        return value

    def ping(self):
        if self._json("GET", "/ping", timeout=10).get("success") is not True:
            raise AbsError("The answer does not look like Audiobookshelf. Is the address right?")

    def me(self, token):
        """The user this token belongs to."""
        user = self._json("GET", "/api/me", token, timeout=15)
        if not user.get("id"):
            raise AbsError("The answer does not look like Audiobookshelf. Is the address right?")
        if user.get("isActive") is False:
            raise AbsDenied("This Audiobookshelf account is switched off.")
        return user

    def login(self, name, password):
        user = self._json("POST", "/login", body={"username": name, "password": password}, timeout=15).get("user")
        if not isinstance(user, dict) or not user.get("id") or user.get("isActive") is False:
            raise AbsDenied("Audiobookshelf does not accept this sign-in.")
        return user

    def libraries(self, token):
        rows = self._json("GET", "/api/libraries", token).get("libraries") or []
        return [x for x in rows if x.get("mediaType") == "book"]

    def items(self, token, library):
        path = f"/api/libraries/{urllib.parse.quote(library, safe='')}/items?limit=0&minified=1"
        return self._json("GET", path, token, timeout=180).get("results") or []

    def item(self, token, item):
        return self._json("GET", f"/api/items/{urllib.parse.quote(item, safe='')}?expanded=1", token)

    def visible(self, token):
        """The ids of all book items this user may see."""
        return {i["id"] for library in self.libraries(token) for i in self.items(token, library["id"]) if i.get("id")}


def is_admin(user):
    return user.get("type") in ADMINS
