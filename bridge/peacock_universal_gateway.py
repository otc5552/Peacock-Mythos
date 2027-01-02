"""Peacock Universal Model Gateway.

One OpenAI-compatible door in front of the six verified renewable free
providers (research: docs/PEACOCK_FREE_AI_PROVIDERS_RESEARCH_AR.md,
2026-12-31): NVIDIA NIM, Google Gemini, Cloudflare Workers AI, Groq,
OpenRouter (:free only) and Cohere (trial). The phone and the agents only
ever see the unified identity ``peacock-mythos-4.5``; which provider/model
actually answered is recorded in the owner-only technical log beside the
bridge, never in the conversation.

Rules baked in:
- Free Providers Only is ON by default: a model that is not marked free
  (for OpenRouter: no ``:free`` suffix) is never called. There is no paid
  model in the registry at all, so nothing here can spend money.
- A provider without a key is disabled and shown as such. No key, no claim.
- Keys live only in the process environment (if deliberately set, env wins,
  same as the existing NVIDIA path) or in a Windows DPAPI file
  ``%LOCALAPPDATA%\\PeacockBridge\\secrets\\<provider>-api-key.dpapi``
  written by set-<provider>-key.ps1 on the laptop. Key values are never
  returned by any status/admin function, never logged, never sent to a phone.
- Failover on 429/502/503/504/timeout/connection drop, with backoff+jitter,
  a per-provider circuit breaker, a per-request retry budget and request-id
  deduplication. 401/403 disables the provider (persisted) with no retry of
  that provider; the owner re-enables it from the admin page after fixing
  the key. A request is never sent to two providers in parallel, and a
  stream that already delivered bytes is never replayed.
- Context sizing is conservative: the estimate counts system text, tool
  definitions, tool calls, Arabic at ~2 chars/token and the requested
  max_tokens, plus a safety reserve; only models whose window fits
  estimate+reserve are candidates, and a large request prefers the larger
  window. A context-overflow error (400/413) is not a provider failure:
  it never feeds the circuit breaker, and routing continues to a model
  with a strictly larger window.
- Quota: local counters (requests/tokens per UTC day and month) plus the
  providers' own rate-limit headers when they send them. Known free limits
  from the research are used to skip an exhausted provider and to warn the
  owner before exhaustion; unknown limits are shown as unknown, not invented.

Stdlib only. The transport is injectable so the whole failover machine is
testable without network or keys (see test_universal_gateway.py).
"""
from __future__ import annotations

import base64
import copy
import hashlib
import html
import json
import math
import os
import random
import re
import threading
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

UNIFIED_MODEL = "peacock-mythos-4.5"
DISPLAY_NAME = "Peacock Mythos 4.5"
# Identify the client honestly; some providers (Groq) reject the default
# Python-urllib agent with a bot-block 403 before the key is even checked.
USER_AGENT = "PeacockMythos/1.0 (+https://github.com/otc5552/Peacock-Mythos-App)"

FAILOVER_STATUSES = {408, 429, 500, 502, 503, 504}
AUTH_STATUSES = {401, 403}

# ---------------------------------------------------------------------------
# Provider / model registry.
# Capability flags are routing hints (arabic/coding/tools/streaming/vision),
# context is the model's advertised window where publicly documented; both
# are verified against the provider page before a model is relied on, and
# every list is overridable from peacock-gateway-config.json ("models").
# "quota" carries only limits proven in the 2026-12-31 research; None means
# "not publicly fixed / per account" and is displayed as such.
# ---------------------------------------------------------------------------

def _m(mid, arabic=3, coding=3, tools=True, streaming=True, vision=False,
       context=131072, free=True):
    return {"id": mid, "free": free, "capabilities": {
        "arabic": arabic, "coding": coding, "tools": tools,
        "streaming": streaming, "vision": vision, "context": context}}


PROVIDERS = [
    {
        "id": "nvidia", "name": "NVIDIA NIM", "priority": 10,
        "base_url": "https://integrate.api.nvidia.com/v1",
        "env_key": "NVIDIA_API_KEY",
        "key_hint_ar": "مفتاح nvapi من build.nvidia.com (موجود أصلًا)",
        "quota": {"rpm": 40, "rpd": None, "monthly": None,
                  "note_ar": "حتى 40 طلب/دقيقة لمعظم النماذج؛ اليومي حسب الحساب"},
        # Real candidate list comes from nvidia-free-state.json written by
        # nvidia_free_selector.py; this is only the cold-start fallback.
        "models": [_m("nvidia/nemotron-3-ultra-550b-a55b", arabic=4, coding=4)],
        "dynamic_models_file": "nvidia-free-state.json",
        "active_model_file": "nvidia.json",
    },
    {
        "id": "gemini", "name": "Google Gemini", "priority": 20,
        "base_url": "https://generativelanguage.googleapis.com/v1beta/openai",
        "env_key": "GEMINI_API_KEY",
        "key_hint_ar": "مفتاح من Google AI Studio لمشروع Free منفصل عن أي فوترة. تنبيه: طبقة Free قد تستخدم المحتوى لتحسين منتجات Google، فلا أسرار عليها",
        "quota": {"rpm": None, "rpd": None, "monthly": None,
                  "note_ar": "الحدود حسب المشروع وتظهر في AI Studio"},
        "models": [
            _m("gemini-flash-lite-latest", arabic=5, coding=4, vision=True, context=1048576),
            _m("gemini-3.5-flash-lite", arabic=4, coding=3, vision=True, context=1048576),
        ],
    },
    {
        "id": "cloudflare", "name": "Cloudflare Workers AI", "priority": 30,
        "base_url": "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
        "env_key": "CLOUDFLARE_API_TOKEN",
        "needs_account_id": True,
        "key_hint_ar": "Account ID + API Token بصلاحيات Workers AI من لوحة Cloudflare",
        "quota": {"rpm": None, "rpd": None, "monthly": None,
                  "note_ar": "10,000 Neurons يوميًا مجانًا، تصفّر 00:00 UTC"},
        "models": [
            _m("@cf/meta/llama-3.3-70b-instruct-fp8-fast", arabic=3, coding=4),
            _m("@cf/meta/llama-4-scout-17b-16e-instruct", arabic=3, coding=3),
        ],
    },
    {
        "id": "groq", "name": "Groq", "priority": 40,
        "base_url": "https://api.groq.com/openai/v1",
        "env_key": "GROQ_API_KEY",
        "key_hint_ar": "مفتاح من console.groq.com (Free بدون وسيلة دفع)",
        "quota": {"rpm": 10, "rpd": 100, "monthly": None,
                  "note_ar": "10/دقيقة و100/يوم لكل نموذج رئيسي على Free"},
        "models": [
            _m("openai/gpt-oss-120b", arabic=3, coding=5),
            _m("openai/gpt-oss-20b", arabic=3, coding=4),
        ],
    },
    {
        "id": "openrouter", "name": "OpenRouter", "priority": 50,
        "base_url": "https://openrouter.ai/api/v1",
        "env_key": "OPENROUTER_API_KEY",
        "key_hint_ar": "مفتاح من openrouter.ai بدون شراء رصيد؛ نماذج :free فقط",
        "quota": {"rpm": 20, "rpd": 50, "monthly": None,
                  "note_ar": "20/دقيقة و50/يوم بدون شراء؛ قائمة :free دوّارة"},
        # :free list rotates; verified current 2026-12-31. openrouter/free
        # is OpenRouter's own free router and survives individual removals.
        "models": [
            _m("openrouter/free", arabic=3, coding=4, vision=True, context=200000),
            _m("z-ai/glm-5.3:free", arabic=3, coding=5, context=1048576),
            _m("google/gemma-4-31b-it:free", arabic=4, coding=3, vision=True, context=262144),
        ],
    },
    {
        "id": "cohere", "name": "Cohere", "priority": 60,
        "base_url": "https://api.cohere.com/compatibility/v1",
        "env_key": "COHERE_API_KEY",
        "key_hint_ar": "Trial key من dashboard.cohere.com (للتجربة، 1000 مكالمة/شهر)",
        "quota": {"rpm": 20, "rpd": None, "monthly": 1000,
                  "note_ar": "20/دقيقة لكل نموذج و1000 مكالمة شهريًا على Trial"},
        "models": [
            _m("command-a-03-2025", arabic=4, coding=3, context=256000),
            _m("command-r-plus-08-2024", arabic=4, coding=3, context=128000),
        ],
    },
]
PROVIDER_IDS = [p["id"] for p in PROVIDERS]


def is_free_model(provider_id, model):
    """Cost protection: is this model allowed under Free Providers Only?"""
    if not model.get("free", False):
        return False
    if provider_id == "openrouter":
        mid = str(model.get("id") or "")
        return mid.endswith(":free") or mid == "openrouter/free"
    return True


# ---------------------------------------------------------------------------
# Key storage (DPAPI, same pattern as peacock_nvidia.py)
# ---------------------------------------------------------------------------

def secrets_dir():
    local = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    return Path(local) / "PeacockBridge" / "secrets"


