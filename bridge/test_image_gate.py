"""A photo to a text-only model is a 400, not a 500.

The probe showed the image path answering HTTP 500: the bridge handed the image
part upstream, the model server refused it, and the app read 500 as "the server
is broken". This pins the honest answer at the door, ahead of the async and
stream branches, and proves a plain text chat still gets through untouched.
"""
import json
import os
import sys
import tempfile
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

TMP = Path(tempfile.mkdtemp(prefix="peacock-img-"))
os.environ["PEACOCK_MEMORY_DIR"] = str(TMP / "memory")
os.environ["PEACOCK_ECO_DIR"] = str(TMP / "eco")
os.environ["PEACOCK_AGENT_DIR"] = str(TMP / "agent")
os.environ["PEACOCK_SCHEDULER_FILE"] = str(TMP / "agent" / "scheduler.json")
os.environ["PEACOCK_PROJECTS_DIR"] = str(TMP / "projects")

sys.path.insert(0, str(Path(__file__).resolve().parent))
import peacock_bridge as b  # noqa: E402

fails = []


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (" " + detail if detail and not ok else ""))
    if not ok:
        fails.append(name)


calls = []


def fake_agent_chat(payload):
    calls.append(payload)
    return 200, {"status": "done", "reply": "ok", "steps": []}


b.agent_chat = fake_agent_chat

server = ThreadingHTTPServer(("127.0.0.1", 0), b.H)
threading.Thread(target=server.serve_forever, daemon=True).start()
BASE = "http://127.0.0.1:%d" % server.server_port


def post(path, body):
    req = urllib.request.Request(BASE + path, method="POST",
                                 data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status, json.loads(resp.read().decode() or "{}")
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode()
        try:
            parsed = json.loads(raw or "{}")
        except ValueError:
            parsed = {"raw": raw}
        return exc.code, parsed


IMG = [{"role": "user", "content": [
    {"type": "text", "text": "what is this"},
    {"type": "image_url", "image_url": {"url": "data:image/png;base64,iVBORw0KGgo="}}]}]
TXT = [{"role": "user", "content": [{"type": "text", "text": "hello"}]}]

code, body = post("/agent/chat", {"messages": IMG})
check("image chat answers 400", code == 400, "got %s" % code)
check("the 400 says text only", "text only" in str(body.get("error", "")).lower(), str(body)[:160])
check("the 400 carries the arabic detail", bool(body.get("detail_ar")))
check("the model was never called for a photo", not calls)

calls.clear()
code, _body = post("/agent/chat?async=1", {"messages": IMG})
check("async image chat also answers 400", code == 400, "got %s" % code)
check("no job started for a photo", not calls)

calls.clear()
code, _body = post("/agent/chat", {"messages": IMG, "stream": True})
check("streaming image chat answers 400", code == 400, "got %s" % code)

calls.clear()
code, _body = post("/agent/chat", {"messages": TXT})
check("plain text chat still goes through", code == 200 and len(calls) == 1,
      "code %s calls %d" % (code, len(calls)))

check("no messages list is not an image error", b._image_part_error({"message": "hi"}) is None)
check("plain string content is not an image error",
      b._image_part_error({"messages": [{"role": "user", "content": "hi"}]}) is None)
check("image_url part is caught", b._image_part_error({"messages": IMG}) is not None)
check("input_image part is caught",
      b._image_part_error({"messages": [{"role": "user", "content": [
          {"type": "input_image", "image_url": "x"}]}]}) is not None)

server.shutdown()
total = 12
print("%d/%d passed" % (total - len(fails), total))
sys.exit(1 if fails else 0)
