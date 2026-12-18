#!/usr/bin/env bash
# E4: does returning memory to the host hurt performance afterwards?
# Usage: bench/mem-perf.sh NAME REPORT(on|off) PR_ORDER [reps=3]
# Per rep: boot -> JIT warm-up -> work#1 (300 MiB, first touch) -> RECLAIM -> settle 20 s
#          -> work#2 (same, now re-faulting memory the host took back) .
# Records fill time (page-fault bound) and random-access Mops (TLB/EPT bound), plus host THP
# (AnonHugePages) and RSS of the guest-RAM mapping at each point.
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
NAME=$1 REPORT=$2 ORDER=$3 REPS=${4:-3}
PORT=18083 MPORT=19103 WMB=${WMB:-300} WSECS=${WSECS:-10}
JOPTS=-XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,-javaagent:/app/jvmos-agent.jar
RES=$JVMOS/bench/results/perf; mkdir -p "$RES"
CSV=$RES/$NAME.csv
echo "rep,fill1_ms,mops1,ram_rss1_mib,thp1_mib,ram_rss_reclaimed_mib,thp_reclaimed_mib,fill2_ms,mops2,ram_rss2_mib,thp2_mib" > "$CSV"

agent() { exec 3<>"/dev/tcp/127.0.0.1/$MPORT"; printf '%s\n' "$1" >&3; timeout 60 cat <&3; exec 3<&-; }
# Rss and AnonHugePages (MiB) of the largest mapping (guest RAM) of the QEMU process
ram() { awk '/^[0-9a-f]+-[0-9a-f]+ /{if(s>best){best=s;r=rr;h=hh}; s=0}
             /^Size:/{s=$2} /^Rss:/{rr=$2} /^AnonHugePages:/{hh=$2}
             END{if(s>best){r=rr;h=hh}; printf "%d,%d", r/1024, h/1024}' "/proc/$1/smaps"; }
work() { curl -fs --max-time 120 "http://127.0.0.1:$PORT/work?mb=$1&secs=$2"; }

for rep in $(seq 1 "$REPS"); do
  MEM=1G PORT=$PORT MPORT=$MPORT REPORT=$REPORT PR_ORDER=$ORDER JOPTS=$JOPTS \
    "$JVMOS/run.sh" > "$RES/$NAME.console.log" 2>&1 < /dev/null &
  QPID=$!
  for _ in $(seq 1 500); do curl -fs -o /dev/null --max-time 0.05 "http://127.0.0.1:$PORT/" && break; sleep 0.01; done
  work 16 2 > /dev/null; agent RECLAIM > /dev/null; sleep 5            # JIT warm-up, clean start
  w1=$(work "$WMB" "$WSECS"); r1=$(ram "$QPID")
  agent RECLAIM > /dev/null; sleep 20; rr=$(ram "$QPID")
  w2=$(work "$WMB" "$WSECS"); r2=$(ram "$QPID")
  f() { sed -nE "s/.*$1=([0-9.]+).*/\1/p" <<<"$2"; }
  line="$rep,$(f fill_ms "$w1"),$(f mops "$w1"),$r1,$rr,$(f fill_ms "$w2"),$(f mops "$w2"),$r2"
  echo "$line" >> "$CSV"; echo "$NAME $line"
  curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$PORT/exit" || kill "$QPID"; wait "$QPID" 2>/dev/null
done
