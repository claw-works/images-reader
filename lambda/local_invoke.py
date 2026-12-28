"""Development only: serves the Lambda Invoke API for this handler on 127.0.0.1.

    .venv/bin/python local_invoke.py [port]     (port 0 or omitted: pick a free one and print it)

Point the SDK at it with endpointOverride. Requests are not authenticated, so it never binds to
another interface.
"""
import json
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent / "src"))
from handler import handler  # noqa: E402

LIMIT = 6 * 1024 * 1024


class Invoke(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if not re.fullmatch(r"/2015-03-31/functions/[^/]+/invocations", self.path):
            return self._send(404, {"message": "not the Invoke API"})
        try:
            result, error = handler(json.loads(body), None), None
            if len(json.dumps(result)) > LIMIT:
                result, error = {"errorType": "Function.ResponseSizeTooLarge"}, "Unhandled"
        except Exception as e:
            result, error = {"errorType": type(e).__name__, "errorMessage": str(e)}, "Unhandled"
        self._send(200, result, error)

    def _send(self, status, payload, function_error=None):
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        if function_error:
            self.send_header("X-Amz-Function-Error", function_error)
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    server = ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 0), Invoke)
    print(f"listening on http://127.0.0.1:{server.server_port}", flush=True)
    server.serve_forever()
