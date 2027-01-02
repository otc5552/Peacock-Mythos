"""Cloud model pool for Peacock: FreeLLMAPI on loopback, auto-routed.

The phone never holds a provider key. It talks to this bridge; this module
talks to the gateway on the laptop. Every call goes to the gateway's own
auto router first, then to a short chain of strong models, and the bridge
falls back to the local model when nothing here answers.

State lives in cloud-state.json next to this file: {"enabled": true,
"mode": "auto"}. The key is read from the gateway's own settings row, so a
rotated key needs no restart and nothing secret is written by us.
"""
from __future__ import annotations

import json
import os
import sqlite3
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

HOME = Path.home()
DB = Path(
    os.environ.get("PEACOCK_CLOUD_DB")
    or (HOME / "AppData" / "Roaming" / "FreeLLMAPI" / "freeapi.db")
)
BASE = (os.environ.get("PEACOCK_CLOUD_BASE") or "http://127.0.0.1:31415").rstrip("/")
STATE = Path(
    os.environ.get("PEACOCK_CLOUD_STATE")
    or (Path(__file__).with_name("cloud-state.json"))
)

# Tried in order. The gateway's auto router already fails over between
# providers inside one call; these are the outer retries for when the
# chosen model itself is down or refuses.
ATTEMPT_TIMEOUT = 12
CHAIN = ("auto:smart", "nvidia:nvidia/nemotron-3-ultra-550b-a55b", "nvidia:poolside/laguna-xs-2.1", "auto", "auto:fast")
ALIASES = ("auto", "auto:smart", "auto:fast", "auto:reliable", "auto:balanced", "auto:cheap")

_lock = threading.Lock()
_key_cache = {"value": "", "at": 0.0}
_models_cache = {"value": [], "at": 0.0}
_last = {}


class CloudError(RuntimeError):
    """No cloud model answered; the caller should fall back to the local model."""


def api_key():
    key = (os.environ.get("PEACOCK_CLOUD_KEY") or "").strip()
    if key:
        return key
    with _lock:
        if _key_cache["value"] and time.time() - _key_cache["at"] < 300:
            return _key_cache["value"]
    value = ""
    try:
        con = sqlite3.connect("file:%s?mode=ro" % DB, uri=True)
        try:
            row = con.execute(
                "select value from settings where key='unified_api_key'"
            ).fetchone()
        finally:
            con.close()
        if row and row[0]:
            value = str(row[0]).strip()
    except Exception:
        value = ""
    if value:
        with _lock:
            _key_cache.update(value=value, at=time.time())
    return value


def state():
    data = {}
    try:
        loaded = json.loads(STATE.read_text(encoding="utf-8"))
        if isinstance(loaded, dict):
            data = loaded
    except Exception:
        data = {}
    enabled = data.get("enabled")
    if enabled is None:
        enabled = True
    mode = str(data.get("mode") or "auto")
    if mode not in ("auto", "smart", "fast"):
        mode = "auto"
    return {"enabled": bool(enabled), "mode": mode}


def configure(enabled=None, mode=None):
    data = state()
    if enabled is not None:
        data["enabled"] = bool(enabled)
    if mode in ("auto", "smart", "fast"):
        data["mode"] = mode
    try:
        STATE.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    except OSError:
        pass
    return data


def enabled():
    return state()["enabled"]


def _headers():
    key = api_key()
    head = {"Content-Type": "application/json"}
    if key:
        head["Authorization"] = "Bearer " + key
    return head


def _request(path, body=None, timeout=120):
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        BASE + path, data=data, method="POST" if data is not None else "GET", headers=_headers()
    )
    return urllib.request.urlopen(req, timeout=timeout)


def reachable():
    """True when the gateway answers a models listing with a key that works."""
    try:
        with _request("/v1/models", None, timeout=8) as r:
            return r.status == 200
    except Exception:
        return False


