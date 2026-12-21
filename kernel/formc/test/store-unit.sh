#!/usr/bin/env bash
# Host-side test of the log-structured store: fault injection on an in-memory disk (no VM).
set -e
FBC=${FBC:-/data/formbc}; . /data/jvmos/env.sh
T=$(mktemp -d); trap 'rm -rf $T' EXIT
javac --release 25 -d $T $FBC/formc/kernel/jkern/api/Store.java $FBC/formc/kernel/jkern/kernel/{BlockDev,StoreHolder,LogStore}.java $FBC/formc/test/StoreTest.java
java -cp $T jkern.kernel.StoreTest
