#!/usr/bin/env python3
"""Outgoing-connection tests: NetStack dials a Python server on the host side of the tap (10.77.0.1:9000)."""
import socket, threading, time, sys, json, hashlib, http.client

fails = []
def check(ok, what):
    print(("  ok   " if ok else "  FAIL ") + what, flush=True)
    if not ok: fails.append(what)

_blk = bytes((((j % 251) * 131 + 7) & 0xff) for j in range(251))
def pat(n):
    return (_blk * (n // 251 + 1))[:n]

served = {"put_ok": 0, "put_bad": 0, "conns": 0}
def handle(s):
    served["conns"] += 1
    try:
        f = s.makefile("rb"); line = f.readline().split()
        if line[0] == b"GET":
            n = int(line[1]); s.sendall(pat(n)); s.shutdown(socket.SHUT_WR)
            f.read()   # wait for the client's FIN
        elif line[0] == b"PUT":
            n = int(line[1]); d = f.read(n)
            if d == pat(n): served["put_ok"] += 1
            else: served["put_bad"] += 1
            s.sendall(b"OK\n"); s.shutdown(socket.SHUT_WR); f.read()
    except Exception as e:
        print("server error", e)
    finally: s.close()

def serve():
    ls = socket.socket(); ls.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    ls.bind(("10.77.0.1", 9000)); ls.listen(256)
    while True:
        s, _ = ls.accept(); threading.Thread(target=handle, args=(s,), daemon=True).start()

def api(path):
    c = http.client.HTTPConnection("10.77.0.2", 8081, timeout=20); c.request("GET", path); r = c.getresponse(); b = r.read(); c.close(); return json.loads(b)

def dial(mode, n, *extra):
    r = api("/dial/%s/%d%s" % (mode, n, "".join("/" + str(e) for e in extra))); return r["id"]

def wait(i, timeout=60):
    t = time.time()
    while time.time() - t < timeout:
        r = api("/result/%d/x" % i) if False else api("/dial/result/%d/x" % i)
        if r.get("state") == "closed": return r
        time.sleep(0.05)
    return {"state": "timeout"}

threading.Thread(target=serve, daemon=True).start(); time.sleep(0.2)
mode = sys.argv[1] if len(sys.argv) > 1 else "clean"
print("== client mode", mode, flush=True)

r = wait(dial("get", 100)); check(r.get("got") == 100 and not r["bad"] and not r["error"], "dial + download 100 B, FIN handshake both ways")
r = wait(dial("get", 0)); check(r.get("got") == 0 and not r["error"], "download 0 B (immediate FIN)")
t0 = time.time(); r = wait(dial("get", 20 << 20)); dt = time.time() - t0
check(r.get("got") == 20 << 20 and not r["bad"] and not r["error"], "download 20 MiB through our receive path (%.1f MiB/s)" % (20 / dt))
n = 10 << 20; before = served["put_ok"]
t0 = time.time(); r = wait(dial("put", n)); dt = time.time() - t0; time.sleep(0.3)
check(not r.get("error") and served["put_ok"] == before + 1 and served["put_bad"] == 0, "upload 10 MiB through our send path, content verified (%.1f MiB/s)" % (10 / dt))
ids = [dial("get", 200000) for _ in range(40)]
rs = [wait(i) for i in ids]
check(all(x.get("got") == 200000 and not x["bad"] and not x["error"] for x in rs), "40 parallel outgoing connections x 200 KB")
r = wait(dial("get", 10, "10.77.0.1", 9999), 20); check(r.get("state") == "closed" and r["error"], "connect to a closed port: RST -> closed(error)")
i = dial("get", 10, "10.77.0.99", 9000); time.sleep(3)
r = api("/dial/result/%d/x" % i); check(r.get("state") == "running", "unreachable host: still retrying ARP/SYN after 3 s (no crash)")
print("served:", served, flush=True)
c = http.client.HTTPConnection("10.77.0.2", 8080, timeout=20); c.request("GET", "/stats"); print("stats:", c.getresponse().read().decode(), flush=True)
print("FAILURES: %d" % len(fails)); sys.exit(len(fails))
