import os, hashlib, sys
root = sys.argv[1]
skip = {"tmp", "dev", "proc", "sys", "data"}
entries = {}
def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        while True:
            b = f.read(1 << 20)
            if not b: break
            h.update(b)
    return h.hexdigest()
files = dirs = links = nbytes = 0
def visit(vp, rp):
    global files, dirs, links, nbytes
    if os.path.islink(rp): entries[vp] = "L " + os.readlink(rp); links += 1
    elif os.path.isdir(rp):
        entries[vp] = "D"; dirs += 1
        for n in os.listdir(rp): visit(vp + "/" + n, os.path.join(rp, n))
    else:
        sz = os.path.getsize(rp); entries[vp] = "F %d %s" % (sz, sha(rp)); files += 1; nbytes += sz
for n in sorted(os.listdir(root)):
    if n in skip: continue
    visit("/" + n, os.path.join(root, n))
h = hashlib.sha256()
for k in sorted(entries): h.update((k + "\0" + entries[k] + "\n").encode())
print("TREE files=%d dirs=%d links=%d bytes=%d digest=%s" % (files, dirs, links, nbytes, h.hexdigest()))
