#!/usr/bin/env python3
"""One request at a time on one keep-alive connection (the server closes it now and then: connect again). For the first
slow answers, print the packets around them.   slow-probe.py IP PORT SECONDS [INTERFACE]      (INTERFACE needs root)"""
import collections, socket, struct, sys, threading, time

ip, port, sec = sys.argv[1], int(sys.argv[2]), float(sys.argv[3])
SLOW, SHOW = 0.1, 4
pkts = collections.deque(maxlen=4000)

def sniff(dev):
    s = socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(3)); s.bind((dev, 0))
    while True:
        f = s.recv(2048); t = time.time()
        if f[12:14] != b"\x08\x00" or f[23] != 6: pkts.append((t, "ethertype " + f[12:14].hex())); continue
        o = 14 + (f[14] & 15) * 4
        sp, dp, seq, ack, off, fl, win = struct.unpack("!HHIIBBH", f[o:o + 16])
        n = struct.unpack("!H", f[16:18])[0] - (o - 14) - (off >> 4) * 4
        names = "".join(c for i, c in enumerate("FSRPA") if fl & (1 << i))
        pkts.append((t, f"{sp}>{dp} {names} seq {seq} ack {ack} len {n} win {win}"))

if len(sys.argv) > 4: threading.Thread(target=sniff, args=(sys.argv[4],), daemon=True).start()
def connect():
    s = socket.create_connection((ip, port), timeout=30); s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1); return s
lat, slow, start, s, what = [], 0, time.time(), None, ""
while time.time() < start + sec:
    t = time.time(); steps = []
    try:
        if s is None: s = connect(); steps.append("connect %.1f ms" % ((time.time() - t) * 1000))
        s.sendall(b"GET /hello?name=x HTTP/1.1\r\nHost: t\r\n\r\n"); b = b""
        while b"hello x\n" not in b:
            d = s.recv(65536)
            if not d: raise ConnectionResetError
            b += d
        if b"connection: close" in b.lower(): s.close(); s = None
    except (ConnectionResetError, BrokenPipeError): s.close(); s = None; steps.append("closed by the server")
    except OSError as e: s and s.close(); s = None; steps.append(repr(e))
    d = time.time() - t; lat.append(d)
    if d > SLOW:
        slow += 1
        if slow <= SHOW:
            print(f"  slow: request {len(lat)} at {t - start:.2f} s took {d * 1000:.0f} ms {steps}")
            time.sleep(0.05)
            for pt, x in [p for p in list(pkts) if t - 0.003 < p[0]][:24]: print(f"    {(pt - t) * 1000:10.2f} ms {x}")
lat.sort()
print(f"  {len(lat)} requests, {slow} slower than {SLOW * 1000:.0f} ms, p50 {lat[len(lat) // 2] * 1e6:.0f} us, p99 {lat[len(lat) * 99 // 100] * 1e6:.0f} us, max {lat[-1] * 1000:.0f} ms")
