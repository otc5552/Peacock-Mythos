"""Facebook Login for Peacock Mythos (identity only).

Official Facebook Login OAuth, mirroring peacock_google_public:
state binds the redirect, the code is exchanged server-side with the
app secret, the access token is verified with debug_token (must belong
to THIS app), then /me gives the app-scoped id + name. Facebook's
classic login issues no nonce (that is OIDC limited login), so state +
server-side exchange + debug_token are the binding here.

Identity ONLY: signing in with Facebook never grants access to any
computer. Each user links their own computer separately, once, with
their consent (see peacock_computers). No Facebook password ever
touches the app, the chat, or this bridge.

Needs a Meta app with the Facebook Login product, configured on the
laptop (never uploaded, secret never printed/logged/returned):
  ~/.peacock-mythos/facebook-app.json  {"app_id": ..., "app_secret": ...}
with Valid OAuth Redirect URI exactly <public base>/auth/facebook/callback
(public base from PEACOCK_PUBLIC_BASE or ~/.peacock-mythos/public-base.txt).
Until that file exists every route answers setup_required honestly.
Public use by people outside the app's roles also needs Meta App
Review for public_profile -- that is Meta's gate, not code.
"""
import hashlib
import hmac
import json
import os
import secrets
import time
import urllib.parse
import urllib.request
from pathlib import Path

HOME = Path(os.environ.get("PEACOCK_HOME") or Path.home())
STATE_DIR = HOME / ".peacock-mythos"
GRAPH = "https://graph.facebook.com/v21.0"
DIALOG = "https://www.facebook.com/v21.0/dialog/oauth"
SCOPES = "public_profile"
TTL = 600


def public_base():
    env = os.environ.get("PEACOCK_PUBLIC_BASE", "").strip().rstrip("/")
    if env:
        return env
    try:
        return (STATE_DIR / "public-base.txt").read_text(
            encoding="utf-8").strip().rstrip("/")
    except OSError:
        return ""


def redirect_uri():
    base = public_base()
    return (base + "/auth/facebook/callback") if base else ""


def _app():
    try:
        data = json.loads((STATE_DIR / "facebook-app.json").read_text(
            encoding="utf-8"))
    except Exception:
        return None
    app_id = str(data.get("app_id") or "").strip()
    secret = str(data.get("app_secret") or "").strip()
    if "PUT_" in app_id or "PUT_" in secret:
        return None
    return {"app_id": app_id, "app_secret": secret} \
        if app_id and secret else None


def status():
    return {
        "configured": bool(_app() and public_base()),
        "app_configured": bool(_app()),
        "public_base": public_base(),
        "redirect_uri": redirect_uri(),
        "scopes": SCOPES.split(),
        "detail_ar": ("تسجيل فيسبوك جاهز." if _app() and public_base()
                      else "تسجيل فيسبوك جاهز في البرنامج، وناقصه خطوة "
                           "إعداد واحدة من صاحب الحساب (تطبيق ميتا "
                           "رسمي). لسه مش شغال للعامة."),
    }


def _pending_path():
    return STATE_DIR / "facebook-pending.json"