def key_file(provider_id):
    return secrets_dir() / f"{provider_id}-api-key.dpapi"


def _dpapi_unprotect(blob: bytes) -> str:
    if os.name != "nt":
        return ""
    import ctypes
    import ctypes.wintypes

    class _DataBlob(ctypes.Structure):
        _fields_ = [("cbData", ctypes.wintypes.DWORD),
                    ("pbData", ctypes.POINTER(ctypes.c_char))]

    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    in_blob = _DataBlob(len(blob), ctypes.cast(
        ctypes.create_string_buffer(blob, len(blob)),
        ctypes.POINTER(ctypes.c_char)))
    out_blob = _DataBlob()
    if not crypt32.CryptUnprotectData(ctypes.byref(in_blob), None, None,
                                      None, None, 0, ctypes.byref(out_blob)):
        return ""
    try:
        return ctypes.string_at(out_blob.pbData, out_blob.cbData).decode(
            "utf-8", "ignore").strip()
    finally:
        kernel32.LocalFree(out_blob.pbData)


def read_key(provider):
    """Read a provider key. Never logged, never returned by status.

    NVIDIA keeps its existing precedence (env before DPAPI). For the other
    providers the DPAPI file written by set-<provider>-key.ps1 wins, so a
    stale/placeholder environment variable can never shadow the key the
    owner deliberately entered on the laptop (observed 2026-12-31).
    """
    env = (os.environ.get(provider["env_key"]) or "").strip()
    dpapi = ""
    try:
        encoded = key_file(provider["id"]).read_text(encoding="utf-8").strip()
        dpapi = _dpapi_unprotect(base64.b64decode(encoded))
    except Exception:
        dpapi = ""
    if provider["id"] == "nvidia":
        if env:
            return env, "env"
        if dpapi:
            return dpapi, "dpapi"
    else:
        if dpapi:
            return dpapi, "dpapi"
        if env:
            return env, "env"
    return "", ""


# ---------------------------------------------------------------------------
# Task classification (routing input only; content is never stored)
# ---------------------------------------------------------------------------

_CODE_RE = re.compile(
    r"```|\b(def|class|function|import|bug|error|traceback|code|python|"
    r"javascript|typescript|kotlin|java|sql|api|debug|compile)\b|"
    r"كود|برمج|خطأ|دالة|كلاس|تطبيق|موقع", re.I)
_AR_RE = re.compile(r"[\u0600-\u06ff]")
_ARABIC_CHARS_RE = re.compile(
    r"[\u0600-\u06ff\u0750-\u077f\u08a0-\u08ff\ufb50-\ufdff\ufe70-\ufeff]")

# Conservative context sizing. Arabic tokenizes far denser than English in
# every provider tokenizer we route to (~2 chars/token, not ~4), code/JSON
# is denser than prose (~3 chars/token), and the window must also hold the
# system prompt, the tool definitions and the requested output. Estimating
# with len(text)//3 alone undercounted all of that and sent large Arabic
# tool-heavy requests to windows that then rejected them.
ARABIC_CHARS_PER_TOKEN = 2
OTHER_CHARS_PER_TOKEN = 3
MESSAGE_OVERHEAD_TOKENS = 8      # role + delimiters per message
IMAGE_TOKEN_ESTIMATE = 1024      # per image part, provider-dependent
DEFAULT_OUTPUT_RESERVE_TOKENS = 1024   # when no max_tokens is requested
CONTEXT_RESERVE_MIN_TOKENS = 1024      # safety margin on top of the estimate
CONTEXT_RESERVE_FRACTION = 0.05
LARGE_REQUEST_TOKENS = 32768     # above this, prefer the larger window


