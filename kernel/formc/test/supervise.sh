#!/usr/bin/env bash
# Crash-only supervisor for a jkern VM: run the command; when it ends with a failure (the VM aborted, e.g. because the
# safepoint watchdog fired), start it again. A clean exit (status 0) ends the supervision.
#   supervise.sh [-n MAX_RESTARTS] [-d DELAY_S] -- command args...
max=5; delay=1
while [ "${1:-}" != "--" ] && [ $# -gt 0 ]; do case "$1" in -n) max=$2; shift 2;; -d) delay=$2; shift 2;; *) break;; esac; done
[ "${1:-}" = "--" ] && shift
n=0
while :; do
  "$@"; rc=$?
  [ $rc -eq 0 ] && { echo "supervise: clean exit"; exit 0; }
  n=$((n+1)); echo "supervise: exit status $rc, restart $n of $max in ${delay}s ($(date +%T.%N | cut -c1-12))"
  [ $n -gt $max ] && { echo "supervise: giving up"; exit $rc; }
  sleep $delay
done
