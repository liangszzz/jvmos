#!/usr/bin/env python3
"""Host side of dns-test.sh: two fake DNS servers (5353, 5354), a UDP echo server (7007), a query log (/tmp/dns.q: "port name type")."""
import socket, struct, threading, time, sys

TTL = {"short.test": 1}
A = {"a.test": ["10.9.8.1"], "multi.test": ["10.9.8.2", "10.9.8.3"], "echo.test": ["10.0.2.2"], "web.test": ["10.0.2.2"],
     "short.test": ["10.9.8.7"], "drop1.test": ["10.9.8.8"], "spoof.test": ["10.9.8.9"], "sf.test": ["10.9.8.10"],
     "big.test": ["10.9.8.%d" % (20 + i) for i in range(20)]}
AAAA = {"six.test": ["fd00::5"], "only6.test": ["fd00::6"], "plainname": ["fd00::7"]}
A["six.test"] = ["10.9.8.11"]
A["plainname"] = ["10.9.8.12"]
seen = {}
log = open("/tmp/dns.q", "w", buffering=1)

def name_wire(n): return b"".join(bytes([len(l)]) + l.encode() for l in n.split(".")) + b"\0"
def rr(n, t, ttl, rd): return name_wire(n) + struct.pack(">HHIH", t, 1, ttl, len(rd)) + rd

def parse_q(d):
    i = 12; labels = []
    while d[i]:
        labels.append(d[i + 1:i + 1 + d[i]].decode()); i += 1 + d[i]
    return ".".join(labels), struct.unpack(">H", d[i + 1:i + 3])[0], d[12:i + 5]

def serve(port, role):
    try: s = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM); s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0); any_ = "::"
    except OSError: s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); any_ = "0.0.0.0"
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind((any_, port))
    while True:
        d, a = s.recvfrom(2048)
        name, qt, qsec = parse_q(d)
        log.write("%d %s %d\n" % (port, name, qt))
        hid = d[:2]
        def reply(rcode, answers, flags_extra=0, id_=None, q=qsec):
            h = (id_ or hid) + struct.pack(">HHHHH", 0x8180 | rcode | flags_extra, 1, len(answers), 0, 0)
            s.sendto(h + q + b"".join(answers), a)
        if name.endswith(".sf.test"): reply(2, []); continue              # a search domain nobody answers for
        if qt == 28: reply(0, [rr(name, 28, 60, socket.inet_pton(socket.AF_INET6, x)) for x in AAAA.get(name, [])]); continue
        if qt != 1: reply(0, []); continue
        key = (port, name); seen[key] = seen.get(key, 0) + 1
        if name == "nx.test": reply(3, []); continue
        if name == "sf.test" and port == 5353: reply(2, []); continue
        if name == "drop1.test" and seen[key] == 1: continue            # the first query is lost
        if name == "chain.test":                                         # CNAME chain, answers in the wrong order, one compressed
            reply(0, [rr("c2.test", 1, 60, socket.inet_aton("10.9.8.4")), rr("c1.test", 5, 60, name_wire("c2.test")), rr("chain.test", 5, 60, name_wire("c1.test"))]); continue
        if name == "spoof.test":
            reply(0, [rr(name, 1, 60, socket.inet_aton("6.6.6.6"))], id_=bytes([hid[0] ^ 0xff, hid[1]]))   # wrong id
            reply(0, [rr("other.test", 1, 60, socket.inet_aton("6.6.6.7"))], q=name_wire("other.test") + struct.pack(">HH", 1, 1))  # wrong question
            time.sleep(0.05)
        if name in AAAA and name not in A: reply(0, []); continue
        if name in A:
            reply(0, [rr(name, 1, TTL.get(name, 60), socket.inet_aton(x)) for x in A[name]]); continue
        reply(3, [])

def echo(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("0.0.0.0", port))
    while True:
        d, a = s.recvfrom(4096); s.sendto(d, a)

for p in (5353, 5354): threading.Thread(target=serve, args=(p, p), daemon=True).start()
threading.Thread(target=echo, args=(7007,), daemon=True).start()
print("ready", flush=True)
while True: time.sleep(3600)
