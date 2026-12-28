import hashlib, io, os
P = r"C:\Users\SMarTech\PeacockBuilds\mythos-src\bridge"
man = os.path.join(P, "MANIFEST.sha256")
names = []
for line in io.open(man, encoding="utf-8"):
    line = line.strip()
    if not line:
        continue
    names.append(line.split()[-1].lstrip("*"))
out = []
for name in sorted(names):
    path = os.path.join(P, name)
    h = hashlib.sha256(io.open(path, "rb").read()).hexdigest()
    out.append("%s  %s" % (h, name))
io.open(man, "w", encoding="utf-8", newline="\n").write("\n".join(out) + "\n")
print("regenerated", len(out), "entries")
