#!/usr/bin/env bash
# jvmos pods on Kubernetes (container/k8s): an image built on jvmos-runtime with the device plugin for /dev/kvm, and an
# ordinary Java image with runtimeClassName: jvmos. What a pod is entitled to: probes, services, names, environment,
# ConfigMaps, Secrets, volumes, logs, stopping, exit codes, limits, sidecars, exec, port-forward.
#   tests/k8s-test.sh            makes a kind cluster of its own and deletes it again (KEEP=1: leaves it)
#   CLUSTER=k3s tests/k8s-test.sh    uses the k3s of this machine (root)
# Needs Docker, kubectl, kind or k3s, /dev/kvm, and the image IMAGE (default jvmos-runtime: container/Dockerfile).
# ACCEL=tcg: without KVM, to try it out.  PARTS="image class"  NODE_IMAGE=kindest/node:...
# FAMILY=ipv4 (default), dual or ipv6: the addresses of kind's pods and services; with k3s it says how that was set up
set -uo pipefail
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd); cd "$KROOT"
FAMILY=${FAMILY:-ipv4}; CLUSTER=${CLUSTER:-kind}; ACCEL=${ACCEL:-kvm}; PARTS=${PARTS:-image class}; IMAGE=${IMAGE:-jvmos-runtime}; SLOW=1; [ "$ACCEL" = kvm ] || SLOW=6; NS=${NS:-jvt}
PF=$((20000 + RANDOM % 9000)); fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
is() { [ "$2" = "$3" ] && ok "$1" || bad "$1: '$(echo "$2" | head -c 300)', wanted '$3'"; }
has() { grep -qF -- "$3" <<< "$2" && ok "$1" || bad "$1: '$(echo "$2" | tail -c 600)' does not have '$3'"; }
W=$(mktemp -d); NAME=jvmos-test; export KUBECONFIG=$W/kubeconfig
cleanup() { kill $(jobs -p) 2>/dev/null; [ -n "${KEEP:-}" ] || [ $CLUSTER != kind ] || kind delete cluster -q --name $NAME; [ -n "${KEEP:-}" ] || rm -rf "$W"; }
trap cleanup EXIT

# ---- images: the test application on jvmos-runtime, and in an ordinary Java image with a start script and another user
[ "$IMAGE" = jvmos-runtime ] || docker tag "$IMAGE" jvmos-runtime
cp tests/container/BoxTest.java $W/
build() { printf 'FROM eclipse-temurin:25-jdk-noble AS b\nCOPY BoxTest.java /\nRUN javac --release 21 -d /app /BoxTest.java\n%s\n' "$2" | docker build -q -t $1 -f - $W >/dev/null || { bad "image $1"; exit 1; }; }
build jvtest-box:1 $'FROM jvmos-runtime\nCOPY --from=b /app /app\nWORKDIR /app\nENTRYPOINT ["java", "-cp", "/app", "BoxTest"]'
build jvtest-plain:1 $'FROM eclipse-temurin:21-jre\nCOPY --from=b /app /app\nRUN printf \'#!/bin/sh\\necho "start script as $(id -u)"\\nexec java $JAVA_OPTS -cp /app BoxTest "$@"\\n\' > /start.sh && chmod +x /start.sh\nUSER 1234:1234\nWORKDIR /app\nENTRYPOINT ["/start.sh"]'
# what container/k8s/app.yaml deploys
build hello:1 $'FROM eclipse-temurin:25-jdk-noble AS j\nCOPY --from=b /app /app\nCOPY --from=b /BoxTest.java /\nRUN mkdir /o && printf \'public class Hello { public static void main(String[] a) throws Exception { BoxTest.main(new String[] {"serve"}); } }\' > /Hello.java && javac -cp /app -d /app /Hello.java && jar --create --file /o/app.jar --main-class Hello -C /app .\nFROM jvmos-runtime\nCOPY --from=j /o /app'

