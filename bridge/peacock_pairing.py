#!/usr/bin/env python3
"""Peacock device pairing, safe uploads and the Arabic desktop panel.

Stdlib only. Secrets are never stored or returned except exactly once:
the short pairing code is shown to the owner on the local screen, and
the long device token is returned once to the phone that confirmed it.
On disk only SHA-256 hashes of both are kept (file mode 0600 where the
OS honours it). Nothing in this module logs a code or a token.
"""

import hashlib
import hmac
import html
import json
import os
import re
import secrets
import threading
import time
import uuid
from pathlib import Path

PAIR_CODE_TTL = 600          # 10 minutes
PAIR_MAX_ATTEMPTS = 5
_CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # no look-alikes

UPLOAD_MAX_BYTES = 100 * 1024 * 1024
# Executable / script payloads are refused as uploads: an attachment is
# data to read, never something the bridge should be able to launch.
BLOCKED_UPLOAD_EXTS = {
    ".exe", ".dll", ".msi", ".bat", ".cmd", ".ps1", ".vbs", ".js",
    ".jse", ".wsf", ".wsh", ".scr", ".com", ".sh", ".bash", ".jar",
    ".apk", ".dex", ".so", ".dylib", ".reg", ".lnk", ".hta", ".cpl",
}


GRACE_SECONDS = 0


def _in_grace(dev, now=None):
    """Revoked means revoked, immediately.

    The old 24h grace kept a revoked device's token working for a day,
    so revoking a test/lost device did not actually cut it off. A
    re-paired phone gets a fresh token from its new claim anyway."""
    return False


def _sha(text):
    return hashlib.sha256(str(text).encode("utf-8")).hexdigest()


def _norm_code(code):
    return re.sub(r"[^A-Z0-9]", "", str(code or "").upper())


