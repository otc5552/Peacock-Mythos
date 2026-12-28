# Owner-level actions need the owner, not whoever can reach the port.
#
# Today: settings.json is the master switch (one line of JSON, no auth), the
# device token is the only thing a non-loopback caller needs, and both
# _hard_deny_integration and /agent/approve accept approved:true from the
# request body, so a caller can approve the card it was just refused.
#
# Contract this file pins (the bridge must provide it):
#   owner_secret_ensure() / owner_secret_present() / owner_secret_path()
#   owner_sign(digest, nonce, expires) -> proof hex
#   owner_verify(digest, nonce, expires, proof) -> bool, consumes the nonce
#   owner_enable_bundle(value) -> proof bundle for the settings change
#   owner_card_new(tool, args, level, ttl=60) -> dict(id, nonce, expires, digest)
#   owner_card_answer(card) -> proof bundle
# A proof bundle is a dict with id, nonce, expires, digest, proof.
import json
import os
import sys
import tempfile
import time
from pathlib import Path

TMP = Path(tempfile.mkdtemp(prefix="peacock-owner-"))
os.environ["PEACOCK_MEMORY_DIR"] = str(TMP / "memory")
os.environ["PEACOCK_ECO_DIR"] = str(TMP / "eco")
os.environ["PEACOCK_AGENT_DIR"] = str(TMP / "agent")
os.environ["PEACOCK_PROJECTS_DIR"] = str(TMP / "projects")
os.environ["PEACOCK_SCHEDULER_FILE"] = str(TMP / "agent" / "scheduler.json")
os.environ.pop("PEACOCK_OWNER_MODE", None)
for _k in list(os.environ):
    if _k.lower() in ("http_proxy", "https_proxy") or _k in ("GITHUB_TOKEN", "GH_TOKEN"):
        del os.environ[_k]
os.environ["no_proxy"] = "*"
sys.path.insert(0, str(Path(__file__).resolve().parent))
import peacock_bridge as b

b.LOG = TMP / "audit.log"
b.HOME = TMP / "home"
b.HOME.mkdir(parents=True, exist_ok=True)
b.SETTINGS_FILE = TMP / "settings.json"
# The secret path is computed at import time from HOME, so point it at the
# temp dir too, and stub the tool runner: a security test must never run a
# real shell action (the first version did, and it wedged the bridge).
b.OWNER_SECRET_FILE = TMP / "owner-secret.bin"
b._OWNER["secret"] = None
b._OWNER_USED.clear()
b._agent_run_tool = lambda tool, args, **kw: "stub: " + str(tool)
b._SETTINGS["loaded"] = False
fails = []


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (" :: " + detail if detail and not ok else ""))
    if not ok:
        fails.append(name)


def audit_text():
    try:
        return b.LOG.read_text(encoding="utf-8")
    except OSError:
        return ""


# --- 1. the settings file is not the switch -------------------------------
check("no owner secret exists yet", b.owner_secret_present() is False)
b.SETTINGS_FILE.write_text('{"minimal_restrictions": true}', encoding="utf-8")
b._SETTINGS["loaded"] = False
check("a hand-written settings.json does not enable owner mode",
      b.minimal_restrictions() is False and b.owner_active() is False,
      "owner_active=%s" % b.owner_active())
check("the tamper is audited",
      "TAMPER" in audit_text() or "unsigned" in audit_text().lower())


# --- 2. the secret lives apart from pairing -------------------------------
check("owner_secret_ensure creates one", b.owner_secret_ensure() is True)
check("a second call finds it", b.owner_secret_ensure() is False)
check("owner_secret_present is true", b.owner_secret_present() is True)
check("the secret is not the settings file",
      Path(str(b.owner_secret_path())) != Path(str(b.SETTINGS_FILE)))


# --- 3. enabling owner mode needs a proof --------------------------------
bundle = b.owner_enable_bundle(True)
check("an enable proof can be built", bool(bundle and bundle.get("proof")))
check("a valid enable proof enables owner mode", b.owner_enable(bundle)[0] is True)
check("owner mode is on afterwards", b.owner_active() is True)
check("the enable is audited", "OWNER-MODE" in audit_text())
check("replaying the same proof is refused", b.owner_enable(bundle)[0] is False)
check("the replay is audited", "REPLAY" in audit_text().upper())


