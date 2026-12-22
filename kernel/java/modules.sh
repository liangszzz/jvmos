# The module graph an application on form C gets: everything Spring Boot needs, and nothing that hands out raw memory.
# Not resolved on purpose: jdk.unsupported (sun.misc.Unsafe: unchecked memory access; sun.reflect.ReflectionFactory),
# jdk.attach. (java.rmi and java.scripting are resolved: Quartz and others link against them, and they give no raw memory.) tests/escape-test.sh proves what an application can still reach.
export JK_MODS=${JK_MODS:-java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.security.jgss,java.sql,java.xml,jdk.zipfs,jdk.localedata,jdk.charsets,java.rmi,java.scripting,java.compiler,java.security.sasl,jdk.security.auth,jdk.net,jdk.naming.dns,jdk.management,jdk.jfr,jdk.httpserver}
# JVM flags every form C VM needs.
# 1. Serial GC does not put safepoint polls into counted loops by default, so one application thread in a tight loop keeps
#    every safepoint (GC, deoptimisation ...) waiting, and with it all other Java threads, the kernel packet loop included:
#    measured 2 s without a CPU quota, 34 s with cpu:25.
export JK_LOOPFLAGS=${JK_LOOPFLAGS--XX:+UseCountedLoopSafepoints -XX:LoopStripMiningIter=100}
# 2. Watchdog for what (1) does not cover (a long intrinsic, a thread stuck in JNI): HotSpot's VM thread is a native thread, so it
#    still runs while every Java thread is stopped. If a safepoint is not reached within JK_STALL_MS it names the threads that
#    did not reach it and aborts the VM (a thread that never reaches a safepoint cannot be stopped safely, so the only way
#    out is to stop everything); supervise.sh starts a new VM and the persistent store (jkern.api.Store) survives.
export JK_STALL_MS=${JK_STALL_MS:-3000}
export JK_WATCHDOG=${JK_WATCHDOG--XX:+UnlockDiagnosticVMOptions -XX:+SafepointTimeout -XX:SafepointTimeoutDelay=$JK_STALL_MS -XX:+AbortVMOnSafepointTimeout -XX:-CreateCoredumpOnCrash -XX:ErrorFile=/tmp/hs_err_jkern.log}
export JK_JVMFLAGS=${JK_JVMFLAGS-$JK_LOOPFLAGS $JK_WATCHDOG}
