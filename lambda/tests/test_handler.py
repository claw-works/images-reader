import base64
import json

import pytest

import fetcher
import handler


def test_success(monkeypatch, capsys):
    from test_imaging import dump, picture
    seen = []
    monkeypatch.setattr(fetcher, "fetch", lambda url, s, d: (seen.append((url, d)), dump(picture(), "WEBP"))[1])
    out = handler.handler({"url": "https://a.com/x?sig=SECRET", "allowedDomains": ["a.com"]}, None)
    assert out["ok"] and (out["width"], out["height"]) == (320, 160)
    head, b64 = out["dataUri"].split(",")
    assert head == "data:image/jpeg;base64" and base64.b64decode(b64, validate=True)
    assert seen == [("https://a.com/x?sig=SECRET", ["a.com"])]
    log = capsys.readouterr().out
    assert json.loads(log)["host"] == "a.com" and "SECRET" not in log


@pytest.mark.parametrize("event,code", [
    (None, "INVALID_URL"), ({}, "INVALID_URL"),
    ({"url": "https://a.com/", "allowedDomains": "a.com"}, "DOMAIN_NOT_ALLOWED"),
    ({"url": "http://169.254.169.254/latest/meta-data/"}, "ADDRESS_BLOCKED"),
    ({"url": "http://127.0.0.1:9001/2018-06-01/runtime/invocation/next"}, "ADDRESS_BLOCKED"),
])
def test_failures_are_reported_not_raised(event, code):
    out = handler.handler(event, None)
    assert out["ok"] is False and out["code"] == code
