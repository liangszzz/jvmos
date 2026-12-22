#!/usr/bin/env bash
# V11 build: agent jar (with MEMBUDGET) and the AI service classes (V7 runtime core + V11App) into out/v11
set -euo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; O=$JVMOS/out/v11
rm -rf $O && mkdir -p $O/agent-classes $O/classes
javac --release 25 -d $O/agent-classes $JVMOS/agent/*.java
printf 'Premain-Class: JvmosAgent\n' > $O/agent.mf
jar --create --file $O/jvmos-agent.jar --manifest $O/agent.mf -C $O/agent-classes .
javac -nowarn -d $O/classes -cp $O/jvmos-agent.jar $JVMOS/prototypes/v7/src/*.java $JVMOS/bench/v11/V11App.java
# the service containers get the same agent
printf 'FROM jvmos-sbapp:v10-pre\nCOPY jvmos-agent.jar /app/\n' > $O/Dockerfile
docker build -q -t jvmos-sbapp:v11 $O >/dev/null
echo "built $O and jvmos-sbapp:v11"
