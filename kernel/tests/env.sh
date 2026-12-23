# Sourced by every test: finds the tree (KROOT = kernel/), loads the toolchain and the JVM flags, makes what the tests
# share and do not build themselves, and leaves the shell in KROOT.
KROOT=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd); export KROOT
cd "$KROOT"
. "$KROOT/../env.sh"
. "$KROOT/java/modules.sh"
export MVN=${MVN:-$(command -v mvn || echo /data/tools/maven/bin/mvn)}
# the VMs are kept off the first two CPUs where there are enough of them (PIN= turns pinning off)
export PIN=${PIN-$([ "$(nproc)" -ge 6 ] && echo 'taskset -c 2-5')}
# the JRE the tests boot: what Spring Boot and the compatibility suites need
JRE_SB_MODULES=java.base,java.compiler,java.datatransfer,java.desktop,java.instrument,java.logging,java.management,java.management.rmi,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,jdk.charsets,jdk.httpserver,jdk.jfr,jdk.localedata,jdk.management,jdk.management.jfr,jdk.naming.dns,jdk.net,jdk.security.auth,jdk.unsupported,jdk.zipfs
if [ ! -x "$KROOT/out/jre-sb/bin/java" ]; then
  mkdir -p "$KROOT/out"
  jlink --add-modules $JRE_SB_MODULES --strip-debug --no-header-files --no-man-pages --generate-cds-archive --output "$KROOT/out/jre-sb"
fi
# the root image with the Spring Boot sample: made again when the Java kernel or the sample is newer
sb_image() {
  [ -f tests/sbmin/target/sbmin.jar ] || (cd tests/sbmin && $MVN -q -B package -DskipTests) || return 1
  local img=out/root-sb.ext4
  [ -f $img ] && [ ! out/java-root/jvmos/mods -nt $img ] && [ ! tests/sbmin/target/sbmin.jar -nt $img ] && return 0
  IMG=$KROOT/$img SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/sbmin/target/sbmin.jar tools/mkroot.sh >/dev/null
}
