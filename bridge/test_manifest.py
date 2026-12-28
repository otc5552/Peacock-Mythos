# The manifest is only worth having if a stale one fails.
#
# It lists the bridge files that must not change unnoticed. Regenerate it with
# refresh_manifest.py after a deliberate change; this file fails when someone
# edits a listed file and forgets, which is the only case it exists for.
import hashlib
import io
import os
import sys

P = os.path.dirname(os.path.abspath(__file__))
man = os.path.join(P, "MANIFEST.sha256")
if not os.path.exists(man):
    print("FAIL no MANIFEST.sha256")
    sys.exit(1)
bad = []
missing = []
checked = 0
for line in io.open(man, encoding="utf-8"):
    line = line.strip()
    if not line:
        continue
    parts = line.split()
    want, name = parts[0], parts[-1].lstrip("*")
    path = os.path.join(P, name)
    checked += 1
    if not os.path.exists(path):
        missing.append(name)
        continue
    got = hashlib.sha256(io.open(path, "rb").read()).hexdigest()
    if got != want:
        bad.append(name)
for name in bad:
    print("FAIL changed without a manifest refresh: " + name)
for name in missing:
    print("FAIL listed but missing: " + name)
if bad or missing:
    print("%d/%d entries stale - run: python refresh_manifest.py" % (len(bad) + len(missing), checked))
    sys.exit(1)
print("manifest matches all %d entries" % checked)