# ---- the cluster
if [ $CLUSTER = kind ]; then
  cat > $W/kind.yaml <<K
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
networking: {ipFamily: $FAMILY}
kubeadmConfigPatches:
  - |
    kind: KubeletConfiguration
    syncFrequency: 5s
    ${KUBELET_EXTRA:-}
K
  kind create cluster -q --name $NAME --config $W/kind.yaml ${NODE_IMAGE:+--image $NODE_IMAGE} --wait 180s || { bad "no cluster"; exit 1; }
  kind load docker-image -q --name $NAME jvmos-runtime jvtest-box:1 jvtest-plain:1 hello:1 || { bad "loading the images"; exit 1; }
  on_node() { docker exec -i $NAME-control-plane "$@"; }
else
  cp /etc/rancher/k3s/k3s.yaml $KUBECONFIG
  docker save jvmos-runtime jvtest-box:1 jvtest-plain:1 hello:1 | k3s ctr -n k8s.io images import - >/dev/null || { bad "loading the images"; exit 1; }
  on_node() { "$@"; }
fi
k() { kubectl "$@"; }
echo "$(k get nodes -o jsonpath='{.items[0].metadata.name} {.items[0].status.nodeInfo.kubeletVersion} {.items[0].status.nodeInfo.containerRuntimeVersion}')"
k create ns $NS >/dev/null; k label ns $NS pod-security.kubernetes.io/enforce=baseline >/dev/null; k config set-context --current --namespace $NS >/dev/null
for i in $(seq 60); do k get sa default >/dev/null 2>&1 && break; sleep 1; done
log_has() { for i in $(seq $((60 * SLOW))); do grep -q "$2" <<< "$(k logs "$1" ${3:+-c $3} 2>/dev/null)" && return 0; sleep 0.5; done; return 1; }
# a client in the cluster: ask <url path of the service or address>
k run client --image=busybox:1.37 --restart=Never --command -- sh -c 'mkdir /w; echo client > /w/index.html; exec httpd -f -p 9000 -h /w' >/dev/null
k create service clusterip short --tcp=80 >/dev/null; k patch svc short -p '{"spec":{"ipFamilyPolicy":"PreferDualStack"}}' >/dev/null
ask() { k exec client -- wget -T 10 -qO- "$1" 2>&1; }
at() { case $1 in *:*) echo "[$1]";; *) echo "$1";; esac; } # an address in a URL
short() { python3 -c 'import ipaddress, re, sys; print(re.sub(r"[0-9a-f]*:[0-9a-f:]+", lambda m: ipaddress.ip_address(m[0]).compressed, sys.argv[1]))' "$1" 2>/dev/null || echo "$1"; } # Java writes IPv6 addresses in full

pod_common() { cat <<P
  terminationGracePeriodSeconds: 20
  hostAliases: [{ip: 10.1.2.3, hostnames: [alias.example]}]
  volumes:
    - {name: conf, configMap: {name: conf}}
    - {name: secret, secret: {secretName: sec}}
    - {name: data, persistentVolumeClaim: {claimName: data-$1}}
    - {name: shared, emptyDir: {}}
P
}
container_common() { cat <<C
      env:
        - {name: FROM_CONF, valueFrom: {configMapKeyRef: {name: conf, key: plain}}}
        - {name: FROM_SECRET, valueFrom: {secretKeyRef: {name: sec, key: password}}}
        - {name: POD_IP, valueFrom: {fieldRef: {fieldPath: status.podIP}}}
        - {name: JVMOS_ACCEL, value: $ACCEL}
      ports: [{name: http, containerPort: 8080}]
      startupProbe: {httpGet: {path: /hello, port: http}, periodSeconds: 1, failureThreshold: 120}
      readinessProbe: {httpGet: {path: /hello, port: http}, periodSeconds: 1}
      livenessProbe: {tcpSocket: {port: http}, periodSeconds: 5}
      volumeMounts:
        - {name: conf, mountPath: /etc/conf}
        - {name: secret, mountPath: /etc/secret, readOnly: true}
        - {name: data, mountPath: /data}
        - {name: shared, mountPath: /shared}
C
}
k apply -f - >/dev/null <<Y
apiVersion: v1
kind: ConfigMap
metadata: {name: conf}
data: {plain: a value, file.txt: "first"}
---
apiVersion: v1
kind: Secret
metadata: {name: sec}
stringData: {password: 's3cret "quoted"'}
Y

