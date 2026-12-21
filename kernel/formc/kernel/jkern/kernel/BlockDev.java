package jkern.kernel;

import java.io.IOException;

/** A disk: byte offsets and lengths are multiples of 512. */
interface BlockDev {
    long size();
    void read(long off, byte[] b, int bo, int len) throws IOException;
    void write(long off, byte[] b, int bo, int len) throws IOException;
    /** Returns once everything written so far is on stable storage. */
    void flush() throws IOException;
    /** One line for the log. */
    default String describe() { return ""; }
}
