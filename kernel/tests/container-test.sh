#!/usr/bin/env bash
# jvmos in place of a container's JVM (container/): files, output, exit codes, limits, signals, names, a user without
# rights, Spring Boot. Needs Docker and /dev/kvm; not part of run-all.sh, which has no Docker (CI: kernel-container.yml).
#   tests/container-test.sh          builds the image jvmos-runtime first, unless IMAGE= names one
# ACCEL=tcg: without KVM, to try it out.  NETS="user tap": the kinds of network to test.
#   RUNTIME=jvmos: also unmodified Java images with this runtime of Docker (container/docker-runtime.sh)
set -uo pipefail
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd); cd "$KROOT"
IMAGE=${IMAGE:-}; ACCEL=${ACCEL:-kvm}; NETS=${NETS:-user tap}; SLOW=1; [ "$ACCEL" = kvm ] || SLOW=10
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
is() { [ "$2" = "$3" ] && ok "$1" || bad "$1: '$(echo "$2" | head -c 300)', wanted '$3'"; }
has() { grep -qF -- "$3" <<< "$2" && ok "$1" || bad "$1: '$(echo "$2" | tail -c 600)' does not have '$3'"; }
if [ -z "$IMAGE" ]; then IMAGE=jvmos-runtime; docker build -q -t $IMAGE -f container/Dockerfile .. >/dev/null || { bad "the image"; exit 1; }; fi
W=$(mktemp -d); N=jvbox-$$; chmod 755 $W
cleanup() { docker ps -aq --filter "name=$N" | xargs -r docker rm -f >/dev/null 2>&1; docker network rm $N >/dev/null 2>&1; docker rmi -f $N-test >/dev/null 2>&1; docker run --rm -v $W:/w ubuntu:24.04 rm -rf /w/vol /w/rovol >/dev/null 2>&1; rm -rf $W; }
trap cleanup EXIT
for i in busybox:1.37; do docker pull -q $i >/dev/null 2>&1; done # or the first run's output has the download in it
mkdir $W/ctx; cp tests/container/BoxTest.java $W/ctx/
# compiled in the JDK's image: the machine that runs the test needs no Java
cat > $W/ctx/Dockerfile <<D
FROM eclipse-temurin:25-jdk-noble AS b
COPY BoxTest.java /
RUN javac -d /app /BoxTest.java && printf 'Main-Class: BoxTest\nAdd-Opens: java.base/java.lang\n' > /m && jar --create --file /app/box.jar --manifest /m -C /app .
FROM $IMAGE
COPY --from=b /app/ /app/
WORKDIR /app
ENTRYPOINT ["java", "-jar", "box.jar"]
D
docker build -q -t $N-test $W/ctx >/dev/null || { bad "the application's image"; exit 1; }
DEV="--device /dev/kvm"; [ "$ACCEL" = kvm ] || DEV="-e JVMOS_ACCEL=$ACCEL"
run() { timeout $((60 * SLOW)) docker run --rm --name $N-$RANDOM $DEV "$@"; }
serve() { local n=$1; shift; docker run -d --name $N-$n $DEV "$@" >/dev/null; }
wait_log() { for i in $(seq $((100 * SLOW))); do grep -q "$2" <<< "$(docker logs $N-$1 2>&1)" && return; [ "$(docker inspect -f '{{.State.Running}}' $N-$1)" = true ] || return 1; sleep 0.1; done; return 1; }
http() { curl -s --max-time 10 "$@"; }

echo "== files of the container and of a volume"
mkdir -p $W/vol $W/conf; chmod 777 $W/vol; echo from-the-host > $W/conf/f
run -v $W/vol:/vol $N-test files /vol
is "exit code" $? 0
is "what was written is on the host" "$(cat $W/vol/c/b/f 2>&1)" in
run --tmpfs /tmp:size=64m $N-test files /app > $W/log 2>&1; is "in the image's own layer, with a /tmp of its own" $? 0; grep FAIL $W/log

