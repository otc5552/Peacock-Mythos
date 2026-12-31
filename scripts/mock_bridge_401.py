"""A tiny stand-in for the laptop bridge, for the refused-token test.

It answers like the bridge while `/tmp/mock/state` says "ok" (a reply for a
turn), and answers 401 for every chat call once the state says anything else.
Every request is appended to /tmp/mock/requests.log, so the test can show that
the app stopped asking instead of retrying for ever.
"""

import json
import os
from http.server import BaseHTTPRequestHandler, HTTPServer

DIR = "/tmp/mock"
STATE = os.path.join(DIR, "state")
LOG = os.path.join(DIR, "requests.log")


def mode():
    try:
        with open(STATE) as f:
            return f.read().strip() or "ok"
    except OSError:
        return "ok"


def log(line):
    with open(LOG, "a") as f:
        f.write(line + "\n")


class Handler(BaseHTTPRequestHandler):
    def _send(self, code, body):
        raw = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        log(f"{mode()} GET {self.path}")
        if mode() != "ok" and self.path.startswith("/agent/chat"):
            return self._send(401, {"error": "bad token"})
        if self.path.startswith("/discover"):
            return self._send(200, {"ok": True, "service": "mock-bridge"})
        if self.path.startswith("/health"):
            return self._send(
                200,
                {"ok": True, "model_ready": True, "agent_state": "idle",
                 "engine": "mock", "display_model": "mock"},
            )
        if self.path.startswith("/agent/chat"):
            return self._send(200, {"status": "done",
                                    "result": {"reply": "تم"}})
        if self.path.startswith("/app/"):
            return self._send(200, {"items": [], "integrations": []})
        return self._send(404, {"error": "not found"})

    def do_POST(self):
        log(f"{mode()} POST {self.path}")
        length = int(self.headers.get("Content-Length") or 0)
        self.rfile.read(length)
        if mode() != "ok":
            return self._send(401, {"error": "bad token"})
        # Pairing works while the bridge is healthy, so the app starts out properly
        # paired to this mock instead of hunting for the laptop's own address.
        if self.path.startswith("/pair/request"):
            return self._send(200, {"ok": True, "status": "pending"})
        if self.path.startswith("/pair/claim"):
            return self._send(200, {"token": "mock-token", "device_id": "mock-device"})
        if self.path.startswith("/agent/chat"):
            return self._send(200, {"job": "job-1"})
        if self.path.startswith("/pair"):
            return self._send(404, {"error": "no pairing here"})
        return self._send(200, {})

    def log_message(self, *args):
        pass


def main():
    os.makedirs(DIR, exist_ok=True)
    open(LOG, "w").close()
    with open(STATE, "w") as f:
        f.write("ok")
    HTTPServer(("0.0.0.0", 8099), Handler).serve_forever()


if __name__ == "__main__":
    main()
