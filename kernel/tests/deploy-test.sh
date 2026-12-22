#!/usr/bin/env bash
# One root image with no application in it; the application, its configuration and its secrets come from the application
# disk (mkapp.sh): a plain one, a changed one, a Spring Boot jar, a GPT partition, NVMe.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
W=$(mktemp -d); PIDF=/tmp/dp.pid; LOG=/tmp/dp.log; P=18092
trap '[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; rm -rf $W' EXIT
(cd tests/sbmin && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/dp-mvn.log 2>&1) || true
IMG=$KROOT/out/root-bare.ext4 SIZE=600M JRE=$KROOT/out/jre-sb tools/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
mkdir -p $W/c; javac --release 25 -d $W/c tests/appcompat/deploy/Deployed.java && jar --create --file $W/demo.jar --main-class Deployed -C $W/c . || { bad jar; exit 1; }
boot() { # boot <APP image> [VAR=value...]
  local img=$1; shift; rm -f $PIDF
  env "$@" JAVADEV=1 DISK=$KROOT/out/root-bare.ext4 APP=$img SMP=2 MEM=1G PIDFILE=$PIDF NET=user NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:$P-:8080 \
    tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
  QPID=$!
}
ask() { for i in $(seq 400); do r=$(curl -sf --max-time 1 http://127.0.0.1:$P$1) && { echo "$r"; return; }; kill -0 $QPID 2>/dev/null || break; sleep 0.1; done; echo "no answer"; }
stop() { [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $QPID 2>/dev/null; }
show() { tr -d '\r' < $LOG | grep -a "application\|panic\|Exception\|Error" | head -5 | cut -c1-200; }
check() { local r; r=$(ask /); [ "$r" = "$2" ] && ok "$1: $r" || { bad "$1: $r"; show; }; }

echo "== an application with configuration and secrets"
echo greeting=hello > $W/app.properties; echo 'API_KEY=k-123 with space' > $W/env; echo s3cret > $W/token
tools/mkapp.sh -o $W/v1.img -c $W/app.properties -s $W/token -e $W/env $W/demo.jar -- "-Ddemo.opt=two words" >/dev/null || bad mkapp
boot $W/v1.img; check "first version" "greeting=hello env=k-123 with space file=s3cret opt=two words"; stop
grep -a "cmdline:" $LOG | grep -q "k-123\|s3cret" && bad "a secret in the boot log" || ok "no secret in the boot log"
echo "== changed configuration: a new application disk, the same root image"
before=$(sha256sum $KROOT/out/root-bare.ext4)
echo greeting=changed > $W/app.properties
tools/mkapp.sh -o $W/v2.img -c $W/app.properties $W/demo.jar >/dev/null || bad mkapp
boot $W/v2.img; check "second version" "greeting=changed env=null file=null opt=null"; stop
[ "$before" = "$(sha256sum $KROOT/out/root-bare.ext4)" ] && ok "root image unchanged" || bad "root image changed"
echo "== a Spring Boot jar, configured by its application.properties"
printf 'server.port=8080\nspring.application.name=deployed\n' > $W/application.properties
tools/mkapp.sh -o $W/sb.img -c $W/application.properties tests/sbmin/target/sbmin.jar >/dev/null || bad mkapp
boot $W/sb.img; r=$(ask /hello); [ "$r" = "hello jvmos" ] && ok "Spring Boot: $r" || { bad "Spring Boot: $r"; show; }
tr -d '\r' < $LOG | grep -aq "\[deployed\]" && ok "the deployed application.properties was read" || bad "application.properties not read"; stop
echo "== the archive in a GPT partition"
truncate -s 64M $W/gpt.img; printf 'label: gpt\nstart=2048, size=65536\nstart=67584, size=32768\n' | /usr/sbin/sfdisk -q $W/gpt.img || bad sfdisk
dd if=$W/v1.img of=$W/gpt.img bs=512 seek=67584 conv=notrunc status=none
boot $W/gpt.img; check "second partition" "greeting=hello env=k-123 with space file=s3cret opt=two words"; stop
echo "== on NVMe"
boot $W/v1.img APPBUS=nvme; check "NVMe disk" "greeting=hello env=k-123 with space file=s3cret opt=two words"; stop
echo "== beside a /data disk"
truncate -s 128M $W/data.img; printf JVDATA01 | dd of=$W/data.img conv=notrunc status=none
boot $W/v1.img VOL=$W/data.img; check "application and /data disks" "greeting=hello env=k-123 with space file=s3cret opt=two words"
tr -d '\r' < $LOG | grep -aq "/data is persistent" && ok "/data is on its disk" || bad "/data disk not found"; stop
echo "== a damaged archive stops the machine"
cp $W/v1.img $W/bad.img; printf 'XXXX' | dd of=$W/bad.img bs=1 seek=1100 conv=notrunc status=none
boot $W/bad.img; wait $QPID 2>/dev/null
tr -d '\r' < $LOG | grep -aq "application disk: not a tar archive" && ! grep -aq "^DEPLOYED" $LOG && ok "refused, nothing was started" || { bad "damaged archive"; show; }
echo "FAILURES: $fails"
