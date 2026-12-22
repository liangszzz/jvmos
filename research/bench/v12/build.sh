#!/usr/bin/env bash
# V12 build: agent jar and the AI service classes (V7 runtime core with KVCOST + V12App) into out/v12.
# The service containers (server) keep using jvmos-sbapp:v11 (same agent protocol; KVCOST fields are app-side).
set -euo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; O=$JVMOS/out/v12
rm -rf $O && mkdir -p $O/agent-classes $O/classes
javac --release 25 -d $O/agent-classes $JVMOS/agent/*.java
printf 'Premain-Class: JvmosAgent\n' > $O/agent.mf
jar --create --file $O/jvmos-agent.jar --manifest $O/agent.mf -C $O/agent-classes .
javac -nowarn -d $O/classes -cp $O/jvmos-agent.jar $JVMOS/prototypes/v7/src/*.java $JVMOS/bench/v11/V11App.java $JVMOS/bench/v12/V12App.java
echo "built $O"