def _load_pending():
    try:
        data = json.loads(_pending_path().read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save_pending(data):
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    tmp = _pending_path().with_suffix(".tmp")
    tmp.write_text(json.dumps(data), encoding="utf-8")
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    tmp.replace(_pending_path())


def _prune(data, now):
    return {k: v for k, v in data.items()
            if now - float(v.get("ts", 0)) < TTL}


def start(link_user_id=None):
    app, base = _app(), public_base()
    if not app or not base:
        return 409, {
            "status": "setup_required", "configured": False,
            "redirect_uri": redirect_uri(),
            "detail_ar": "تسجيل فيسبوك جاهز في البرنامج، وناقصه خطوة "
                         "إعداد واحدة: تطبيق ميتا رسمي فيه Facebook "
                         "Login بنفس عنوان الرجوع ده، وحفظ ملف إعداده "
                         "على الجهاز. لسه مش شغال للعامة، والشات شغال "
                         "من غيره.",
            "setup_url": "https://developers.facebook.com/apps/",
        }
    state = secrets.token_urlsafe(32)
    now = time.time()
    data = _prune(_load_pending(), now)
    data[hashlib.sha256(state.encode()).hexdigest()] = {
        "ts": now, "kind": "oauth",
        "purpose": "link" if link_user_id else "login",
        "link_user_id": str(link_user_id or "")}
    _save_pending(data)
    params = {
        "client_id": app["app_id"], "redirect_uri": redirect_uri(),
        "state": state, "response_type": "code", "scope": SCOPES,
    }
    return 200, {"status": "consent_required", "configured": True,
                 "auth_url": DIALOG + "?" + urllib.parse.urlencode(params)}


def _get_json(url):
    req = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def callback(params):
    """Exchange Facebook's code; return (code, one-time login code)."""
    app = _app()
    if not app:
        return 409, {"error": "setup_required"}
    if params.get("error"):
        return 400, {"error": "facebook_denied",
                     "detail_ar": "تسجيل فيسبوك ما اكتملش."}
    state = str(params.get("state") or "")
    code = str(params.get("code") or "")
    data = _prune(_load_pending(), time.time())
    entry = data.pop(hashlib.sha256(state.encode()).hexdigest(), None)
    _save_pending(data)
    if not entry or entry.get("kind") != "oauth" or not code:
        return 400, {"error": "bad_state",
                     "detail_ar": "رابط تسجيل فيسبوك انتهى، حاول تاني."}
    try:
        tok = _get_json(GRAPH + "/oauth/access_token?" +
                        urllib.parse.urlencode({
                            "client_id": app["app_id"],
                            "client_secret": app["app_secret"],
                            "redirect_uri": redirect_uri(),
                            "code": code}))
        access = str(tok.get("access_token") or "")
        if not access:
            raise ValueError("no access token")
        # The token must be valid AND issued for this exact app.
        dbg = _get_json(GRAPH + "/debug_token?" + urllib.parse.urlencode({
            "input_token": access,
            "access_token": app["app_id"] + "|" + app["app_secret"]}))
        info_dbg = (dbg.get("data") or {})
        if (not info_dbg.get("is_valid")
                or str(info_dbg.get("app_id") or "") != app["app_id"]):
            return 400, {"error": "bad_token",
                         "detail_ar": "رابط تسجيل فيسبوك مش صالح، "
                                      "حاول تاني."}
        me = _get_json(GRAPH + "/me?" + urllib.parse.urlencode({
            "fields": "id,name", "access_token": access}))
    except Exception:
        return 502, {"error": "facebook_exchange_failed",
                     "detail_ar": "فيسبوك ما ردش، حاول تاني."}
    fb_id = str(me.get("id") or "")
    if not fb_id:
        return 403, {"error": "no_identity",
                     "detail_ar": "حساب فيسبوك ده ما ادناش هوية."}
    login_code = secrets.token_urlsafe(32)
    data = _prune(_load_pending(), time.time())
    data[hashlib.sha256(login_code.encode()).hexdigest()] = {
        "kind": "login", "ts": time.time(), "fb_id": fb_id,
        "purpose": entry.get("purpose") or "login",
        "link_user_id": entry.get("link_user_id") or "",
        "name": str(me.get("name") or "")[:80]}
    _save_pending(data)
    return 200, {"login_code": login_code,
                 "purpose": entry.get("purpose") or "login",
                 "name": str(me.get("name") or "")[:80]}


def exchange(login_code, device_store, computers, session_token=""):
    """One-time code -> user session + restricted user-role device token.

    The session identifies the Facebook user for "كمبيوتري"; the device
    token is the same restricted public role as any install. Neither
    grants access to anyone's computer by itself.
    """
    data = _prune(_load_pending(), time.time())
    entry = data.pop(
        hashlib.sha256(str(login_code or "").encode()).hexdigest(), None)
    _save_pending(data)
    if not entry or entry.get("kind") != "login":
        return 400, {"error": "bad_login_code",
                     "detail_ar": "كود تسجيل فيسبوك انتهى، حاول تاني."}
    if device_store is None or computers is None:
        return 503, {"error": "pairing module missing"}
    if entry.get("purpose") == "link":
        user_id = computers.verify_session(session_token)
        if not user_id or user_id != entry.get("link_user_id"):
            return 403, {
                "error": "link_session_mismatch",
                "detail_ar": "ربط فيسبوك لازم يتم من داخل حساب بيكوك "
                             "المسجل نفسه. سجّل دخولك الأول وبعدين "
                             "اربط من جوه الحساب."}
        code, out = computers.link_identity(
            user_id, "facebook", entry.get("fb_id"),
            entry.get("name") or "")
        if code != 200:
            return code, out
        return 200, {"ok": True, "linked": "facebook", "user": out,
                     "facebook": {"name": entry.get("name", "")},
                     "detail_ar": "اتربط حساب فيسبوك بحساب بيكوك "
                                  "بتاعك. دلوقتي تقدر تدخل بفيسبوك "
                                  "أو بجوجل وتشوف نفس كمبيوتراتك."}
    user = computers.upsert_user("facebook", entry.get("fb_id"),
                                 entry.get("name") or "")
    session = computers.issue_session(user["id"], provider="facebook")
    secret = secrets.token_urlsafe(32)
    digest = hashlib.sha256(secret.encode()).hexdigest()
    device_store.request_pairing(entry.get("name") or "مستخدم بيكوك",
                                 digest)
    code, out = device_store.claim_pairing(secret)
    if code not in (200, 201):
        return code, out
    out = dict(out)
    out["session_token"] = session
    out["facebook"] = {"name": entry.get("name", "")}
    out["user"] = user
    return 200, out