other_family() { # other_family <pod>: in a cluster with both, the second address of the pod and of its service; in every one, straight to another pod
  local p=$1 url=http://$1 six svc cl
  for cl in $(k get pod client -o jsonpath='{.status.podIPs[*].ip}'); do is "out, straight to a pod at $cl" "$(ask "$url/get?http://$(at $cl):9000/")" client; done
  [ $FAMILY != ipv4 ] || return
  is "at the pod's own ::1, as a sidecar sees it" "$(k exec $p -c side -- wget -T 5 -qO- 'http://[::1]:8080/hello' 2>&1)" hello
  [ $FAMILY = dual ] || return
  six=$(k get pod $p -o jsonpath='{.status.podIPs[1].ip}'); svc=$(k get svc $p -o jsonpath='{.spec.clusterIPs[1]}')
  has "the pod has an IPv6 address too" "$six" :
  is "at that address" "$(ask "http://[$six]:8080/hello")" hello
  is "through its service's IPv6 address" "$(ask "http://[$svc]/hello")" hello
  is "out, through an IPv6 service" "$(ask "$url/get?http://[$svc]/hello")" hello
  is "both addresses of a service, IPv4 first" "$(short "$(ask "$url/all?short")")" "$(k get svc short -o jsonpath='{.spec.clusterIPs[0]} {.spec.clusterIPs[1]}')"
  is "NetworkInterface has it" "$(short "$(ask "$url/interface6")")" "$six"
}
checks() { # checks <pod> <claim suffix>: what both kinds of pod are asked
  local p=$1 url=http://$1 ip
  k wait --for=condition=Ready pod/$p --timeout=$((60 * SLOW))s >/dev/null && ok "ready (startup, readiness and TCP liveness probes)" || { bad "not ready"; k describe pod $p | tail -15; k logs $p -c app | tail -40; return 1; }
  ip=$(k get pod $p -o jsonpath='{.status.podIP}')
  is "through its service, by name" "$(ask $url/hello)" hello
  is "at the pod's address" "$(ask http://$(at $ip):8080/hello)" hello
  other_family $p
  is "environment from a ConfigMap" "$(ask "$url/env?FROM_CONF")" "a value"
  is "environment from a Secret" "$(ask "$url/env?FROM_SECRET")" 's3cret "quoted"'
  is "a file from a ConfigMap" "$(ask "$url/read?/etc/conf/file.txt")" first
  is "a file from a Secret" "$(ask "$url/read?/etc/secret/password")" 's3cret "quoted"'
  has "the pod's own name and address" "$(short "$(ask "$url/who")")" "$p/$ip $ip"
  is "a service by its short name" "$(short "$(ask "$url/resolve?short")")" "$(k get svc short -o jsonpath='{.spec.clusterIP}')"
  is "... in another namespace" "$(short "$(ask "$url/resolve?kubernetes.default")")" "$(k get svc -n default kubernetes -o jsonpath='{.spec.clusterIP}')"
  is "hostAliases" "$(ask "$url/resolve?alias.example")" 10.1.2.3
  is "a request through a service of the cluster" "$(ask "$url/get?http://$p.$NS.svc.cluster.local/hello")" hello
  is "write to a persistent volume" "$(ask "$url/write?/data/f")" ok
  is "write to an emptyDir" "$(ask "$url/write?/shared/from-app")" ok
  is "... which a sidecar reads" "$(k exec $p -c side -- cat /shared/from-app 2>&1)" "written in the machine"
  k exec $p -c side -- sh -c 'echo from the sidecar > /shared/from-side'
  is "... and writes" "$(ask "$url/read?/shared/from-side")" "from the sidecar"
  is "the sidecar reaches the application on localhost" "$(k exec $p -c side -- wget -T 5 -qO- http://127.0.0.1:8080/hello 2>&1)" hello
  is "the application reaches the sidecar on localhost" "$(ask "$url/get?http://localhost:9000/")" sidecar
  has "kubectl logs" "$(k logs $p -c app)" "SERVE ready"
  has "kubectl exec ... jvmos info" "$(k exec $p -c app -- jvmos info 2>&1)" heap_used_mib
  k port-forward pod/$p $PF:8080 >/dev/null 2>&1 & local pf=$!
  for i in 1 2 3 4 5 6 7 8 9 10; do sleep 0.5; r=$(curl -s --max-time 5 http://127.0.0.1:$PF/hello) && break; done; kill $pf 2>/dev/null
  is "kubectl port-forward" "$r" hello
  has "the kubelet's memory figure for the container" "$(k get --raw "/api/v1/nodes/$(k get pod $p -o jsonpath='{.spec.nodeName}')/proxy/metrics/resource" | grep "container_memory_working_set_bytes.*pod=\"$p\"")" 'container="app"'
  k patch configmap conf -p '{"data":{"file.txt":"second"}}' >/dev/null
  for i in $(seq 60); do [ "$(ask "$url/read?/etc/conf/file.txt")" = second ] && break; sleep 2; done
  is "a changed ConfigMap arrives in the running application" "$(ask "$url/read?/etc/conf/file.txt")" second
  k patch configmap conf -p '{"data":{"file.txt":"first"}}' >/dev/null
  k logs $p -c app | grep "^FAILED" | sed 's/^/       /'
  # ends with an exit code of its own: the kubelet starts it again
  ask "$url/exit?7" >/dev/null
  for i in $(seq 60); do [ "$(k get pod $p -o jsonpath='{.status.containerStatuses[?(@.name=="app")].restartCount}')" = 1 ] && break; sleep 0.5; done
  is "the exit code reaches Kubernetes" "$(k get pod $p -o jsonpath='{.status.containerStatuses[?(@.name=="app")].lastState.terminated.exitCode}')" 7
  k wait --for=condition=Ready pod/$p --timeout=$((60 * SLOW))s >/dev/null; is "started again after that" "$(ask $url/hello)" hello
  (k logs -f $p -c app > $W/last.log 2>&1 &) ; sleep 1
  local t=$EPOCHREALTIME; k delete pod $p --wait >/dev/null; t=$(echo "$EPOCHREALTIME - $t" | bc | cut -c1-5)
  grep -q "HOOK RAN" $W/last.log && ok "deleting the pod runs the shutdown hooks ($t s, 20 allowed)" || { bad "no shutdown hook ($t s)"; tail -5 $W/last.log; }
}
again() { # the volume of a pod that was deleted
  k wait --for=condition=Ready pod/$1 --timeout=$((60 * SLOW))s >/dev/null
  is "a new pod finds what the old one wrote to the volume" "$(ask "http://$1/read?/data/f")" "written in the machine"
}
objects() { cat <<Y
apiVersion: v1
kind: PersistentVolumeClaim
metadata: {name: data-$1}
spec: {accessModes: [ReadWriteOnce], resources: {requests: {storage: 100Mi}}}
---
apiVersion: v1
kind: Service
metadata: {name: $1}
spec: {ipFamilyPolicy: PreferDualStack, selector: {app: $1}, ports: [{port: 80, targetPort: http}]}
Y
}
SIDE='    - {name: side, image: "busybox:1.37", command: [sh, -c, "mkdir /tmp/w; echo sidecar > /tmp/w/index.html; trap exit TERM; httpd -f -p 127.0.0.1:9000 -h /tmp/w & wait"], volumeMounts: [{name: shared, mountPath: /shared}]}'
SEC='      securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}, seccompProfile: {type: RuntimeDefault}}'

