"""Small HTTP client on top of http.client.

It never follows redirects, so a token or an API key cannot travel to another address, and it can be cancelled from
another thread, which urllib does not offer.
"""
import http.client
import json
import socket
import ssl
import threading
import urllib.parse


class NetError(Exception):
    """The other side could not be reached or the connection broke."""


class Cancelled(Exception):
    """Somebody called cancel() while the request was running."""

    usage, unclear = None, False


class Response:
    def __init__(self, status, headers, body=b""):
        self.status, self.headers, self.body = status, headers, body

    def json(self):
        try:
            return json.loads(self.body)
        except ValueError:
            return None


class Request:
    """One request. Use it once, read() for the whole answer or lines() for a stream."""

    def __init__(self, method, url, headers=None, body=None, timeout=30):
        try:
            parts = urllib.parse.urlsplit(url)
            port = parts.port
        except ValueError:
            raise NetError("the address is not valid") from None
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise NetError("the address is not valid")
        self.method = method
        self.path = (parts.path or "/") + ("?" + parts.query if parts.query else "")
        self.headers = {"User-Agent": "lorecue", "Accept-Encoding": "identity", **(headers or {})}
        if isinstance(body, (dict, list)):
            body = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.headers.setdefault("Content-Type", "application/json")
        self.body = body
        if parts.scheme == "https":
            self.conn = http.client.HTTPSConnection(parts.hostname, port, timeout=timeout, context=ssl.create_default_context())
        else:
            self.conn = http.client.HTTPConnection(parts.hostname, port, timeout=timeout)
        self._sock = None
        self._cancelled = False
        self.sent = False                    # the other side may have got the request
        self._lock = threading.Lock()

    def cancel(self):
        with self._lock:
            self._cancelled = True
            sock = self._sock
        if sock:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def _open(self):
        self.conn.connect()
        with self._lock:
            self._sock = self.conn.sock
            if self._cancelled:
                raise Cancelled()
        self.sent = True
        self.conn.request(self.method, self.path, body=self.body, headers=self.headers)
        return self.conn.getresponse()

    def _translate(self, error):
        if self._cancelled:
            return Cancelled()
        if isinstance(error, TimeoutError):
            return NetError("no answer in time")
        if isinstance(error, ssl.SSLCertVerificationError):
            return NetError("the certificate is not trusted")
        if isinstance(error, socket.gaierror):
            return NetError("the host name is unknown")
        if isinstance(error, ConnectionRefusedError):
            return NetError("connection refused")
        return NetError(type(error).__name__)

    def read(self, limit=200_000_000):
        """The whole answer. Answers longer than limit are refused."""
        try:
            r = self._open()
            body = r.read(limit + 1)
            if len(body) > limit:
                raise NetError("the answer is too large")
            return Response(r.status, r.headers, body)
        except (OSError, http.client.HTTPException, ValueError) as error:
            raise self._translate(error) from None
        finally:
            self.conn.close()

    def lines(self):
        """Yields the Response first (with body set if the status is not 200), then the lines of the stream."""
        try:
            r = self._open()
            if r.status != 200:
                yield Response(r.status, r.headers, r.read(200_000))
                return
            yield Response(r.status, r.headers)
            while True:
                line = r.readline(20_000_000)
                if not line:
                    if self._cancelled:
                        raise Cancelled()
                    return
                yield line.decode("utf-8", "replace").rstrip("\r\n")
        except (OSError, http.client.HTTPException, ValueError) as error:
            raise self._translate(error) from None
        finally:
            self.conn.close()


def get(url, headers=None, timeout=30):
    return Request("GET", url, headers, None, timeout).read()


def send(method, url, body, headers=None, timeout=30):
    return Request(method, url, headers, body, timeout).read()
