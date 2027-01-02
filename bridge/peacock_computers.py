#!/usr/bin/env python3
"""Per-user computers for Peacock Mythos ("كمبيوتري").

Design rule (owner's order, 2027-01-02): a Google or Facebook account
alone never grants access to anyone's computer. Both are identity only,
and both sign in to ONE Peacock account: a user may explicitly link the
second identity from inside a signed-in session, so switching sign-in
method never loses their computers. Accounts are NEVER merged just
because e-mails match; an identity already on another account with
computers is refused, not merged. Each user
links THEIR OWN computer once, with their consent: the signed-in user
generates a short one-time code in the app, the small companion running
on that computer presents the code once and receives its own computer
credential (only its SHA-256 hash is stored here). Commands are routed
only to computers owned by the requesting user; a revoked computer is
refused immediately. The owner's computers/data are never visible to a
public user, and one user can never reach another user's computer.

Stdlib only. No secret is logged or returned except exactly once: the
link code (to its user), the session token and the computer token (to
their holders at issue time).
"""
import hashlib
import hmac
import json
import os
import re
import secrets
import threading
import time
import uuid
from pathlib import Path

HOME = Path(os.environ.get("PEACOCK_HOME") or Path.home())
STATE_DIR = HOME / ".peacock-mythos"
STORE_FILE = Path(os.environ.get("PEACOCK_COMPUTERS_FILE")
                  or STATE_DIR / "computers.json")

OWNER_USER = "owner"
LINK_CODE_TTL = 600            # 10 minutes, single use
LINK_MAX_ATTEMPTS = 5
SESSION_TTL = 30 * 24 * 3600
COMMAND_TTL = 3600
ONLINE_SECONDS = 90
_CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # no look-alikes
TOOLS = ("shell", "fs_list", "fs_read", "fs_write", "browser_fetch",
         "info")

# Shell/fs actions that always need the user's explicit approval in the
# app before the companion ever sees them.
_SENSITIVE = re.compile(
    r"(?i)(\bdel\b|\berase\b|\brmdir\b|\brd\s+/s|remove-item|\bformat\b|"
    r"\bshutdown\b|\brestart-computer\b|\bstop-computer\b|\breg\s+(add|delete)|"
    r"set-executionpolicy|-enc(odedcommand)?\b|\bnet\s+user\b|"
    r"\bsc\s+(delete|stop)\b|\btaskkill\b|format-volume|clear-disk|"
    r"invoke-expression|\biex\b|downloadstring|frombase64string)")


def _sha(text):
    return hashlib.sha256(str(text).encode("utf-8")).hexdigest()


def _norm_code(code):
    return re.sub(r"[^A-Z0-9]", "", str(code or "").upper())


def needs_approval(tool, args):
    if tool == "fs_write":
        return True
    if tool == "shell":
        return bool(_SENSITIVE.search(str((args or {}).get("command") or "")))
    return False


