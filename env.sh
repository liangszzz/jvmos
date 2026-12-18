# usage: . env.sh   (from any directory; JVMOS is the checkout this file is in)
export JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)
export JAVA_HOME=${JVMOS_JDK:-/data/jdk/current}
export PATH=$JAVA_HOME/bin:$PATH
export KBUILD_OUTPUT=$JVMOS/out/kernel
