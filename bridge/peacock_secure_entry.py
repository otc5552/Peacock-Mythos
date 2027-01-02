"""Secure entry cards for Peacock Mythos (owner request 2027-01-01).

Instinct-style secure links: the chat never carries a key or password.
The owner asks in chat (or the model needs a secret), the bridge mints a
one-time link, the owner opens it and types the secret into a masked
field on a page served by this bridge, and the value is stored only as
Windows DPAPI ciphertext under %LOCALAPPDATA%\\PeacockBridge\\secrets --
the same store the set-*-key.ps1 scripts use, so a provider key entered
here is picked up by the gateway with no extra step.

Rules:
- Tokens are random, stored only as SHA-256 hashes, single-use, and
  expire after 15 minutes.
- The value is never logged, never returned by any endpoint, and never
  written anywhere except DPAPI ciphertext.
- Status endpoints report filled/not-filled only.
"""
import base64
import hashlib
import hmac
import html
import json
import os
import secrets as _secrets
import threading
import time
import uuid
from pathlib import Path

BASE_URL = "https://desktop-o73us63.tail49a8a8.ts.net"
TTL_SECONDS = 15 * 60
KINDS = ("api_key", "password", "secret", "owner_pin")
# Providers whose key file the gateway already reads.
PROVIDERS = (
    "nvidia", "gemini", "cloudflare", "groq", "openrouter", "cohere",
    "mistral", "together", "fireworks", "huggingface", "cerebras",
    "deepinfra",
)
_HERE = Path(__file__).resolve().parent
_STATE = _HERE / "secure-entries.json"
_LOCK = threading.Lock()


def _secrets_dir():
    base = os.environ.get("LOCALAPPDATA") or str(_HERE)
    d = Path(base) / "PeacockBridge" / "secrets"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _load():
    try:
        data = json.loads(_STATE.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save(data):
    tmp = _STATE.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp, _STATE)


def _hash(token):
    return hashlib.sha256(token.encode()).hexdigest()


def create(label, kind="secret", provider=""):
    """Mint a one-time secure-entry link. Returns (entry_id, url)."""
    kind = kind if kind in KINDS else "secret"
    provider = provider.lower().strip() if provider else ""
    if provider not in PROVIDERS:
        provider = ""
    label = (str(label or "").strip() or "إدخال آمن")[:80]
    token = _secrets.token_urlsafe(32)
    entry_id = "se-" + uuid.uuid4().hex[:12]
    now = time.time()
    with _LOCK:
        data = _load()
        # Drop expired/used entries so the file never grows unbounded.
        data = {k: v for k, v in data.items()
                if not v.get("used") and v.get("expires", 0) > now}
        data[entry_id] = {
            "id": entry_id, "label": label, "kind": kind,
            "provider": provider, "token_hash": _hash(token),
            "created": now, "expires": now + TTL_SECONDS,
            "used": False, "filled_at": None,
        }
        _save(data)
    return entry_id, f"{BASE_URL}/secure/{token}"


def _find(token):
    """Entry for a live token, or None. Constant-shape failure."""
    if not token or len(token) > 200:
        return None
    digest = _hash(token)
    now = time.time()
    with _LOCK:
        data = _load()
        for entry in data.values():
            if hmac.compare_digest(str(entry.get("token_hash") or ""), digest):
                if entry.get("used") or entry.get("expires", 0) <= now:
                    return None
                return dict(entry)
    return None


def status(entry_id):
    with _LOCK:
        entry = _load().get(str(entry_id or ""))
    if not entry:
        return None
    return {"id": entry["id"], "label": entry["label"],
            "kind": entry["kind"], "provider": entry.get("provider", ""),
            "filled": bool(entry.get("filled_at")),
            "expired": entry.get("expires", 0) <= time.time()}


