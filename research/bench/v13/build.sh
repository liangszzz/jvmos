#!/usr/bin/env bash
# V13 build: agent jar (with the Elastic SPI) and the cache service + database into out/v13.
# Caffeine 3.3.1 is copied in from a local Maven repository (lib/), not downloaded here.
set -euo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; O=$JVMOS/out/v13; CAF=$JVMOS/lib/caffeine-3.3.1.jar
rm -rf $O && mkdir -p $O/agent-classes $O/classes
javac --release 25 -d $O/agent-classes $JVMOS/agent/*.java
printf 'Premain-Class: JvmosAgent\n' > $O/agent.mf
jar --create --file $O/jvmos-agent.jar --manifest $O/agent.mf -C $O/agent-classes .
javac -nowarn -d $O/classes -cp $O/jvmos-agent.jar:$CAF $JVMOS/bench/v13/*.java
echo "built $O"
