/**
 * Form C: a kernel path written in Java. This module owns the hardware (virtio-net via MMIO and
 * DMA memory, accessed with FFM in ring 0) and is the only module granted native access.
 * Applications are separate modules in their own layers; they get capability objects, not memory.
 */
module jkern.kernel {
    exports jkern.api;
    requires java.management;
    requires java.instrument;
    requires jdk.management;
    requires jdk.httpserver;
    exports jkern.kernel to java.base, java.instrument; // the NIO provider is instantiated by java.base from a class name
    uses jkern.api.App;
    provides java.net.spi.InetAddressResolverProvider with jkern.kernel.DnsProvider; // name resolution over the Java UDP stack
}
