"""Runs imaging.py on untrusted bytes in a throw-away process.

Decoders are native code and some small files cost minutes or gigabytes. A separate process can be
killed, gets no AWS credentials, and leaves nothing behind for the next invocation.

Protocol: image on stdin, settings as JSON in argv[1]; one JSON line plus the encoded image on stdout.
"""
import json
import os
import resource
import subprocess
import sys

if __name__ == "__main__":
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # -I leaves it out

from errors import ImageError
from settings import Settings

_TOO_EXPENSIVE = "image takes too much time or memory to decode"


def normalize(data: bytes, settings: Settings):
    """Returns (encoded bytes, mime type, width, height)."""
    options = {name: getattr(settings, name) for name in (
        "allowed_formats", "max_pixels", "max_dimension", "max_output_bytes",
        "decode_timeout_seconds", "decode_memory_mb",
    )}
    # LD_LIBRARY_PATH is how the Lambda runtime's Python finds its own libraries.
    env = {k: v for k, v in os.environ.items() if k in ("PATH", "LD_LIBRARY_PATH")}
    try:
        done = subprocess.run(
            [sys.executable, "-I", os.path.abspath(__file__), json.dumps(options)],
            input=data, stdout=subprocess.PIPE, env=env, timeout=settings.decode_timeout_seconds,
        )
    except subprocess.TimeoutExpired:
        raise ImageError("DECODE_FAILED", _TOO_EXPENSIVE) from None
    header, newline, encoded = done.stdout.partition(b"\n")
    if done.returncode != 0 or not newline:
        raise ImageError("DECODE_FAILED", _TOO_EXPENSIVE)
    result = json.loads(header)
    if "code" in result:
        raise ImageError(result["code"], result["message"])
    return encoded, result["mime"], result["width"], result["height"]


def _worker():
    options = json.loads(sys.argv[1])
    memory = options["decode_memory_mb"] * 1024 * 1024
    cpu = options["decode_timeout_seconds"] + 1  # in case the parent is gone
    resource.setrlimit(resource.RLIMIT_AS, (memory, memory))
    resource.setrlimit(resource.RLIMIT_CPU, (cpu, cpu))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    resource.setrlimit(resource.RLIMIT_FSIZE, (0, 0))
    import imaging

    encoded = b""
    try:
        encoded, mime, width, height = imaging.normalize(sys.stdin.buffer.read(), Settings(**options))
        result = {"mime": mime, "width": width, "height": height}
    except ImageError as e:
        result = {"code": e.code, "message": e.message}
    except MemoryError:
        result = {"code": "DECODE_FAILED", "message": _TOO_EXPENSIVE}
    sys.stdout.buffer.write(json.dumps(result).encode() + b"\n" + encoded)


if __name__ == "__main__":
    _worker()
