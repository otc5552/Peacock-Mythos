#!/usr/bin/env python3
"""Peacock companion: the small program on YOUR computer.

Link once, with your consent: in the Peacock app open "كمبيوتري",
generate a short code, then run:

    python peacock_companion.py --bridge <address> --code XXXX-XXXX

The companion presents the code once, receives its own credential
(saved in ~/.peacock-companion.json on this computer only), then polls
Peacock and executes ONLY commands from its own account, on this
computer. Sensitive actions never arrive here until the user approved
them in the app. Revoking the computer in the app cuts this companion
off immediately. A Facebook account alone never reaches this computer:
without this companion running and linked by its owner, nothing can.

Stdlib only. Tools: shell, fs_list, fs_read, fs_write, browser_fetch,
info -- the same tool family the owner's bridge already exposes.
"""
import argparse
import json
import os
import platform
import socket
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

CONFIG = Path(os.environ.get("PEACOCK_COMPANION_CONFIG")
              or Path.home() / ".peacock-companion.json")
OUT_CAP = 20000


def _req(bridge, route, payload=None, token=None, timeout=30):
    data = json.dumps(payload or {}).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(bridge.rstrip("/") + route, data=data,
                                 headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:
            return e.code, {"error": "http %s" % e.code}


def enroll(bridge, code, name):
    status, out = _req(bridge, "/computers/enroll", {
        "code": code, "name": name or socket.gethostname(),
        "platform": platform.system() + " " + platform.release()})
    if status not in (200, 201) or not out.get("computer_token"):
        print(out.get("detail_ar") or out.get("error") or "الربط فشل")
        return None
    cfg = {"bridge": bridge.rstrip("/"),
           "computer_id": out["computer_id"],
           "token": out["computer_token"], "name": out.get("name") or ""}
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps(cfg), encoding="utf-8")
    try:
        os.chmod(CONFIG, 0o600)
    except OSError:
        pass
    print("اتربط الكمبيوتر بحسابك. سيب الرفيق شغال عشان يشتغل من "
          "التطبيق، وافصله في أي وقت من «كمبيوتري».")
    return cfg


def load_config():
    try:
        cfg = json.loads(CONFIG.read_text(encoding="utf-8"))
        return cfg if cfg.get("token") and cfg.get("bridge") else None
    except Exception:
        return None


# -- tools (this computer only, own account's commands only) ----------
def tool_shell(args):
    command = str(args.get("command") or "").strip()
    if not command:
        return {"error": "empty command"}
    timeout = max(1, min(int(args.get("timeout") or 60), 300))
    try:
        p = subprocess.run(command, shell=True, capture_output=True,
                           text=True, timeout=timeout,
                           encoding="utf-8", errors="replace")
        return {"exit_code": p.returncode,
                "stdout": (p.stdout or "")[-OUT_CAP:],
                "stderr": (p.stderr or "")[-4000:]}
    except subprocess.TimeoutExpired:
        return {"error": "timeout", "detail_ar": "الأمر أخد وقت طويل."}


def tool_fs_list(args):
    base = Path(str(args.get("path") or Path.home()))
    if not base.is_dir():
        return {"error": "not a folder", "path": str(base)}
    entries = []
    for f in sorted(base.iterdir(), key=lambda x: x.name.lower())[:500]:
        try:
            entries.append({"name": f.name,
                            "type": "dir" if f.is_dir() else "file",
                            "size": f.stat().st_size if f.is_file() else 0})
        except OSError:
            continue
    return {"path": str(base), "entries": entries}


def tool_fs_read(args):
    p = Path(str(args.get("path") or ""))
    if not p.is_file():
        return {"error": "not a file", "path": str(p)}
    if p.stat().st_size > 2 * 1024 * 1024:
        return {"error": "file too large"}
    return {"path": str(p),
            "content": p.read_text(encoding="utf-8",
                                   errors="replace")[:OUT_CAP]}


def tool_fs_write(args):
    # Sensitive: the bridge holds this until the user approves in app.
    p = Path(str(args.get("path") or ""))
    content = str(args.get("content") or "")
    if not str(p) or len(content) > 500000:
        return {"error": "bad write"}
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding="utf-8")
    return {"ok": True, "path": str(p), "bytes": len(content.encode())}


def tool_browser_fetch(args):
    url = str(args.get("url") or "").strip()
    if not url.lower().startswith(("http://", "https://")):
        return {"error": "bad url"}
    req = urllib.request.Request(url, headers={
        "User-Agent": "Mozilla/5.0 PeacockCompanion"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            body = resp.read(512 * 1024).decode("utf-8", "replace")
            return {"url": resp.geturl(), "status": resp.status,
                    "text": body[:OUT_CAP]}
    except Exception as exc:
        return {"error": type(exc).__name__}


def tool_info(args):
    return {"hostname": socket.gethostname(),
            "system": platform.system(),
            "release": platform.release(),
            "python": platform.python_version()}


TOOLS = {"shell": tool_shell, "fs_list": tool_fs_list,
         "fs_read": tool_fs_read, "fs_write": tool_fs_write,
         "browser_fetch": tool_browser_fetch, "info": tool_info}


def run_once(cfg):
    """Poll once; execute at most one command. Returns status string."""
    status, out = _req(cfg["bridge"], "/computers/agent/poll", {},
                       token=cfg["token"])
    if status == 401:
        return "revoked"
    if status != 200:
        return "error:%s" % status
    cmd = out.get("command")
    if not cmd:
        return "idle"
    fn = TOOLS.get(cmd.get("tool"))
    result = fn(cmd.get("args") or {}) if fn else {"error": "unknown tool"}
    _req(cfg["bridge"], "/computers/agent/result",
         {"command_id": cmd["command_id"], "result": result},
         token=cfg["token"])
    return "ran:%s" % cmd.get("tool")


def main(argv=None):
    ap = argparse.ArgumentParser(description="Peacock companion")
    ap.add_argument("--bridge", default="")
    ap.add_argument("--code", default="")
    ap.add_argument("--name", default="")
    ap.add_argument("--once", action="store_true",
                    help="poll/execute one command then exit")
    a = ap.parse_args(argv)
    cfg = None
    if a.code:
        if not a.bridge:
            print("لازم عنوان بيكوك مع الرمز.")
            return 2
        cfg = enroll(a.bridge, a.code, a.name)
        if cfg is None:
            return 1
    else:
        cfg = load_config()
        if cfg is None:
            print("الكمبيوتر ده لسه مش مربوط. افتح «كمبيوتري» في "
                  "التطبيق، اعمل رمز ربط، وشغّل الرفيق بالرمز مرة "
                  "واحدة.")
            return 2
        if a.bridge:
            cfg["bridge"] = a.bridge.rstrip("/")
    if a.once:
        print(run_once(cfg))
        return 0
    print("رفيق بيكوك شغال على الكمبيوتر ده. Ctrl+C للإيقاف.")
    while True:
        try:
            state = run_once(cfg)
        except Exception:
            state = "error"
        if state == "revoked":
            print("الكمبيوتر ده اتفضل من الحساب. اربطه من جديد لو "
                  "عاوز تشغّله تاني.")
            return 1
        time.sleep(0.2 if state.startswith("ran") else 2)


if __name__ == "__main__":
    sys.exit(main())
