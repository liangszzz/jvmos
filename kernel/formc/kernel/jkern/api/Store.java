package jkern.api;

import java.io.IOException;
import java.util.List;

/**
 * A persistent key-value store on the data disk, managed entirely by the Java kernel (virtio-blk
 * driver and log-structured storage in Java). A completed {@link #put} or {@link #delete} has been
 * flushed to the disk and survives a crash or power loss; a crash during a call leaves either the old
 * or the new value, never a mixture.
 */
public interface Store {
    /** The value of key, or null. */
    byte[] get(String key) throws IOException;

    /** Stores value under key (keys: 1 to 255 UTF-8 bytes; values: up to 16 MiB). */
    void put(String key, byte[] value) throws IOException;

    /** Removes key; returns whether it existed. */
    boolean delete(String key) throws IOException;

    /** All keys starting with prefix, sorted. */
    List<String> keys(String prefix);

    /** Bytes of live keys and values. */
    long liveBytes();

    /** Usable log size in bytes (live data plus garbage that compaction reclaims). */
    long capacity();

    /**
     * The store of this system. Throws SecurityException if the kernel policy
     * ({@code -Djkern.main.store=off}) denies it, IllegalStateException if no data disk is attached.
     */
    static Store system() { return jkern.kernel.StoreHolder.get(); }
}
