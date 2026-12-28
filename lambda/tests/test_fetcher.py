import gc
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

import fetcher
from errors import ImageError
from settings import Settings


def code(call, *args, **kwargs):
    with pytest.raises(ImageError) as e:
        call(*args, **kwargs)
    return e.value.code


# ---- URL parsing ----

@pytest.mark.parametrize("url,expected", [
    (None, "INVALID_URL"), ("", "INVALID_URL"), (123, "INVALID_URL"),
    ("https://a.com/" + "x" * 5000, "INVALID_URL"),
    ("https://a.com/\r\nHost: evil", "INVALID_URL"),
    ("https://a.com\\@b.com/", "INVALID_URL"),
    ("https://user:pw@a.com/", "INVALID_URL"),
    ("https://a.com@169.254.169.254/", "INVALID_URL"),
    ("https:///x.png", "INVALID_URL"),
    ("https://a b.com/", "INVALID_URL"),
    ("https://a.com:99999/", "INVALID_URL"),
    ("https://a.com/\ud800", "INVALID_URL"),
    ("file:///etc/passwd", "UNSUPPORTED_SCHEME"),
    ("s3://bucket/key", "UNSUPPORTED_SCHEME"),
    ("gopher://a.com/", "UNSUPPORTED_SCHEME"),
    ("https://a.com:22/", "ADDRESS_BLOCKED"),
    ("http://a.com:9001/", "ADDRESS_BLOCKED"),
])
def test_rejected_urls(url, expected):
    assert code(fetcher.parse_url, url, Settings()) == expected


@pytest.mark.parametrize("url,host,port,path", [
    ("HTTPS://Example.COM./a.png", "example.com", 443, "/a.png"),
    ("http://example.com", "example.com", 80, "/"),
    ("https://example.com/图 片.png?签=1&x=%2F#frag", "example.com", 443,
     "/%E5%9B%BE%20%E7%89%87.png?%E7%AD%BE=1&x=%2F"),
    ("https://bücher.de/", "xn--bcher-kva.de", 443, "/"),
    ("https://[2606:4700::1111]/x", "2606:4700::1111", 443, "/x"),
])
def test_url_normalisation(url, host, port, path):
    t = fetcher.parse_url(url, Settings())
    assert (t.host, t.port, t.path) == (host, port, path)


# ---- Address checks ----

@pytest.mark.parametrize("ip", [
    "127.0.0.1", "127.8.8.8", "0.0.0.0", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1",
    "169.254.169.254", "169.254.170.2", "100.64.0.1", "100.100.100.200", "198.18.0.1", "224.0.0.1",
    "255.255.255.255", "::", "::1", "::ffff:127.0.0.1", "::ffff:169.254.169.254", "fe80::1",
    "fd00:ec2::254", "fc00::1", "ff02::1", "64:ff9b::a9fe:a9fe", "2002:7f00:1::", "2001:0:1::",
    "2001:db8::1",
])
def test_non_public_addresses(ip):
    assert not fetcher.is_public_address(ip)


@pytest.mark.parametrize("ip", ["1.1.1.1", "8.8.8.8", "172.32.0.1", "2606:4700:4700::1111"])
def test_public_addresses(ip):
    assert fetcher.is_public_address(ip)


@pytest.mark.parametrize("host", ["127.0.0.1", "2130706433", "0x7f000001", "0177.0.0.1", "127.1",
                                  "localhost", "[::1]", "[::ffff:7f00:1]", "１２７.０.０.１"])
def test_loopback_spellings_are_blocked(host):
    assert code(fetcher.fetch, f"http://{host}/", Settings()) in ("ADDRESS_BLOCKED", "DNS_FAILED")


def addrinfo(*ips):
    return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (ip, 443)) for ip in ips]


def test_one_private_address_rejects_the_host(monkeypatch):
    monkeypatch.setattr(socket, "getaddrinfo", lambda *a, **k: addrinfo("1.1.1.1", "10.0.0.1"))
    assert code(fetcher.fetch, "https://mixed.test/", Settings()) == "ADDRESS_BLOCKED"


def test_dns_rebinding_cannot_change_the_connected_address(monkeypatch):
    answers = [addrinfo("1.1.1.1"), addrinfo("127.0.0.1")]
    lookups, connected = [], []
    monkeypatch.setattr(socket, "getaddrinfo", lambda *a, **k: (lookups.append(a), answers.pop(0))[1])

    def connect(address, timeout):
        connected.append(address)
        raise OSError

    monkeypatch.setattr(socket, "create_connection", connect)
    assert code(fetcher.fetch, "https://rebind.test/", Settings()) == "FETCH_FAILED"
    assert connected == [("1.1.1.1", 443)] and len(lookups) == 1


def test_dns_lookup_counts_towards_the_deadline(monkeypatch):
    monkeypatch.setattr(socket, "getaddrinfo", lambda *a, **k: time.sleep(5))
    started = time.monotonic()
    assert code(fetcher.fetch, "https://slow-dns.test/", Settings(fetch_timeout_seconds=1)) == "TIMEOUT"
    assert time.monotonic() - started < 2


# ---- Allowlist ----