echo "== arguments, environment, output"
out=$(run $N-test echo 'a b' '"q"' '\' '' '*' 2>$W/err); is "arguments arrive as they are" "$out" 'a b|"q"|\||*'
is "... those that look like options too" "$(run $N-test echo --a.b=c:/d -Xe @f 2>/dev/null)" '--a.b=c:/d|-Xe|@f'
is "standard error is separate" "$(grep -v 'software emulation' $W/err)" "on standard error"
out=$(run -e JAVA_TOOL_OPTIONS=-Dx=y -w /etc --hostname boxhost --entrypoint java $N-test -cp /app BoxTest who 2>/dev/null)
has "start directory and host name" "$out" "dir /etc user root host boxhost"
is "the interface has the container's address" "$(sed 's/.*address \(.*\) interface \(.*\)/\1 \2/' <<< "$out" | awk '{print ($1 == $2) && ($1 ~ /^172\./ || $1 ~ /^10\./ || $1 ~ /^192\./)}')" 1
run $N-test lines $((20000 / SLOW)) > $W/lines 2> $W/err; is "every line of a long log, in order" "$(awk '$2 != NR-1 {b=1} END {print NR, b+0}' $W/lines)" "$((20000 / SLOW)) 0"; grep LINES $W/err

echo "== exit codes"
run $N-test exit 3 >/dev/null 2>&1; is "System.exit(3)" $? 3
run $N-test exit 200 >/dev/null 2>&1; is "System.exit(200)" $? 200
out=$(run $N-test throw 2>&1); is "an exception in main" $? 1; has "... is reported" "$out" "java.lang.IllegalStateException: on purpose"
run $N-test return >/dev/null 2>&1; is "main returns" $? 0
out=$(run $N-test thread 2>/dev/null); is "main returns before the last thread" "$? $out" "0 the last thread ends"
run --entrypoint java $N-test -XX:+ExitOnOutOfMemoryError -Xmx64m -jar box.jar oom >/dev/null 2>&1; is "-XX:+ExitOnOutOfMemoryError" $? 3
out=$(run $N-test nosuch 2>&1); is "an unknown mode" $? 1

echo "== limits"
is "-m 512m --cpus 1.5" "$(run -m 512m --cpus 1.5 $N-test limits 2>/dev/null | sed 's/heap.*memory \(.*\)/\1/' | awk '{print $1, $2, ($3 > 380 && $3 <= 416)}')" "cpus 2 1"
out=$(run -m 200m $N-test limits 2>&1); is "too little memory is refused" $? 1; has "... with the reason" "$out" "is too small"
out=$(timeout 20 docker run --rm $N-test return 2>&1); [ "$ACCEL" != kvm ] || { is "without /dev/kvm" $? 1; has "... it says what to do" "$out" "--device /dev/kvm"; }

for net in $NETS; do
  NETOPT="-e JVMOS_NET=$net"; [ $net = user ] || NETOPT="$NETOPT --cap-add NET_ADMIN --device /dev/net/tun"
  echo "== a server, network $net"
  docker network inspect $N >/dev/null 2>&1 || docker network create $N >/dev/null
  serve $net $NETOPT -v $W/conf:/conf:ro -p 127.0.0.1::8080 -e GREETING=$'two\nlines' $N-test serve 1500
  P=$(docker port $N-$net 8080 | head -1); wait_log $net "SERVE starting"
  ip=$(docker inspect -f '{{.NetworkSettings.IPAddress}}' $N-$net 2>/dev/null); [ -n "$ip" ] || ip=$(docker inspect -f '{{.NetworkSettings.Networks.bridge.IPAddress}}' $N-$net)
  (exec 3<>/dev/tcp/$ip/8080) 2>/dev/null && bad "the port is open before the application listens" || ok "the port is closed until the application listens"
  wait_log $net "SERVE ready" || { bad "it did not start"; docker logs $N-$net 2>&1 | tail -20; continue; }
  sleep 0.3
  is "a published port" "$(http http://$P/hello)" hello
  most=$(curl -s -Z --parallel-immediate --parallel-max 60 -o /dev/null -w '%{http_code} %{time_total}\n' "http://$ip:8080/hello?[1-60]" | awk '$1 != 200 {b=1} $2 > m {m=$2} END {print (b || NR != 60) ? "lost" : m}')
  [ "$(awk -v m="$most" -v s=$SLOW 'BEGIN {print (m > 0 && m < 0.9 * s)}')" = 1 ] && ok "60 clients at the same moment ($most s)" || bad "60 clients at the same moment: $most s"
  is "an environment variable of two lines" "$(http "http://$P/env?GREETING")" $'two\nlines'
  is "a mounted file" "$(http "http://$P/read?/conf/f")" from-the-host
  echo changed > $W/conf/f; is "... changed outside" "$(http "http://$P/read?/conf/f")" changed
  has "a file mounted read-only" "$(http "http://$P/write?/conf/f")" "Read-only file system"
  echo from-the-host > $W/conf/f
  [ $net = user ] || is "the client's own address is seen" "$(http http://$ip:8080/peer)" "$(ip -4 -o addr show docker0 | sed 's/.*inet \([0-9.]*\).*/\1/')"
  has "docker exec ... jvmos info" "$(docker exec $N-$net jvmos info 2>&1)" "heap_used_mib"
  has "... metrics" "$(docker exec $N-$net jvmos metrics 2>&1)" "jvmos_heap_used_bytes"
  has "... threads" "$(docker exec $N-$net jvmos threads 2>&1)" "HTTP-Dispatcher"
  is "from the container's own loopback interface" "$(docker run --rm --network container:$N-$net busybox:1.37 wget -qO- http://127.0.0.1:8080/hello 2>&1)" hello
  if [ $net = user ]; then
    docker run -d --name $N-side --network container:$N-$net busybox:1.37 sh -c 'mkdir /w; echo sidecar > /w/index.html; httpd -f -p 127.0.0.1:9000 -h /w' >/dev/null; sleep 0.5
    is "localhost reaches another container of the pod" "$(http "http://$P/get?http://localhost:9000/")" sidecar
  fi
  docker kill -s QUIT $N-$net >/dev/null; wait_log $net "Full thread dump" && ok "SIGQUIT prints the threads" || bad "no thread dump"
  t=$EPOCHREALTIME; docker stop -t 20 $N-$net >/dev/null; t=$(echo "$EPOCHREALTIME - $t" | bc)
  is "docker stop: exit code" "$(docker inspect -f '{{.State.ExitCode}}' $N-$net)" 143
  grep -q "HOOK RAN" <<< "$(docker logs $N-$net 2>&1)" && ok "... shutdown hooks run ($t s)" || bad "no shutdown hook"
  if [ $net = user ]; then # Docker's own name server is on the container's loopback interface
    serve other --network $N --network-alias friend $NETOPT $N-test serve; serve asker --network $N -p 127.0.0.1::8080 $NETOPT $N-test serve
    wait_log other "SERVE ready"; wait_log asker "SERVE ready"; sleep 0.3; P=$(docker port $N-asker 8080 | head -1)
    is "another container by name" "$(http "http://$P/get?http://friend:8080/hello")" hello
    has "a name that does not exist" "$(http "http://$P/resolve?nosuch.invalid")" UnknownHostException
  fi
  docker ps -aq --filter "name=$N-" | xargs -r docker rm -f >/dev/null
done

echo "== without rights: another user, no capabilities, nothing to write to"
G=(); [ "$ACCEL" != kvm ] || G=(--group-add "$(stat -c %g /dev/kvm)")
mkdir -p $W/rovol; chmod 777 $W/rovol
run --user 1234:1234 "${G[@]}" --cap-drop ALL --security-opt no-new-privileges --read-only --pids-limit 100 -v $W/rovol:/vol $N-test files /vol > $W/log 2>&1
is "files" $? 0; grep "FAIL\|jvmos:" $W/log
is "files belong to the user" "$(stat -c %u:%g $W/rovol/y 2>&1)" 1234:1234

if [ -n "${RUNTIME:-}" ]; then # ordinary images with their own java, unchanged
  R="--runtime $RUNTIME -e JVMOS_ACCEL=$ACCEL"; mkdir $W/app; docker run --rm --entrypoint cat $N-test /app/box.jar > $W/app/box.jar; chmod -R a+rX $W/app
  for i in ${IMAGES:-eclipse-temurin:17-jre eclipse-temurin:21-jre-alpine gcr.io/distroless/java21-debian12}; do
    echo "== --runtime $RUNTIME: $i"
    java=(--entrypoint java); [[ $i != *distroless* ]] || java=(--entrypoint /usr/bin/java)
    docker pull -q $i >/dev/null 2>&1
    out=$(run $R --user 1234:1234 -m 512m --cpus 1 -v $W/app:/app -w /app "${java[@]}" $i -jar box.jar limits 2>$W/err); is "exit code" $? 0; grep -v 'software emulation' $W/err | tail -20
    has "it runs in a machine of the limit's size" "$(awk '/^cpus/ {print "cpus", $2, ($6 > 380 && $6 <= 416)}' <<< "$out")" "cpus 1 1"
    run $R -v $W/app:/app -w /app "${java[@]}" $i -jar box.jar exit 7 >/dev/null 2>&1; is "System.exit(7)" $? 7
  done
  out=$(run $R -v $W/app:/app eclipse-temurin:21-jre-alpine sh -c 'echo first; java -jar /app/box.jar return; echo "then $?"; java -jar /app/box.jar exit 5; echo "then $?"' 2>/dev/null)
  is "a start script, two JVMs one after the other" "$(grep -E '^(first|then)' <<< "$out" | tr '\n' ' ')" "first then 0 then 5 "
  is "an image without Java is an ordinary container" "$(run $R busybox:1.37 echo plain 2>&1)" plain
fi

echo "FAILURES: $fails"
[ $fails = 0 ]
