#!/usr/bin/env bash
# Host-side test of the log-structured store: fault injection on an in-memory disk (no VM).
set -e
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
T=$(mktemp -d); trap 'rm -rf $T' EXIT
javac --release 25 -d $T $KROOT/java/src/jvmos/api/Store.java $KROOT/java/src/jvmos/kernel/{BlockDev,StoreHolder,LogStore}.java $KROOT/tests/StoreTest.java
java -cp $T jvmos.kernel.StoreTest
