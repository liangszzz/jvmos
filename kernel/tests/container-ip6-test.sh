#!/usr/bin/env bash
# IPv6 of jvmos containers under Docker, with both kinds of network (JVMOS_NET=user and tap): a network with IPv4 and IPv6,
# one with IPv6 alone, and the way Calico connects a pod (no neighbours, a link-local router). In, out, names, large transfers,
# a bridge that keeps count of multicast groups, a narrower link on the way, more clients than the stack has handles.
#   sudo tests/container-ip6-test.sh     needs Docker 28, ip, python3, curl, /dev/kvm, IPv6 in the kernel; IMAGE as in container-test.sh
# ACCEL=tcg  NETS="user tap"  PARTS="dual six routed"  RUNTIME=jvmos (with this runtime of Docker instead of the image's own java)
set -uo pipefail
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd); cd "$KROOT"
IMAGE=${IMAGE:-}; ACCEL=${ACCEL:-kvm}; NETS=${NETS:-user tap}; PARTS=${PARTS:-dual six routed}; SLOW=1; [ "$ACCEL" = kvm ] || SLOW=10
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
is() { [ "$2" = "$3" ] && ok "$1" || bad "$1: '$(echo "$2" | head -c 300)', wanted '$3'"; }
like() { [[ $2 =~ $3 ]] && ok "$1" || bad "$1: '$(echo "$2" | head -c 300)', wanted $3"; }
[ "$(id -u)" = 0 ] && [ -e /proc/net/if_inet6 ] || { echo "needs root and IPv6"; exit 1; }
if [ -z "$IMAGE" ]; then IMAGE=jvmos-runtime; docker build -q -t $IMAGE -f container/Dockerfile .. >/dev/null || { bad "the image"; exit 1; }; fi
W=$(mktemp -d); N=jv6-$$; chmod 755 $W; FORWARD=()
cleanup() {
  docker ps -aq --filter "name=$N" | xargs -r docker rm -f >/dev/null 2>&1; docker network rm $N-dual $N-six >/dev/null 2>&1; docker rmi -f $N-test >/dev/null 2>&1
  kill $(jobs -p) 2>/dev/null; ip netns del $N-far 2>/dev/null; ip link del jv6host 2>/dev/null; ip link del jv6calico 2>/dev/null
  ip -6 route del local fd77:a::/64 dev lo 2>/dev/null
  for r in "${FORWARD[@]}"; do ip6tables -D FORWARD $r -j ACCEPT 2>/dev/null; done
  rm -rf $W
}
trap cleanup EXIT
docker pull -q busybox:1.37 >/dev/null 2>&1
mkdir $W/ctx $W/www; cp tests/container/BoxTest.java $W/ctx/; head -c 5000000 /dev/urandom > $W/www/big; echo peer > $W/www/i; chmod -R a+rX $W/www
BASE=$IMAGE; R=(); [ -z "${RUNTIME:-}" ] || { BASE=eclipse-temurin:21-jre; R=(--runtime "$RUNTIME"); }
cat > $W/ctx/Dockerfile <<D
FROM eclipse-temurin:25-jdk-noble AS b
COPY BoxTest.java /
RUN javac --release 21 -d /app /BoxTest.java
FROM $BASE
COPY --from=b /app/ /app/
WORKDIR /app
ENTRYPOINT ["java", "-cp", "/app"]
CMD ["BoxTest", "serve", "1000"]
D
docker build -q -t $N-test $W/ctx >/dev/null || { bad "the application's image"; exit 1; }
DEV=("${R[@]}" -e JVMOS_ACCEL=$ACCEL); [ "$ACCEL" != kvm ] || [ -n "${RUNTIME:-}" ] || DEV+=(--device /dev/kvm)
serve() { local n=$1; shift; docker run -d --name $N-$n "${DEV[@]}" "$@" >/dev/null; }
wait_log() { for i in $(seq $((100 * SLOW))); do grep -q "$2" <<< "$(docker logs $N-$1 2>&1)" && { sleep 0.3; return; }; [ "$(docker inspect -f '{{.State.Running}}' $N-$1)" = true ] || return 1; sleep 0.1; done; return 1; }
http() { curl -g -s --max-time 15 "$@"; }
short() { python3 -c 'import ipaddress, sys; print(" ".join(sorted(ipaddress.ip_address(a).compressed for a in sys.argv[1:])))' $1 2>/dev/null || echo "$1"; }
crc() { python3 -c 'import sys, zlib; print("%x" % zlib.crc32(open(sys.argv[1], "rb").read()))' $1; }
udp6() { python3 -c '
import socket, sys
s = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM); s.settimeout(1)
for i in range(5):
    s.sendto(b"ping", (sys.argv[1], int(sys.argv[2])))
    try: print(s.recv(2000).decode()); break
    except OSError: pass' "$1" "$2"; }
