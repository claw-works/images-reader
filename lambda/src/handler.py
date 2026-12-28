"""Request:  {"url": "https://...", "allowedDomains": ["*.example.com"]}   (allowedDomains optional)
Response: {"ok": true, "dataUri": "data:image/jpeg;base64,...", "width": 1, "height": 1}
       or {"ok": false, "code": "ADDRESS_BLOCKED", "message": "..."}
"""
import base64
import json
import time

import decoder
import fetcher
from errors import ImageError
from settings import Settings

SETTINGS = Settings()


def handler(event, context):
    started = time.monotonic()
    log = {}
    try:
        url, domains = _parse_event(event)
        log["host"] = _host_for_log(url)
        data = fetcher.fetch(url, SETTINGS, domains)
        log["inBytes"] = len(data)
        encoded, mime, width, height = decoder.normalize(data, SETTINGS)
        log.update(code="OK", outBytes=len(encoded), mime=mime, width=width, height=height)
        return {
            "ok": True,
            "dataUri": f"data:{mime};base64,{base64.b64encode(encoded).decode('ascii')}",
            "width": width,
            "height": height,
        }
    except ImageError as e:
        log["code"] = e.code
        return {"ok": False, "code": e.code, "message": e.message}
    finally:
        log["ms"] = round((time.monotonic() - started) * 1000)
        print(json.dumps(log), flush=True)


def _parse_event(event):
    if not isinstance(event, dict):
        raise ImageError("INVALID_URL", "event must be an object with a url")
    domains = event.get("allowedDomains") or []
    if not isinstance(domains, list) or not all(isinstance(d, str) for d in domains):
        raise ImageError("DOMAIN_NOT_ALLOWED", "allowedDomains must be a list of strings")
    return event.get("url"), domains


def _host_for_log(url):
    """Host only: the path and query of a presigned URL are a credential."""
    try:
        return fetcher.parse_url(url, SETTINGS).host
    except ImageError:
        return None
