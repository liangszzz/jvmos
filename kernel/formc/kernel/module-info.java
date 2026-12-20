/**
 * Form C: a kernel path written in Java. This module owns the hardware (virtio-net via MMIO and
 * DMA memory, accessed with FFM in ring 0) and is the only module granted native access.
 * Applications are separate modules in their own layers; they get capability objects, not memory.
 */
module jkern.kernel {
    exports jkern.api;
    requires java.management;
    requires jdk.management;
    uses jkern.api.App;
}