def models(force=False):
    with _lock:
        if not force and _models_cache["value"] and time.time() - _models_cache["at"] < 300:
            return list(_models_cache["value"])
    out = []
    try:
        with _request("/v1/models", None, timeout=15) as r:
            payload = json.loads(r.read() or b"{}")
        for item in payload.get("data") or []:
            if isinstance(item, dict) and item.get("id"):
                out.append(str(item["id"]))
    except Exception:
        out = []
    if out:
        with _lock:
            _models_cache.update(value=list(out), at=time.time())
    return out


def _provider_of(payload, model):
    routed = payload.get("_routed_via")
    if isinstance(routed, dict):
        for name in ("platform", "provider", "name", "key_label", "label"):
            if routed.get(name):
                return str(routed[name])
        return json.dumps(routed, ensure_ascii=False)[:120]
    if isinstance(routed, str) and routed.strip():
        return routed.strip()[:120]
    return ""


def note(lane, model, provider="", ms=None, label=""):
    """Remember which lane and model answered, for the app's composer line."""
    global _last
    with _lock:
        _last = {
            "lane": lane,
            "model": model,
            "provider": provider,
            "ms": ms,
            "label": label,
            "at": time.strftime("%Y-%m-%dT%H:%M:%S"),
        }
    return _last


def note_local(model):
    return note("local", model or "local")


def last():
    with _lock:
        return dict(_last)


def chat(messages, max_tokens, label="", model=None, temperature=None):
    """One non-streaming cloud call, walking the chain until a model answers.

    Returns {content, finish_reason, usage, model, provider, latency_s, lane,
    waited_s}. Raises CloudError when every attempt failed.
    """
    if not enabled():
        raise CloudError("cloud off")
    chain = [model] if model else []
    for item in CHAIN:
        if item not in chain:
            chain.append(item)
    errors = []
    for candidate in chain:
        body = {
            "model": candidate,
            "messages": messages,
            "max_tokens": max(1, int(max_tokens or 1024)),
            "stream": False,
        }
        if temperature is not None:
            body["temperature"] = temperature
        started = time.time()
        try:
            with _request("/v1/chat/completions", body, timeout=ATTEMPT_TIMEOUT) as r:
                payload = json.loads(r.read() or b"{}")
        except urllib.error.HTTPError as e:
            text = ""
            try:
                text = e.read()[:200].decode("utf-8", "replace")
            except Exception:
                text = ""
            errors.append("%s: HTTP %s %s" % (candidate, e.code, text))
            continue
        except Exception as e:
            errors.append("%s: %s" % (candidate, str(e)[:120]))
            continue
        try:
            choice = payload["choices"][0]
            content = (choice.get("message") or {}).get("content") or ""
            finish = choice.get("finish_reason")
        except (KeyError, IndexError, TypeError):
            errors.append("%s: unreadable payload" % candidate)
            continue
        served = str(payload.get("model") or candidate)
        provider = _provider_of(payload, served)
        ms = int((time.time() - started) * 1000)
        note("cloud", served, provider, ms, label)
        return {
            "content": content,
            "finish_reason": finish,
            "usage": payload.get("usage"),
            "model": served,
            "provider": provider,
            "latency_s": round(time.time() - started, 1),
            "waited_s": 0.0,
            "lane": "cloud",
        }
    raise CloudError("; ".join(errors)[:400])


def open_stream(body, timeout=ATTEMPT_TIMEOUT):
    """Open a streaming chat completion; the caller forwards the bytes."""
    return _request("/v1/chat/completions", body, timeout=timeout)


def status():
    st = state()
    info = {
        "enabled": st["enabled"],
        "mode": st["mode"],
        "base": BASE,
        "key": bool(api_key()),
        "chain": list(CHAIN),
        "aliases": list(ALIASES),
        "last": last(),
    }
    try:
        names = models()
        info["models"] = len(names)
        info["reachable"] = True
    except Exception:
        info["models"] = 0
        info["reachable"] = False
    if not info["reachable"]:
        info["reachable"] = reachable()
    return info
