#!/usr/bin/env bash
# K1: build the images for the k8s DaemonSet version of the node agent. Local base images only, no download.
#   jvmos-nodeagent:${TAG:-k1}  the broker (memory-arbiter/node-agent/arbiter.py) + the host's Python 3.12, on the Ubuntu 24.04 run image
#                        (same glibc as the host; the image has no Python of its own)
#   the services use jvmos-sbapp:v10 unchanged (V10 agent with heap_max_mib)
set -euo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd); CTX=$JVMOS/out/k8s/nodeagent; rm -rf $CTX; mkdir -p $CTX/usr/bin $CTX/usr/lib $CTX/lib $CTX/app
cp /usr/bin/python3.12 $CTX/usr/bin/
tar -C /usr/lib --exclude=test --exclude=__pycache__ --exclude=idlelib --exclude=tkinter --exclude=turtledemo \
    --exclude=ensurepip --exclude=lib2to3 --exclude=site-packages --exclude=dist-packages -cf - python3.12 | tar -C $CTX/usr/lib -xf -
for so in libz.so.1 libexpat.so.1 libssl.so.3 libcrypto.so.3 libffi.so.8 libm.so.6; do
  cp -L /lib/x86_64-linux-gnu/$so $CTX/lib/
done
cp $JVMOS/../memory-arbiter/node-agent/arbiter.py $CTX/app/broker.py
cat > $CTX/Dockerfile <<'EOF'
FROM paketobuildpacks/ubuntu-noble-run-tiny:0.0.96
COPY usr/ /usr/
COPY lib/ /usr/lib/x86_64-linux-gnu/
COPY app/ /app/
USER 0:0
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
ENTRYPOINT ["/usr/bin/python3.12", "-I", "/app/broker.py"]
EOF
docker build -q -t jvmos-nodeagent:${TAG:-k1} $CTX
docker run --rm jvmos-nodeagent:${TAG:-k1} --help | head -3
docker images jvmos-nodeagent:${TAG:-k1} --format '{{.Repository}}:{{.Tag}} {{.Size}}'