if [[ " $PARTS " == *" image "* ]]; then
  echo "== an image built on jvmos-runtime, /dev/kvm from the device plugin"
  KVM="devic.es/kvm: 1,"
  if [ "$ACCEL" = kvm ]; then
    k apply -f container/k8s/kvm-device-plugin.yaml >/dev/null
    for i in $(seq 60); do [ -n "$(k get nodes -o jsonpath='{.items[0].status.allocatable.devic\.es/kvm}')" ] && break; sleep 1; done
    has "the node offers it" "$(k get nodes -o jsonpath='{.items[0].status.allocatable}')" devic.es/kvm
  else KVM=; fi
  cat > $W/boxed.yaml <<Y
apiVersion: v1
kind: Pod
metadata: {name: boxed, labels: {app: boxed}}
spec:
$(pod_common boxed)
  containers:
    - name: app
      image: jvtest-box:1
      imagePullPolicy: IfNotPresent
      args: [serve, "2000"]
      resources: {requests: {cpu: 100m}, limits: {$KVM cpu: "2", memory: 768Mi}}
$SEC
$(container_common)
$SIDE
Y
  objects boxed | k apply -f - >/dev/null; k apply -f $W/boxed.yaml >/dev/null || bad "apply"
  checks boxed; k apply -f $W/boxed.yaml >/dev/null; again boxed; k delete pod boxed --wait=false >/dev/null
  k run limits --image=jvtest-box:1 --image-pull-policy=IfNotPresent --restart=Never --overrides='{"spec":{"containers":[{"name":"limits","image":"jvtest-box:1","args":["limits"],"env":[{"name":"JVMOS_ACCEL","value":"'$ACCEL'"}],"resources":{"limits":{'$([ -z "$KVM" ] || echo '"devic.es/kvm":"1",')'"cpu":"1500m","memory":"600Mi"}}}]}}' >/dev/null
  log_has limits "^cpus"; is "limits: CPUs and memory" "$(k logs limits 2>/dev/null | awk '/^cpus/ {print $2, ($6 > 470 && $6 <= 504)}')" "2 1"
  k delete pod limits --wait=false >/dev/null
  echo "== the example, container/k8s/app.yaml"
  if [ "$ACCEL" = kvm ]; then cat container/k8s/app.yaml; else sed 's/devic.es.*//; s/^          envFrom:/          env: [{name: JVMOS_ACCEL, value: tcg}]\n&/' container/k8s/app.yaml; fi | k apply -f - >/dev/null
  k rollout status deploy/hello --timeout=$((60 * SLOW))s >/dev/null && ok "rolled out" || { bad "not rolled out"; k describe pod -l app=hello | tail -15; k logs deploy/hello | tail -20; }
  is "answers through its service" "$(ask http://hello/hello)" hello
  is "its secret" "$(ask "http://hello/env?API_KEY")" change-me
  has "its configuration" "$(ask "http://hello/read?/config/application.properties")" spring.application.name
  k delete -f container/k8s/app.yaml --wait=false >/dev/null
