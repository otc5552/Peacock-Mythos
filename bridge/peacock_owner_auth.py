"""Owner-mode authorization: a signature only the owner's phone can make.

Threat this closes: any command running on the laptop (including one the
agent itself was tricked into running) could switch approvals off by
editing settings.json or POSTing to the bridge from a local/Tailscale
address. Owner mode therefore no longer trusts a settings flag. It is
active only while a short-lived activation record exists whose ECDSA
P-256 signature verifies against the public key enrolled from the
paired phone; the private key never leaves the phone's keystore, so a
local command cannot forge, edit, or extend an activation. Challenges
are single-use nonces (replay of a captured signature fails), every
enroll/activate/disable/reject is audit-logged by the caller, and an
activation expires on its own (24 h max) so a restored old state file
cannot revive it for long.

Stdlib only: P-256 verification is plain integer math below.
"""
import base64
import hashlib
import json
import os
import secrets
import threading
import time
from pathlib import Path

# NIST P-256 domain parameters.
_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_A = _P - 3
_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
_GX = 0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296
_GY = 0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5
_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551

CHALLENGE_TTL = 300          # seconds to answer a challenge
ACTIVATION_TTL = 24 * 3600   # owner mode switches itself off after this
MESSAGE_PREFIX = "peacock-owner-v1"


def _inv(x, mod):
    return pow(x % mod, -1, mod)


def _add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2 and (y1 + y2) % _P == 0:
        return None
    if p1 == p2:
        slope = (3 * x1 * x1 + _A) * _inv(2 * y1, _P) % _P
    else:
        slope = (y2 - y1) * _inv(x2 - x1, _P) % _P
    x3 = (slope * slope - x1 - x2) % _P
    return x3, (slope * (x1 - x3) - y1) % _P


def _mul(k, point):
    result = None
    addend = point
    while k:
        if k & 1:
            result = _add(result, addend)
        addend = _add(addend, addend)
        k >>= 1
    return result


def public_point(private_key):
    """(x, y) for a private scalar; used by tests to build a keypair."""
    return _mul(int(private_key) % _N, (_GX, _GY))


def parse_public_key(b64):
    """Accept a raw 65-byte uncompressed point or X.509 SubjectPublicKeyInfo.

    Returns (x, y) or raises ValueError. The point must be on the curve:
    an off-curve key is how invalid-curve tricks start, so it is refused.
    """
    raw = base64.b64decode(str(b64 or ""), validate=True)
    if len(raw) > 65:  # SPKI: the uncompressed point is the last 65 bytes
        raw = raw[-65:]
    if len(raw) != 65 or raw[0] != 0x04:
        raise ValueError("not a P-256 uncompressed public key")
    x = int.from_bytes(raw[1:33], "big")
    y = int.from_bytes(raw[33:65], "big")
    if not (0 <= x < _P and 0 <= y < _P):
        raise ValueError("public key out of range")
    if (y * y - (x * x * x + _A * x + _B)) % _P != 0:
        raise ValueError("public key is not on P-256")
    return x, y


def _parse_der_signature(raw):
    """DER ECDSA-Sig-Value -> (r, s); Android's SHA256withECDSA emits DER."""
    if len(raw) < 8 or raw[0] != 0x30:
        raise ValueError("bad signature")
    pos = 2
    if raw[1] & 0x80:  # long-form length, not expected at this size
        pos += raw[1] & 0x7F
    out = []
    for _ in range(2):
        if pos + 2 > len(raw) or raw[pos] != 0x02:
            raise ValueError("bad signature")
        size = raw[pos + 1]
        value = int.from_bytes(raw[pos + 2:pos + 2 + size], "big")
        out.append(value)
        pos += 2 + size
    return out


def verify_signature(public_key_b64, message, signature_b64):
    """True only for a valid ECDSA P-256 / SHA-256 signature of `message`."""
    try:
        point = parse_public_key(public_key_b64)
        r, s = _parse_der_signature(base64.b64decode(str(signature_b64 or ""),
                                                      validate=True))
    except Exception:
        return False
    if not (1 <= r < _N and 1 <= s < _N):
        return False
    digest = hashlib.sha256(str(message).encode("utf-8")).digest()
    z = int.from_bytes(digest, "big")
    w = _inv(s, _N)
    check = _add(_mul(z * w % _N, (_GX, _GY)), _mul(r * w % _N, point))
    return check is not None and check[0] % _N == r


def challenge_message(action, nonce, expires, counter, act_expires=0):
    return "%s|%s|%s|%d|%d|%d" % (MESSAGE_PREFIX, action, nonce, expires,
                                   counter, act_expires)