python3 -c '
import http.server, socket, sys, os
os.chdir(sys.argv[1])
class S(http.server.ThreadingHTTPServer): address_family = socket.AF_INET6
class H(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *a): pass
S(("::", 9200), H).serve_forever()' $W/www &
python3 tests/fakedns.py > $W/dns.log 2>&1 & # names: six.test has both kinds of address, only6.test IPv6 alone

server() { # server <name> <address> <network>: what every server is asked at its IPv6 address
  local n=$1 ip=$2 net=$3 u="http://[$2]:8080" most
  is "at its IPv6 address" "$(http $u/hello)" hello
  most=$(curl -g -s -Z --parallel-immediate --parallel-max 60 -o /dev/null -w '%{http_code} %{time_total}\n' "$u/hello" $(for i in $(seq 59); do echo "-o /dev/null $u/hello"; done) | awk '$1 != 200 {b=1} $2 > m {m=$2} END {print (b || NR != 60) ? "lost" : m}')
  [ "$(awk -v m="$most" -v s=$SLOW 'BEGIN {print (m > 0 && m < 0.9 * s)}')" = 1 ] && ok "60 clients at the same moment ($most s)" || bad "60 clients at the same moment: $most s"
  is "3 MB from it" "$(http "$u/zeros?3000000" | wc -c)" 3000000
  is "5 MB to it, intact" "$(http -X POST -H Expect: --data-binary @$W/www/big $u/crc)" "$(crc $W/www/big)"
  is "the address NetworkInterface shows" "$(short "$(http $u/interface6)")" "$(short $ip)"
  if [ $net = tap ]; then is "the client's own address is seen" "$(short "$(http $u/peer)")" "$(ip -6 route get $ip | sed 's/.* src \([^ ]*\).*/\1/')"
    is "... and by UDP" "$(short "$(udp6 $ip 8081 | cut -d' ' -f1)")" "$(ip -6 route get $ip | sed 's/.* src \([^ ]*\).*/\1/')"
  else like "an IPv6 client has an IPv4 stand-in" "$(http $u/peer)" '^198\.1[89]\.'; like "... and by UDP" "$(udp6 $ip 8081)" '^198\.1[89]\..* ping$'; fi
  is "from the container's own ::1" "$(docker run --rm --network container:$N-$n busybox:1.37 wget -T 5 -qO- 'http://[::1]:8080/hello' 2>&1)" hello
  is "... and from inside at its address" "$(docker run --rm --network container:$N-$n busybox:1.37 wget -T 5 -qO- $u/hello 2>&1)" hello
  if [ $net = user ]; then
    docker run -d --name $N-side --network container:$N-$n -v $W/www:/www:ro busybox:1.37 httpd -f -p '[::1]:9001' -h /www >/dev/null; sleep 0.5
    is "the application reaches another container of the pod at ::1" "$(http "$u/get?http://[::1]:9001/i")" peer; docker rm -f $N-side >/dev/null
  fi
  is "the application at its own address" "$(http "$u/get?$u/hello")" hello
  grep -q heap_used_mib <<< "$(docker exec $N-$n jvmos info 2>&1)" && ok "docker exec ... jvmos info" || bad "jvmos info"
}