class ComputerStore:
    """Users, sessions, linked computers, link codes, command queue."""

    def __init__(self, path=None):
        self.path = Path(path or STORE_FILE)
        self._lock = threading.Lock()

    # -- persistence ---------------------------------------------------
    def _load(self):
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                for k in ("users", "sessions", "computers",
                          "link_codes", "commands"):
                    data.setdefault(k, [])
                return data
        except Exception:
            pass
        return {"users": [], "sessions": [], "computers": [],
                "link_codes": [], "commands": []}

    def _save(self, data):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1),
                       encoding="utf-8")
        try:
            os.chmod(tmp, 0o600)
        except OSError:
            pass
        # Windows refuses replace while another process (bridge /
        # companion) has the file open; retry briefly instead of
        # losing the write.
        for attempt in range(20):
            try:
                tmp.replace(self.path)
                break
            except PermissionError:
                if attempt == 19:
                    raise
                time.sleep(0.1)
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    def _prune(self, data, now):
        data["link_codes"] = [c for c in data["link_codes"]
                              if not c.get("used")
                              and now <= float(c.get("expires_at") or 0)]
        data["sessions"] = [s for s in data["sessions"]
                            if not s.get("revoked")
                            and now <= float(s.get("expires_at") or 0)]
        data["commands"] = [c for c in data["commands"]
                            if now - float(c.get("created_at") or 0)
                            < 7 * 24 * 3600][-500:]

    # -- identity --------------------------------------------------------
    # One Peacock account, several linked identities (google sub /
    # facebook id). Only hashes of provider ids (and e-mails) are kept.
    # Legacy rows (single provider/provider_id_hash) are migrated in
    # place on first touch; computers/sessions keep pointing at the
    # same account id, so nothing is lost.
    @staticmethod
    def _identities(user):
        ids = user.get("identities")
        if not isinstance(ids, list) or not ids:
            ids = []
            if user.get("provider_id_hash"):
                ids.append({
                    "provider": user.get("provider") or "",
                    "id_hash": user["provider_id_hash"],
                    "name": user.get("name") or "",
                    "email_hash": user.get("email_hash") or "",
                    "linked_at": user.get("created_at") or 0})
            user["identities"] = ids
        return ids

    @staticmethod
    def _summary(user):
        return {"id": user["id"], "name": user.get("name") or "",
                "identities": [
                    {"provider": i.get("provider") or "",
                     "name": i.get("name") or "",
                     "linked_at": i.get("linked_at")}
                    for i in ComputerStore._identities(user)]}

    def upsert_user(self, provider, provider_id, name="", test=False,
                    email=""):
        """Sign-in: the account holding this identity, else a NEW one.
        A matching e-mail on another account never merges them."""
        pid_hash = _sha("%s:%s" % (provider, provider_id))
        with self._lock:
            data = self._load()
            for u in data["users"]:
                for ident in self._identities(u):
                    if hmac.compare_digest(
                            pid_hash, str(ident.get("id_hash") or "")):
                        if name:
                            ident["name"] = str(name)[:80]
                            u["name"] = str(name)[:80]
                        if email:
                            ident["email_hash"] = _sha(
                                str(email).strip().lower())
                        self._save(data)
                        return self._summary(u)
            user = {"id": "usr-" + uuid.uuid4().hex[:12],
                    "name": str(name or "")[:80],
                    "test": bool(test),
                    "created_at": time.time(),
                    "identities": [{
                        "provider": str(provider)[:24],
                        "id_hash": pid_hash,
                        "name": str(name or "")[:80],
                        "email_hash": (_sha(str(email).strip().lower())
                                       if email else ""),
                        "linked_at": time.time()}]}
            data["users"].append(user)
            self._save(data)
            return self._summary(user)

    def link_identity(self, user_id, provider, provider_id, name="",
                      email=""):
        """Explicitly link another identity to THIS signed-in account.
        Both identities are freshly proven (session + OAuth). An
        identity on an otherwise EMPTY account (only identity, no
        computers) moves here; an account WITH computers is refused
        (409), never merged. No e-mail-based merge, ever."""
        pid_hash = _sha("%s:%s" % (provider, provider_id))
        with self._lock:
            data = self._load()
            me = next((u for u in data["users"]
                       if u.get("id") == user_id), None)
            if me is None:
                return 404, {"error": "account not found",
                             "detail_ar": "الحساب ده مش موجود."}
            for u in data["users"]:
                for ident in self._identities(u):
                    if not hmac.compare_digest(
                            pid_hash, str(ident.get("id_hash") or "")):
                        continue
                    if u["id"] == user_id:
                        return 200, dict(self._summary(me),
                                         already_linked=True)
                    other_pcs = [c for c in data["computers"]
                                 if c.get("user_id") == u["id"]
                                 and not c.get("revoked")]
                    if (len(self._identities(u)) == 1 and not other_pcs
                            and not any(
                                i.get("provider") == provider
                                for i in self._identities(me))):
                        moved = dict(ident)
                        if name:
                            moved["name"] = str(name)[:80]
                        if email:
                            moved["email_hash"] = _sha(
                                str(email).strip().lower())
                        moved["linked_at"] = time.time()
                        self._identities(me).append(moved)
                        data["users"] = [x for x in data["users"]
                                         if x["id"] != u["id"]]
                        for sess in data["sessions"]:
                            if sess.get("user_id") == u["id"]:
                                sess["revoked"] = True
                        data["link_codes"] = [
                            c for c in data["link_codes"]
                            if c.get("user_id") != u["id"]]
                        self._save(data)
                        return 200, dict(
                            self._summary(me), already_linked=False,
                            moved_from_empty_account=True)
                    return 409, {
                        "error": "identity_in_use",
                        "detail_ar": "الحساب ده مربوط أصلًا بحساب "
                                     "بيكوك تاني فيه كمبيوترات، فما "
                                     "ربطناهوش ولا دمجنا الحسابين. "
                                     "سجّل دخولك بيه لو هو حسابك، أو "
                                     "استخدم حساب تاني للربط."}
            if any(i.get("provider") == provider
                   for i in self._identities(me)):
                return 409, {
                    "error": "provider_already_linked",
                    "detail_ar": "عندك حساب من نفس النوع مربوط أصلًا. "
                                 "افصله الأول لو عايز تبدّله."}
            self._identities(me).append({
                "provider": str(provider)[:24], "id_hash": pid_hash,
                "name": str(name or "")[:80],
                "email_hash": (_sha(str(email).strip().lower())
                               if email else ""),
                "linked_at": time.time()})
            self._save(data)
            return 200, dict(self._summary(me), already_linked=False)

    def unlink_identity(self, user_id, provider):
        """Remove one identity; the last one can never be removed, and
        sessions issued through it die immediately."""
        with self._lock:
            data = self._load()
            me = next((u for u in data["users"]
                       if u.get("id") == user_id), None)
            if me is None:
                return 404, {"error": "account not found",
                             "detail_ar": "الحساب ده مش موجود."}
            ids = self._identities(me)
            if not any(i.get("provider") == provider for i in ids):
                return 404, {"error": "identity not linked",
                             "detail_ar": "الحساب ده مش مربوط أصلًا."}
            if len(ids) <= 1:
                return 409, {
                    "error": "last_identity",
                    "detail_ar": "ده آخر حساب مربوط، فمش هنفصله عشان "
                                 "ما تخسرش دخولك وكمبيوتراتك. اربط "
                                 "الحساب التاني الأول."}
            me["identities"] = [i for i in ids
                                if i.get("provider") != provider]
            for sess in data["sessions"]:
                if (sess.get("user_id") == user_id
                        and sess.get("provider") == provider):
                    sess["revoked"] = True
            self._save(data)
            return 200, dict(self._summary(me), ok=True,
                             detail_ar="اتفضل الحساب من حساب بيكوك. "
                                       "كمبيوتراتك زي ما هي.")

    def user_by_id(self, user_id):
        with self._lock:
            for u in self._load()["users"]:
                if u.get("id") == user_id:
                    return self._summary(u)
        return None

    def issue_session(self, user_id, provider=""):
        token = secrets.token_urlsafe(32)
        now = time.time()
        with self._lock:
            data = self._load()
            self._prune(data, now)
            data["sessions"].append({
                "token_hash": _sha(token), "user_id": user_id,
                "provider": str(provider or "")[:24],
                "created_at": now, "expires_at": now + SESSION_TTL,
                "revoked": False})
            self._save(data)
        return token

    def verify_session(self, token):
        """User id for a live session token, else None."""
        token = str(token or "").strip()
        if len(token) < 24:
            return None
        digest = _sha(token)
        now = time.time()
        with self._lock:
            data = self._load()
            for s in data["sessions"]:
                if s.get("revoked") or now > float(s.get("expires_at") or 0):
                    continue
                if hmac.compare_digest(digest, str(s.get("token_hash") or "")):
                    return s.get("user_id")
        return None

    # -- linking a computer ----------------------------------------------
    def start_link(self, user_id):
        """Short one-time code the user types into the companion on
        THEIR computer. Shown once; only its hash is stored."""
        raw = "".join(secrets.choice(_CODE_ALPHABET) for _ in range(8))
        code = raw[:4] + "-" + raw[4:]
        now = time.time()
        with self._lock:
            data = self._load()
            self._prune(data, now)
            # One live code per user: a new code kills the old one.
            data["link_codes"] = [c for c in data["link_codes"]
                                  if c.get("user_id") != user_id]
            data["link_codes"].append({
                "code_hash": _sha(_norm_code(code)), "user_id": user_id,
                "expires_at": now + LINK_CODE_TTL, "attempts": 0,
                "used": False, "created_at": now})
            self._save(data)
        return {"code": code, "expires_in": LINK_CODE_TTL,
                "qr_payload": "peacock-mythos://computer-link?code=" + code,
                "detail_ar": "افتح رفيق بيكوك على كمبيوترك واكتب الرمز ده "
                             "مرة واحدة. الرمز صالح ١٠ دقائق ولمرة واحدة."}

    def enroll(self, code, name="", platform=""):
        """Companion presents the user's code once -> computer token."""
        now = time.time()
        given = _sha(_norm_code(code))
        with self._lock:
            data = self._load()
            self._prune(data, now)
            entry = None
            for c in data["link_codes"]:
                if hmac.compare_digest(given, str(c.get("code_hash") or "")):
                    entry = c
                    break
            if entry is None:
                # Wrong guesses burn every live code's budget slowly is
                # unfair; instead count globally per code presented is
                # impossible (unknown which). Rate-limit at bridge.
                self._save(data)
                return 403, {"error": "bad link code",
                             "detail_ar": "الرمز غلط أو انتهى؛ اعمل رمز "
                                          "جديد من التطبيق."}
            entry["used"] = True
            token = secrets.token_urlsafe(32)
            comp = {"id": "pc-" + uuid.uuid4().hex[:12],
                    "user_id": entry["user_id"],
                    "name": (str(name or "").strip() or "كمبيوتري")[:80],
                    "platform": str(platform or "")[:40],
                    "token_hash": _sha(token),
                    "created_at": now, "last_seen": now,
                    "revoked": False}
            data["computers"].append(comp)
            self._prune(data, now)
            self._save(data)
        return 201, {"ok": True, "computer_id": comp["id"],
                     "computer_token": token, "name": comp["name"],
                     "detail_ar": "اتربط الكمبيوتر بحسابك."}

    def verify_computer(self, token):
        """Computer dict for a live computer token, else None.
        Revocation is immediate: checked on every call."""
        token = str(token or "").strip()
        if len(token) < 24:
            return None
        digest = _sha(token)
        now = time.time()
        with self._lock:
            data = self._load()
            for c in data["computers"]:
                if c.get("revoked"):
                    continue
                if hmac.compare_digest(digest, str(c.get("token_hash") or "")):
                    c["last_seen"] = now
                    self._save(data)
                    return {"id": c["id"], "user_id": c["user_id"],
                            "name": c.get("name") or ""}
        return None

    def list_computers(self, user_id):
        now = time.time()
        with self._lock:
            data = self._load()
            return [{"id": c["id"], "name": c.get("name") or "",
                     "platform": c.get("platform") or "",
                     "online": (not c.get("revoked")
                                and now - float(c.get("last_seen") or 0)
                                <= ONLINE_SECONDS),
                     "last_seen": c.get("last_seen"),
                     "created_at": c.get("created_at")}
                    for c in data["computers"]
                    if c.get("user_id") == user_id and not c.get("revoked")]

    def revoke_computer(self, user_id, computer_id):
        """Only the owning user can revoke; effective immediately."""
        with self._lock:
            data = self._load()
            for c in data["computers"]:
                if c.get("id") == computer_id:
                    if c.get("user_id") != user_id:
                        return 403, {"error": "not your computer",
                                     "detail_ar": "الكمبيوتر ده مش بتاعك."}
                    c["revoked"] = True
                    c["revoked_at"] = time.time()
                    # Queued work for a revoked computer dies with it.
                    for cmd in data["commands"]:
                        if (cmd.get("computer_id") == computer_id
                                and cmd.get("status") in
                                ("queued", "pending_approval", "running")):
                            cmd["status"] = "cancelled"
                    self._save(data)
                    return 200, {"ok": True,
                                 "detail_ar": "اتفضل الكمبيوتر فورًا."}
        return 404, {"error": "computer not found",
                     "detail_ar": "الكمبيوتر ده مش موجود."}

    # -- commands ----------------------------------------------------------
    def create_command(self, user_id, computer_id, tool, args):
        tool = str(tool or "").strip()
        if tool not in TOOLS:
            return 400, {"error": "unknown tool"}
        args = args if isinstance(args, dict) else {}
        if len(json.dumps(args, ensure_ascii=False)) > 60000:
            return 413, {"error": "args too large"}
        now = time.time()
        with self._lock:
            data = self._load()
            comp = next((c for c in data["computers"]
                         if c.get("id") == computer_id), None)
            if comp is None or comp.get("revoked"):
                return 404, {"error": "computer not found",
                             "detail_ar": "الكمبيوتر ده مش مربوط."}
            if comp.get("user_id") != user_id:
                # Isolation: another user's (or the owner's) computer
                # is unreachable, whatever id was guessed.
                return 403, {"error": "not your computer",
                             "detail_ar": "الكمبيوتر ده مش بتاعك."}
            approve = needs_approval(tool, args)
            cmd = {"id": "cmd-" + uuid.uuid4().hex[:12],
                   "user_id": user_id, "computer_id": computer_id,
                   "tool": tool, "args": args,
                   "status": "pending_approval" if approve else "queued",
                   "needs_approval": approve,
                   "created_at": now, "expires_at": now + COMMAND_TTL,
                   "result": None}
            data["commands"].append(cmd)
            self._prune(data, now)
            self._save(data)
        return 201, {"ok": True, "command_id": cmd["id"],
                     "status": cmd["status"],
                     "needs_approval": approve,
                     "detail_ar": ("العملية دي حساسة ومحتاجة موافقتك "
                                   "قبل ما تتنفذ." if approve
                                   else "اتبعتت لكمبيوترك.")}

    def approve_command(self, user_id, command_id, approved=True):
        with self._lock:
            data = self._load()
            for cmd in data["commands"]:
                if cmd.get("id") == command_id:
                    if cmd.get("user_id") != user_id:
                        return 403, {"error": "not your command"}
                    if cmd.get("status") != "pending_approval":
                        return 409, {"error": "not awaiting approval",
                                     "status": cmd.get("status")}
                    cmd["status"] = "queued" if approved else "rejected"
                    self._save(data)
                    return 200, {"ok": True, "status": cmd["status"]}
        return 404, {"error": "command not found"}

    def get_command(self, user_id, command_id):
        with self._lock:
            for cmd in self._load()["commands"]:
                if cmd.get("id") == command_id:
                    if cmd.get("user_id") != user_id:
                        return 403, {"error": "not your command"}
                    return 200, {"command_id": cmd["id"],
                                 "computer_id": cmd["computer_id"],
                                 "tool": cmd["tool"],
                                 "status": cmd["status"],
                                 "needs_approval": cmd.get("needs_approval"),
                                 "result": cmd.get("result"),
                                 "created_at": cmd.get("created_at"),
                                 "finished_at": cmd.get("finished_at")}
        return 404, {"error": "command not found"}

    def poll(self, computer):
        """Companion: next queued command for ITS computer only."""
        now = time.time()
        with self._lock:
            data = self._load()
            for cmd in data["commands"]:
                if cmd.get("computer_id") != computer["id"]:
                    continue
                if cmd.get("status") == "queued":
                    if now > float(cmd.get("expires_at") or 0):
                        cmd["status"] = "expired"
                        continue
                    cmd["status"] = "running"
                    cmd["started_at"] = now
                    self._save(data)
                    return {"command_id": cmd["id"], "tool": cmd["tool"],
                            "args": cmd.get("args") or {}}
            self._save(data)
        return None

    def submit_result(self, computer, command_id, result):
        with self._lock:
            data = self._load()
            for cmd in data["commands"]:
                if cmd.get("id") == command_id:
                    if cmd.get("computer_id") != computer["id"]:
                        return 403, {"error": "not your command"}
                    if cmd.get("status") not in ("running", "queued"):
                        return 409, {"error": "command not running",
                                     "status": cmd.get("status")}
                    text = json.dumps(result, ensure_ascii=False) \
                        if not isinstance(result, str) else result
                    cmd["result"] = text[:60000]
                    cmd["status"] = "done"
                    cmd["finished_at"] = time.time()
                    self._save(data)
                    return 200, {"ok": True}
        return 404, {"error": "command not found"}

    # -- test cleanup --------------------------------------------------------
    def cleanup_test(self):
        """Remove marked test users and everything they own."""
        with self._lock:
            data = self._load()
            test_ids = {u["id"] for u in data["users"] if u.get("test")}
            data["users"] = [u for u in data["users"]
                             if u["id"] not in test_ids]
            data["sessions"] = [s for s in data["sessions"]
                                if s.get("user_id") not in test_ids]
            data["computers"] = [c for c in data["computers"]
                                 if c.get("user_id") not in test_ids]
            data["link_codes"] = [c for c in data["link_codes"]
                                  if c.get("user_id") not in test_ids]
            data["commands"] = [c for c in data["commands"]
                                if c.get("user_id") not in test_ids]
            self._save(data)
            return sorted(test_ids)


