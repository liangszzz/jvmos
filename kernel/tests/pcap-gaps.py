#!/usr/bin/env python3
"""Where the connections of a machine's capture (JVMOS_PCAP) stood still: pcap-gaps.py FILE [SECONDS [PORT]]
Prints the packets around every silence longer than SECONDS (0.3) in a connection that then goes on, or that was never closed."""
import collections, struct, sys
b = open(sys.argv[1], 'rb').read(); least = float(sys.argv[2]) if len(sys.argv) > 2 else 0.3; port = int(sys.argv[3]) if len(sys.argv) > 3 else 8080
flows = collections.defaultdict(list); o = 24; end = 0
while o + 16 <= len(b):
    sec, usec, caplen, _ = struct.unpack_from('<IIII', b, o); p = b[o + 16:o + 16 + caplen]; o += 16 + caplen
    if len(p) < 54 or p[12:14] != b'\x08\0' or p[23] != 6: continue
    ih = (p[14] & 15) * 4; total = struct.unpack_from('>H', p, 16)[0]; t = 14 + ih
    sport, dport, seq, ack = struct.unpack_from('>HHII', p, t); flags = p[t + 13]; wnd = struct.unpack_from('>H', p, t + 14)[0]
    if port not in (sport, dport): continue
    end = sec + usec / 1e6
    flows[dport if sport == port else sport].append((end, '>' if sport == port else '<', seq, ack, flags, wnd, total - ih - (p[t + 12] >> 4) * 4))
if not flows: sys.exit('no connection to port %d' % port)
start = min(f[0][0] for f in flows.values()); found = 0; again = 0
for k, f in flows.items():
    top = None
    for x in f:
        if x[1] == '>' and x[6]:
            if top is not None and (x[2] - top) & 0xffffffff >= 0x80000000: again += 1
            else: top = (x[2] + x[6]) & 0xffffffff
    closed = any(x[4] & 5 for x in f)
    silent = [(f[i][0] - f[i - 1][0], i) for i in range(1, len(f)) if not f[i][4] & 5] + ([] if closed else [(end - f[-1][0], len(f))])
    for gap, i in silent:
        if gap < least: continue
        found += 1
        if found > 8: continue
        print(f'connection {k}: {gap:.3f} s of silence after packet {i} of {len(f)}{"" if i < len(f) else ", never closed"}   (> from the machine)')
        for x in f[max(0, i - 12):i + 10]:
            print('   %8.4f %s seq %d ack %d %s window %d data %d' % (x[0] - start, x[1], x[2], x[3], ''.join(c if x[4] >> n & 1 else '.' for n, c in enumerate('FSRPA')), x[5], x[6]))
print(f'{len(flows)} connections, {sum(map(len, flows.values()))} packets, {again} sent again by the machine, {found} silences over {least} s')