def _estimate_text_tokens(text):
    if not text:
        return 0
    arabic = len(_ARABIC_CHARS_RE.findall(text))
    other = len(text) - arabic
    return (-(-arabic // ARABIC_CHARS_PER_TOKEN)
            + -(-other // OTHER_CHARS_PER_TOKEN))


def _estimate_json_tokens(value):
    try:
        text = json.dumps(value, ensure_ascii=False, sort_keys=True,
                          default=str)
    except (TypeError, ValueError):
        text = str(value)
    return _estimate_text_tokens(text)


def _output_reserve(body):
    """Tokens the window must keep free for the answer."""
    requested = []
    for key in ("max_tokens", "max_completion_tokens"):
        value = body.get(key)
        if isinstance(value, bool):
            continue
        if isinstance(value, (int, float)) and value > 0 \
                and math.isfinite(value):
            requested.append(int(value))
    return max(requested) if requested else DEFAULT_OUTPUT_RESERVE_TOKENS


def context_reserve(est_tokens):
    """Safety margin above the estimate (tokenizer error grows with size)."""
    return max(CONTEXT_RESERVE_MIN_TOKENS,
               math.ceil(max(0, est_tokens) * CONTEXT_RESERVE_FRACTION))


def classify(body, label=""):
    if not isinstance(body, dict):
        body = {}
    text_parts, vision = [], False
    input_tokens = 0
    # Top-level system/instructions (some callers send them beside messages).
    for key in ("system", "instructions"):
        value = body.get(key)
        if isinstance(value, str) and value:
            text_parts.append(value)
            input_tokens += (_estimate_text_tokens(value)
                             + MESSAGE_OVERHEAD_TOKENS)
        elif value:
            input_tokens += _estimate_json_tokens(value)
    for m in body.get("messages") or []:
        if not isinstance(m, dict):
            input_tokens += _estimate_json_tokens(m)
            continue
        input_tokens += MESSAGE_OVERHEAD_TOKENS
        for key in ("role", "name", "tool_call_id"):
            if m.get(key):
                input_tokens += _estimate_text_tokens(str(m[key]))
        c = m.get("content")
        if isinstance(c, str):
            text_parts.append(c)
            input_tokens += _estimate_text_tokens(c)
        elif isinstance(c, list):
            for part in c:
                if isinstance(part, str):
                    text_parts.append(part)
                    input_tokens += _estimate_text_tokens(part)
                elif isinstance(part, dict):
                    if part.get("type") in ("image_url", "input_image"):
                        vision = True
                        # Fixed charge; the URL/base64 length is not tokens.
                        input_tokens += IMAGE_TOKEN_ESTIMATE
                    elif part.get("text"):
                        text_parts.append(str(part["text"]))
                        input_tokens += _estimate_text_tokens(
                            str(part["text"]))
                    else:
                        # Other part kinds (audio/file/...): count their
                        # shape, not any inline base64 payload.
                        shape = {k: v for k, v in part.items()
                                 if k not in ("data", "image_url", "url",
                                              "file_data")}
                        input_tokens += (_estimate_json_tokens(shape)
                                         + IMAGE_TOKEN_ESTIMATE // 4)
        # Tool calls already in the history occupy the window too.
        for key in ("tool_calls", "function_call"):
            if m.get(key):
                input_tokens += _estimate_json_tokens(m[key])
        if m.get("reasoning_content"):
            input_tokens += _estimate_text_tokens(
                str(m["reasoning_content"]))
    # Tool definitions are resent on every request and are often the
    # largest single block; they must count against the window.
    for key in ("tools", "functions", "tool_choice", "response_format"):
        value = body.get(key)
        if isinstance(value, str):
            input_tokens += _estimate_text_tokens(value)
        elif value:
            input_tokens += _estimate_json_tokens(value)
    text = "\n".join(text_parts)
    output_tokens = _output_reserve(body)
    est_tokens = max(1, input_tokens + output_tokens)
    reserve = context_reserve(est_tokens)
    return {
        "label": label or "",
        "arabic": bool(_AR_RE.search(text)),
        "coding": bool(_CODE_RE.search(text)) or "code" in (label or ""),
        "tools": bool(body.get("tools") or body.get("functions")),
        "vision": vision,
        "stream": bool(body.get("stream")),
        # Total window the request needs: input + requested output.
        "est_tokens": est_tokens,
        "input_tokens": input_tokens,
        "output_tokens": output_tokens,
        "reserve_tokens": reserve,
        "needed_tokens": est_tokens + reserve,
    }


# A context-overflow rejection says the request did not fit this model's
# window; it says nothing about the provider's health or the key. It must
# not count as a provider failure / feed the circuit breaker, and routing
# continues to a strictly larger window. 413 is always this class; a 400
# only when the body actually names the context/token limit (a generic
# 400, e.g. an invalid parameter, still counts as a failure).
_CONTEXT_OVERFLOW_RE = re.compile(
    r"context[_ ]?length[_ ]?exceeded"
    r"|context length"
    r"|maximum context"
    r"|too many tokens"
    r"|token limit (?:exceeded|reached)"
    r"|exceeds? (?:the )?(?:maximum (?:number of )?tokens|context|"
    r"token limit|input (?:token )?limit)"
    r"|input token count exceeds"
    r"|input length.{0,40}exceed"
    r"|(?:input|prompt|request|messages?) (?:is )?too (?:long|large)"
    r"|reduce the length of (?:the )?(?:messages|prompt|input)",
    re.I)


def _is_context_overflow(status, raw):
    if status == 413:
        return True
    if status != 400:
        return False
    text = (raw or b"").decode("utf-8", "ignore") \
        if isinstance(raw, (bytes, bytearray)) else str(raw or "")
    return bool(_CONTEXT_OVERFLOW_RE.search(text))



# ---------------------------------------------------------------------------
# Tool-call normalization / validation.
#
# Structured tool calls are the primary contract. Some free models instead
# print an invocation as assistant text (observed: "shell_execute" plus a
# curl command in chat, 2027-01-01). That text must never reach the user as
# if it were an answer, and it must never be executed merely because it
# resembles a call. The compatibility path below is deliberately narrow:
# the whole visible content must be one invocation (JSON object, a fenced
# JSON object, <tool_call>...</tool_call>, or name({...})), the name must be
# registered for this request (or the one documented shell_execute ->
# laptop_shell alias), and arguments must validate against the registered
# schema's required fields, primitive types and enums. Anything else is a
# provider-format failure and routing fails over.
# ---------------------------------------------------------------------------

_TOOL_ALIASES = {"shell_execute": "laptop_shell"}


def _registered_tools(body):
    """{name: parameters-schema} from OpenAI tools/functions definitions."""
    out = {}
    for item in body.get("tools") or []:
        if not isinstance(item, dict):
            continue
        fn = item.get("function") if isinstance(item.get("function"), dict) else item
        name = str((fn or {}).get("name") or "").strip()
        if name:
            params = (fn or {}).get("parameters")
            out[name] = params if isinstance(params, dict) else {}
    for item in body.get("functions") or []:
        if isinstance(item, dict) and item.get("name"):
            params = item.get("parameters")
            out[str(item["name"])] = params if isinstance(params, dict) else {}
    return out


def _tool_choice_requirement(body):
    """(required_bool, specific_name_or_None)."""
    choice = body.get("tool_choice", body.get("function_call"))
    if choice == "required":
        return True, None
    if isinstance(choice, dict):
        fn = choice.get("function") if isinstance(choice.get("function"), dict) else choice
        name = str((fn or {}).get("name") or "").strip()
        if name:
            return True, name
    return False, None


def _validate_tool_args(name, args, schema):
    if not isinstance(args, dict):
        return False
    props = schema.get("properties") if isinstance(schema, dict) else None
    props = props if isinstance(props, dict) else {}
    for req in (schema.get("required") or []) if isinstance(schema, dict) else []:
        if req not in args or args[req] in (None, ""):
            return False
    types = {"string": str, "integer": int, "number": (int, float),
             "boolean": bool, "object": dict, "array": list}
    for key, value in args.items():
        spec = props.get(key)
        if not isinstance(spec, dict):
            continue
        if "enum" in spec and value not in spec["enum"]:
            return False
        want = types.get(str(spec.get("type") or ""))
        if want is not None:
            if want is int and isinstance(value, bool):
                return False
            if not isinstance(value, want):
                return False
    return True


def _coerce_tool_call(raw, registered, index=0):
    """One structured/legacy call -> normalized call dict, or None."""
    if not isinstance(raw, dict):
        return None
    fn = raw.get("function") if isinstance(raw.get("function"), dict) else raw
    name = str((fn or {}).get("name") or "").strip()
    args = (fn or {}).get("arguments", (fn or {}).get("parameters",
            (fn or {}).get("input", {})))
    if isinstance(args, str):
        try:
            args = json.loads(args) if args.strip() else {}
        except (json.JSONDecodeError, ValueError):
            return None
    if name not in registered and name in _TOOL_ALIASES \
            and _TOOL_ALIASES[name] in registered:
        name = _TOOL_ALIASES[name]
        if isinstance(args, dict) and "tool_title" not in args \
                and "tool_title" in ((registered[name].get("properties") or {})):
            args = dict(args, tool_title="تنفيذ أمر")
    if name not in registered or not _validate_tool_args(
            name, args, registered[name]):
        return None
    call_id = str(raw.get("id") or "").strip() or f"call-peacock-{index}"
    return {"id": call_id, "type": "function",
            "function": {"name": name,
                         "arguments": json.dumps(args, ensure_ascii=False)}}


def _pseudo_tool_call(content, registered):
    """Strict whole-content textual invocation -> normalized call, or None."""
    if not isinstance(content, str) or not registered:
        return None
    text = content.strip()
    if not text or len(text) > 20000:
        return None
    # Optional single code fence around the whole invocation.
    fence = re.fullmatch(r"```(?:json|tool_call)?\s*(.*?)\s*```", text, re.S)
    if fence:
        text = fence.group(1).strip()
    tag = re.fullmatch(r"<tool_call>\s*(.*?)\s*</tool_call>", text, re.S)
    if tag:
        text = tag.group(1).strip()
    candidates = []
    try:
        parsed = json.loads(text)
    except (json.JSONDecodeError, ValueError):
        parsed = None
    if isinstance(parsed, dict):
        candidates.append(parsed)
        # {"tool_calls":[{...}]} printed as text.
        for item in parsed.get("tool_calls") or []:
            candidates.append(item)
    call = re.fullmatch(r"([A-Za-z_][\w-]*)\s*\(\s*(\{.*\})\s*\)", text, re.S)
    if call:
        try:
            candidates.append({"name": call.group(1),
                               "arguments": json.loads(call.group(2))})
        except (json.JSONDecodeError, ValueError):
            pass
    for cand in candidates:
        if not isinstance(cand, dict):
            continue
        name = cand.get("name") or cand.get("tool") or cand.get("function")
        if isinstance(name, dict):
            cand = name
            name = cand.get("name")
        args = cand.get("arguments", cand.get("parameters",
                        cand.get("input", cand.get("args", {}))))
        normalized = _coerce_tool_call(
            {"name": name, "arguments": args}, registered)
        if normalized:
            return normalized
    return None


def normalize_tool_payload(payload, body):
    """Validate/normalize one completion against the requested tools.

    Returns (ok, payload, tool_format, error_kind). tool_format is
    "structured", "compat_text", or "none". When ok is False the caller
    must fail over and must not surface the raw payload to the user.
    """
    registered = _registered_tools(body)
    try:
        choice = payload["choices"][0]
        message = choice["message"]
    except (KeyError, IndexError, TypeError):
        return False, payload, "none", "malformed"
    if not isinstance(message, dict):
        return False, payload, "none", "malformed"
    content = message.get("content")
    if isinstance(content, list):
        content = "".join(str(part.get("text") or "")
                          for part in content if isinstance(part, dict))
        message["content"] = content
    elif content is None:
        content = ""
    elif not isinstance(content, str):
        content = str(content)
        message["content"] = content
    if not registered:
        return True, payload, "none", ""
    raw_calls = message.get("tool_calls")
    if not raw_calls and isinstance(message.get("function_call"), dict):
        raw_calls = [message["function_call"]]
    required, specific = _tool_choice_requirement(body)
    if raw_calls:
        if not isinstance(raw_calls, list):
            return False, payload, "structured", "invalid_tool_call"
        normalized = []
        seen_ids = set()
        for i, raw in enumerate(raw_calls):
            call = _coerce_tool_call(raw, registered, i)
            if call is None:
                return False, payload, "structured", "invalid_tool_call"
            if call["id"] in seen_ids:
                call["id"] = f"{call['id']}-{i}"
            seen_ids.add(call["id"])
            normalized.append(call)
        if specific and not any(c["function"]["name"] == specific
                                for c in normalized):
            return False, payload, "structured", "tool_choice_unsatisfied"
        message["tool_calls"] = normalized
        message.pop("function_call", None)
        choice["finish_reason"] = "tool_calls"
        return True, payload, "structured", ""
    pseudo = _pseudo_tool_call(content, registered)
    if pseudo is not None:
        if specific and pseudo["function"]["name"] != specific:
            return False, payload, "compat_text", "tool_choice_unsatisfied"
        message["content"] = ""
        message["tool_calls"] = [pseudo]
        choice["finish_reason"] = "tool_calls"
        return True, payload, "compat_text", ""
    if required:
        return False, payload, "none", "tool_choice_unsatisfied"
    return True, payload, "none", ""


class GatewayError(Exception):
    def __init__(self, message, status=502, attempts=None):
        super().__init__(message)
        self.status = status
        self.attempts = attempts or []


class _TransportFailure(Exception):
    def __init__(self, kind, detail=""):
        super().__init__(kind)
        self.kind = kind          # timeout | connection
        self.detail = detail


# ---------------------------------------------------------------------------
# The gateway
# ---------------------------------------------------------------------------

class UniversalGateway:
    def __init__(self, base_dir=None, transport=None, stream_transport=None,
                 key_reader=None, clock=None, sleep=None, providers=None):
        self.dir = Path(base_dir) if base_dir else Path(__file__).resolve().parent
        self.config_path = self.dir / "peacock-gateway-config.json"
        self.state_path = self.dir / "peacock-gateway-state.json"
        self.usage_path = self.dir / "peacock-gateway-usage.jsonl"
        self.providers = copy.deepcopy(providers or PROVIDERS)
        self._transport = transport or self._urllib_transport
        self._stream_transport = stream_transport or self._urllib_stream
        self._key_reader = key_reader or read_key
        self._clock = clock or time.time
        self._sleep = sleep or time.sleep
        self._lock = threading.RLock()
        self._dedup = {}          # request_id -> {hash, event, result, ts}
        self.config = self._load_json(self.config_path, {})
        self.config.setdefault("free_only", True)
        self.config.setdefault("disabled", {})        # provider -> True (manual)
        self.config.setdefault("timeout_s", 300)
        self.config.setdefault("max_attempts", 8)
        self.state = self._load_json(self.state_path, {})
        self.state.setdefault("providers", {})
        self.state.setdefault("current", None)        # {provider, model, ts}
        for p in self.providers:
            self._pstate(p["id"])

    # -- persistence -------------------------------------------------------
    @staticmethod
    def _load_json(path, default):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else default
        except Exception:
            return default

    def _save(self, path, data):
        try:
            tmp = path.with_suffix(path.suffix + ".tmp")
            tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2),
                           encoding="utf-8")
            tmp.replace(path)
        except OSError:
            pass

    def _save_config(self):
        self._save(self.config_path, self.config)

    def _save_state(self):
        self._save(self.state_path, self.state)

    def _pstate(self, pid):
        st = self.state["providers"].setdefault(pid, {})
        st.setdefault("success", 0)
        st.setdefault("failure", 0)
        st.setdefault("consecutive_failures", 0)
        st.setdefault("latency_total_s", 0.0)
        st.setdefault("last_checked", None)
        st.setdefault("last_error", None)       # {kind, status, ts}
        st.setdefault("auth_disabled", None)    # {status, ts, reason_ar}
        st.setdefault("circuit_open_until", 0)
        st.setdefault("quota", {})              # day/month counters + headers
        st.setdefault("minute", [])             # request timestamps (rpm)
        return st

    def _log_usage(self, record):
        """Owner technical log: provider/model per request, no content."""
        try:
            with self.usage_path.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps(record, ensure_ascii=False) + "\n")
        except OSError:
            pass

    # -- registry / models --------------------------------------------------
    def provider(self, pid):
        for p in self.providers:
            if p["id"] == pid:
                return p
        return None

    def models_for(self, provider):
        override = (self.config.get("models") or {}).get(provider["id"])
        if isinstance(override, list) and override:
            models = []
            for item in override:
                if isinstance(item, str):
                    models.append(_m(item))
                elif isinstance(item, dict) and item.get("id"):
                    base = _m(item["id"])
                    base.update({k: v for k, v in item.items()
                                 if k != "capabilities"})
                    base["capabilities"].update(item.get("capabilities") or {})
                    models.append(base)
            if models:
                return models
        models = copy.deepcopy(provider["models"])
        dyn = provider.get("dynamic_models_file")
        if dyn:
            # NVIDIA: the free selector's verified candidate list, active
            # model first. Only ids it wrote are used, nothing invented.
            try:
                state = self._load_json(self.dir / dyn, {})
                cands = [str(c) for c in state.get("candidates", []) if c]
            except Exception:
                cands = []
            active = ""
            try:
                active = str(self._load_json(
                    self.dir / provider["active_model_file"], {}
                ).get("model") or "")
            except Exception:
                pass
            ordered = ([active] if active else []) + \
                [c for c in cands if c != active]
            if ordered:
                known = {m["id"]: m for m in models}
                models = [known.get(mid) or _m(mid, arabic=3, coding=3)
                          for mid in ordered]
        return models

    def base_url(self, provider):
        # Owner config may override an endpoint (e.g. a local mock in
        # tests); the config file lives beside the bridge on the laptop.
        override = (self.config.get("base_urls") or {}).get(provider["id"])
        url = override or provider["base_url"]
        if "{account_id}" in url:
            account = (os.environ.get("CLOUDFLARE_ACCOUNT_ID") or
                       self.config.get("cloudflare_account_id") or "").strip()
            if not account:
                return ""
            url = url.replace("{account_id}", account)
        return url.rstrip("/")

    # -- quota --------------------------------------------------------------
    def _quota_keys(self):
        now = datetime.fromtimestamp(self._clock(), timezone.utc)
        return now.strftime("%Y-%m-%d"), now.strftime("%Y-%m")

    def _quota_used(self, pid):
        day, month = self._quota_keys()
        q = self._pstate(pid)["quota"]
        return (q.get("day") if q.get("day_key") == day else None) or \
            {"requests": 0, "tokens": 0}, \
            (q.get("month") if q.get("month_key") == month else None) or \
            {"requests": 0, "tokens": 0}

    def _quota_record(self, pid, tokens, headers):
        day, month = self._quota_keys()
        st = self._pstate(pid)
        q = st["quota"]
        if q.get("day_key") != day:
            q["day_key"], q["day"] = day, {"requests": 0, "tokens": 0}
        if q.get("month_key") != month:
            q["month_key"], q["month"] = month, {"requests": 0, "tokens": 0}
        for bucket in (q["day"], q["month"]):
            bucket["requests"] += 1
            bucket["tokens"] += int(tokens or 0)
        # Official rate-limit headers, when the provider sends them.
        official = {}
        for name, value in (headers or {}).items():
            low = str(name).lower()
            if "ratelimit" in low or low in ("retry-after",):
                official[low] = str(value)[:40]
        if official:
            q["official_headers"] = official
            q["official_headers_ts"] = self._clock()
        now = self._clock()
        st["minute"] = [t for t in st["minute"] if now - t < 60] + [now]

    def quota_status(self, provider):
        pid = provider["id"]
        day, month = self._quota_used(pid)
        limits = provider.get("quota") or {}
        now = self._clock()
        minute = [t for t in self._pstate(pid)["minute"] if now - t < 60]
        warnings, exhausted = [], False
        for label, used, limit in (
                ("دقيقة", len(minute), limits.get("rpm")),
                ("يوم", day["requests"], limits.get("rpd")),
                ("شهر", month["requests"], limits.get("monthly"))):
            if limit:
                if used >= limit:
                    exhausted = True
                    warnings.append(f"حصة ال{label} نفدت محليًا ({used}/{limit})")
                elif used >= 0.8 * limit:
                    warnings.append(f"قرب نفاد حصة ال{label} ({used}/{limit})")
        return {
            "day_requests": day["requests"], "day_tokens": day["tokens"],
            "month_requests": month["requests"],
            "minute_requests": len(minute),
            "limits": limits, "exhausted_local": exhausted,
            "warnings_ar": warnings,
            "official_headers": self._pstate(pid)["quota"].get(
                "official_headers") or {},
        }

    # -- routing -------------------------------------------------------------
    def _provider_blocked(self, provider):
        """(blocked, reason_ar, key_present, key_source)"""
        pid = provider["id"]
        st = self._pstate(pid)
        key, source = self._key_reader(provider)
        if self.config.get("disabled", {}).get(pid):
            return True, "معطّل يدويًا من صفحة الإدارة", bool(key), source
        if st.get("auth_disabled"):
            return True, st["auth_disabled"].get(
                "reason_ar", "موقوف بسبب رفض المفتاح"), bool(key), source
        if not key:
            return True, "لا مفتاح: شغّل سكربت الإدخال على اللاب", False, ""
        if not self.base_url(provider):
            return True, "ناقص Account ID", True, source
        if st.get("circuit_open_until", 0) > self._clock():
            return True, "قاطع الحماية مفتوح مؤقتًا بعد فشل متكرر", True, source
        if self.quota_status(provider)["exhausted_local"]:
            return True, "الحصة المحلية المعروفة نفدت", True, source
        return False, "", True, source

    def candidates(self, task):
        """Ordered [(provider, model)] the router would try for this task.

        Only models whose context window holds estimate+reserve are
        eligible. For a large request the larger window is preferred
        (log-scaled, so 1M clearly beats 128k but does not grow without
        bound); small requests keep the priority/capability order.
        """
        free_only = bool(self.config.get("free_only", True))
        est_tokens = int(task.get("est_tokens") or 0)
        reserve = task.get("reserve_tokens")
        reserve = context_reserve(est_tokens) if reserve is None \
            else int(reserve)
        needed = est_tokens + reserve
        large = needed >= LARGE_REQUEST_TOKENS
        scored = []
        for provider in self.providers:
            blocked, _reason, _key, _src = self._provider_blocked(provider)
            if blocked:
                continue
            st = self._pstate(provider["id"])
            total = st["success"] + st["failure"]
            health = (st["success"] / total) if total else 0.8
            avg_latency = (st["latency_total_s"] / st["success"]
                           if st["success"] else 5.0)
            quota = self.quota_status(provider)
            for idx, model in enumerate(self.models_for(provider)):
                if free_only and not is_free_model(provider["id"], model):
                    continue
                caps = model["capabilities"]
                if task.get("vision") and not caps.get("vision"):
                    continue
                if task.get("tools") and not caps.get("tools"):
                    continue
                if task.get("stream") and not caps.get("streaming"):
                    continue
                context = int(caps.get("context") or 0)
                if context < needed:
                    continue
                score = -provider["priority"] - idx * 2
                if task.get("arabic"):
                    score += caps.get("arabic", 0) * 2
                if task.get("coding"):
                    score += caps.get("coding", 0) * 2
                if large and context > 0:
                    # 64k: -12, 128k: 0, 256k: +12, 1M: +36.
                    score += 12 * math.log2(context / 131072)
                score += health * 10 - min(avg_latency, 60) / 10
                if quota["warnings_ar"]:
                    score -= 15
                scored.append((score, provider, model))
        scored.sort(key=lambda item: -item[0])
        return [(p, m) for _s, p, m in scored]

    # -- transport ------------------------------------------------------------
    def _urllib_transport(self, provider, model, body, key, timeout):
        req = urllib.request.Request(
            self.base_url(provider) + "/chat/completions",
            data=json.dumps(body, ensure_ascii=False).encode(),
            headers={"Content-Type": "application/json",
                     "User-Agent": USER_AGENT,
                     "Authorization": "Bearer " + key},
            method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers or {}), exc.read()
        except (TimeoutError, urllib.error.URLError) as exc:
            reason = getattr(exc, "reason", exc)
            kind = "timeout" if isinstance(
                reason, (TimeoutError,)) or "timed out" in str(reason).lower() \
                else "connection"
            raise _TransportFailure(kind, str(reason)[:160])

    def _urllib_stream(self, provider, model, body, key, timeout):
        req = urllib.request.Request(
            self.base_url(provider) + "/chat/completions",
            data=json.dumps(body, ensure_ascii=False).encode(),
            headers={"Content-Type": "application/json",
                     "User-Agent": USER_AGENT,
                     "Authorization": "Bearer " + key},
            method="POST")
        try:
            resp = urllib.request.urlopen(req, timeout=timeout)
            return resp.status, dict(resp.headers), resp
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers or {}), exc
        except (TimeoutError, urllib.error.URLError) as exc:
            reason = getattr(exc, "reason", exc)
            kind = "timeout" if "timed out" in str(reason).lower() \
                else "connection"
            raise _TransportFailure(kind, str(reason)[:160])

    # -- outcome bookkeeping ---------------------------------------------------
    def _record_success(self, provider, model, latency, tokens, headers):
        st = self._pstate(provider["id"])
        st["success"] += 1
        st["consecutive_failures"] = 0
        st["latency_total_s"] += latency
        st["last_checked"] = self._clock()
        st["last_error"] = None
        # A proven-good call clears an earlier auth stop / open circuit.
        st["auth_disabled"] = None
        st["circuit_open_until"] = 0
        self._quota_record(provider["id"], tokens, headers)
        self.state["current"] = {"provider": provider["id"],
                                 "model": model["id"], "ts": self._clock()}
        self._save_state()

    def _record_failure(self, provider, kind, status=None, headers=None):
        st = self._pstate(provider["id"])
        st["failure"] += 1
        st["consecutive_failures"] += 1
        st["last_checked"] = self._clock()
        st["last_error"] = {"kind": kind, "status": status,
                            "ts": self._clock()}
        if status in AUTH_STATUSES:
            st["auth_disabled"] = {
                "status": status, "ts": self._clock(),
                "reason_ar": f"المزوّد رفض المفتاح ({status}) فأُوقف حتى "
                             "يُصلح المفتاح ويُعاد تفعيله من صفحة الإدارة"}
        elif st["consecutive_failures"] >= 5:
            # Circuit breaker: cool down, then a single probe decides.
            st["circuit_open_until"] = self._clock() + 60
            st["consecutive_failures"] = 0
        self._quota_record(provider["id"], 0, headers)
        self._save_state()

    @staticmethod
    def _context_of(model):
        return int((model.get("capabilities") or {}).get("context") or 0)

    def _has_more(self, cands, idx, made, max_attempts, context_floor=0):
        """Another attempt is possible: budget left and a later candidate
        above the context floor (after an overflow, only a strictly larger
        window may be tried)."""
        return made < max_attempts and any(
            self._context_of(m) > context_floor for _p, m in cands[idx + 1:])

    @staticmethod
    def _retry_after(headers):
        try:
            return min(float((headers or {}).get("Retry-After") or
                             (headers or {}).get("retry-after") or 0), 30.0)
        except (TypeError, ValueError):
            return 0.0

    def _backoff(self, attempt, headers=None):
        # An explicit Retry-After (even 0) is the provider's own instruction.
        if headers and any(str(k).lower() == "retry-after" for k in headers):
            delay = self._retry_after(headers)
        else:
            delay = min(0.5 * (2 ** attempt), 8.0)
        delay += random.uniform(0, 0.25)
        if delay > 0:
            self._sleep(delay)

    # -- dedup ------------------------------------------------------------------
    def _dedup_begin(self, request_id, body):
        if not request_id:
            return None, None
        digest = hashlib.sha256(json.dumps(
            body, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
        with self._lock:
            now = self._clock()
            self._dedup = {k: v for k, v in self._dedup.items()
                           if now - v["ts"] < 600}
            entry = self._dedup.get(request_id)
            if entry is not None:
                if entry["hash"] != digest:
                    raise GatewayError(
                        "request id reused with a different body", status=409)
                return entry, False
            entry = {"hash": digest, "event": threading.Event(),
                     "result": None, "error": None, "ts": now}
            self._dedup[request_id] = entry
            return entry, True

    # -- main entry: non-streaming ---------------------------------------------
    def chat(self, body, label="", request_id=None, timeout=None):
        """Run one chat completion through the gateway.

        Returns (payload_dict, meta). payload["model"] is always the unified
        identity; meta carries the real provider/model for the owner log.
        Raises GatewayError with a provider-free message on total failure.
        """
        entry, owner = self._dedup_begin(request_id, body)
        if entry is not None and not owner:
            entry["event"].wait(timeout=900)
            if entry["error"] is not None:
                raise entry["error"]
            if entry["result"] is not None:
                payload, meta = entry["result"]
                return copy.deepcopy(payload), dict(meta, deduped=True)
        try:
            result = self._chat_once(body, label, request_id, timeout)
        except BaseException as exc:
            if entry is not None:
                entry["error"] = exc
                entry["event"].set()
            raise
        if entry is not None:
            entry["result"] = result
            entry["event"].set()
        return result

    def _chat_once(self, body, label, request_id, timeout):
        task = classify(body, label)
        task["stream"] = False
        cands = self.candidates(task)
        if not cands:
            raise GatewayError(
                "لا مزوّد مجاني متاح الآن. راجع صفحة إدارة المزوّدين على اللاب.",
                status=503)
        timeout = timeout or float(self.config.get("timeout_s", 300))
        deadline = self._clock() + timeout
        max_attempts = int(self.config.get("max_attempts", 8))
        attempts, last_status = [], 502
        made = 0                # actual upstream attempts (budget)
        context_floor = 0       # after an overflow: only larger windows
        for idx, (provider, model) in enumerate(cands):
            if made >= max_attempts:
                break
            if self._context_of(model) <= context_floor:
                continue
            key, _src = self._key_reader(provider)
            if not key:
                continue
            made += 1
            attempt = made - 1
            upstream_body = copy.deepcopy(body)
            upstream_body["model"] = model["id"]
            upstream_body["stream"] = False
            # Provider-specific knobs other providers may reject.
            for knob in ("chat_template_kwargs", "cache_prompt", "_rag_ids",
                         "_memory_ids"):
                upstream_body.pop(knob, None)
            remaining = deadline - self._clock()
            if remaining <= 0:
                last_status = 504
                break
            started = self._clock()
            try:
                status, headers, raw = self._transport(
                    provider, model, upstream_body, key, remaining)
            except _TransportFailure as exc:
                latency = self._clock() - started
                self._record_failure(provider, exc.kind)
                attempts.append({"provider": provider["id"],
                                 "model": model["id"], "error": exc.kind})
                self._log_usage(self._usage(request_id, label, provider,
                                            model, exc.kind, latency, 0))
                last_status = 504 if exc.kind == "timeout" else 502
                if self._has_more(cands, idx, made, max_attempts,
                                  context_floor):
                    self._backoff(attempt)
                continue
            latency = self._clock() - started
            if status == 200:
                try:
                    payload = json.loads(raw or b"{}")
                    message = payload["choices"][0]["message"]
                    content = message.get("content") or ""
                    if isinstance(content, list):
                        content = "".join(
                            str(part.get("text") or "") for part in content
                            if isinstance(part, dict))
                    tool_calls = message.get("tool_calls") or (
                        [message["function_call"]]
                        if isinstance(message.get("function_call"), dict)
                        else None)
                except Exception:
                    payload, content, tool_calls = None, "", None
                tool_format = "none"
                if payload is not None and _registered_tools(body):
                    ok, payload, tool_format, tool_error = \
                        normalize_tool_payload(payload, body)
                    if not ok:
                        # Invalid/unregistered/missing tool call: a format
                        # failure of this model. Never surface the raw
                        # invocation text; fail over to the next candidate.
                        self._record_failure(provider, "tool_format",
                                             status=200, headers=headers)
                        attempts.append({"provider": provider["id"],
                                         "model": model["id"],
                                         "error": tool_error})
                        self._log_usage(self._usage(
                            request_id, label, provider, model,
                            "tool_format", latency, 0))
                        last_status = 502
                        if self._has_more(cands, idx, made, max_attempts,
                                          context_floor):
                            self._backoff(attempt, headers)
                        continue
                    message = payload["choices"][0]["message"]
                    content = message.get("content") or ""
                    tool_calls = message.get("tool_calls")
                if payload is not None and (str(content).strip() or tool_calls):
                    tokens = (payload.get("usage") or {}).get("total_tokens", 0)
                    self._record_success(provider, model, latency, tokens,
                                         headers)
                    payload["model"] = UNIFIED_MODEL
                    payload.pop("provider", None)
                    self._strip_reasoning(payload)
                    meta = {"provider": provider["id"], "model": model["id"],
                            "latency_s": round(latency, 2),
                            "attempts": attempts,
                            "tool_format": tool_format,
                            "request_id": request_id}
                    self._log_usage(self._usage(
                        request_id, label, provider, model, "ok", latency,
                        tokens))
                    return payload, meta
                # Empty answer (thinking ate the budget): try next candidate.
                self._record_failure(provider, "empty", status=200,
                                     headers=headers)
                attempts.append({"provider": provider["id"],
                                 "model": model["id"], "error": "empty"})
                last_status = 502
                continue
            # Non-200. Some providers (Gemini) report a bad key as
            # 400 API_KEY_INVALID instead of 401: treat that as auth.
            auth_like = status in AUTH_STATUSES or (
                status == 400 and b"api key" in (raw or b"").lower())
            if not auth_like and _is_context_overflow(status, raw):
                # The request did not fit this window. Not a provider
                # failure: no failure/consecutive count, no circuit, no
                # quota charge. Continue at once to a strictly larger
                # window, skipping every candidate that is not larger.
                context_floor = max(context_floor, self._context_of(model))
                attempts.append({"provider": provider["id"],
                                 "model": model["id"], "status": status,
                                 "error": "context_overflow"})
                self._log_usage(self._usage(
                    request_id, label, provider, model, "context_overflow",
                    latency, 0))
                last_status = 502
                continue
            self._record_failure(
                provider, "auth" if auth_like else "http",
                status=401 if auth_like and status == 400 else status,
                headers=headers)
            attempts.append({"provider": provider["id"], "model": model["id"],
                             "status": status})
            self._log_usage(self._usage(request_id, label, provider, model,
                                        f"http_{status}", latency, 0))
            last_status = status if status in FAILOVER_STATUSES else 502
            if status in FAILOVER_STATUSES or status in AUTH_STATUSES \
                    or status in (400, 404, 422):
                # 400/404/422: this model rejected the shape; another model
                # may accept it. Auth: provider now disabled, move on.
                if self._has_more(cands, idx, made, max_attempts,
                                  context_floor):
                    self._backoff(attempt, headers)
                continue
            break
        if attempts and all(a.get("error") == "context_overflow"
                            for a in attempts):
            raise GatewayError(
                "الطلب أكبر من نافذة السياق المتاحة عند المزوّدين "
                "المجانيين الآن. قصّر المحادثة أو قسّم الطلب وحاول مجددًا.",
                status=502, attempts=attempts)
        raise GatewayError(
            "المزوّدون المجانيون لم يردّوا الآن. حاول بعد قليل.",
            status=last_status if last_status in FAILOVER_STATUSES else 502,
            attempts=attempts)

    def _usage(self, request_id, label, provider, model, outcome, latency,
               tokens):
        return {"ts": datetime.fromtimestamp(
                    self._clock(), timezone.utc).isoformat(),
                "request_id": request_id, "label": label,
                "provider": provider["id"], "model": model["id"],
                "outcome": outcome, "latency_s": round(latency, 2),
                "tokens": int(tokens or 0)}

    # -- main entry: streaming ---------------------------------------------------
    def stream_chat(self, body, label="", request_id=None, timeout=None):
        """Return (byte_iterator, meta). Failover happens only before the
        first byte; once bytes flow, the stream is never replayed."""
        task = classify(body, label)
        task["stream"] = True
        cands = self.candidates(task)
        if not cands:
            raise GatewayError(
                "لا مزوّد مجاني متاح الآن. راجع صفحة إدارة المزوّدين على اللاب.",
                status=503)
        timeout = timeout or float(self.config.get("timeout_s", 300))
        deadline = self._clock() + timeout
        max_attempts = int(self.config.get("max_attempts", 8))
        attempts = []
        made = 0
        context_floor = 0       # after an overflow: only larger windows
        for idx, (provider, model) in enumerate(cands):
            if made >= max_attempts:
                break
            if self._context_of(model) <= context_floor:
                continue
            key, _src = self._key_reader(provider)
            if not key:
                continue
            made += 1
            attempt = made - 1
            upstream_body = copy.deepcopy(body)
            upstream_body["model"] = model["id"]
            upstream_body["stream"] = True
            for knob in ("chat_template_kwargs", "cache_prompt", "_rag_ids",
                         "_memory_ids"):
                upstream_body.pop(knob, None)
            remaining = deadline - self._clock()
            if remaining <= 0:
                break
            started = self._clock()
            try:
                status, headers, resp = self._stream_transport(
                    provider, model, upstream_body, key, remaining)
            except _TransportFailure as exc:
                self._record_failure(provider, exc.kind)
                attempts.append({"provider": provider["id"],
                                 "model": model["id"], "error": exc.kind})
                if self._has_more(cands, idx, made, max_attempts,
                                  context_floor):
                    self._backoff(attempt)
                continue
            if status != 200:
                try:
                    raw = resp.read()
                except Exception:
                    raw = b""
                if isinstance(raw, str):
                    raw = raw.encode()
                auth_like = status in AUTH_STATUSES or (
                    status == 400 and b"api key" in (raw or b"").lower())
                if not auth_like and _is_context_overflow(status, raw):
                    # Same rule as the non-streaming path: not a provider
                    # failure, no circuit, continue to a larger window.
                    context_floor = max(context_floor,
                                        self._context_of(model))
                    attempts.append({"provider": provider["id"],
                                     "model": model["id"], "status": status,
                                     "error": "context_overflow"})
                    self._log_usage(self._usage(
                        request_id, label, provider, model,
                        "context_overflow", self._clock() - started, 0))
                    continue
                self._record_failure(
                    provider, "auth" if auth_like else "http",
                    status=401 if auth_like and status == 400 else status,
                    headers=headers)
                attempts.append({"provider": provider["id"],
                                 "model": model["id"], "status": status})
                if self._has_more(cands, idx, made, max_attempts,
                                  context_floor):
                    self._backoff(attempt, headers)
                continue
            latency = self._clock() - started
            if _registered_tools(body):
                # Validate before the first byte: collect, normalize, and
                # only then emit a clean SSE stream. An invalid call fails
                # over here instead of leaking into the chat.
                payload = self._collect_stream_payload(resp)
                ok, payload, tool_format, tool_error = \
                    normalize_tool_payload(payload, body)
                message = payload["choices"][0]["message"]
                if not ok or not (str(message.get("content") or "").strip()
                                  or message.get("tool_calls")):
                    self._record_failure(provider, "tool_format",
                                         status=200, headers=headers)
                    attempts.append({"provider": provider["id"],
                                     "model": model["id"],
                                     "error": tool_error or "empty"})
                    self._log_usage(self._usage(
                        request_id, label, provider, model,
                        "tool_format", latency, 0))
                    if self._has_more(cands, idx, made, max_attempts,
                                      context_floor):
                        self._backoff(attempt, headers)
                    continue
                tokens = (payload.get("usage") or {}).get("total_tokens", 0)
                self._record_success(provider, model, latency, tokens,
                                     headers)
                self._log_usage(self._usage(request_id, label, provider,
                                            model, "ok_stream", latency,
                                            tokens))
                meta = {"provider": provider["id"], "model": model["id"],
                        "latency_s": round(latency, 2), "attempts": attempts,
                        "tool_format": tool_format,
                        "request_id": request_id}
                return self._payload_to_sse(payload), meta
            self._record_success(provider, model, latency, 0, headers)
            self._log_usage(self._usage(request_id, label, provider, model,
                                        "ok_stream", latency, 0))
            meta = {"provider": provider["id"], "model": model["id"],
                    "latency_s": round(latency, 2), "attempts": attempts,
                    "request_id": request_id}
            return self._rewrite_stream(resp), meta
        if attempts and all(a.get("error") == "context_overflow"
                            for a in attempts):
            raise GatewayError(
                "الطلب أكبر من نافذة السياق المتاحة عند المزوّدين "
                "المجانيين الآن. قصّر المحادثة أو قسّم الطلب وحاول مجددًا.",
                status=502, attempts=attempts)
        raise GatewayError("المزوّدون المجانيون لم يردّوا الآن. حاول بعد قليل.",
                           status=502, attempts=attempts)

    @staticmethod
    def _strip_reasoning(payload):
        """Remove reasoning fields from a client-bound payload in place.

        Provider thinking (reasoning_content / reasoning) is internal:
        it must never reach the phone, in message or delta, streaming
        or not. Returns the payload for chaining."""
        if isinstance(payload, dict):
            for key in ("reasoning_content", "reasoning"):
                payload.pop(key, None)
            usage = payload.get("usage")
            if isinstance(usage, dict):
                details = usage.get("completion_tokens_details")
                if isinstance(details, dict):
                    details.pop("reasoning_tokens", None)
            for choice in payload.get("choices") or []:
                if isinstance(choice, dict):
                    for part in (choice.get("message"), choice.get("delta")):
                        if isinstance(part, dict):
                            part.pop("reasoning_content", None)
                            part.pop("reasoning", None)
        return payload

    @staticmethod
    def _collect_stream_payload(resp):
        """Reassemble one SSE stream into a completion payload.

        Used only when tools are registered: the stream is validated and
        normalized before any byte reaches the phone, so a textual pseudo
        invocation or an invalid structured call can fail over instead of
        leaking raw protocol text into the chat. Handles delta.tool_calls
        (keyed by index, arguments in fragments), a final message.tool_calls,
        and legacy delta/message function_call.
        """
        content, reasoning = [], []
        calls = {}
        finish, usage, payload_id = None, {}, "chatcmpl-peacock"
        buffer = b""
        lines = []
        try:
            while True:
                chunk = resp.read(8192)
                if not chunk:
                    break
                buffer += chunk
                while b"\n" in buffer:
                    line, buffer = buffer.split(b"\n", 1)
                    lines.append(line)
            if buffer:
                lines.append(buffer)
        finally:
            try:
                resp.close()
            except Exception:
                pass
        for line in lines:
            text = line.strip()
            if not text.startswith(b"data:"):
                continue
            data = text[5:].strip()
            if data in (b"[DONE]", b""):
                continue
            try:
                event = json.loads(data)
            except Exception:
                continue
            if not isinstance(event, dict):
                continue
            payload_id = event.get("id") or payload_id
            if isinstance(event.get("usage"), dict):
                usage = event["usage"]
            choices = event.get("choices") or []
            if not choices or not isinstance(choices[0], dict):
                continue
            choice = choices[0]
            if choice.get("finish_reason"):
                finish = choice["finish_reason"]
            delta = choice.get("delta") if isinstance(
                choice.get("delta"), dict) else {}
            message = choice.get("message") if isinstance(
                choice.get("message"), dict) else {}
            for source in (delta, message):
                piece = source.get("content")
                if isinstance(piece, str) and piece:
                    # A final message repeats the whole content; only take
                    # it when no deltas were seen.
                    if source is delta or not content:
                        content.append(piece)
                rc = source.get("reasoning_content") or source.get("reasoning")
                if isinstance(rc, str) and rc and source is delta:
                    reasoning.append(rc)
                raw_calls = source.get("tool_calls")
                if isinstance(raw_calls, list):
                    for pos, raw in enumerate(raw_calls):
                        if not isinstance(raw, dict):
                            continue
                        idx = raw.get("index", pos)
                        acc = calls.setdefault(idx, {
                            "id": "", "type": "function",
                            "function": {"name": "", "arguments": ""}})
                        if raw.get("id"):
                            acc["id"] = str(raw["id"])
                        fn = raw.get("function") if isinstance(
                            raw.get("function"), dict) else {}
                        if fn.get("name"):
                            acc["function"]["name"] = str(fn["name"])
                        args = fn.get("arguments")
                        if isinstance(args, str) and args:
                            # Final-message arguments are whole, delta
                            # arguments are fragments.
                            if source is message:
                                acc["function"]["arguments"] = args
                            else:
                                acc["function"]["arguments"] += args
                        elif isinstance(args, dict):
                            acc["function"]["arguments"] = json.dumps(args)
                legacy = source.get("function_call")
                if isinstance(legacy, dict) and legacy.get("name"):
                    acc = calls.setdefault(0, {
                        "id": "", "type": "function",
                        "function": {"name": "", "arguments": ""}})
                    acc["function"]["name"] = str(legacy["name"])
                    args = legacy.get("arguments")
                    if isinstance(args, str) and args:
                        if source is message:
                            acc["function"]["arguments"] = args
                        else:
                            acc["function"]["arguments"] += args
        message = {"role": "assistant", "content": "".join(content)}
        # reasoning collected above is deliberately dropped: provider
        # thinking never reaches the client (see _strip_reasoning).
        ordered = [calls[k] for k in sorted(calls, key=lambda k: str(k))]
        if ordered:
            message["tool_calls"] = ordered
        return {"id": payload_id, "object": "chat.completion",
                "model": UNIFIED_MODEL,
                "choices": [{"index": 0, "message": message,
                             "finish_reason": finish or (
                                 "tool_calls" if ordered else "stop")}],
                "usage": usage}

    @staticmethod
    def _payload_to_sse(payload):
        choice = (payload.get("choices") or [{}])[0]
        message = choice.get("message") or {}
        delta = {"role": "assistant"}
        if message.get("content"):
            delta["content"] = message["content"]
        if message.get("tool_calls"):
            delta["tool_calls"] = [
                dict(call, index=i)
                for i, call in enumerate(message["tool_calls"])]
        chunk = {"id": payload.get("id") or "chatcmpl-peacock",
                 "object": "chat.completion.chunk", "model": UNIFIED_MODEL,
                 "choices": [{"index": 0, "delta": delta,
                              "finish_reason": choice.get("finish_reason")
                              or "stop"}]}
        if payload.get("usage"):
            chunk["usage"] = payload["usage"]
        return iter([(b"data: " + json.dumps(
            chunk, ensure_ascii=False).encode() + b"\n\ndata: [DONE]\n\n")])

    @staticmethod
    def _rewrite_stream(resp):
        """Yield SSE bytes with the unified model identity only."""
        buffer = b""
        try:
            while True:
                chunk = resp.read(8192)
                if not chunk:
                    break
                buffer += chunk
                while b"\n" in buffer:
                    line, buffer = buffer.split(b"\n", 1)
                    yield UniversalGateway._rewrite_sse_line(line) + b"\n"
            if buffer:
                yield UniversalGateway._rewrite_sse_line(buffer)
        finally:
            try:
                resp.close()
            except Exception:
                pass

    @staticmethod
    def _rewrite_sse_line(line: bytes) -> bytes:
        stripped = line.strip()
        if not stripped.startswith(b"data:"):
            return line
        data = stripped[5:].strip()
        if data in (b"[DONE]", b""):
            return line
        try:
            payload = json.loads(data)
        except Exception:
            return line
        if isinstance(payload, dict):
            payload["model"] = UNIFIED_MODEL
            payload.pop("provider", None)
            UniversalGateway._strip_reasoning(payload)
            return b"data: " + json.dumps(
                payload, ensure_ascii=False).encode()
        return line

    # -- status / admin ------------------------------------------------------------
    def public_status(self):
        """What a phone may see: general state, no provider names."""
        ready = any(not self._provider_blocked(p)[0] for p in self.providers)
        return {"model": UNIFIED_MODEL, "display_name": DISPLAY_NAME,
                "ready": ready,
                "free_only": bool(self.config.get("free_only", True))}

    def status(self):
        """Owner status. Never contains a key value."""
        providers = []
        for provider in self.providers:
            pid = provider["id"]
            st = self._pstate(pid)
            blocked, reason, key_present, key_source = \
                self._provider_blocked(provider)
            total = st["success"] + st["failure"]
            providers.append({
                "id": pid, "name": provider["name"],
                "priority": provider["priority"],
                "enabled": not blocked,
                "blocked_reason_ar": reason,
                "manually_disabled": bool(
                    self.config.get("disabled", {}).get(pid)),
                "auth_disabled": st.get("auth_disabled"),
                "key_present": key_present, "key_source": key_source,
                "key_hint_ar": provider.get("key_hint_ar", ""),
                "needs_account_id": bool(provider.get("needs_account_id")),
                "account_id_present": bool(self.base_url(provider))
                if provider.get("needs_account_id") else None,
                "models": [{"id": m["id"], "free": is_free_model(pid, m),
                            "capabilities": m["capabilities"]}
                           for m in self.models_for(provider)],
                "quota": self.quota_status(provider),
                "success": st["success"], "failure": st["failure"],
                "success_rate": round(st["success"] / total, 3) if total else None,
                "avg_latency_s": round(st["latency_total_s"] / st["success"], 2)
                if st["success"] else None,
                "last_checked": st.get("last_checked"),
                "last_error": st.get("last_error"),
                "circuit_open_until": st.get("circuit_open_until") or None,
            })
        return {
            "model": UNIFIED_MODEL, "display_name": DISPLAY_NAME,
            "free_only": bool(self.config.get("free_only", True)),
            "current": self.state.get("current"),
            "providers": providers,
            "ready": any(p["enabled"] for p in providers),
        }

    def set_enabled(self, pid, enabled):
        if not self.provider(pid):
            raise GatewayError("unknown provider", status=404)
        disabled = self.config.setdefault("disabled", {})
        if enabled:
            disabled.pop(pid, None)
            # Owner re-enabling also clears an auth stop / open circuit:
            # that is the documented way back after fixing a key.
            st = self._pstate(pid)
            st["auth_disabled"] = None
            st["circuit_open_until"] = 0
            st["consecutive_failures"] = 0
            self._save_state()
        else:
            disabled[pid] = True
        self._save_config()
        return self.status()

    def set_free_only(self, enabled):
        self.config["free_only"] = bool(enabled)
        self._save_config()
        return self.status()

    def delete_key(self, pid):
        """Delete the DPAPI key file. An env key cannot be deleted here and
        is reported honestly instead of pretending."""
        provider = self.provider(pid)
        if not provider:
            raise GatewayError("unknown provider", status=404)
        removed = False
        try:
            path = key_file(pid)
            if path.exists():
                path.unlink()
                removed = True
        except OSError as exc:
            raise GatewayError(f"تعذّر حذف ملف المفتاح: {exc}", status=500)
        env_present = bool((os.environ.get(provider["env_key"]) or "").strip())
        return {"provider": pid, "dpapi_removed": removed,
                "env_key_still_present": env_present,
                "note_ar": "المفتاح موجود أيضًا في متغير بيئة؛ احذفه من هناك"
                           if env_present else "حُذف المفتاح المحفوظ"}

    def test_provider(self, pid):
        """One tiny real call to exactly this provider (owner action)."""
        provider = self.provider(pid)
        if not provider:
            raise GatewayError("unknown provider", status=404)
        key, _src = self._key_reader(provider)
        if not key:
            return {"provider": pid, "ok": False,
                    "reason_ar": "لا مفتاح محفوظ لهذا المزوّد"}
        if not self.base_url(provider):
            return {"provider": pid, "ok": False,
                    "reason_ar": "ناقص Account ID"}
        free_only = bool(self.config.get("free_only", True))
        models = [m for m in self.models_for(provider)
                  if not free_only or is_free_model(pid, m)]
        if not models:
            return {"provider": pid, "ok": False,
                    "reason_ar": "لا نموذج مجاني معروف لهذا المزوّد"}
        model = models[0]
        body = {"model": model["id"], "stream": False, "max_tokens": 8,
                "messages": [{"role": "user", "content": "Reply with: OK"}]}
        started = self._clock()
        try:
            status, headers, raw = self._transport(
                provider, model, body, key,
                float(self.config.get("timeout_s", 300)))
        except _TransportFailure as exc:
            self._record_failure(provider, exc.kind)
            return {"provider": pid, "ok": False, "model": model["id"],
                    "reason_ar": f"فشل اتصال ({exc.kind})"}
        latency = round(self._clock() - started, 2)
        if status == 200:
            tokens = 0
            try:
                tokens = (json.loads(raw).get("usage") or {}).get(
                    "total_tokens", 0)
            except Exception:
                pass
            self._record_success(provider, model, latency, tokens, headers)
            return {"provider": pid, "ok": True, "model": model["id"],
                    "latency_s": latency}
        auth_like = status in AUTH_STATUSES or (
            status == 400 and b"api key" in (raw or b"").lower())
        self._record_failure(provider, "auth" if auth_like else "http",
                             status=401 if auth_like and status == 400
                             else status, headers=headers)
        return {"provider": pid, "ok": False, "model": model["id"],
                "status": status, "latency_s": latency,
                "reason_ar": "رفض المفتاح، أُوقف المزوّد" if auth_like
                else f"رد المزوّد بخطأ {status}"}

    def health_check(self):
        """Passive monitor tick: refresh last_checked for configured
        providers without burning quota on probe calls."""
        for provider in self.providers:
            _blocked, _reason, key_present, _src = \
                self._provider_blocked(provider)
            if key_present:
                self._pstate(provider["id"])["last_checked"] = self._clock()
        self._save_state()
        return self.public_status()


_gateway = None
_gateway_lock = threading.Lock()


def get_gateway(base_dir=None):
    global _gateway
    with _gateway_lock:
        if _gateway is None:
            _gateway = UniversalGateway(base_dir=base_dir)
        return _gateway


# ---------------------------------------------------------------------------
# Owner admin page (served by the bridge on loopback only)
# ---------------------------------------------------------------------------

def admin_html():
    return """<!doctype html>
<html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Peacock AI Providers</title>
<style>
body{font-family:system-ui,sans-serif;margin:16px;background:#101418;color:#e8edf2}
h1{font-size:20px} .card{background:#1a2129;border:1px solid #2b3542;border-radius:12px;padding:14px;margin:12px 0}
button{background:#2b3542;color:#e8edf2;border:0;border-radius:8px;padding:7px 12px;margin:2px;cursor:pointer}
button.danger{background:#5a2b2b} .ok{color:#7dd87d} .bad{color:#ff9a9a} .warn{color:#ffd27d}
small{color:#9fb0c0} code{direction:ltr;unicode-bidi:embed}
</style></head><body>
<h1>Peacock AI Providers — إدارة المزوّدين</h1>
<p id="summary">جاري التحميل…</p>
<label><input type="checkbox" id="freeOnly"> Free Providers Only (المجاني فقط، حماية من أي تكلفة)</label>
<div id="list"></div>
<script>
const fmtTs=t=>t?new Date(t*1000).toLocaleString('ar-EG'):'—';
async function load(){
  const s=await (await fetch('/providers/status')).json();
  document.getElementById('freeOnly').checked=s.free_only;
  const cur=s.current?`آخر نموذج رد: <code>${s.current.provider}/${s.current.model}</code> (${fmtTs(s.current.ts)})`:'لم يرد أي مزوّد بعد';
  document.getElementById('summary').innerHTML=
    `الهوية الموحدة: <code>${s.model}</code> — الحالة العامة: <b class="${s.ready?'ok':'bad'}">${s.ready?'جاهز':'لا مزوّد متاح'}</b><br>${cur}`;
  document.getElementById('list').innerHTML=s.providers.map(p=>`
   <div class="card"><b>${p.name}</b>
    <span class="${p.enabled?'ok':'bad'}">${p.enabled?'مفعّل':'معطّل'}</span>
    ${p.blocked_reason_ar?`<div class="warn">${p.blocked_reason_ar}</div>`:''}
    <div><small>${p.key_hint_ar}</small></div>
    <div>المفتاح: ${p.key_present?'موجود ('+p.key_source+')':'غير موجود'}
     ${p.needs_account_id?`— Account ID: ${p.account_id_present?'موجود':'ناقص'}`:''}</div>
    <div>نجاح ${p.success} / فشل ${p.failure}
     ${p.success_rate!==null?'('+(p.success_rate*100).toFixed(0)+'%)':''}
     — متوسط الزمن ${p.avg_latency_s??'—'} ث — آخر فحص ${fmtTs(p.last_checked)}</div>
    <div>الحصة اليوم: ${p.quota.day_requests} طلب / ${p.quota.day_tokens} توكن
     — الشهر: ${p.quota.month_requests} — آخر دقيقة: ${p.quota.minute_requests}
     <br><small>${p.quota.limits.note_ar||''}</small>
     ${p.quota.warnings_ar.map(w=>`<div class="warn">${w}</div>`).join('')}</div>
    <div>النماذج: ${p.models.map(m=>`<code>${m.id}</code>${m.free?'':' (مدفوع: ممنوع)'}`).join('، ')}</div>
    <div>
     <button onclick="act('${p.id}','${p.manually_disabled||p.auth_disabled?'enable':'disable'}')">${p.manually_disabled||p.auth_disabled?'تفعيل':'تعطيل يدوي'}</button>
     <button onclick="act('${p.id}','test')">اختبار حقيقي</button>
     <button class="danger" onclick="if(confirm('حذف مفتاح ${p.name} المحفوظ؟'))act('${p.id}','delete_key')">حذف المفتاح</button>
     <span id="r-${p.id}"></span>
    </div></div>`).join('');
}
async function act(id,action){
  const r=await (await fetch('/providers/action',{method:'POST',
    headers:{'Content-Type':'application/json'},
    body:JSON.stringify({provider:id,action})})).json();
  const el=document.getElementById('r-'+id);
  if(el) el.textContent=r.result?JSON.stringify(r.result):(r.error||'تم');
  load();
}
document.getElementById('freeOnly').onchange=async e=>{
  await fetch('/providers/action',{method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({action:'free_only',enabled:e.target.checked})}); load();};
load();
</script></body></html>"""
