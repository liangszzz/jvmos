# What is in the JRE (jlink) that runs Spring Boot and most libraries; an application gets less of it by default, see JV_MODS.
export JV_JRE_MODULES=java.base,java.compiler,java.datatransfer,java.desktop,java.instrument,java.logging,java.management,java.management.rmi,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,jdk.charsets,jdk.httpserver,jdk.jfr,jdk.localedata,jdk.management,jdk.management.jfr,jdk.naming.dns,jdk.net,jdk.security.auth,jdk.unsupported,jdk.zipfs
# The module graph an application gets: everything Spring Boot needs, and nothing that hands out raw memory.
# Not resolved on purpose: jdk.unsupported (sun.misc.Unsafe: unchecked memory access; sun.reflect.ReflectionFactory),
# jdk.attach. (java.rmi and java.scripting are resolved: Quartz and others link against them, and they give no raw memory.) tests/escape-test.sh proves what an application can still reach.
export JV_MODS=${JV_MODS:-java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.security.jgss,java.sql,java.xml,jdk.zipfs,jdk.localedata,jdk.charsets,java.rmi,java.scripting,java.compiler,java.security.sasl,jdk.security.auth,jdk.net,jdk.naming.dns,jdk.management,jdk.jfr,jdk.httpserver}
# JVM flags every VM needs.
# 1. Serial GC does not put safepoint polls into counted loops by default, so one application thread in a tight loop keeps
#    every safepoint (GC, deoptimisation ...) waiting, and with it all other Java threads, the kernel packet loop included:
#    measured 2 s without a CPU quota, 34 s with cpu:25.
export JV_LOOPFLAGS=${JV_LOOPFLAGS--XX:+UseCountedLoopSafepoints -XX:LoopStripMiningIter=100}
# 2. Watchdog for what (1) does not cover (a long intrinsic, a thread stuck in JNI): HotSpot's VM thread is a native thread, so it
#    still runs while every Java thread is stopped. If a safepoint is not reached within JV_STALL_MS it names the threads that
#    did not reach it and aborts the VM (a thread that never reaches a safepoint cannot be stopped safely, so the only way
#    out is to stop everything); supervise.sh starts a new VM and the persistent store (jvmos.api.Store) survives.
export JV_STALL_MS=${JV_STALL_MS:-3000}
export JV_WATCHDOG=${JV_WATCHDOG--XX:+UnlockDiagnosticVMOptions -XX:+SafepointTimeout -XX:SafepointTimeoutDelay=$JV_STALL_MS -XX:+AbortVMOnSafepointTimeout -XX:-CreateCoredumpOnCrash -XX:ErrorFile=/tmp/hs_err_jvmos.log}
export JV_JVMFLAGS=${JV_JVMFLAGS-$JV_LOOPFLAGS $JV_WATCHDOG}
