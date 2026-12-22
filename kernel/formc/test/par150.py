import socket, threading, time, sys
port = int(sys.argv[1]); rounds = int(sys.argv[2]); n = int(sys.argv[3]) if len(sys.argv) > 3 else 150
gap = float(sys.argv[4]) if len(sys.argv) > 4 else 0
def one(res, i):
    t0 = time.time(); ph = "connect"
    try:
        s = socket.create_connection(("127.0.0.1", port), timeout=45)
        t1 = time.time(); ph = "send"
        s.sendall(b"GET /size/204800 HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n")
        ph = "first-byte"; d = s.recv(65536); t2 = time.time(); ph = "body"
        tot = len(d)
        while True:
            c = s.recv(65536)
            if not c: break
            tot += c and len(c)
        res[i] = (t1 - t0, t2 - t1, time.time() - t2, tot, None)
    except Exception as e:
        res[i] = (0, 0, time.time() - t0, 0, ph + ":" + type(e).__name__)
for r in range(rounds):
    res = [None] * n
    th = [threading.Thread(target=one, args=(res, i)) for i in range(n)]
    t = time.time()
    for x in th:
        x.start()
        if gap: time.sleep(gap)
    for x in th: x.join()
    el = time.time() - t
    bad = [x for x in res if x[4]]
    slow = [x for x in res if not x[4] and (x[0] > 3 or x[1] > 3 or x[2] > 3)]
    print("round %d: %.1fs, errors %d %s, slow %d%s" % (r, el, len(bad), sorted(set(b[4] for b in bad)), len(slow),
          (" worst connect %.1f first-byte %.1f body %.1f" % (max(x[0] for x in res if not x[4]), max(x[1] for x in res if not x[4]), max(x[2] for x in res if not x[4]))) if len(bad) < n else ""), flush=True)