class OwnerAuth:
    """Enrolled phone key + single-use challenges + signed activation."""

    def __init__(self, path, audit=None):
        self.path = Path(path)
        self.audit = audit or (lambda _msg: None)
        self._lock = threading.Lock()

    # -- state ---------------------------------------------------------
    def _load(self):
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except Exception:
            return {}

    def _save(self, data):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
        os.replace(tmp, self.path)

    # -- enrollment ------------------------------------------------------
    def enrolled(self):
        return bool(self._load().get("public_key"))

    def enroll(self, public_key_b64, replace_signature=""):
        """Register the phone's public key, once.

        Replacing an enrolled key needs a signature from the key already
        enrolled (over a fresh challenge), so a local command that finds
        enrollment done cannot swap in its own key.
        """
        try:
            parse_public_key(public_key_b64)
        except Exception as e:
            return 400, {"error": "invalid public key: %s" % e}
        with self._lock:
            data = self._load()
            if data.get("public_key"):
                if data["public_key"] == public_key_b64:
                    return 200, {"status": "already_enrolled"}
                ok, why = self._consume_challenge(
                    data, "replace-key", replace_signature)
                if not ok:
                    self.audit("OWNER enroll-replace REFUSED: " + why)
                    return 403, {"error": "replacing the owner key needs a "
                                          "signature from the enrolled phone"}
            data["public_key"] = public_key_b64
            data["enrolled_at"] = int(time.time())
            data.pop("activation", None)
            self._save(data)
        self.audit("OWNER key enrolled from paired phone")
        return 200, {"status": "enrolled"}

    # -- challenges ------------------------------------------------------
    def challenge(self, action="activate", ttl=ACTIVATION_TTL):
        if action not in ("activate", "replace-key"):
            return 400, {"error": "unknown action"}
        with self._lock:
            data = self._load()
            if not data.get("public_key"):
                return 409, {"error": "owner key not enrolled yet",
                             "detail_ar": "فعّل وضع المالك من التطبيق الأول عشان يتسجل مفتاح هاتفك."}
            nonce = secrets.token_hex(16)
            expires = int(time.time()) + CHALLENGE_TTL
            counter = int(data.get("counter") or 0) + 1
            challenges = {k: v for k, v in (data.get("challenges") or {}).items()
                          if v.get("expires", 0) > time.time()}
            ttl = max(60, min(int(ttl or ACTIVATION_TTL), ACTIVATION_TTL))
            act_expires = int(time.time()) + ttl if action == "activate" else 0
            challenges[nonce] = {"action": action, "expires": expires,
                                 "counter": counter, "act_expires": act_expires}
            data["challenges"] = challenges
            self._save(data)
        return 200, {"nonce": nonce, "expires": expires, "counter": counter,
                     "activation_expires": act_expires,
                     "message": challenge_message(action, nonce, expires,
                                                  counter, act_expires)}

    def _consume_challenge(self, data, action, signature_b64, nonce=""):
        """Verify+burn one challenge. Caller holds the lock and saves."""
        challenges = data.get("challenges") or {}
        chosen = None
        for candidate, rec in list(challenges.items()):
            if rec.get("action") != action:
                continue
            if nonce and candidate != nonce:
                continue
            chosen = (candidate, rec)
            break
        if chosen is None:
            return False, "no live challenge"
        nonce, rec = chosen
        challenges.pop(nonce, None)  # single use, whatever happens next
        data["challenges"] = challenges
        if rec.get("expires", 0) <= time.time():
            return False, "challenge expired"
        message = challenge_message(action, nonce, rec["expires"],
                                    rec["counter"], rec.get("act_expires", 0))
        if not verify_signature(data.get("public_key"), message, signature_b64):
            return False, "bad signature"
        data["counter"] = rec["counter"]
        data["_act_expires"] = rec.get("act_expires", 0)
        return True, message

    # -- activation --------------------------------------------------------
    def activate(self, nonce, signature_b64, ttl=ACTIVATION_TTL):
        # ttl is ignored here: the signed challenge already fixed the
        # activation expiry, so the record cannot be stretched afterwards.
        with self._lock:
            data = self._load()
            if not data.get("public_key"):
                return 409, {"error": "owner key not enrolled yet"}
            ok, detail = self._consume_challenge(
                data, "activate", signature_b64, nonce=str(nonce or ""))
            if not ok:
                self._save(data)  # the burned challenge stays burned
                self.audit("OWNER activation REFUSED: " + detail)
                return 403, {"error": "owner signature rejected: " + detail}
            now = int(time.time())
            act_expires = int(data.pop("_act_expires", 0) or now + ACTIVATION_TTL)
            ttl = max(0, act_expires - now)
            data["activation"] = {
                "counter": data["counter"],
                "activated_at": now,
                "expires": act_expires,
                "message": detail,
                "signature": signature_b64,
            }
            self._save(data)
        self.audit("OWNER mode ACTIVATED by signed phone request, "
                   "expires in %dh" % round(ttl / 3600, 1))
        return 200, {"status": "owner_mode_on", "expires": act_expires}

    def disable(self, why=""):
        with self._lock:
            data = self._load()
            was = bool(data.pop("activation", None))
            self._save(data)
        self.audit("OWNER mode disabled (%s)" % (why or "request"))
        return 200, {"status": "owner_mode_off", "was_on": was}

    def is_active(self):
        """Re-verify the stored activation every time; trust no flag."""
        data = self._load()
        act = data.get("activation") or {}
        if not data.get("public_key") or not act:
            return False
        if act.get("expires", 0) <= time.time():
            return False
        if act.get("counter") != data.get("counter"):
            return False  # a newer challenge/disable superseded this record
        parts = str(act.get("message", "")).split("|")
        if len(parts) != 6 or parts[0] != MESSAGE_PREFIX or parts[1] != "activate":
            return False
        try:
            if int(parts[5]) != int(act.get("expires", 0)):
                return False  # expiry was edited after signing
            if int(parts[4]) != int(act.get("counter", -1)):
                return False
        except ValueError:
            return False
        return verify_signature(data["public_key"], act.get("message", ""),
                                act.get("signature", ""))

    def status(self):
        data = self._load()
        act = data.get("activation") or {}
        return {
            "enrolled": bool(data.get("public_key")),
            "owner_mode": self.is_active(),
            "expires": act.get("expires") if self.is_active() else None,
        }
