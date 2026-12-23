# usage: . env.sh   (from any directory; JVMOS is the checkout this file is in)
export JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)
# the JDK: JVMOS_JDK, else the test nodes' /data/jdk/current, else the machine's JAVA_HOME (or the javac on PATH)
if [ -z "${JVMOS_JDK:-}" ]; then
  if [ -d /data/jdk/current ]; then JVMOS_JDK=/data/jdk/current
  else JVMOS_JDK=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}; fi
fi
export JAVA_HOME=$JVMOS_JDK
export PATH=$JAVA_HOME/bin:$PATH
export KBUILD_OUTPUT=$JVMOS/out/kernel
