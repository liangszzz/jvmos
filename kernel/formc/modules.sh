# The module graph an application on form C gets: everything Spring Boot needs, and nothing that hands out raw memory.
# Not resolved on purpose: jdk.unsupported (sun.misc.Unsafe: unchecked memory access; sun.reflect.ReflectionFactory),
# java.rmi, java.scripting, jdk.attach. test/escape-test.sh proves what an application can still reach.
export JK_MODS=${JK_MODS:-java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.security.jgss,java.sql,java.xml,jdk.zipfs,jdk.naming.dns,jdk.management,jdk.jfr,jdk.httpserver}
# JVM flags every form C VM needs. Serial GC does not put safepoint polls into counted loops by default, so one
# application thread in a tight loop keeps every safepoint (GC, deoptimisation ...) waiting, and with it all
# other Java threads, the kernel packet loop included: measured 2 s without a CPU quota, 34 s with cpu:25.
export JK_JVMFLAGS=${JK_JVMFLAGS:--XX:+UseCountedLoopSafepoints -XX:LoopStripMiningIter=100}