_STORE = None
_STORE_LOCK = threading.Lock()


def store():
    global _STORE
    with _STORE_LOCK:
        if _STORE is None:
            _STORE = ComputerStore()
        return _STORE


def _bearer(headers):
    auth = str(headers.get("Authorization") or "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return str(headers.get("X-Peacock-Token") or "").strip()


def handle(method, route, query, payload, headers, resolve_device):
    """HTTP logic for /computers/*. Returns (status, obj).

    resolve_device(token) -> {"id","role"} or None, supplied by the
    bridge (paired-phone store). An owner-role device acts as the owner
    user; a public "user" device alone gets NOTHING here -- computer
    access needs a signed-in identity session (Google or Facebook,
    same Peacock account) or the owner.
    """
    st = store()
    payload = payload if isinstance(payload, dict) else {}
    token = _bearer(headers)
    session_token = str(headers.get("X-Peacock-Session") or "").strip()

    # Companion routes: computer credential only.
    if route in ("/computers/agent/poll", "/computers/agent/result"):
        comp = st.verify_computer(token)
        if comp is None:
            return 401, {"error": "computer credential required",
                         "detail_ar": "الكمبيوتر ده مش مربوط أو اتفضل."}
        if route == "/computers/agent/poll":
            cmd = st.poll(comp)
            return 200, {"ok": True, "command": cmd}
        return st.submit_result(comp, payload.get("command_id"),
                                payload.get("result"))

    # Enrollment: the one-time code IS the credential (user consent).
    if route == "/computers/enroll":
        return st.enroll(payload.get("code"), payload.get("name"),
                         payload.get("platform"))

    # Everything else: signed-in user session, or the owner device.
    user_id = st.verify_session(session_token or token)
    if user_id is None and token:
        dev = resolve_device(token) if resolve_device else None
        if dev and dev.get("role") == "owner":
            user_id = OWNER_USER
    if user_id is None:
        if not token and not session_token:
            return 401, {"error": "sign-in required",
                         "detail_ar": "سجّل دخولك الأول."}
        return 403, {"error": "sign-in required",
                     "detail_ar": "سجّل دخولك بحسابك عشان تشوف كمبيوترك. "
                                  "حسابك لوحده ما بيفتحش أي كمبيوتر؛ "
                                  "كل كمبيوتر بيتربط بموافقة صاحبه مرة "
                                  "واحدة."}

    if method == "GET" and route == "/computers":
        me = ({"id": OWNER_USER, "name": "صاحب الحساب", "identities": []}
              if user_id == OWNER_USER else st.user_by_id(user_id))
        return 200, {"ok": True, "user": me,
                     "computers": st.list_computers(user_id)}
    if method == "GET" and route == "/computers/account":
        if user_id == OWNER_USER:
            return 200, {"ok": True,
                         "user": {"id": OWNER_USER,
                                  "name": "صاحب الحساب",
                                  "identities": []}}
        return 200, {"ok": True, "user": st.user_by_id(user_id)}
    if route == "/computers/account/unlink":
        if user_id == OWNER_USER:
            return 409, {"error": "owner account",
                         "detail_ar": "حساب صاحب التطبيق ما بيتفصلش "
                                      "من هنا."}
        if payload.get("confirm") is not True:
            return 400, {"error": "confirmation required",
                         "detail_ar": "أكّد فصل الحساب الأول."}
        return st.unlink_identity(user_id,
                                  str(payload.get("provider") or ""))
    if route == "/computers/link-code":
        return 200, dict({"ok": True}, **st.start_link(user_id))
    if route == "/computers/revoke":
        return st.revoke_computer(user_id, payload.get("computer_id"))
    if route == "/computers/command":
        return st.create_command(user_id, payload.get("computer_id"),
                                 payload.get("tool"), payload.get("args"))
    if route == "/computers/command/approve":
        return st.approve_command(
            user_id, payload.get("command_id"),
            approved=payload.get("approved", True) is not False)
    if method == "GET" and route == "/computers/command/status":
        return st.get_command(user_id, (query or {}).get("id", ""))
    return 404, {"error": "not found"}