fi

if [[ " $PARTS " == *" class "* ]]; then
  echo "== an ordinary Java image, runtimeClassName: jvmos"
  k apply -f container/k8s/runtime.yaml >/dev/null
  k rollout status -n jvmos-system ds/jvmos-runtime --timeout=180s >/dev/null && ok "the runtime is installed on the node" || { bad "installing"; k logs -n jvmos-system ds/jvmos-runtime -c install | tail; }
  k logs -n jvmos-system ds/jvmos-runtime -c install | sed 's/^/       /'
  sleep 5; for i in $(seq 60); do k get nodes 2>/dev/null | grep -q " Ready" && break; sleep 1; done
  on_node sh -c 'mkdir -p /etc/jvmos; echo "{\"tap\": true}" > /etc/jvmos/runtime.json'
  plain() { cat <<Y
apiVersion: v1
kind: Pod
metadata: {name: $1, labels: {app: $1}}
spec:
$2
$(pod_common $1)
  initContainers:
    - {name: init, image: "busybox:1.37", command: [sh, -c, "echo init > /shared/init; chmod 777 /data"], securityContext: {runAsUser: 0}, volumeMounts: [{name: shared, mountPath: /shared}, {name: data, mountPath: /data}]}
  securityContext: {fsGroup: 1234}
  containers:
    - name: app
      image: jvtest-plain:1
      imagePullPolicy: IfNotPresent
      args: [serve, "2000"]
      resources: {requests: {cpu: 100m}, limits: {cpu: "2", memory: 768Mi}}
$SEC
$(container_common)
$SIDE
Y
  }
  objects plain | k apply -f - >/dev/null; plain plain '  runtimeClassName: jvmos' > $W/plain.yaml; k apply -f $W/plain.yaml >/dev/null || bad "apply"
  checks plain && { k apply -f $W/plain.yaml >/dev/null; again plain; has "the image's start script ran, as its user" "$(k logs plain -c app)" "start script as 1234"
    has "it is jvmos" "$(k exec plain -c app -- jvmos info 2>&1)" "tcp_connections"; }
  echo "== the same pod without the runtime class: an ordinary container"
  k delete pod plain --wait >/dev/null; plain plain '' | k apply -f - >/dev/null; k wait --for=condition=Ready pod/plain --timeout=60s >/dev/null
  is "the same volume, the same answer" "$(ask "http://plain/read?/data/f")" "written in the machine"
  k exec plain -c app -- jvmos info >/dev/null 2>&1 && bad "this is jvmos too" || ok "it is not jvmos"
  k delete pod plain --wait >/dev/null
  if [ "${TAP:-1}" = 1 ]; then
    echo "== runtimeClassName: jvmos with the pod's own address (JVMOS_NET=tap)"
    plain plain '  runtimeClassName: jvmos' | sed 's/^      env:$/      env:\n        - {name: JVMOS_NET, value: tap}/' | k apply -f - >/dev/null
    k wait --for=condition=Ready pod/plain --timeout=$((60 * SLOW))s >/dev/null && ok "ready" || { bad "not ready"; k logs plain -c app | tail -40; }
    is "through its service" "$(ask http://plain/hello)" hello
    other_family plain
    is "the client's address is seen" "$(short "$(ask http://$(at $(k get pod plain -o jsonpath='{.status.podIP}')):8080/peer)")" "$(k get pod client -o jsonpath='{.status.podIP}')"
    is "names" "$(short "$(ask "http://plain/resolve?kubernetes.default")")" "$(k get svc -n default kubernetes -o jsonpath='{.spec.clusterIP}')"
    has "kubectl exec ... jvmos info" "$(k exec plain -c app -- jvmos info 2>&1)" heap_used_mib
    ask "http://plain/exit?7" >/dev/null; for i in $(seq 60); do [ "$(k get pod plain -o jsonpath='{.status.containerStatuses[?(@.name=="app")].restartCount}')" = 1 ] && break; sleep 0.5; done
    k wait --for=condition=Ready pod/plain --timeout=$((60 * SLOW))s >/dev/null; is "after a restart in the same pod" "$(ask http://plain/hello)" hello; other_family plain
  fi
  k delete pod plain --wait >/dev/null 2>&1
  if [ $CLUSTER = kind ]; then # taking it out again, as container/README.md says
    echo "== removing the runtime"
    k delete ds -n jvmos-system jvmos-runtime >/dev/null; node=$(k get nodes -o jsonpath='{.items[0].metadata.name}')
    k label ns $NS pod-security.kubernetes.io/enforce=privileged --overwrite >/dev/null
    k debug node/$node --image=jvmos-runtime --image-pull-policy=IfNotPresent --profile=sysadmin -- /opt/jvmos/install.sh /host --remove >/dev/null 2>&1
    for i in $(seq 40); do on_node grep -q "jvmos" /etc/containerd/config.toml || break; sleep 0.5; done
    on_node grep -q jvmos /etc/containerd/config.toml && bad "still in containerd's configuration" || ok "out of containerd's configuration"
    is "that is as it was" "$(on_node diff /etc/containerd/config.toml /etc/containerd/config.toml.before-jvmos 2>&1)" ""
  fi
fi
echo "FAILURES: $fails"
[ $fails = 0 ]
