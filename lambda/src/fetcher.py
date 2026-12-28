"""Downloads one URL chosen by an untrusted end user.

SSRF defence: the host is resolved once, every returned address must be public, and the socket is
opened to one of those exact addresses. Nothing resolves the name a second time, so a DNS answer
that changes between check and use (DNS rebinding) has no effect.
"""
import http.client
import ipaddress
import queue
import re
import socket
import ssl
import threading
import time
from dataclasses import dataclass
from urllib.parse import quote, urljoin, urlsplit

from errors import ImageError
from settings import Settings

_DEFAULT_PORTS = {"http": 80, "https": 443}
_HOSTNAME = re.compile(r"[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?(\.[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?)*")
_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f\\]")
_REDIRECTS = {301, 302, 303, 307, 308}
_CHUNK = 64 * 1024
_TLS = ssl.create_default_context()

_GLOBAL_V6 = ipaddress.ip_network("2000::/3")
# Ranges that can tunnel to an IPv4 address, or that is_global has treated differently over time.
_BLOCKED = [
    ipaddress.ip_network(n)
    for n in (
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
        "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
        "2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20",
    )
]


@dataclass(frozen=True)
class Target:
    scheme: str
    host: str
    port: int
    path: str

    @property
    def url(self) -> str:
        host = f"[{self.host}]" if ":" in self.host else self.host
        return f"{self.scheme}://{host}:{self.port}{self.path}"


def parse_url(raw, settings: Settings) -> Target:
    if not isinstance(raw, str) or not raw.strip():
        raise ImageError("INVALID_URL", "url is missing")
    raw = raw.strip()
    if len(raw) > settings.max_url_length:
        raise ImageError("INVALID_URL", f"url is longer than {settings.max_url_length} characters")
    if _FORBIDDEN.search(raw):
        raise ImageError("INVALID_URL", "url contains control characters or backslashes")
    try:
        parts = urlsplit(raw)
        port = parts.port
        host = (parts.hostname or "").rstrip(".")
    except ValueError:
        raise ImageError("INVALID_URL", "url cannot be parsed") from None

    scheme = parts.scheme.lower()
    if scheme not in _DEFAULT_PORTS:
        raise ImageError("UNSUPPORTED_SCHEME", "only http and https are supported")
    if parts.username is not None or parts.password is not None:
        raise ImageError("INVALID_URL", "credentials in the url are not allowed")
    port = _DEFAULT_PORTS[scheme] if port is None else port
    if port not in settings.allowed_ports:
        raise ImageError("ADDRESS_BLOCKED", f"port {port} is not allowed")

    # quote() keeps existing %XX escapes and encodes spaces and non-ASCII characters.
    try:
        path = quote(parts.path or "/", safe="%/:@!$&'()*+,;=~-._[]|")
        if parts.query:
            path += "?" + quote(parts.query, safe="%/?:@!$&'()*+,;=~-._[]|")
    except UnicodeError:  # lone surrogates
        raise ImageError("INVALID_URL", "url contains invalid characters") from None
    return Target(scheme, _normalize_host(host), port, path)


def _normalize_host(host: str) -> str:
    try:
        return str(ipaddress.ip_address(host))
    except ValueError:
        pass
    try:
        host = host.encode("idna").decode("ascii").lower()
    except UnicodeError:
        raise ImageError("INVALID_URL", "invalid host name") from None
    if len(host) > 253 or not _HOSTNAME.fullmatch(host):
        raise ImageError("INVALID_URL", "invalid host name")
    return host


def domain_allowed(host: str, patterns) -> bool:
    """`example.com` matches that host only; `*.example.com` matches its subdomains only."""
    for pattern in patterns:
        pattern = pattern.strip().lower().rstrip(".")
        wildcard = pattern.startswith("*.")
        try:
            name = (pattern[2:] if wildcard else pattern).encode("idna").decode("ascii")
        except UnicodeError:
            continue
        if name and (host.endswith("." + name) if wildcard else host == name):
            return True
    return False


def is_public_address(address: str) -> bool:
    ip = ipaddress.ip_address(address)
    if ip.version == 6:
        if ip.ipv4_mapped:
            return is_public_address(str(ip.ipv4_mapped))
        if ip not in _GLOBAL_V6:
            return False
    return ip.is_global and not ip.is_multicast and not any(
        ip in net for net in _BLOCKED if net.version == ip.version
    )


def _lookup(host: str, port: int, deadline: float) -> list:
    """getaddrinfo() has no timeout of its own, so it runs in a thread that can be left behind."""
    answer = queue.SimpleQueue()

    def run():
        try:
            answer.put(socket.getaddrinfo(host, port, type=socket.SOCK_STREAM))
        except (OSError, UnicodeError):
            answer.put([])

    threading.Thread(target=run, daemon=True).start()
    try:
        return answer.get(timeout=max(deadline - time.monotonic(), 0.001))
    except queue.Empty:
        raise ImageError("TIMEOUT", "host name was not resolved in time") from None