def _protect(plain_bytes):
    """Windows DPAPI (CurrentUser), same as set-*-key.ps1."""
    if os.name != "nt":
        raise RuntimeError("DPAPI is only available on Windows")
    import ctypes
    from ctypes import wintypes

    class DATA_BLOB(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD),
                    ("pbData", ctypes.POINTER(ctypes.c_char))]

    buf = ctypes.create_string_buffer(plain_bytes, len(plain_bytes))
    blob_in = DATA_BLOB(len(plain_bytes), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    blob_out = DATA_BLOB()
    crypt32 = ctypes.windll.crypt32
    ok = crypt32.CryptProtectData(
        ctypes.byref(blob_in), None, None, None, None, 0,
        ctypes.byref(blob_out))
    if not ok:
        raise RuntimeError("CryptProtectData failed")
    try:
        return ctypes.string_at(blob_out.pbData, blob_out.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(blob_out.pbData)


def _store(entry, value, username=""):
    """Encrypt and store. Returns the file name only, never the value."""
    if entry.get("kind") == "owner_pin":
        # The PIN itself is never stored anywhere: only its scrypt hash
        # in the owner-pin file, created once and never overwritten.
        import peacock_owner
        peacock_owner.create_pin(value.strip())
        return "owner-pin"
    d = _secrets_dir()
    if entry.get("provider") and entry.get("kind") == "api_key":
        name = f"{entry['provider']}-api-key.dpapi"
    else:
        name = f"secure-{entry['id']}.dpapi"
    cipher = _protect(value.strip().encode("utf-8"))
    (d / name).write_text(base64.b64encode(cipher).decode(), encoding="ascii")
    if username and username.strip():
        uname = f"secure-{entry['id']}-user.dpapi"
        ucipher = _protect(username.strip().encode("utf-8"))
        (d / uname).write_text(base64.b64encode(ucipher).decode(),
                               encoding="ascii")
    return name


def submit(token, value, username=""):
    """Consume the token and store the secret. (ok, label_or_error)"""
    entry = _find(token)
    if entry is None:
        return False, "الرابط ده خلص أو اتستخدم قبل كده. اطلب رابط جديد من المحادثة."
    value = str(value or "")
    if not value.strip():
        return False, "الحقل فاضي. اكتب القيمة وحاول تاني."
    if len(value) > 8192:
        return False, "القيمة طويلة زيادة عن اللازم."
    if entry.get("kind") == "owner_pin" and len(value.strip()) < 6:
        return False, "رقم PIN لازم يكون 6 خانات على الأقل. جرّب تاني بنفس الرابط."
    # Consume first so a double-submit can never store twice.
    with _LOCK:
        data = _load()
        cur = data.get(entry["id"])
        if not cur or cur.get("used"):
            return False, "الرابط ده اتستخدم خلاص."
        cur["used"] = True
        _save(data)
    try:
        _store(entry, value, username)
    except FileExistsError:
        return False, "رقم PIN المالك متعمل قبل كده ومش بيتبدل من رابط. لو نسيته كلّم بيكوك."
    except Exception:
        with _LOCK:  # storage failed: give the link back
            data = _load()
            if entry["id"] in data:
                data[entry["id"]]["used"] = False
                _save(data)
        return False, "حصلت مشكلة في الحفظ. جرّب تاني."
    with _LOCK:
        data = _load()
        if entry["id"] in data:
            data[entry["id"]]["filled_at"] = time.time()
            _save(data)
    return True, entry["label"]


_KIND_AR = {"api_key": "مفتاح API", "password": "كلمة المرور",
            "secret": "القيمة السرية",
            "owner_pin": "رقم PIN المالك الجديد (6 خانات على الأقل، اختره بنفسك)"}


def page_html(token):
    entry = _find(token)
    if entry is None:
        return None
    label = html.escape(entry["label"])
    kind_ar = _KIND_AR.get(entry["kind"], "القيمة السرية")
    user_field = ""
    if entry["kind"] == "password":
        user_field = (
            '<label>اسم المستخدم أو الإيميل (اختياري)</label>'
            '<input name="username" autocomplete="off" dir="ltr">')
    return f"""<!doctype html>
<html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; form-action 'self'">
<meta name="referrer" content="no-referrer">
<title>إدخال آمن — بيكوك ميثوس</title>
<style>
body{{font-family:sans-serif;background:#0a0e1a;color:#eef;margin:0;
display:flex;min-height:100vh;align-items:center;justify-content:center}}
.card{{background:#141a2e;border:1px solid #2a3352;border-radius:18px;
padding:28px;max-width:420px;width:92%;box-shadow:0 12px 40px #0008}}
h1{{font-size:20px;margin:0 0 6px}} p{{color:#aab;line-height:1.7}}
label{{display:block;margin:16px 0 6px;color:#ccd}}
input{{width:100%;box-sizing:border-box;padding:13px;border-radius:10px;
border:1px solid #39436b;background:#0d1224;color:#fff;font-size:16px}}
button{{width:100%;margin-top:20px;padding:14px;border:0;border-radius:10px;
background:#1f6feb;color:#fff;font-size:17px;cursor:pointer}}
.show{{background:none;color:#8ab4ff;width:auto;padding:4px 0;font-size:14px}}
.lock{{font-size:34px;text-align:center}}
</style></head><body><div class="card">
<div class="lock">🔒</div>
<h1>إدخال آمن: {label}</h1>
<p>اكتب {kind_ar} هنا. القيمة بتتحفظ مشفّرة ومش بتظهر في المحادثة
ولا بتتبعت لأي نموذج. الرابط ده بيشتغل مرة واحدة وبيخلص بعد 15 دقيقة.</p>
<form method="post" action="/secure/{html.escape(token, quote=True)}"
 autocomplete="off">
{user_field}
<label>{kind_ar}</label>
<input name="value" type="password" required autocomplete="new-password"
 dir="ltr" id="v">
<button type="button" class="show" onclick="var i=document.getElementById('v');i.type=i.type=='password'?'text':'password'">إظهار / إخفاء</button>
<button type="submit">حفظ بأمان</button>
</form></div></body></html>"""


def done_html(ok, message):
    title = "اتحفظ بأمان ✅" if ok else "ما اتحفظش"
    return f"""<!doctype html>
<html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
<meta name="referrer" content="no-referrer">
<title>{title} — بيكوك ميثوس</title>
<style>body{{font-family:sans-serif;background:#0a0e1a;color:#eef;margin:0;
display:flex;min-height:100vh;align-items:center;justify-content:center}}
.card{{background:#141a2e;border:1px solid #2a3352;border-radius:18px;
padding:28px;max-width:420px;width:92%;text-align:center}}
p{{color:#aab;line-height:1.7}}</style></head>
<body><div class="card"><h1>{title}</h1>
<p>{html.escape(message)}</p>
<p>ارجع للمحادثة وكمل من هناك.</p></div></body></html>"""
