#!/usr/bin/env python3
"""Checks against the Spring Boot sample on 127.0.0.1:18090 (works for form B and form C)."""
import socket, http.client, hashlib, threading, time, sys, os

HOST, PORT = "127.0.0.1", 18090
fails = []
def check(ok, what):
    print(("  ok   " if ok else "  FAIL ") + what, flush=True)
    if not ok: fails.append(what)

_blk = bytes((((j % 251) * 131 + 7) & 0xff) for j in range(251))
def pat(n): return (_blk * (n // 251 + 1))[:n]

def req(method, path, body=None, headers=None, timeout=60):
    c = http.client.HTTPConnection(HOST, PORT, timeout=timeout); c.request(method, path, body, headers or {})
    r = c.getresponse(); d = r.read(); c.close(); return r.status, d

s, d = req("GET", "/hello?name=x"); check(s == 200 and d == b"hello x\n", "GET /hello")
for n in (0, 1, 1459, 1460, 1461, 65536, 1 << 20):
    s, d = req("GET", "/size/%d" % n); check(s == 200 and d == pat(n), "GET /size/%d (%d B intact)" % (n, n))
t0 = time.time(); s, d = req("GET", "/size/%d" % (32 << 20)); dt = time.time() - t0
check(s == 200 and hashlib.sha256(d).digest() == hashlib.sha256(pat(32 << 20)).digest(), "download 32 MiB, SHA matches (%.1f MiB/s)" % (32 / dt))
for n in (0, 1, 5000, 1 << 20, 24 << 20):
    b = os.urandom(n)
    t0 = time.time(); s, d = req("POST", "/sum", b, {"Content-Type": "application/octet-stream"}); dt = time.time() - t0
    check(s == 200 and d.decode().split() == [str(n), hashlib.sha256(b).hexdigest()], "POST %d B, server SHA matches%s" % (n, " (%.1f MiB/s)" % (n / dt / 1048576) if n > 1 << 20 else ""))

# keep-alive: many requests on one connection
c = http.client.HTTPConnection(HOST, PORT, timeout=30); ok = True
for i in range(2000):
    c.request("GET", "/size/%d" % (i % 3000)); r = c.getresponse(); d = r.read()
    if r.status != 200 or d != pat(i % 3000): ok = False; break
c.close(); check(ok, "2000 keep-alive requests on one connection")

# slow reader: window closes, server must wait and resume
sk = socket.create_connection((HOST, PORT)); sk.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 65536); sk.settimeout(60)
sk.sendall(b"GET /size/6000000 HTTP/1.1\r\nHost: t\r\n\r\n"); time.sleep(1.5)
buf = b""
while b"\r\n\r\n" not in buf: buf += sk.recv(65536)
head, _, rest = buf.partition(b"\r\n\r\n"); n = int([l.split(b":")[1] for l in head.split(b"\r\n") if l.lower().startswith(b"content-length")][0])
body = bytearray(rest)
while len(body) < n:
    d = sk.recv(65536)
    if not d: break
    body += d; time.sleep(0.0005)
sk.close(); check(bytes(body) == pat(6000000), "6 MB to a client that stalls 1.5 s before reading (small receive buffer)")

# client aborts mid-transfer, server survives
import struct
for _ in range(20):
    sk = socket.create_connection((HOST, PORT)); sk.sendall(b"GET /size/20000000 HTTP/1.1\r\nHost: t\r\n\r\n"); sk.recv(1000)
    sk.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0)); sk.close()
time.sleep(0.5); s, d = req("GET", "/hello"); check(s == 200, "20 clients reset mid-download, server still answers")

# many parallel connections
res = []; errs = []
def w():
    try: s, d = req("GET", "/size/200000"); res.append(s == 200 and d == pat(200000))
    except Exception as e: res.append(False); errs.append(repr(e))
ts = [threading.Thread(target=w) for _ in range(150)]; t0 = time.time(); [(t.start(), time.sleep(0.01)) for t in ts]; [t.join() for t in ts]  # 10 ms apart: QEMU user networking drops SYNs of a simultaneous burst (same on Linux guests)
check(len(res) == 150 and all(res), "150 parallel connections x 200 KB (%.1fs)%s" % (time.time() - t0, (" errors: " + str(sorted(set(errs)))) if errs else ""))
# connection that never sends: server should keep going
idle = [socket.create_connection((HOST, PORT)) for _ in range(50)]
s, d = req("GET", "/hello"); check(s == 200, "50 idle connections open, requests still served")
[i.close() for i in idle]
time.sleep(1); s, d = req("GET", "/hello"); check(s == 200, "still alive after closing them")
print("FAILURES: %d" % len(fails)); sys.exit(len(fails))
