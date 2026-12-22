#!/usr/bin/env bash
# What happens to the kernel when an application fills the shared heap?   heap-probe.sh [extra -D args]
. "$(dirname "$(readlink -f "$0")")/abuse-lib.sh"
echo "== heap full, then a burst of 120 downloads, then recovery (JVM heap 192m)  args: $*"
boot -Xmx192m "$@" || bad "no boot"
python3 - <<'PY' && ok "kernel survived, shed load while the heap was full, and recovered" || bad "see above"
import http.client, time, urllib.request, concurrent.futures as cf, sys
def conn(): return http.client.HTTPConnection("127.0.0.1", 18093, timeout=30)
def call(c, p):
    c.request("GET", p); r = c.getresponse(); return r.status, r.read()
admin = conn()   # opened before the leak: an established connection is not refused
print("  ", call(admin, "/leak?mb=300")[1].decode().strip())
def one(i):
    try: return len(urllib.request.urlopen("http://127.0.0.1:18093/size/300000", timeout=20).read())
    except Exception as e: return type(e).__name__
with cf.ThreadPoolExecutor(120) as ex: rs = list(ex.map(one, range(120)))
good = sum(1 for r in rs if r == 300000)
print("   burst while the heap is full: %d of 120 complete, the rest: %s" % (good, sorted(set(str(r) for r in rs if r != 300000))[:3]))
st, b = call(admin, "/hello"); assert st == 200, "the established connection stopped working"
print("   established connection still served: HTTP", st)
print("   clearing the leak:", call(admin, "/leak/clear")[1].decode().strip())
for i in range(100):
    try:
        if urllib.request.urlopen("http://127.0.0.1:18093/hello", timeout=5).status == 200: break
    except Exception: pass
    time.sleep(0.2)
else: raise SystemExit("new connections are still refused 20 s after the heap recovered")
print("   new connections accepted again after %.1f s" % (i * 0.2))
r = [urllib.request.urlopen("http://127.0.0.1:18093/size/300000", timeout=20).read() for _ in range(3)]
assert all(len(x) == 300000 for x in r)
PY
grep -E "heap guard|ran out of heap|packet loop:|Exception in thread" $LOG | head -6
stop
echo "FAILURES: $fails"
