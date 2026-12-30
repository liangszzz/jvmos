#!/usr/bin/env bash
# Makes a Kubernetes node offer the runtime "jvmos" (runtimeClassName: jvmos). Runs in the image jvmos-runtime, privileged, in
# the host's PID namespace and with the host's root at $1: container/k8s/runtime.yaml does that on every node.
#   /opt/jvmos/install.sh /host            install (again: nothing happens unless something changed)
#   /opt/jvmos/install.sh /host --remove   take the runtime out of containerd's configuration again
# Copies this image's /opt/jvmos to /opt/jvmos/VERSION on the node, names it in containerd's configuration and restarts
# containerd if that changed; running containers go on. Older versions stay: containers may still run from them.
# containerd 1.7 and 2 with /etc/containerd/config.toml (kubeadm, kind), and k3s (its own containerd, by a template).
set -euo pipefail
H=${1:?the host root}; MODE=${2:-}
MARK="# jvmos runtime"
D=$H/opt/jvmos

section() { # section <configuration version>: the runtime for the CRI plugin of that version
  local p="io.containerd.grpc.v1.cri"; [ "$1" = 3 ] && p="io.containerd.cri.v1.runtime"
  cat <<T
$MARK: begin
[plugins.'$p'.containerd.runtimes.jvmos]
  runtime_type = "io.containerd.runc.v2"
[plugins.'$p'.containerd.runtimes.jvmos.options]
  BinaryName = "/opt/jvmos/current/jvmos-runc"
  SystemdCgroup = $2
$MARK: end
T
}
without() { [ ! -f "$1" ] || sed "/^$MARK: begin/,/^$MARK: end/d" "$1"; }
put() { # put <file> <contents>: 0 if that changed it
  [ -f "$1" ] && [ "$(cat "$1")" = "$2" ] && return 1
  [ ! -f "$1" ] || [ -f "$1.before-jvmos" ] || cp -p "$1" "$1.before-jvmos"
  printf '%s\n' "$2" > "$1.jvmos-new" && mv "$1.jvmos-new" "$1"
}
restart() { echo "restarting $1"; nsenter -t 1 -m -u -i -n -p -- systemctl restart --no-block "$1" || echo "warning: could not restart $1: do it by hand, the runtime is not known before that"; }

if [ "$MODE" != --remove ]; then
  V=$(cd /opt/jvmos && find . -type f -exec sha256sum {} + | sort | sha256sum | cut -c1-12)
  if [ ! -d "$D/$V" ]; then
    mkdir -p "$D"; rm -rf "$D/.$V"; cp -a /opt/jvmos "$D/.$V"; mv "$D/.$V" "$D/$V"
  fi
  ln -sfn "$V" "$D/.current" && mv -T "$D/.current" "$D/current" # new containers use it; no restart needed
  echo "jvmos $V is in /opt/jvmos"
  [ -e "$H/dev/kvm" ] || echo "warning: this node has no /dev/kvm: containers with this runtime will not start"
fi

K=$H/var/lib/rancher/k3s/agent/etc/containerd
if [ -d "$K" ]; then
  gen=$K/config.toml
  if grep -q '^version *= *3' "$gen" 2>/dev/null; then v=3; T=$K/config-v3.toml.tmpl; else v=2; T=$K/config.toml.tmpl; fi
  base=$(without "$T"); [ -n "$base" ] || base='{{ template "base" . }}'
  sys=$(grep -m1 -oE 'SystemdCgroup *= *(true|false)' "$gen" | grep -oE 'true|false' || echo false)
  if [ "$MODE" = --remove ]; then new=$base; else new=$base$'\n\n'$(section $v "$sys"); fi
  if put "$T" "$new"; then
    if [ -e "$H/etc/systemd/system/k3s-agent.service" ]; then restart k3s-agent; else restart k3s; fi
  else echo "containerd is set up already"; fi
else
  C=$H/etc/containerd/config.toml
  [ -f "$C" ] || { echo "no $C: add the runtime to the container runtime of this node by hand:"; section 3 true; exit 1; }
  if grep -q '^version *= *3' "$C"; then v=3; else v=2; fi
  sys=$(grep -m1 -oE 'SystemdCgroup *= *(true|false)' "$C" | grep -oE 'true|false' || echo false)
  new=$(without "$C"); [ "$MODE" = --remove ] || new=$new$'\n'$(section $v "$sys")
  if put "$C" "$new"; then restart containerd; else echo "containerd is set up already"; fi
fi
[ "$MODE" != --remove ] || echo "removed; the files are still in /opt/jvmos on the node"
