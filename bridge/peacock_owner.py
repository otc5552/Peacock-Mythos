"""Owner Mode authentication: a PIN separate from device pairing.

The mode lives in memory only, so editing settings.json or restarting the
bridge never turns it on. The PIN hash is read once, at startup.
Limit: a process running as the same Windows user can still replace the hash
file or the code and wait for a restart.
"""
import hashlib, hmac, json, os, secrets, socket, threading, time
from pathlib import Path

PIN_FILE = Path(os.environ.get("PEACOCK_OWNER_PIN_FILE")
                or Path.home() / ".peacock-mythos" / "owner-pin")
SESSION_SECONDS = 3600
NONCE_SECONDS = 120


def _digest(pin, salt):
    return hashlib.scrypt(pin.encode(), salt=salt, n=2**14, r=8, p=1)


def same_machine(peer):
    """True if the caller's address belongs to this computer (loopback, LAN
    or Tailscale): only a local address can be bound."""
    peer = str(peer).split("%")[0]
    if peer.startswith("::ffff:"):
        peer = peer[7:]
    try:
        family = socket.AF_INET6 if ":" in peer else socket.AF_INET
        with socket.socket(family, socket.SOCK_DGRAM) as s:
            s.bind((peer, 0))
        return True
    except OSError:
        return False


def create_pin(pin, path=None):
    path = Path(path or PIN_FILE)
    if len(pin) < 6:
        raise ValueError("PIN needs at least 6 characters")
    path.parent.mkdir(parents=True, exist_ok=True)
    salt = secrets.token_bytes(16)
    with open(path, "x", encoding="utf-8") as fh:  # never overwrites
        json.dump({"salt": salt.hex(), "hash": _digest(pin, salt).hex()}, fh)


class OwnerAuth:
    def __init__(self, path=None, clock=time.time):
        self.clock = clock
        self.path = Path(path or PIN_FILE)
        self.record = self._load_record()
        self.lock = threading.Lock()
        self.nonces, self.failures, self.locked_until, self.until = {}, 0, 0, 0

    def _load_record(self):
        try:
            record = json.loads(self.path.read_text(encoding="utf-8"))
            bytes.fromhex(record["salt"]), bytes.fromhex(record["hash"])
            return record
        except (OSError, ValueError, KeyError, TypeError):
            return None

    def reload_if_created(self):
        """Pick up a PIN created after startup (secure-entry link), so
        setting the owner PIN never needs a bridge restart. An existing
        record is never re-read: replacing the PIN still needs the file
        removed by the owner himself plus a restart."""
        if self.record is None:
            self.record = self._load_record()
        return self.record is not None

    def nonce(self):
        with self.lock:
            now = self.clock()
            live = [(n, t) for n, t in self.nonces.items() if t > now]
            self.nonces = dict(live[-255:])
            value = secrets.token_hex(16)
            self.nonces[value] = now + NONCE_SECONDS
            return value

    def enable(self, pin, nonce):
        with self.lock:  # parallel guesses must not slip past the lockout
            return self._enable(pin, nonce)

    def _enable(self, pin, nonce):
        """Return "" on success, else the reason it was refused."""
        now = self.clock()
        if not self.record:
            self.reload_if_created()
        if not self.record:
            return "no owner PIN yet: create it from the secure-entry link"
        if now < self.locked_until:
            return "too many wrong attempts, try later"
        if self.nonces.pop(str(nonce), 0) <= now:
            return "stale or reused request"
        salt = bytes.fromhex(self.record["salt"])
        if not hmac.compare_digest(_digest(str(pin), salt).hex(), self.record["hash"]):
            self.failures += 1
            if self.failures >= 5:
                self.failures, self.locked_until = 0, now + 900
            return "wrong PIN"
        self.failures, self.until = 0, now + SESSION_SECONDS
        return ""

    def disable(self):
        self.until = 0

    def active(self):
        return self.clock() < self.until