for kind in dual six; do
  [[ " $PARTS " == *" $kind "* ]] || continue
  if [ $kind = dual ]; then P=fd77:1:; docker network create --ipv6 --subnet 172.30.77.0/24 --subnet $P:/64 $N-dual >/dev/null || { bad "no network"; continue; }
  else P=fd77:2:; docker network create --ipv4=false --ipv6 --subnet $P:/64 $N-six >/dev/null || { bad "no network without IPv4"; continue; }; fi
  BR=br-$(docker network inspect -f '{{.Id}}' $N-$kind | cut -c1-12)
  echo 1 > /sys/class/net/$BR/bridge/multicast_querier # it asks who listens, and stops flooding
  docker run -d --name $N-peer --network $N-$kind -v $W/www:/www:ro busybox:1.37 httpd -f -p 9000 -h /www >/dev/null
  peer=$(docker inspect -f "{{(index .NetworkSettings.Networks \"$N-$kind\").GlobalIPv6Address}}" $N-peer)
  for net in $NETS; do
    echo "== $([ $kind = dual ] && echo "IPv4 and IPv6" || echo "IPv6 alone"), network $net"
    o=(-e JVMOS_NET=$net -e "JVMOS_DNS=[$P:1]:5353"); [ $net = user ] || o+=(--cap-add NET_ADMIN --device /dev/net/tun)
    serve $net --network $N-$kind --dns-search sf.test "${o[@]}" -p 8080 -p 8081/udp $N-test; T=$SECONDS
    ip=$(docker inspect -f "{{(index .NetworkSettings.Networks \"$N-$kind\").GlobalIPv6Address}}" $N-$net); u="http://[$ip]:8080"
    wait_log $net "SERVE starting"; (exec 3<>/dev/tcp/$ip/8080) 2>/dev/null && bad "the port is open before the application listens" || ok "the port is closed until the application listens"
    wait_log $net "SERVE ready" || { bad "it did not start"; docker logs $N-$net 2>&1 | tail -20; docker rm -f $N-$net >/dev/null; continue; }
    server $net $ip $net
    pub=$(docker port $N-$net 8080/tcp | grep '^\[::\]' | sed 's/.*://'); is "a published port" "$(http "http://[::1]:$pub/hello")" hello
    is "out, to an address, 5 MB" "$(http "$u/getcrc?http://[$peer]:9000/big")" "$(crc $W/www/big)"
    is "out, to a port nobody listens on" "$(http "$u/connect?$peer%209999")" "Connection refused 0"
    is "a name that has IPv6 alone" "$(short "$(http "$u/all?only6.test")")" fd00::6
    is "a search domain whose server fails is passed over" "$(short "$(http "$u/resolve?plainname")")" "$([ $kind = dual ] && echo 10.9.8.12 || echo fd00::7)"
    if [ $kind = dual ]; then
      four=$(docker inspect -f "{{(index .NetworkSettings.Networks \"$N-$kind\").IPAddress}}" $N-$net)
      is "IPv4 beside it" "$(http http://$four:8080/hello)" hello
      is "both addresses of a name, IPv4 first" "$(http "$u/all?six.test")" "10.9.8.11 fd00:0:0:0:0:0:0:5"
      is "the host name is the IPv4 address" "$(http $u/who | sed 's/.* //')" "$four"
    else
      is "a name with both kinds of address" "$(short "$(http "$u/all?six.test")")" fd00::5
      is "the host name is the IPv6 address" "$(short "$(http $u/who | sed 's/.* //')")" "$(short $ip)"
      like "IPv4 is unreachable, at once" "$(http "$u/connect?192.0.2.1%2080")" ' 0$'
    fi
    if [ $net = tap ]; then
      while [ $((SECONDS - T)) -lt 15 ]; do sleep 1; done; ip -6 neigh flush dev $BR 2>/dev/null
      is "found again on a bridge that keeps count of groups" "$(http $u/hello)" hello
      group=$(python3 -c 'import ipaddress, sys; print(ipaddress.ip_address((0xff0200000000000000000001ff << 24) + (int(ipaddress.ip_address(sys.argv[1])) & 0xffffff)))' $ip)
      grep -q "grp $group " <<< "$(bridge mdb show dev $BR)" && ok "... which has the machine's group" || bad "$group is not among $(bridge mdb show dev $BR | sed 's/.*grp \([^ ]*\).*/\1/' | sort -u | tr '\n' ' ')"
    fi
    if [ $net = tap ] && [ $kind = dual ]; then
      ip -6 route add local fd77:a::/64 dev lo
      is "5000 clients with an address each" "$(python3 - $ip <<'P'
import socket, sys
n = 0
for i in range(1, 5001):
    s = socket.socket(socket.AF_INET6); s.settimeout(5)
    try:
        s.setsockopt(socket.IPPROTO_IPV6, 78, 1) # IPV6_FREEBIND: a route makes them ours, not an interface
        s.bind((f"fd77:a::{i:x}", 0)); s.connect((sys.argv[1], 8080)); s.sendall(b"GET /peer HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        b = b""
        while d := s.recv(4096): b += d
        n += b.endswith(f":{i:x}".encode())
    except OSError as e:
        if i - n < 4: print(i, e, file=sys.stderr)
    s.close()
print(n)
P
)" 5000
      is "... and out to a new address after that" "$(http "$u/get?http://[$P:1]:9200/i")" peer
      ip -6 route del local fd77:a::/64 dev lo
    fi
    if [ $net = user ]; then
      serve asker --network $N-$kind -e JVMOS_NET=user -e JAVA_TOOL_OPTIONS=-Djava.net.preferIPv6Addresses=true $N-test; wait_log asker "SERVE ready"
      a=$(docker inspect -f "{{(index .NetworkSettings.Networks \"$N-$kind\").GlobalIPv6Address}}" $N-asker)
      is "another container by name, from Docker's name server" "$(http "http://[$a]:8080/get?http://$N-peer:9000/i")" peer
      is "java.net.preferIPv6Addresses=true" "$(short "$(http "http://[$a]:8080/resolve?$N-peer")")" "$(short $peer)"
      docker rm -f $N-asker >/dev/null
    fi
    docker stop -t 20 $N-$net >/dev/null; is "docker stop: exit code" "$(docker inspect -f '{{.State.ExitCode}}' $N-$net)" 143
    docker rm -f $N-$net >/dev/null
  done
  docker rm -f $N-peer >/dev/null
