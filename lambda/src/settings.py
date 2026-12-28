"""Limits, read once from the environment. The defaults are the ones in template.yaml."""
import os
from dataclasses import dataclass, field

# Pillow format names. JPEG includes MPO, the multi-picture JPEG some phones write.
ALL_FORMATS = "JPEG,PNG,GIF,WEBP,BMP,TIFF,ICO,AVIF,HEIF,JPEG2000"


def _csv(name: str, default: str = "") -> tuple[str, ...]:
    return tuple(p.strip() for p in os.environ.get(name, default).split(",") if p.strip())


def _int(name: str, default: int) -> int:
    return int(os.environ.get(name) or default)


@dataclass(frozen=True)
class Settings:
    max_url_length: int = field(default_factory=lambda: _int("MAX_URL_LENGTH", 4096))
    allowed_domains: tuple = field(default_factory=lambda: _csv("ALLOWED_DOMAINS"))
    allowed_ports: tuple = field(
        default_factory=lambda: tuple(int(p) for p in _csv("ALLOWED_PORTS", "80,443"))
    )
    max_redirects: int = field(default_factory=lambda: _int("MAX_REDIRECTS", 0))
    fetch_timeout_seconds: int = field(default_factory=lambda: _int("FETCH_TIMEOUT_SECONDS", 10))
    max_download_bytes: int = field(default_factory=lambda: _int("MAX_DOWNLOAD_BYTES", 20_000_000))
    allowed_formats: tuple = field(default_factory=lambda: _csv("ALLOWED_FORMATS", ALL_FORMATS))
    max_pixels: int = field(default_factory=lambda: _int("MAX_PIXELS", 50_000_000))
    max_dimension: int = field(default_factory=lambda: _int("MAX_DIMENSION", 2048))
    # Together with FETCH_TIMEOUT_SECONDS this must stay below the function timeout.
    decode_timeout_seconds: int = field(default_factory=lambda: _int("DECODE_TIMEOUT_SECONDS", 10))
    decode_memory_mb: int = field(default_factory=lambda: _int("DECODE_MEMORY_MB", 1600))
    # A synchronous Lambda response is capped at 6 MB and base64 adds a third.
    max_output_bytes: int = field(default_factory=lambda: _int("MAX_OUTPUT_BYTES", 3_500_000))
