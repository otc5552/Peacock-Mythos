"""Public Google sign-in for Peacock Mythos (identity only).

Any install can sign in with Google through the bridge's stable public
address. Scopes are openid/email/profile only -- this never grants the
app Gmail/Drive access and never touches the owner's Google link
(/integrations/google/*, loopback, Desktop client).

Needs a Web OAuth client on the laptop:
  ~/.peacock-mythos/google-web-client.json  {"web": {"client_id": ...,
  "client_secret": ...}}  (flat {"client_id":..., "client_secret":...}
  also accepted). The authorized redirect URI is exactly
  <public base>/auth/google/callback where the public base comes from
  PEACOCK_PUBLIC_BASE or ~/.peacock-mythos/public-base.txt.
No secret is ever returned, logged, or sent to the phone.
"""
import base64
import hashlib
import hmac as _hmac_mod


def _hmac_compare(a, b):
    return _hmac_mod.compare_digest(str(a), str(b))
import json
import os
import secrets
import time
import urllib.parse
import urllib.request
from pathlib import Path

HOME = Path(os.environ.get("PEACOCK_HOME") or Path.home())
STATE_DIR = HOME / ".peacock-mythos"
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo"
SCOPES = "openid email profile"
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
    return (base + "/auth/google/callback") if base else ""


def _client():
    try:
        data = json.loads((STATE_DIR / "google-web-client.json").read_text(
            encoding="utf-8"))
    except Exception:
        return None
    inner = data.get("web") or data
    cid = str(inner.get("client_id") or "").strip()
    secret = str(inner.get("client_secret") or "").strip()
    if "PUT_" in cid or "PUT_" in secret:
        return None  # the example template is not a real client
    return {"client_id": cid, "client_secret": secret} if cid and secret else None


def status():
    ready = bool(_client() and public_base())
    return {
        "configured": ready,
        "client_configured": bool(_client()),
        "public_base": public_base(),
        "redirect_uri": redirect_uri(),
        "scopes": SCOPES.split(),
        "config_file": "google-web-client.json",
        "example_file": "google-web-client.example.json",
        "detail_ar": ("تسجيل جوجل جاهز." if ready else
                      "تسجيل جوجل جاهز في البرنامج، وناقصه خطوة إعداد "
                      "واحدة من صاحب الحساب (اعتماد جوجل رسمي). لسه "
                      "مش شغال للعامة."),
    }


def _pending_path():
    return STATE_DIR / "google-public-pending.json"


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
    os.replace(tmp, _pending_path())


def _prune(data, now):
    return {k: v for k, v in data.items()
            if now - float(v.get("ts", 0)) < TTL}


