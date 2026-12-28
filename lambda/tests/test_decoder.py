import struct
import time
import zlib

import pytest

import decoder
import imaging
from errors import ImageError
from settings import Settings
from test_imaging import dump, picture

S = Settings()


def code(data, settings=S):
    with pytest.raises(ImageError) as e:
        decoder.normalize(data, settings)
    return e.value.code


def test_same_result_as_in_process():
    data = dump(picture(), "WEBP")
    assert decoder.normalize(data, S) == imaging.normalize(data, S)


def test_errors_keep_their_code():
    assert code(b"<html>") == "UNSUPPORTED_FORMAT"
    assert code(dump(picture(), "PNG"), Settings(max_pixels=100)) == "TOO_MANY_PIXELS"


def slow_progressive_jpeg(size=7000, scans=20_000):
    """Under 2 MB, but every scan makes the decoder walk the whole image again."""
    def bits(s):
        s += "1" * (-len(s) % 8)
        return int(s, 2).to_bytes(len(s) // 8, "big").replace(b"\xff", b"\xff\x00")
    blocks = ((size + 7) // 8) ** 2
    one_code = bytes([1] + [0] * 15)
    runs, left = "", blocks
    while left > 0:
        run = max(min(left, 32767), 16384)
        runs += "0" + format(run - 16384, "014b")
        left -= run
    scan = b"\xff\xda" + struct.pack(">HBBBBBB", 8, 1, 1, 0, 1, 63, 0) + bits(runs)
    return (b"\xff\xd8\xff\xdb" + struct.pack(">HB", 67, 0) + b"\x01" * 64
            + b"\xff\xc2" + struct.pack(">HBHHB", 11, 8, size, size, 1) + b"\x01\x11\x00"
            + b"\xff\xc4" + struct.pack(">HB", 20, 0x00) + one_code + b"\x00"
            + b"\xff\xc4" + struct.pack(">HB", 20, 0x10) + one_code + b"\xe0"
            + b"\xff\xda" + struct.pack(">HBBBBBB", 8, 1, 1, 0, 0, 0, 0) + bits("0" * blocks)
            + scan * scans + b"\xff\xd9")


def test_slow_image_is_killed():
    data = slow_progressive_jpeg()
    assert len(data) < 2_000_000
    started = time.monotonic()
    assert code(data, Settings(decode_timeout_seconds=1)) == "DECODE_FAILED"
    assert time.monotonic() - started < 3


def test_memory_hungry_image_is_stopped():
    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    height = 49_999_999
    data = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, height, 16, 0, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(3 * height))) + chunk(b"IEND", b""))
    assert len(data) < 200_000
    assert code(data) == "DECODE_FAILED"


def test_worker_gets_no_credentials(monkeypatch):
    monkeypatch.setenv("AWS_SECRET_ACCESS_KEY", "x")
    seen = {}

    def run(args, env, **kwargs):
        seen.update(env)
        raise decoder.subprocess.TimeoutExpired(args, 1)

    monkeypatch.setattr(decoder.subprocess, "run", run)
    assert code(b"") == "DECODE_FAILED"
    assert "PATH" in seen and not [k for k in seen if k.startswith("AWS")]