def resolve_public(host: str, port: int, deadline: float) -> list[str]:
    infos = _lookup(host, port, deadline)
    addresses = list(dict.fromkeys(info[4][0] for info in infos))
    if not addresses:
        raise ImageError("DNS_FAILED", "host name could not be resolved")
    # One internal address is enough to reject the host, even when others are public.
    if not all(is_public_address(a) for a in addresses):
        raise ImageError("ADDRESS_BLOCKED", "host resolves to a non-public address")
    return sorted(addresses, key=lambda a: ":" in a)  # Lambda has no IPv6 egress by default


class _PinnedConnection(http.client.HTTPConnection):
    """Connects to an already vetted address; the host name is used only for Host, SNI and TLS."""

    def __init__(self, target: Target, addresses: list[str], deadline: float):
        super().__init__(target.host, target.port)
        self.default_port = _DEFAULT_PORTS[target.scheme]
        self._target = target
        self._addresses = addresses
        self._deadline = deadline
        # http.client drops self.sock once a "Connection: close" response starts; abort() needs it.
        self._live_socket = None

    def connect(self):
        error = OSError("no address")
        for address in self._addresses[:3]:
            remaining = self._deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError
            try:
                self.sock = socket.create_connection((address, self.port), timeout=min(remaining, 5))
                self._live_socket = self.sock
                break
            except OSError as e:
                error = e
        else:
            raise error
        self.sock.settimeout(max(self._deadline - time.monotonic(), 0.001))
        if self._target.scheme == "https":
            self.sock = _TLS.wrap_socket(
                self.sock, server_hostname=self._target.host, do_handshake_on_connect=False
            )
            self._live_socket = self.sock
            self.sock.do_handshake()

    def abort(self):
        if self._live_socket is not None:
            try:
                socket.socket.shutdown(self._live_socket, socket.SHUT_RDWR)
            except OSError:
                pass


def fetch(url: str, settings: Settings, allowed_domains=()) -> bytes:
    """Returns the body. `allowed_domains` can only narrow what the function itself allows."""
    deadline = time.monotonic() + settings.fetch_timeout_seconds
    target = parse_url(url, settings)
    for hop in range(settings.max_redirects + 1):
        for allowlist in (settings.allowed_domains, allowed_domains):
            if allowlist and not domain_allowed(target.host, allowlist):
                raise ImageError("DOMAIN_NOT_ALLOWED", "domain is not in the allowlist")
        addresses = resolve_public(target.host, target.port, deadline)
        body, location = _get(target, addresses, deadline, settings.max_download_bytes)
        if location is None:
            return body
        if hop == settings.max_redirects:
            break
        try:
            location = urljoin(target.url, location)
        except ValueError:
            raise ImageError("INVALID_URL", "redirect target cannot be parsed") from None
        redirected = parse_url(location, settings)
        if target.scheme == "https" and redirected.scheme == "http":
            raise ImageError("REDIRECT_BLOCKED", "redirect from https to http")
        target = redirected
    raise ImageError("REDIRECT_BLOCKED", "origin answered with a redirect")


def _get(target: Target, addresses, deadline: float, max_bytes: int):
    """Returns (body, None) or (None, redirect location)."""
    conn = _PinnedConnection(target, addresses, deadline)
    # Socket timeouts restart on every byte, so a slow-drip origin needs an absolute cut-off.
    timer = threading.Timer(max(deadline - time.monotonic(), 0), conn.abort)
    timer.daemon = True
    timer.start()
    try:
        conn.request("GET", target.path, headers={
            "User-Agent": "images-reader/1.0",
            "Accept": "image/*",
            "Accept-Encoding": "identity",
            "Connection": "close",
        })
        response = conn.getresponse()
        if response.status in _REDIRECTS:
            return None, response.getheader("Location") or ""
        if response.status != 200:
            raise ImageError("HTTP_STATUS", f"origin returned {response.status}")
        if (response.getheader("Content-Encoding") or "identity").strip().lower() != "identity":
            raise ImageError("FETCH_FAILED", "origin sent a compressed response")
        # Raised in place: an exception kept in a local variable would keep the body alive.
        if response.length is not None and response.length > max_bytes:
            raise ImageError("TOO_LARGE", f"image is larger than {max_bytes} bytes")
        body = bytearray()
        while chunk := response.read(_CHUNK):
            body += chunk
            if len(body) > max_bytes:
                raise ImageError("TOO_LARGE", f"image is larger than {max_bytes} bytes")
        if time.monotonic() >= deadline:
            raise TimeoutError
        if response.length:  # closed before Content-Length bytes arrived
            raise ImageError("FETCH_FAILED", "origin closed the connection early")
        return bytes(body), None
    except ImageError:
        raise
    except (OSError, http.client.HTTPException, ValueError) as e:
        if isinstance(e, TimeoutError) or time.monotonic() >= deadline:
            raise ImageError("TIMEOUT", "origin did not respond in time") from None
        if isinstance(e, ssl.SSLError):
            raise ImageError("FETCH_FAILED", "TLS handshake or certificate check failed") from None
        raise ImageError("FETCH_FAILED", "connection to origin failed") from None
    finally:
        timer.cancel()
        conn.close()
