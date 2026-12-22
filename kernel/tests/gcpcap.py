"""What the guest's network card saw (QEMU filter-dump): how long inbound TCP data and SYNs waited for their acknowledgement."""
import struct, sys

f = open(sys.argv[1], "rb")
endian = "<" if f.read(24)[:4] in (b"\xd4\xc3\xb2\xa1", b"\x4d\x3c\xb2\xa1") else ">"
waiting, high, delays, syn_delays, retrans, rst = {}, {}, [], [], 0, 0
def after(a, b): return ((a - b) & 0xffffffff) < 0x80000000
t0 = float(sys.argv[2])   # ignore what came before the load began (host clock)
while True:
    h = f.read(16)
    if len(h) < 16: break
    sec, usec, n, _ = struct.unpack(endian + "IIII", h)
    p = f.read(n)
    t = sec + usec / 1e6
    if t < t0 or len(p) < 54 or p[12:14] != b"\x08\x00" or p[23] != 6: continue
    ihl = (p[14] & 15) * 4
    total = struct.unpack(">H", p[16:18])[0]
    o = 14 + ihl
    sport, dport, seq, ack = struct.unpack(">HHII", p[o:o + 12])
    off, flags = (p[o + 12] >> 4) * 4, p[o + 13]
    length = total - ihl - off
    inbound = p[26:30] == bytes((10, 0, 2, 2))
    if flags & 4: rst += 1
    if inbound:
        key = (sport, dport)
        end = (seq + length + (1 if flags & 2 else 0)) & 0xffffffff
        if end == seq: continue
        if flags & 2 and key in high and high[key] != end: high.pop(key); waiting.pop(key, None)   # port reused
        if key in high and after(high[key], end): retrans += 1; continue
        high[key] = end
        waiting.setdefault(key, []).append((end, t, bool(flags & 2)))
    else:
        key = (dport, sport)
        q = waiting.get(key)
        if not q or not flags & 16: continue
        while q and after(ack, q[0][0]):
            end, when, syn = q.pop(0)
            (syn_delays if syn else delays).append(t - when)
a = sorted(delays)
def q(p): return a[min(len(a) - 1, int(p * len(a)))] * 1000 if a else float("nan")
print("WIRE segments=%d ack_p99=%.1f ack_max=%.0f syn_max=%.0f over200ms=%d retransmitted=%d unacked=%d rst=%d" % (
    len(a), q(.99), q(1), max(syn_delays, default=0) * 1000, sum(x > .2 for x in delays + syn_delays), retrans,
    sum(len(v) for v in waiting.values()), rst))