# --- 4. the stored value is signed ---------------------------------------
data = json.loads(Path(str(b.SETTINGS_FILE)).read_text(encoding="utf-8"))
stored = data.get("minimal_restrictions")
check("minimal_restrictions is stored signed",
      isinstance(stored, dict) and "proof" in stored, str(stored)[:120])
Path(str(b.SETTINGS_FILE)).write_text('{"minimal_restrictions": true}', encoding="utf-8")
b._SETTINGS["loaded"] = False
check("stripping the signature turns owner mode off", b.minimal_restrictions() is False)


# --- 5. cards: single use, bound to the exact action ---------------------
card = b.owner_card_new("laptop_shell", {"command": "Get-Date"}, "C")
check("a card carries id, nonce, expiry and digest",
      all(k in card for k in ("id", "nonce", "expires", "digest")))
answer = b.owner_card_answer(card)
check("a card answer carries a proof", bool(answer.get("proof")))
check("a valid card verifies once", b.owner_card_verify(answer) is True)
check("the same card does not verify twice", b.owner_card_verify(answer) is False)
card2 = b.owner_card_new("laptop_shell", {"command": "Get-Date"}, "C")
tampered = dict(b.owner_card_answer(card2), digest=card2["digest"] + "x")
check("a proof for a different action is refused", b.owner_card_verify(tampered) is False)
old = b.owner_card_new("laptop_shell", {"command": "Get-Date"}, "C", ttl=-1)
check("an expired card is refused", b.owner_card_verify(b.owner_card_answer(old)) is False)


# --- 6. approved:true is not a card --------------------------------------
b._gh_cli_authed = lambda: True
posted = []


def fake_gh(method, path, payload=None):
    posted.append((method, path))
    if path == "user":
        return 200, {"login": "otc5552"}
    if method == "POST":
        return 201, {"html_url": "https://github.com/x/issues/1", "number": 1}
    return 200, []


b._GH_BACKEND = fake_gh
code, out = b.integration_action({"integration": "github", "action": "create_issue",
                                  "approved": True,
                                  "args": {"repo": "peacock", "title": "t", "body": "b"}})
check("create_issue with approved:true alone is refused", code == 403, "%s %s" % (code, out))
check("and nothing was posted", not any(m == "POST" for m, _p in posted))
posted.clear()
issue_card = b.owner_card_new("integration:github:create_issue",
                              {"repo": "peacock", "title": "t", "body": "b"}, "C")
code, out = b.integration_action({"integration": "github", "action": "create_issue",
                                  "owner_proof": b.owner_card_answer(issue_card),
                                  "args": {"repo": "peacock", "title": "t", "body": "b"}})
check("create_issue with a real card is allowed", code in (200, 201), "%s %s" % (code, out))
check("and it posted once", sum(1 for m, _p in posted if m == "POST") == 1)


# --- 7. /agent/approve is not self-service -------------------------------
def pending(aid):
    b._AGENT_PENDING[aid] = {"tool": "laptop_shell", "args": {"command": "Get-Date"},
                             "why": "test", "steps": [], "messages": [],
                             "expires": time.time() + 60, "level": "C",
                             "deterministic": False}
    b._pending_save()


pending("card-test")
code, out = b.agent_approve({"id": "card-test", "approved": True})
check("approve with approved:true alone is refused", code == 403, "%s %s" % (code, out))
pending("card-test2")
card3 = b.owner_card_new("laptop_shell", {"command": "Get-Date"}, "C")
code, out = b.agent_approve({"id": "card-test2", "approved": True,
                             "owner_proof": b.owner_card_answer(card3)})
check("approve with a real card runs the tool",
      code == 200 and out.get("status") not in ("rejected", "expired"),
      "%s %s" % (code, str(out)[:200]))

print("FAILED: %d checks" % len(fails))
for f in fails:
    print("  -", f)
sys.exit(1 if fails else 0)