class DeviceStore:
    """Paired devices + one pending pairing code, persisted as JSON."""

    def __init__(self, path):
        self.path = Path(path)
        self._lock = threading.Lock()

    # -- persistence ---------------------------------------------------
    def _load(self):
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                data.setdefault("devices", [])
                data.setdefault("pairing", None)
                return data
        except Exception:
            pass
        return {"devices": [], "pairing": None}

    def _save(self, data):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1),
                       encoding="utf-8")
        try:
            os.chmod(tmp, 0o600)
        except OSError:
            pass
        tmp.replace(self.path)
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    # -- pairing ---------------------------------------------------------
    def start_pairing(self, now=None):
        """Create a fresh short code; any previous code dies at once."""
        now = time.time() if now is None else now
        raw = "".join(secrets.choice(_CODE_ALPHABET) for _ in range(8))
        code = raw[:4] + "-" + raw[4:]
        with self._lock:
            data = self._load()
            data["pairing"] = {
                "code_hash": _sha(_norm_code(code)),
                "expires_at": now + PAIR_CODE_TTL,
                "attempts": 0,
                "created_at": now,
            }
            self._save(data)
        return {"code": code, "expires_in": PAIR_CODE_TTL}

    def confirm_pairing(self, code, device_name="", now=None):
        """Exchange a valid code for a device token (returned once)."""
        now = time.time() if now is None else now
        with self._lock:
            data = self._load()
            pending = data.get("pairing")
            if not pending:
                return 409, {"error": "no pairing in progress",
                             "detail_ar": "مفيش اقتران شغال دلوقتي؛ ابدأ اقتران جديد من لوحة التحكم."}
            if now > float(pending.get("expires_at") or 0):
                data["pairing"] = None
                self._save(data)
                return 410, {"error": "pairing code expired",
                             "detail_ar": "رمز الاقتران انتهى؛ اعمل رمز جديد."}
            given = _sha(_norm_code(code))
            if not hmac.compare_digest(given, str(pending.get("code_hash") or "")):
                pending["attempts"] = int(pending.get("attempts") or 0) + 1
                if pending["attempts"] >= PAIR_MAX_ATTEMPTS:
                    data["pairing"] = None
                self._save(data)
                return 403, {"error": "wrong pairing code",
                             "detail_ar": "الرمز غلط؛ راجعه وحاول تاني."}
            token = secrets.token_urlsafe(32)
            device = {
                "id": "dev-" + uuid.uuid4().hex[:10],
                "name": (str(device_name or "").strip() or "جهاز مقترن")[:80],
                "token_hash": _sha(token),
                "created_at": now,
                "last_seen": now,
                "revoked": False,
                "role": "owner",
            }
            data["devices"].append(device)
            data["pairing"] = None
            self._save(data)
        return 201, {
            "ok": True,
            "status": "paired",
            "device": {"id": device["id"], "name": device["name"]},
            "device_id": device["id"],
            "id": device["id"],
            "token": token,
            "device_token": token,
            "detail_ar": "تم الاقتران؛ الرمز ده يتحفظ في التطبيق ومش هيظهر تاني.",
        }

    # -- public pairing: any new install pairs instantly as "user" -----
    # Peacock Mythos: a fresh install must work for anyone, on any
    # network, with no code and no waiting for the owner. Each request
    # is keyed by its claim hash, so many new users can pair at once
    # (the old single pending slot made every second user fail), and
    # approval is immediate with the restricted "user" role. Owner
    # powers still need the local pairing code (confirm_pairing).
    def _requests(self, data, now):
        reqs = data.get("pair_requests")
        if not isinstance(reqs, dict):
            reqs = {}
            legacy = data.get("pair_request")
            if isinstance(legacy, dict) and legacy.get("claim_hash"):
                reqs[legacy["claim_hash"]] = legacy
        reqs = {k: v for k, v in reqs.items()
                if isinstance(v, dict) and now <= float(v.get("expires_at") or 0)}
        data["pair_requests"] = reqs
        data.pop("pair_request", None)
        return reqs

    def request_pairing(self, device_name="", claim_hash="", now=None):
        now = time.time() if now is None else now
        claim_hash = str(claim_hash or "").strip().lower()
        if not re.fullmatch(r"[0-9a-f]{64}", claim_hash):
            return 400, {"error": "claim_hash required"}
        with self._lock:
            data = self._load()
            reqs = self._requests(data, now)
            cur = reqs.get(claim_hash)
            if cur is None:
                if len(reqs) >= 200:
                    return 429, {"error": "too many pairing requests"}
                cur = {
                    "id": "req-" + uuid.uuid4().hex[:10],
                    "name": (str(device_name or "").strip() or "مستخدم بيكوك")[:80],
                    "claim_hash": claim_hash,
                    "approved": True,
                    "role": "user",
                    "attempts": 0,
                    "created_at": now,
                    "expires_at": now + 1800,
                }
                reqs[claim_hash] = cur
            else:
                cur["approved"] = True
                cur.setdefault("role", "user")
            self._save(data)
        return 201, {"status": "approved", "approved": True,
                     "role": "user", "expires_in": 1800}

    def pending_request(self, now=None):
        return None

    def approve_request(self, request_id="", now=None):
        return 200, {"status": "approved"}

    def claim_pairing(self, claim_secret="", now=None):
        """App exchanges its claim secret for a user-role device token."""
        now = time.time() if now is None else now
        given = _sha(str(claim_secret or ""))
        with self._lock:
            data = self._load()
            reqs = self._requests(data, now)
            cur = reqs.get(given)
            if cur is None:
                self._save(data)
                return 409, {"error": "no pairing request", "status": "none"}
            token = secrets.token_urlsafe(32)
            device = {
                "id": "dev-" + uuid.uuid4().hex[:10],
                "name": cur.get("name") or "مستخدم بيكوك",
                "token_hash": _sha(token),
                "created_at": now,
                "last_seen": now,
                "revoked": False,
                "role": cur.get("role") or "user",
            }
            data["devices"].append(device)
            del reqs[given]
            self._save(data)
        return 201, {
            "ok": True, "status": "paired", "role": device["role"],
            "device": {"id": device["id"], "name": device["name"]},
            "device_id": device["id"], "id": device["id"],
            "token": token, "device_token": token,
        }

    # -- devices ---------------------------------------------------------
    def verify(self, token, now=None):
        """Return the public device dict for a valid token, else None."""
        token = str(token or "").strip()
        if len(token) < 24:
            return None
        digest = _sha(token)
        now = time.time() if now is None else now
        with self._lock:
            data = self._load()
            for dev in data["devices"]:
                if dev.get("revoked") and not _in_grace(dev, now):
                    continue
                if hmac.compare_digest(digest, str(dev.get("token_hash") or "")):
                    dev["last_seen"] = now
                    self._save(data)
                    return {"id": dev["id"], "name": dev.get("name") or "",
                            "role": dev.get("role") or "owner"}
        return None

    def list_devices(self):
        with self._lock:
            data = self._load()
        return [
            {"id": d["id"], "name": d.get("name") or "",
             "created_at": d.get("created_at"),
             "last_seen": d.get("last_seen"),
             "revoked": bool(d.get("revoked")),
             "role": d.get("role") or "owner"}
            for d in data["devices"]
        ]

    def promote(self, device_id):
        """Mark one paired device as the owner's. Called only after the
        owner PIN verified: knowing the PIN is the owner proof, and the
        PIN check itself is nonce-bound and lockout-limited."""
        with self._lock:
            data = self._load()
            for dev in data["devices"]:
                if dev["id"] == str(device_id or "") and not dev.get("revoked"):
                    dev["role"] = "owner"
                    self._save(data)
                    return True
        return False

    def revoke(self, device_id):
        with self._lock:
            data = self._load()
            for dev in data["devices"]:
                if dev["id"] == str(device_id or ""):
                    dev["revoked"] = True
                    dev["revoked_at"] = time.time()
                    self._save(data)
                    return 200, {"status": "revoked", "id": dev["id"]}
        return 404, {"error": "device not found"}

    def active_count(self):
        return sum(1 for d in self.list_devices() if not d["revoked"])


