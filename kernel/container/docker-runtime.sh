#!/usr/bin/env bash
# Gives Docker on this machine the runtime "jvmos": `docker run --runtime jvmos IMAGE` starts the Java of an ordinary image in a
# jvmos machine. As root, with the image jvmos-runtime built (container/Dockerfile). TAP=1 also allows -e JVMOS_NET=tap.
#   container/docker-runtime.sh            install in /opt/jvmos and restart Docker if its configuration changed
#   container/docker-runtime.sh --remove
set -euo pipefail
IMAGE=${IMAGE:-jvmos-runtime}; C=/etc/docker/daemon.json
edit() { # the rest of the file stays as it is
  python3 -I - "$C" "$1" <<'P'
import json, os, sys
path, on = sys.argv[1], sys.argv[2] == 'on'
old = open(path).read() if os.path.exists(path) else '{}'
conf = json.loads(old or '{}'); before = json.dumps(conf)
if on: conf.setdefault('runtimes', {})['jvmos'] = {'path': '/opt/jvmos/current/jvmos-runc'}
else:
    conf.get('runtimes', {}).pop('jvmos', None)
    if not conf.get('runtimes', 1): del conf['runtimes']
if json.dumps(conf) == before: sys.exit(3)
if os.path.exists(path) and not os.path.exists(path + '.before-jvmos'): open(path + '.before-jvmos', 'w').write(old)
os.makedirs(os.path.dirname(path), exist_ok=True)
open(path + '.new', 'w').write(json.dumps(conf, indent=2) + '\n'); os.rename(path + '.new', path)
P
}
if [ "${1:-}" = --remove ]; then
  edit off && systemctl restart docker || [ $? = 3 ]; echo "removed; the files are still in /opt/jvmos"; exit
fi
V=$(docker image inspect -f '{{.Id}}' "$IMAGE" | sed 's/^sha256://' | cut -c1-12)
if [ ! -d /opt/jvmos/$V ]; then
  mkdir -p /opt/jvmos; c=$(docker create "$IMAGE" true); rm -rf /opt/jvmos/.$V
  docker cp -q "$c:/opt/jvmos" /opt/jvmos/.$V; docker rm "$c" >/dev/null; mv /opt/jvmos/.$V /opt/jvmos/$V
fi
ln -sfn $V /opt/jvmos/.current && mv -T /opt/jvmos/.current /opt/jvmos/current
if [ "${TAP:-}" = 1 ]; then mkdir -p /etc/jvmos; echo '{"tap": true}' > /etc/jvmos/runtime.json; fi
rc=0; edit on || rc=$?
case $rc in 0) systemctl restart docker;; 3) ;; *) exit $rc;; esac
echo "docker run --runtime jvmos IMAGE"
