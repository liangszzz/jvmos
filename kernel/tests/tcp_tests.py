#!/usr/bin/env python3
"""Real-peer TCP tests against NetStack (run inside the test namespace). Exit code = number of failures."""
import socket, time, sys, threading, hashlib, json, struct, os, subprocess

H, P = "10.77.0.2", 8080
fails = []
def check(ok, what):
    print(("  ok   " if ok else "  FAIL ") + what, flush=True)
    if not ok: fails.append(what)

def pat(n):
    p = bytes(((j * 131 + 7) & 0xff) for j in range(251))
    return (p * (n // 251 + 1))[:n]

def conn(rcvbuf=None, nodelay=False):
    s = socket.socket()
    if rcvbuf: s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, rcvbuf)
    if nodelay: s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    s.settimeout(30)
    s.connect((H, P))
    return s

def read_resp(s, buf=b"", slow=0):
    while b"\r\n\r\n" not in buf:
        d = s.recv(65536)
        if not d: raise EOFError("closed before headers")
        buf += d
    head, _, rest = buf.partition(b"\r\n\r\n")
    n = int([l.split(b":")[1] for l in head.split(b"\r\n") if l.lower().startswith(b"content-length")][0])
    body = bytearray(rest)
    while len(body) < n:
        d = s.recv(65536)
        if not d: raise EOFError("closed in body (%d/%d)" % (len(body), n))
        body += d
        if slow: time.sleep(slow)
    return head, bytes(body[:n]), bytes(body[n:])

def get(s, path, extra=""):
    s.sendall(("GET %s HTTP/1.1\r\nHost: t\r\n%s\r\n" % (path, extra)).encode())
    return read_resp(s)

def stats():
    s = conn(); _, b, _ = get(s, "/stats"); s.close(); return json.loads(b)

def t_small():
    s = conn(); ok = True
    for i in range(1500):
        _, b, _ = get(s, "/size/%d" % (i % 700))
        if b != pat(i % 700): ok = False; break
    s.close(); check(ok, "1500 small keep-alive requests")

def t_big(mb, label):
    n = mb << 20
    s = conn(); t0 = time.time(); _, b, _ = get(s, "/size/%d" % n); dt = time.time() - t0; s.close()
    check(hashlib.sha256(b).digest() == hashlib.sha256(pat(n)).digest(), "%s: %d MiB intact, %.1f MiB/s" % (label, mb, mb / dt))

def t_pipeline():
    s = conn(); sizes = [10, 1000, 50000, 3, 200000, 0, 77, 1500, 30000, 9]
    s.sendall(b"".join(("GET /size/%d HTTP/1.1\r\nHost: t\r\n\r\n" % n).encode() for n in sizes))
    buf = b""; ok = True
    for n in sizes:
        _, body, buf = read_resp(s, buf)
        if body != pat(n): ok = False
    s.close(); check(ok, "10 pipelined requests, responses in order")

def t_close():
    s = conn(); s.sendall(b"GET /size/5000 HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n")
    _, body, _ = read_resp(s); eof = s.recv(10) == b""; s.close()
    check(body == pat(5000) and eof, "Connection: close: response then FIN")

def t_halfclose():
    s = conn(); s.sendall(b"GET /size/300000 HTTP/1.1\r\nHost: t\r\n\r\n"); s.shutdown(socket.SHUT_WR)
    _, body, _ = read_resp(s); eof = s.recv(10) == b""; s.close()
    check(body == pat(300000) and eof, "half-close: client FIN after request, server answers then closes")

def t_tiny_writes():
    s = conn(nodelay=True); req = b"GET /size/1234 HTTP/1.1\r\nHost: t\r\n\r\n"
    for i in range(len(req)): s.send(req[i:i+1]); time.sleep(0.002)
    _, body, _ = read_resp(s); s.close(); check(body == pat(1234), "request in 1-byte segments")

def t_zero_window():
    before = stats()
    s = conn(rcvbuf=4096); s.sendall(b"GET /size/3000000 HTTP/1.1\r\nHost: t\r\n\r\n")
    time.sleep(1.5)   # client does not read: window closes
    _, body, _ = read_resp(s, slow=0.0005); s.close()
    after = stats()
    check(body == pat(3000000), "3 MB to a client with a 4 KiB receive buffer that stalls 1.5 s")
    check(after["probes"] > before["probes"] or after["stalls"] > before["stalls"], "sender stalled on a zero window and probed (probes %d, stalls %d)" % (after["probes"] - before["probes"], after["stalls"] - before["stalls"]))

def t_parallel(nconn, kb):
    res = []
    def w():
        try:
            s = conn(); _, b, _ = get(s, "/size/%d" % (kb << 10)); s.close(); res.append(b == pat(kb << 10))
        except Exception as e: res.append(False)
    ts = [threading.Thread(target=w) for _ in range(nconn)]
    t0 = time.time(); [t.start() for t in ts]; [t.join() for t in ts]
    check(len(res) == nconn and all(res), "%d parallel connections x %d KiB (%.1fs)" % (nconn, kb, time.time() - t0))

def t_refused():
    try:
        s = socket.socket(); s.settimeout(5); s.connect((H, 9999)); check(False, "closed port refuses"); 
    except ConnectionRefusedError: check(True, "closed port answers RST")
    except Exception as e: check(False, "closed port: %r" % e)

def t_abort():
    s = conn(); s.sendall(b"GET /size/5000000 HTTP/1.1\r\nHost: t\r\n\r\n"); s.recv(1000)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0)); s.close()   # RST
    time.sleep(0.5); check(True, "client RST mid-transfer")

def t_ping():
    try:
        out = subprocess.run(["ping", "-c", "3", "-W", "1", "-s", "600", H], capture_output=True, text=True, timeout=10).stdout
        check(" 0% packet loss" in out, "ICMP echo (ping -s 600)")
    except FileNotFoundError:
        check(True, "ping not installed (skipped)")

def t_bigheader():
    s = conn(); s.sendall(b"GET /x HTTP/1.1\r\nX: " + b"a" * 20000)
    try: d = s.recv(200)
    except Exception: d = b""
    s.close(); check(d.startswith(b"HTTP/1.1 431"), "oversized header block answered with 431")

def t_connect_at_once(n):
    slow = 0
    for _ in range(n):
        t0 = time.time(); s = conn(); get(s, "/size/10"); s.close(); slow = max(slow, time.time() - t0)
    check(slow < 0.15, "%d connections one after the other, the slowest took %.3f s" % (n, slow))

def t_no_leak(settle=3.5):
    time.sleep(settle)
    st = stats()
    check(st["conns"] <= 2 and st["mem"] < 100000, "connection table drained (conns %d, buffered %d B, opened %d closed %d)" % (st["conns"], st["mem"], st["opened"], st["closed"]))

if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "clean"
    print("== mode", mode, flush=True)
    t_ping(); t_refused(); t_small(); t_pipeline(); t_close(); t_halfclose(); t_tiny_writes(); t_bigheader()
    if mode != "lossy": t_connect_at_once(300)
    if mode != "lossy":
        t_big(32, "clean link"); t_zero_window(); t_abort(); t_parallel(200, 100)
    else:
        t_big(8, "lossy link"); t_parallel(50, 100)
    t_no_leak()
    st = stats(); print("stats:", st, flush=True)
    print("FAILURES: %d" % len(fails)); sys.exit(len(fails))