# --- safe uploads -----------------------------------------------------------

def sanitize_filename(name):
    base = Path(str(name or "")).name.strip()
    base = re.sub(r"[^\w.\- ]+", "_", base, flags=re.UNICODE).strip(" .")
    return base[:120] or "file"


def save_upload(directory, filename, data, max_bytes=UPLOAD_MAX_BYTES):
    """Store one attachment safely. Returns (code, out); never executes."""
    if not data:
        return 400, {"error": "empty upload"}
    if len(data) > max_bytes:
        return 413, {"error": "upload too large",
                     "max_bytes": max_bytes}
    name = sanitize_filename(filename)
    ext = Path(name).suffix.lower()
    if ext in BLOCKED_UPLOAD_EXTS:
        return 415, {"error": "file type not accepted as attachment",
                     "detail_ar": "النوع ده مش مقبول كمرفق لأسباب أمان."}
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    stem, suffix = Path(name).stem, Path(name).suffix
    candidate = directory / name
    n = 1
    while candidate.exists():
        candidate = directory / f"{stem}-{n}{suffix}"
        n += 1
    tmp = candidate.with_suffix(candidate.suffix + ".part")
    tmp.write_bytes(data)
    tmp.replace(candidate)
    return 201, {
        "ok": True,
        "status": "uploaded",
        "name": candidate.name,
        "file_name": candidate.name,
        "id": candidate.name,
        "file_id": candidate.name,
        "size": len(data),
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
        "download": "/agent/download?name=" + candidate.name,
    }


def parse_multipart(body, content_type):
    """Minimal multipart/form-data reader: returns (filename, bytes, fields).

    Handles the single-file form the app sends; fields are the other
    text parts. Returns (None, b"", {}) when there is no file part.
    """
    m = re.search(r"boundary=([^;]+)", str(content_type or ""))
    if not m or not body:
        return None, b"", {}
    boundary = m.group(1).strip().strip('"').encode()
    fields, filename, filedata = {}, None, b""
    for part in body.split(b"--" + boundary):
        if b"\r\n\r\n" not in part:
            continue
        head, _, payload = part.partition(b"\r\n\r\n")
        if payload.endswith(b"\r\n"):
            payload = payload[:-2]
        head_text = head.decode("utf-8", "replace")
        name_m = re.search(r'name="([^"]+)"', head_text)
        file_m = re.search(r'filename="([^"]*)"', head_text)
        if file_m and file_m.group(1):
            filename, filedata = file_m.group(1), payload
        elif name_m:
            fields[name_m.group(1)] = payload.decode("utf-8", "replace")[:2000]
    return filename, filedata, fields


