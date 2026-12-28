"""Turns untrusted image bytes into a clean PNG or JPEG the model can read."""
import io
import warnings

import pi_heif
from PIL import Image, ImageOps, ImageStat

from errors import ImageError
from settings import Settings

pi_heif.register_heif_opener()
warnings.simplefilter("error", Image.DecompressionBombWarning)

_LOSSLESS_SOURCES = {"PNG", "GIF", "BMP", "ICO"}
_PNG_KEEP_BYTES = 1_000_000


def normalize(data: bytes, settings: Settings):
    """Returns (encoded bytes, mime type, width, height). The source bytes are never passed on."""
    Image.MAX_IMAGE_PIXELS = settings.max_pixels  # also guards frames nested inside containers
    try:
        with Image.open(io.BytesIO(data), formats=settings.allowed_formats) as source:
            if source.width * source.height > settings.max_pixels:
                raise _too_many_pixels(settings)
            source_format = source.format
            image = _decode(source, settings.max_dimension)
    except ImageError:
        raise
    except (Image.DecompressionBombError, Image.DecompressionBombWarning):
        raise _too_many_pixels(settings) from None
    except Image.UnidentifiedImageError:
        raise ImageError("UNSUPPORTED_FORMAT", "content is not a supported image") from None
    except MemoryError:
        raise  # reported by decoder.py
    except Exception:  # decoders raise many types on corrupt input
        raise ImageError("DECODE_FAILED", "image is corrupt or cannot be decoded") from None

    encoded, mime = _encode(image, source_format in _LOSSLESS_SOURCES, settings.max_output_bytes)
    return encoded, mime, image.width, image.height


def _too_many_pixels(settings: Settings) -> ImageError:
    return ImageError("TOO_MANY_PIXELS", f"image has more than {settings.max_pixels} pixels")


def _decode(source: Image.Image, max_dimension: int) -> Image.Image:
    source.draft("RGB", (max_dimension, max_dimension))  # JPEG only: decode at reduced scale
    source.load()  # first frame of an animation
    image = ImageOps.exif_transpose(source)
    image = _to_rgb(image)
    image.thumbnail((max_dimension, max_dimension), Image.Resampling.LANCZOS)
    return _flatten(image) if image.mode == "RGBA" else image


def _to_rgb(image: Image.Image) -> Image.Image:
    if image.mode == "I" or image.mode.startswith("I;16"):  # 16-bit gray: convert() would clip
        return image.convert("I").point(lambda v: v * (1 / 256)).convert("L").convert("RGB")
    if image.mode == "F":
        low, high = image.getextrema()
        scale = 255 / (high - low) if high > low else 0
        return image.point(lambda v: v * scale - low * scale).convert("L").convert("RGB")
    return image.convert("RGBA" if image.has_transparency_data else "RGB")


def _flatten(image: Image.Image) -> Image.Image:
    """Transparent areas may end up black, which would hide dark text and line art."""
    alpha = image.getchannel("A")
    visible = alpha.point(lambda a: 255 if a >= 128 else 0)
    background = "white"
    if visible.getbbox() and alpha.getextrema()[0] < 128:
        if ImageStat.Stat(image.convert("L"), mask=visible).mean[0] > 200:
            background = "#404040"  # light artwork, e.g. a white logo
    canvas = Image.new("RGB", image.size, background)
    canvas.paste(image, mask=alpha)
    return canvas


def _encode(image: Image.Image, lossless_source: bool, max_bytes: int):
    # Output is deterministic, so a repeated image keeps the model's prompt cache valid.
    if lossless_source:
        png = _save(image, "PNG")
        if len(png) <= min(max_bytes, _PNG_KEEP_BYTES):
            return png, "image/png"
    for quality in (90, 80, 70, 60):
        jpeg = _save(image, "JPEG", quality=quality)
        if len(jpeg) <= max_bytes:
            return jpeg, "image/jpeg"
    while len(jpeg) > max_bytes and max(image.size) > 64:
        image.thumbnail((image.width * 3 // 4 or 1, image.height * 3 // 4 or 1))
        jpeg = _save(image, "JPEG", quality=60)
    return jpeg, "image/jpeg"


def _save(image: Image.Image, fmt: str, **options) -> bytes:
    out = io.BytesIO()
    image.info = {}  # no EXIF, ICC or comments in the output
    image.save(out, fmt, **options)
    return out.getvalue()
