"""Host side of gc-test.sh: 4 request/reply connections, one stream that keeps data arriving, a new connection every 100 ms."""
import socket, sys, threading, time

PORT, SECONDS = int(sys.argv[1]), float(sys.argv[2])
end = time.monotonic() + SECONDS
rtt, fresh, errors = [], [], []

def read(s, n):
    while n:
        d = s.recv(n)
        if not d: raise OSError("closed")
        n -= len(d)

def requests():
    try:
        s = socket.create_connection(("127.0.0.1", PORT), timeout=30)
        while time.monotonic() < end:
            t = time.monotonic(); s.sendall(b"q" * 64); read(s, 64); rtt.append(time.monotonic() - t)
            time.sleep(0.005)
    except OSError as e: errors.append(str(e))

def stream():
    try:
        s = socket.create_connection(("127.0.0.1", PORT), timeout=30)
        def drain():
            try:
                while s.recv(65536): pass
            except OSError: pass
        threading.Thread(target=drain, daemon=True).start()
        while time.monotonic() < end:
            s.sendall(b"s" * 4096); time.sleep(0.001)   # about 4 MB/s
    except OSError as e: errors.append(str(e))

def connects():
    while time.monotonic() < end:
        try:
            t = time.monotonic()
            with socket.create_connection(("127.0.0.1", PORT), timeout=30) as s:
                s.sendall(b"c" * 64); read(s, 64)
            fresh.append(time.monotonic() - t)
        except OSError as e: errors.append("connect: %s after %.0f ms" % (e, (time.monotonic() - t) * 1000))
        time.sleep(0.1)

ts = [threading.Thread(target=f) for f in [requests] * 4 + [stream, connects]]
for t in ts: t.start()
for t in ts: t.join()
def q(a, p): a = sorted(a); return a[min(len(a) - 1, int(p * len(a)))] * 1000 if a else float("nan")
print("LOAD requests=%d p50=%.2f p99=%.1f max=%.0f new_conn_max=%.0f errors=%d" % (len(rtt), q(rtt, .5), q(rtt, .99), q(rtt, 1), q(fresh, 1), len(errors)))
for e in sorted(set(errors))[:6]: print("ERR %d x %s" % (errors.count(e), e), file=sys.stderr)