@pytest.mark.parametrize("host,patterns,expected", [
    ("example.com", ["example.com"], True),
    ("a.example.com", ["example.com"], False),
    ("a.b.example.com", ["*.example.com"], True),
    ("example.com", ["*.example.com"], False),
    ("evilexample.com", ["*.example.com", "example.com"], False),
    ("example.com.evil.com", ["*.example.com", "example.com"], False),
    ("xn--bcher-kva.de", ["bücher.de"], True),
    ("a.com", ["*.", "*", ""], False),
])
def test_domain_allowed(host, patterns, expected):
    assert fetcher.domain_allowed(host, patterns) is expected


def test_request_allowlist_only_narrows_the_function_allowlist():
    s = Settings(allowed_domains=("a.com",))
    assert code(fetcher.fetch, "https://b.com/", s, ["b.com"]) == "DOMAIN_NOT_ALLOWED"
    assert code(fetcher.fetch, "https://a.com/", s, ["b.com"]) == "DOMAIN_NOT_ALLOWED"


# ---- Transfer limits, against a loopback origin ----

class Origin(BaseHTTPRequestHandler):
    def do_GET(self):
        path, _, arg = self.path.partition("?")
        if path == "/redirect":
            self.send_response(302)
            self.send_header("Location", arg)
            self.end_headers()
        elif path == "/ok":
            self.reply(b"hello")
        elif path == "/404":
            self.send_error(404)
        elif path == "/gzip":
            self.send_response(200)
            self.send_header("Content-Encoding", "gzip")
            self.end_headers()
        elif path == "/declared-large":
            self.send_response(200)
            self.send_header("Content-Length", "999999999")
            self.end_headers()
        elif path == "/undeclared-large":
            self.send_response(200)
            self.end_headers()
            self.drip(b"x" * 65536, 0)
        elif path == "/truncated":
            self.send_response(200)
            self.send_header("Content-Length", "100")
            self.end_headers()
            self.wfile.write(b"short")
        elif path == "/slow-body":
            self.send_response(200)
            self.end_headers()
            self.drip(b"x", 0.05)
        elif path == "/slow-header":
            self.wfile.write(b"HTTP/1.1 200 OK\r\nX-A: ")
            self.drip(b"x", 0.05)

    def reply(self, body):
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def drip(self, data, pause):
        try:
            for _ in range(2000):
                self.wfile.write(data)
                self.wfile.flush()
                time.sleep(pause)
        except OSError:
            pass

    def log_message(self, *args):
        pass


@pytest.fixture
def origin(monkeypatch):
    server = ThreadingHTTPServer(("127.0.0.1", 0), Origin)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setattr(fetcher, "is_public_address", lambda a: a == "127.0.0.1")
    yield server.server_port
    server.shutdown()


def settings(port, **kw):
    return Settings(allowed_ports=(port, 80), fetch_timeout_seconds=1, max_download_bytes=1_000_000, **kw)


def test_download(origin):
    assert fetcher.fetch(f"http://127.0.0.1:{origin}/ok", settings(origin)) == b"hello"


@pytest.mark.parametrize("path,expected", [
    ("404", "HTTP_STATUS"), ("gzip", "FETCH_FAILED"), ("truncated", "FETCH_FAILED"),
    ("declared-large", "TOO_LARGE"), ("undeclared-large", "TOO_LARGE"),
    ("slow-body", "TIMEOUT"), ("slow-header", "TIMEOUT"),
])
def test_bad_origins(origin, path, expected):
    started = time.monotonic()
    assert code(fetcher.fetch, f"http://127.0.0.1:{origin}/{path}", settings(origin)) == expected
    assert time.monotonic() - started < 2


def test_rejected_bodies_are_freed_at_once(origin):
    gc.collect()
    gc.disable()
    try:
        with pytest.raises(ImageError):
            fetcher.fetch(f"http://127.0.0.1:{origin}/undeclared-large", settings(origin))
        # The cancelled timer thread refers to the connection until it has exited, a few milliseconds
        # later. A reference cycle would stay for good, because the collector is off.
        give_up = time.monotonic() + 5
        while leaked := [o for o in gc.get_objects() if isinstance(o, fetcher._PinnedConnection)]:
            assert time.monotonic() < give_up, leaked
            del leaked
            time.sleep(0.01)
    finally:
        gc.enable()


def test_redirects(origin):
    base = f"http://127.0.0.1:{origin}"
    assert code(fetcher.fetch, f"{base}/redirect?/ok", settings(origin)) == "REDIRECT_BLOCKED"
    follow = settings(origin, max_redirects=1)
    assert fetcher.fetch(f"{base}/redirect?/ok", follow) == b"hello"
    assert code(fetcher.fetch, f"{base}/redirect?/redirect?/ok", follow) == "REDIRECT_BLOCKED"


@pytest.mark.parametrize("location,expected", [
    ("http://169.254.169.254/latest/meta-data/", "ADDRESS_BLOCKED"),
    ("file:///etc/passwd", "UNSUPPORTED_SCHEME"),
    ("http://[x/", "INVALID_URL"),
])
def test_every_redirect_hop_is_checked(origin, location, expected):
    url = f"http://127.0.0.1:{origin}/redirect?{location}"
    assert code(fetcher.fetch, url, settings(origin, max_redirects=3)) == expected


def test_redirect_cannot_leave_the_allowlist(origin):
    url = f"http://127.0.0.1:{origin}/redirect?http://other.test/"
    assert code(fetcher.fetch, url, settings(origin, max_redirects=3), ["127.0.0.1"]) == "DOMAIN_NOT_ALLOWED"