def start(link_user_id=None):
    client, base = _client(), public_base()
    if not client or not base:
        return 409, {
            "status": "setup_required", "configured": False,
            "redirect_uri": redirect_uri(),
            "detail_ar": "تسجيل جوجل جاهز في البرنامج، وناقصه خطوة "
                         "إعداد واحدة من صاحب الحساب: اعتماد جوجل "
                         "رسمي بنفس عنوان الرجوع ده. لسه مش شغال "
                         "للعامة، والشات شغال من غيره.",
            "setup_url": "https://console.cloud.google.com/apis/credentials",
        }
    state = secrets.token_urlsafe(32)
    nonce = secrets.token_urlsafe(32)
    verifier = secrets.token_urlsafe(64)
    challenge = base64.urlsafe_b64encode(
        hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    now = time.time()
    data = _prune(_load_pending(), now)
    data[hashlib.sha256(state.encode()).hexdigest()] = {
        "verifier": verifier, "ts": now, "kind": "oauth",
        "purpose": "link" if link_user_id else "login",
        "link_user_id": str(link_user_id or ""),
        "nonce_hash": hashlib.sha256(nonce.encode()).hexdigest()}
    _save_pending(data)
    params = {
        "client_id": client["client_id"], "redirect_uri": redirect_uri(),
        "response_type": "code", "scope": SCOPES, "state": state,
        "code_challenge": challenge, "code_challenge_method": "S256",
        "nonce": nonce,
        "prompt": "select_account",
    }
    return 200, {"status": "consent_required", "configured": True,
                 "auth_url": AUTH_URL + "?" + urllib.parse.urlencode(params)}


def _post_form(url, form):
    req = urllib.request.Request(
        url, data=urllib.parse.urlencode(form).encode(),
        headers={"Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _get_json(url, token):
    req = urllib.request.Request(
        url, headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def callback(params):
    """Exchange Google's code; return (code, one-time login code or error)."""
    client = _client()
    if not client:
        return 409, {"error": "setup_required"}
    if params.get("error"):
        return 400, {"error": "google_denied",
                     "detail_ar": "تسجيل جوجل ما اكتملش."}
    state = str(params.get("state") or "")
    code = str(params.get("code") or "")
    data = _prune(_load_pending(), time.time())
    entry = data.pop(hashlib.sha256(state.encode()).hexdigest(), None)
    _save_pending(data)
    if not entry or entry.get("kind") != "oauth" or not code:
        return 400, {"error": "bad_state",
                     "detail_ar": "رابط تسجيل جوجل انتهى، حاول تاني."}
    try:
        tok = _post_form(TOKEN_URL, {
            "code": code, "client_id": client["client_id"],
            "client_secret": client["client_secret"],
            "redirect_uri": redirect_uri(),
            "grant_type": "authorization_code",
            "code_verifier": entry["verifier"]})
        # nonce: the id_token Google returns over this direct TLS
        # exchange must carry the nonce issued at start, binding the
        # identity to this exact flow (state binds the redirect,
        # PKCE binds the code, nonce binds the id_token).
        id_token = str(tok.get("id_token") or "")
        claims = {}
        if id_token.count(".") == 2:
            payload_b64 = id_token.split(".")[1]
            payload_b64 += "=" * (-len(payload_b64) % 4)
            claims = json.loads(base64.urlsafe_b64decode(payload_b64))
        expected = str(entry.get("nonce_hash") or "")
        got = hashlib.sha256(
            str(claims.get("nonce") or "").encode()).hexdigest()
        if not expected or not _hmac_compare(expected, got):
            return 400, {"error": "bad_nonce",
                         "detail_ar": "رابط تسجيل جوجل مش صالح، حاول تاني."}
        info = _get_json(USERINFO_URL, tok["access_token"])
        if claims.get("sub") and str(claims["sub"]) != str(info.get("sub") or ""):
            return 400, {"error": "sub_mismatch",
                         "detail_ar": "رابط تسجيل جوجل مش صالح، حاول تاني."}
    except Exception:
        return 502, {"error": "google_exchange_failed",
                     "detail_ar": "جوجل ما ردتش، حاول تاني."}
    sub = str(info.get("sub") or "")
    if not sub or info.get("email_verified") is False:
        return 403, {"error": "email_not_verified",
                     "detail_ar": "حساب جوجل ده مش موثّق."}
    login_code = secrets.token_urlsafe(32)
    data = _prune(_load_pending(), time.time())
    data[hashlib.sha256(login_code.encode()).hexdigest()] = {
        "kind": "login", "ts": time.time(),
        "purpose": entry.get("purpose") or "login",
        "link_user_id": entry.get("link_user_id") or "",
        "sub_hash": hashlib.sha256(sub.encode()).hexdigest(),
        "name": str(info.get("name") or "")[:80],
        "email": str(info.get("email") or "")[:120]}
    _save_pending(data)
    return 200, {"login_code": login_code,
                 "purpose": entry.get("purpose") or "login",
                 "name": str(info.get("name") or "")[:80],
                 "email": str(info.get("email") or "")[:120]}


def exchange(login_code, device_store, computers=None, session_token=""):
    """One-time code -> Peacock account session + restricted device.

    Same account model as Facebook: the Google identity resolves to
    ONE Peacock account (created on first sign-in), the session sees
    that account's computers, and the device token is the restricted
    public "user" role. With purpose=link the code only links this
    Google identity to the already signed-in account named at start
    (session must match); it never creates/merges accounts by e-mail.
    """
    data = _prune(_load_pending(), time.time())
    entry = data.pop(
        hashlib.sha256(str(login_code or "").encode()).hexdigest(), None)
    _save_pending(data)
    if not entry or entry.get("kind") != "login":
        return 400, {"error": "bad_login_code",
                     "detail_ar": "كود تسجيل جوجل انتهى، حاول تاني."}
    if device_store is None or computers is None:
        return 503, {"error": "pairing module missing"}
    # sub_hash is the stable identity key (raw sub is never stored).
    identity = entry.get("sub_hash") or ""
    if entry.get("purpose") == "link":
        user_id = computers.verify_session(session_token)
        if not user_id or user_id != entry.get("link_user_id"):
            return 403, {
                "error": "link_session_mismatch",
                "detail_ar": "ربط جوجل لازم يتم من داخل حساب بيكوك "
                             "المسجل نفسه. سجّل دخولك الأول وبعدين "
                             "اربط من جوه الحساب."}
        code, out = computers.link_identity(
            user_id, "google", identity, entry.get("name") or "",
            email=entry.get("email") or "")
        if code != 200:
            return code, out
        return 200, {"ok": True, "linked": "google", "user": out,
                     "google": {"name": entry.get("name", ""),
                                "email": entry.get("email", "")},
                     "detail_ar": "اتربط حساب جوجل بحساب بيكوك بتاعك. "
                                  "دلوقتي تقدر تدخل بجوجل أو بفيسبوك "
                                  "وتشوف نفس كمبيوتراتك."}
    user = computers.upsert_user("google", identity,
                                 entry.get("name") or "",
                                 email=entry.get("email") or "")
    session = computers.issue_session(user["id"], provider="google")
    secret = secrets.token_urlsafe(32)
    digest = hashlib.sha256(secret.encode()).hexdigest()
    device_store.request_pairing(entry.get("name") or "مستخدم بيكوك", digest)
    code, out = device_store.claim_pairing(secret)
    if code not in (200, 201):
        return code, out
    out = dict(out)
    out["session_token"] = session
    out["google"] = {"name": entry.get("name", ""),
                     "email": entry.get("email", "")}
    out["user"] = user
    return 200, out
