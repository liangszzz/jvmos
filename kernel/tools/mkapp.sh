#!/usr/bin/env bash
# Make the application disk of a jvmos machine: the jar, its configuration and secrets, and how to start it. Attach it as a
# disk (APP=app.img ./run.sh ...) or write it to a partition; a new version is a new image and a restart.
#   ./mkapp.sh -o app.img [-m main.Class] [-c application.properties]... [-s secret-file]... [-e env-file] app.jar [-- java options]
# The files of -c are in /deploy/config (Spring Boot reads them), those of -s in /deploy/secrets; -e: lines NAME=value that
# become environment variables. The image holds the secrets as they are: protect it like them.
set -euo pipefail
usage() { sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 2; }
out= main= envfile= config=() secrets=()
while getopts o:m:c:s:e: f; do
  case $f in o) out=$OPTARG ;; m) main=$OPTARG ;; c) config+=("$OPTARG") ;; s) secrets+=("$OPTARG") ;; e) envfile=$OPTARG ;; *) usage ;; esac
done
shift $((OPTIND - 1))
[ -n "$out" ] && [ $# -ge 1 ] || usage
jar=$1; shift
[ "${1:-}" = -- ] && shift
[ -n "$main" ] || main=$(unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r' | sed -n 's/^Main-Class: *//p')
[ -n "$main" ] || { echo "mkapp: $jar names no Main-Class: give it with -m" >&2; exit 1; }
t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
cp "$jar" "$t/app.jar"
{
  echo "-cp"; echo "/deploy/app.jar"
  echo "-Djvmos.main=$main"
  [ ${#config[@]} = 0 ] || echo "-Dspring.config.additional-location=file:/deploy/config/"
  for o in "$@"; do printf '"%s"\n' "$(printf %s "$o" | sed 's/\\/\\\\/g; s/"/\\"/g')"; done
} > "$t/jvmos.conf"
members=(jvmos.conf app.jar)
if [ ${#config[@]} != 0 ]; then mkdir "$t/config"; cp "${config[@]}" "$t/config/"; members+=(config); fi
if [ ${#secrets[@]} != 0 ]; then mkdir "$t/secrets"; cp "${secrets[@]}" "$t/secrets/"; members+=(secrets); fi
if [ -n "$envfile" ]; then cp "$envfile" "$t/env"; members+=(env); fi
rm -f "$out"
(umask 077; tar --format=ustar --owner=0 --group=0 -C "$t" -cf "$out" "${members[@]}")
truncate -s $(( ($(stat -c %s "$out") + 1048575) / 1048576 ))M "$out"
echo "$out: $main, $(stat -c %s "$out" | awk '{printf "%.1f MiB", $1 / 1048576}')"
