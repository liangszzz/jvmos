# The module graph an application on form C gets: everything Spring Boot needs, and nothing that hands out raw memory.
# Not resolved on purpose: jdk.unsupported (sun.misc.Unsafe: unchecked memory access; sun.reflect.ReflectionFactory),
# java.rmi, java.scripting, jdk.attach. test/escape-test.sh proves what an application can still reach.
export JK_MODS=${JK_MODS:-java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.security.jgss,java.sql,java.xml,jdk.zipfs,jdk.naming.dns,jdk.management,jdk.jfr,jdk.httpserver}