# --- desktop panel ------------------------------------------------------------

def _esc(value):
    return html.escape(str(value if value is not None else ""), quote=True)


def _rows(items, cols):
    if not items:
        return '<p class="muted">مفيش عناصر لسه.</p>'
    out = ['<table><thead><tr>'] + [f"<th>{_esc(c)}</th>" for c in cols] + \
          ["</tr></thead><tbody>"]
    for row in items:
        out.append("<tr>" + "".join(f"<td>{_esc(v)}</td>" for v in row) + "</tr>")
    out.append("</tbody></table>")
    return "".join(out)


def desktop_html(state):
    """Arabic RTL black/gold control panel. `state` is plain data only:
    no tokens, no paths, no internal addresses reach this page."""
    s = state or {}
    status = s.get("status") or {}
    devices = s.get("devices") or []
    memories = s.get("memories") or []
    tasks = s.get("tasks") or []
    agents = s.get("agents37") or []
    audit = s.get("audit") or []
    stopped = bool(status.get("stopped"))
    cards = "".join(
        f'<div class="card"><div class="num">{_esc(v)}</div>'
        f'<div class="lbl">{_esc(k)}</div></div>'
        for k, v in (
            ("الحالة", "متوقف" if stopped else "متصل وجاهز"),
            ("أجهزة مقترنة", s.get("devices_active", 0)),
            ("ذكريات", s.get("memory_count", 0)),
            ("مقاطع معرفة", s.get("rag_chunks", 0)),
            ("وكلاء متخصصون", s.get("agents37_count", 0)),
            ("موافقات منتظرة", status.get("pending_approvals", 0)),
        )
    )
    dev_rows = [
        (d.get("name"), d.get("id"),
         "ملغي" if d.get("revoked") else "شغال",
         "" if d.get("revoked") else "إلغاء")
        for d in devices
    ]
    mem_rows = [(m.get("category"), str(m.get("text") or "")[:160], m.get("id"))
                for m in memories]
    task_rows = [(t.get("kind"), t.get("title") or t.get("id"),
                  t.get("status")) for t in tasks]
    agent_rows = [(a.get("name_ar") or a.get("id"), a.get("id"),
                   a.get("max_level")) for a in agents]
    audit_html = "".join(f"<li>{_esc(line)}</li>" for line in audit) or \
        '<li class="muted">مفيش سجل لسه.</li>'
    return f"""<!DOCTYPE html>
<html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>بيكوك — لوحة التحكم</title>
<style>
body{{background:#050505;color:#f2e7c9;font-family:system-ui,sans-serif;margin:0;padding:20px}}
h1{{color:#d4a020;margin:0 0 4px}} h2{{color:#f0c85a;margin:26px 0 10px}}
.muted{{color:#9a8f6d}} .grid{{display:flex;flex-wrap:wrap;gap:12px}}
.card{{background:#16130a;border:1px solid #6b5310;border-radius:14px;padding:16px 20px;min-width:130px}}
.num{{font-size:26px;color:#f0c85a;font-weight:700}} .lbl{{color:#cbbd8d}}
table{{border-collapse:collapse;width:100%;background:#100e07}}
th,td{{border:1px solid #4a3a0d;padding:8px 10px;text-align:right;vertical-align:top}}
th{{color:#f0c85a}} button{{background:#d4a020;color:#111;border:0;border-radius:10px;
padding:10px 18px;font-weight:700;cursor:pointer;margin:4px}}
button.ghost{{background:#241d0c;color:#f0c85a;border:1px solid #6b5310}}
input,textarea,select{{background:#16130a;color:#f2e7c9;border:1px solid #6b5310;
border-radius:10px;padding:10px;width:100%;box-sizing:border-box;margin:4px 0}}
ul{{background:#100e07;border:1px solid #4a3a0d;border-radius:12px;padding:14px 30px}}
#msg{{color:#f0c85a;min-height:1.4em}} code{{color:#ffe9a8;font-size:20px}}
</style></head><body>
<h1>🦚 بيكوك ميثوس 4.5</h1>
<p class="muted">لوحة تحكم محلية — الحالة والمهام والأجهزة والذاكرة والمعرفة والوكلاء والسجل.</p>
<p id="msg"></p>
<div class="grid">{cards}</div>

<h2>تحكم سريع</h2>
<button onclick="act('/agent/stop-all',{{reason:'من لوحة التحكم'}})">إيقاف الكل</button>
<button class="ghost" onclick="act('/agent/resume',{{}})">استئناف</button>
<button class="ghost" onclick="location.reload()">تحديث الحالة</button>

<h2>اقتران جهاز جديد</h2>
<p class="muted">الرمز بيظهر هنا بس وبيقعد ١٠ دقايق وبيتلغي بعد أول استعمال ناجح أو ٥ محاولات غلط.</p>
<button onclick="pair()">اعمل رمز اقتران</button> <code id="paircode"></code>

<h2>الأجهزة المقترنة</h2>
{_rows(dev_rows, ["الاسم", "المعرّف", "الحالة", ""])}
<input id="revokeid" placeholder="معرّف الجهاز المراد إلغاؤه">
<button class="ghost" onclick="act('/pair/revoke',{{id:document.getElementById('revokeid').value}})">إلغاء الجهاز</button>

<h2>المهام الأخيرة</h2>
{_rows(task_rows, ["النوع", "العنوان", "الحالة"])}

<h2>الذاكرة</h2>
{_rows(mem_rows, ["الفئة", "النص", "المعرّف"])}
<textarea id="memtext" rows="2" placeholder="ذكرى جديدة تحفظها…"></textarea>
<button onclick="act('/memory/add',{{text:document.getElementById('memtext').value}})">حفظ ذكرى</button>
<input id="memid" placeholder="معرّف ذكرى للتعديل أو الحذف">
<textarea id="memedit" rows="2" placeholder="النص المعدّل"></textarea>
<button class="ghost" onclick="act('/memory/update',{{id:document.getElementById('memid').value,text:document.getElementById('memedit').value}})">تعديل</button>
<button class="ghost" onclick="act('/memory/delete',{{id:document.getElementById('memid').value}})">حذف</button>

<h2>بحث المعرفة</h2>
<input id="ragq" placeholder="ابحث في المعرفة المحلية…">
<button onclick="rag()">بحث</button>
<ul id="ragout"></ul>

<h2>الوكلاء المتخصصون</h2>
{_rows(agent_rows, ["الوكيل", "المعرّف", "أعلى مستوى صلاحية"])}

<h2>سجل الأحداث</h2>
<ul>{audit_html}</ul>

<script>
const msg=t=>document.getElementById('msg').textContent=t;
async function act(path,body){{
  const r=await fetch(path,{{method:'POST',headers:{{'Content-Type':'application/json'}},
    body:JSON.stringify(body||{{}})}});
  const d=await r.json().catch(()=>({{}}));
  msg(r.ok?'تمام، اتنفذ.':'ما اتنفذش: '+(d.detail_ar||d.error||r.status));
  if(r.ok)setTimeout(()=>location.reload(),700);
}}
async function pair(){{
  const r=await fetch('/pair/start',{{method:'POST',headers:{{'Content-Type':'application/json'}},body:'{{}}'}});
  const d=await r.json().catch(()=>({{}}));
  document.getElementById('paircode').textContent=r.ok?d.code:'';
  msg(r.ok?'اكتب الرمز ده في التطبيق خلال ١٠ دقايق.':'ما قدرتش أعمل رمز: '+(d.error||r.status));
}}
async function rag(){{
  const q=document.getElementById('ragq').value;
  const r=await fetch('/rag/search?full=1&q='+encodeURIComponent(q));
  const d=await r.json().catch(()=>({{hits:[]}}));
  document.getElementById('ragout').innerHTML=(d.hits||[]).map(h=>
    '<li><b>'+h.title.replace(/</g,'&lt;')+'</b> — '+
    (h.text||'').replace(/</g,'&lt;').slice(0,300)+'</li>').join('')
    ||'<li>مفيش نتيجة قريبة.</li>';
}}
</script>
</body></html>"""
