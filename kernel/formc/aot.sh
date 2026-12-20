#!/usr/bin/env bash
# Form C "AOT": JDK 25 AOT cache (JEP 483/514: classes loaded+linked ahead of time, method profiles),
# trained and assembled INSIDE jkern (same JRE, same module path), stored on the rootfs.
#   1. record: run the kernel under load, exit after jkern.exitAfterMs -> /formc/c.aotconf
#   2. create: assemble /formc/c.aot from the configuration (no network needed)
# Then: JOPTS="-XX:AOTCache=/formc/c.aot" bench/bench-c.sh ...
set -euo pipefail
FBC=/data/jvmos/formbc; J=/data/jvmos; cd $FBC; . $J/env.sh
MODS="--module-path /formc/mods --enable-native-access=jkern.kernel --illegal-native-access=deny"
GRANT="-Djkern.grant=app.items=8080;app.evil=8081"
echo "== record"
PERSIST=1 JAVADEV=1 NET=jktap0 MEM=512M taskset -c 2,3 ./run.sh $MODS -XX:AOTMode=record -XX:AOTConfiguration=/formc/c.aotconf \
  -Djkern.exitAfterMs=15000 "$GRANT" -m jkern.kernel/jkern.kernel.Kernel > out/aot-record.log 2>&1 < /dev/null & P=$!
for _ in $(seq 2000); do curl -sf -o /dev/null --max-time 0.2 "http://10.98.0.2:8080/item?id=1" && break; sleep 0.005; done
taskset -c 8-15 java -cp $J/v6/v6.jar V6Load 10.98.0.2 8080 1 4 1
taskset -c 8-15 java -cp $J/v6/v6.jar V6Load 10.98.0.2 8080 8 4 1
wait $P || true
tail -3 out/aot-record.log
echo "== create"
PERSIST=1 MEM=1G taskset -c 2,3 ./run.sh $MODS -XX:AOTMode=create -XX:AOTConfiguration=/formc/c.aotconf -XX:AOTCache=/formc/c.aot \
  "$GRANT" -m jkern.kernel/jkern.kernel.Kernel > out/aot-create.log 2>&1 < /dev/null || true
tail -5 out/aot-create.log
debugfs -R "ls -l /formc" out/root.ext4 2>/dev/null | grep -E "aot"
