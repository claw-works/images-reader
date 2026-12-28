import io
import os
import struct
import zlib

import pytest
from PIL import Image, ImageDraw

import imaging
from errors import ImageError
from settings import Settings

S = Settings()


def picture(size=(320, 160), mode="RGB"):
    im = Image.new("RGB", size, "white")
    ImageDraw.Draw(im).rectangle((0, 0, size[0] // 4, size[1] // 4), fill="red")
    return im.convert(mode)


def dump(im, fmt, **kw):
    out = io.BytesIO()
    im.save(out, fmt, **kw)
    return out.getvalue()


def run(data, settings=S):
    out, mime, w, h = imaging.normalize(data, settings)
    im = Image.open(io.BytesIO(out))
    im.load()
    assert Image.MIME[im.format] == mime and mime in ("image/png", "image/jpeg")
    assert im.size == (w, h) and im.mode == "RGB"
    return im


def code(data, settings=S):
    with pytest.raises(ImageError) as e:
        imaging.normalize(data, settings)
    return e.value.code


def near(pixel, expected, tolerance=12):
    return all(abs(a - b) <= tolerance for a, b in zip(pixel, expected))


@pytest.mark.parametrize("fmt", ["JPEG", "PNG", "GIF", "WEBP", "BMP", "TIFF", "AVIF", "JPEG2000"])
def test_formats(fmt):
    im = run(dump(picture(), fmt))
    assert im.size == (320, 160)
    assert near(im.getpixel((20, 10)), (255, 0, 0), 40) and near(im.getpixel((300, 150)), (255, 255, 255))


def test_ico():
    assert run(dump(picture((64, 64)), "ICO")).size == (64, 64)


@pytest.mark.parametrize("data", [
    b"", b"<html></html>", b"%PDF-1.7", b"<svg xmlns='http://www.w3.org/2000/svg'/>", os.urandom(500),
    b"%!PS-Adobe-3.0 EPSF-3.0\n%%BoundingBox: 0 0 10 10\n",
])
def test_not_an_image(data):
    assert code(data) == "UNSUPPORTED_FORMAT"


def test_format_can_be_disabled():
    assert code(dump(picture(), "TIFF"), Settings(allowed_formats=("PNG",))) == "UNSUPPORTED_FORMAT"


def test_truncated_image():
    data = dump(Image.effect_noise((400, 400), 80), "PNG")
    assert code(data[: len(data) // 2]) == "DECODE_FAILED"


def test_decompression_bomb_is_rejected_from_the_header():
    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    bomb = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 30000, 30000, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"\0" * 1000)) + chunk(b"IEND", b""))
    assert code(bomb) == "TOO_MANY_PIXELS"


def test_pixel_limit_is_exact():
    data = dump(picture((100, 100)), "PNG")
    assert run(data, Settings(max_pixels=10_000)).size == (100, 100)
    assert code(data, Settings(max_pixels=9_999)) == "TOO_MANY_PIXELS"


def test_downscale_keeps_aspect_ratio():
    assert run(dump(picture((6000, 3000)), "JPEG")).size == (2048, 1024)
    assert run(dump(picture((3000, 6000)), "PNG")).size == (1024, 2048)


def test_output_stays_under_the_byte_limit():
    noise = Image.frombytes("RGB", (2048, 2048), os.urandom(2048 * 2048 * 3))
    for limit in (3_500_000, 200_000):
        out, *_ = imaging.normalize(dump(noise, "PNG"), Settings(max_output_bytes=limit))
        assert len(out) <= limit


def test_exif_rotation_is_applied_and_metadata_removed():
    exif = Image.Exif()
    exif[0x0112] = 6  # rotate 90 degrees clockwise to display
    exif[0x010F] = "SecretCamera"
    data = dump(picture((320, 160)), "JPEG", exif=exif)
    out, _, w, h = imaging.normalize(data, S)
    assert (w, h) == (160, 320)
    assert b"SecretCamera" in data and b"SecretCamera" not in out
    assert not Image.open(io.BytesIO(out)).getexif()


def art(color):
    im = Image.new("RGBA", (200, 100), (0, 0, 0, 0))
    ImageDraw.Draw(im).rectangle((50, 25, 150, 75), fill=color)
    return im


@pytest.mark.parametrize("color,background", [("black", (255, 255, 255)), ("white", (64, 64, 64))])
@pytest.mark.parametrize("fmt", ["PNG", "WEBP"])
def test_transparent_art_stays_visible(color, background, fmt):
    im = run(dump(art(color), fmt, **({"lossless": True} if fmt == "WEBP" else {})))
    assert near(im.getpixel((5, 5)), background)
    assert not near(im.getpixel((100, 50)), background, 100)


def test_palette_transparency():
    im = Image.new("P", (10, 10), 0)
    im.putpalette([0, 0, 0, 255, 0, 0])
    im.putpixel((5, 5), 1)
    assert run(dump(im, "GIF", transparency=0)).getpixel((0, 0)) == (255, 255, 255)


def test_16_bit_gray_is_scaled_not_clipped():
    im = Image.new("I;16", (10, 10), 0x4000)
    assert near(run(dump(im, "PNG")).getpixel((5, 5)), (64, 64, 64), 2)


def test_cmyk_jpeg():
    im = run(dump(Image.new("CMYK", (20, 20), (0, 255, 255, 0)), "JPEG"))
    assert near(im.getpixel((5, 5)), (255, 0, 0), 30)


def test_animation_uses_first_frame():
    frames = [Image.new("RGB", (20, 20), c) for c in ("red", "blue")]
    data = dump(frames[0], "GIF", save_all=True, append_images=frames[1:])
    assert near(run(data).getpixel((5, 5)), (255, 0, 0))


def test_output_is_deterministic():
    data = dump(picture(), "WEBP")
    assert imaging.normalize(data, S) == imaging.normalize(data, S)