done

if [[ " $PARTS " == *" routed "* ]]; then # as Calico does it: /32 and /128, routers that are no neighbours by their address
  sysctl -q -w net.ipv6.conf.all.forwarding=1 net.ipv4.ip_forward=1
  ip link add jv6host type dummy; ip link set jv6host up; ip addr add 172.30.79.1/32 dev jv6host; ip addr add fd77:9::1/128 dev jv6host nodad
  for net in $NETS; do
    echo "== addresses without neighbours, a link-local router, network $net"
    docker run -d --name $N-pod --network none busybox:1.37 sleep 100000 >/dev/null; pid=$(docker inspect -f '{{.State.Pid}}' $N-pod)
    ip link add jv6calico address ee:ee:ee:ee:ee:ee type veth peer name eth0 netns $pid
    sysctl -q -w net.ipv4.conf.jv6calico.proxy_arp=1 net.ipv6.conf.jv6calico.addr_gen_mode=0; ip link set jv6calico up
    nsenter -t $pid -n sysctl -q -w net.ipv6.conf.all.disable_ipv6=0 net.ipv6.conf.default.disable_ipv6=0 2>/dev/null
    in_pod() { nsenter -t $pid -n ip "$@"; }
    in_pod link set eth0 up; in_pod addr add 172.30.78.2/32 dev eth0; in_pod addr add fd77:5::2/128 dev eth0 nodad
    in_pod route add 169.254.1.1 dev eth0 scope link; in_pod route add default via 169.254.1.1 dev eth0
    in_pod -6 route add default via fe80::ecee:eeff:feee:eeee dev eth0
    ip route add 172.30.78.2/32 dev jv6calico src 172.30.79.1; ip -6 route add fd77:5::2/128 dev jv6calico src fd77:9::1; sleep 2
    o=(-e JVMOS_NET=$net -e "JVMOS_DNS=[fd77:9::1]:5353,172.30.79.1:5353"); [ $net = user ] || o+=(--cap-add NET_ADMIN --device /dev/net/tun)
    serve $net --network container:$N-pod "${o[@]}" $N-test; wait_log $net "SERVE ready" || { bad "it did not start"; docker logs $N-$net 2>&1 | tail -20; }
    server $net fd77:5::2 $net
    u="http://[fd77:5::2]:8080"
    is "IPv4 beside it" "$(http http://172.30.78.2:8080/hello)" hello
    is "out over IPv6" "$(http "$u/getcrc?http://[fd77:9::1]:9200/big")" "$(crc $W/www/big)"
    is "out over IPv4" "$(http "$u/getcrc?http://172.30.79.1:9200/big")" "$(crc $W/www/big)"
    is "a name" "$(http "$u/resolve?a.test")" 10.9.8.1
    # a client behind a link of 1300 bytes that does not know it: the router in between has to say so
    ip netns add $N-far; ip link add jv6far mtu 1300 type veth peer name eth0 netns $N-far mtu 1500
    ip link set jv6far up; ip addr add fd77:6::1/64 dev jv6far nodad; ip -n $N-far link set eth0 up; ip -n $N-far addr add fd77:6::2/64 dev eth0 nodad; ip -n $N-far -6 route add default via fd77:6::1
    for r in "-s fd77:5::/64" "-d fd77:5::/64"; do ip6tables -I FORWARD $r -j ACCEPT && FORWARD+=("$r"); done; sleep 1
    big() { awk '$1 == "Icmp6OutPktTooBigs" {print $2}' /proc/net/snmp6; }; before=$(big)
    is "3 MB over a narrower link" "$(ip netns exec $N-far curl -g -s --max-time 20 "$u/zeros?3000000" | wc -c)" 3000000
    [ $(big) -gt $before ] && ok "... after $(($(big) - before)) segments that were too big" || bad "the link was not too narrow: this showed nothing"
    for r in "${FORWARD[@]}"; do ip6tables -D FORWARD $r -j ACCEPT; done; FORWARD=(); ip netns del $N-far; ip link del jv6far 2>/dev/null
    # started again in the same pod
    docker restart -t 20 $N-$net >/dev/null; for i in $(seq $((100 * SLOW))); do [ "$(docker logs $N-$net 2>&1 | grep -c "SERVE ready")" = 2 ] && break; sleep 0.1; done; sleep 0.3
    is "after a restart in the same pod: IPv6" "$(http $u/hello)" hello
    is "... IPv4" "$(http http://172.30.78.2:8080/hello)" hello
    is "... out" "$(http "$u/get?http://[fd77:9::1]:9200/i")" peer
    docker rm -f $N-$net $N-pod >/dev/null; ip link del jv6calico 2>/dev/null
  done
fi
echo "FAILURES: $fails"
[ $fails = 0 ]
