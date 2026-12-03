package org.jenkinsci.plugins.cortexcloud.scanner;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * In-memory output stream that keeps at most {@code max} bytes, so a process
 * that prints without limit cannot exhaust controller memory. The buffer grows
 * as needed up to {@code max}.
 *
 * <ul>
 *   <li>{@link #head(int)} keeps the first bytes and drops the rest (git metadata
 *       reads, where only the start of the output is used).</li>
 *   <li>{@link #tail(int)} keeps the last bytes (CLI output, where the error
 *       reason is printed at the end).</li>
 * </ul>
 */
public final class BoundedOutputStream extends OutputStream {

    private static final int INITIAL_SIZE = 8192;

    private final int max;
    private final boolean keepTail;
    private byte[] buf;
    /** Bytes held, at most {@code max}. */
    private int size;
    /** Tail mode, once full: index of the oldest byte. 0 while {@code size < max}. */
    private int start;
    /** Bytes written in total. */
    private long written;

    private BoundedOutputStream(int max, boolean keepTail) {
        this.max = Math.max(0, max);
        this.keepTail = keepTail;
        this.buf = new byte[Math.min(this.max, INITIAL_SIZE)];
    }

    /** @return a stream that keeps the first {@code max} bytes. */
    public static BoundedOutputStream head(int max) {
        return new BoundedOutputStream(max, false);
    }

    /** @return a stream that keeps the last {@code max} bytes. */
    public static BoundedOutputStream tail(int max) {
        return new BoundedOutputStream(max, true);
    }

    @Override
    public void write(int b) {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        if (len <= 0) {
            return;
        }
        written += len;
        if (max == 0) {
            return;
        }
        if (!keepTail) {
            int n = Math.min(len, max - size);
            if (n > 0) {
                ensure(size + n);
                System.arraycopy(b, off, buf, size, n);
                size += n;
            }
            return;
        }
        if (len >= max) {
            ensure(max);
            System.arraycopy(b, off + len - max, buf, 0, max);
            size = max;
            start = 0;
            return;
        }
        if (size + len <= max) {
            ensure(size + len);
            System.arraycopy(b, off, buf, size, len);
            size += len;
            return;
        }
        ensure(max);
        int o = off;
        int l = len;
        if (size < max) {
            int n = max - size;
            System.arraycopy(b, o, buf, size, n);
            size = max;
            o += n;
            l -= n;
        }
        // Ring buffer: overwrite the oldest bytes.
        int first = Math.min(l, max - start);
        System.arraycopy(b, o, buf, start, first);
        System.arraycopy(b, o + first, buf, 0, l - first);
        start = (start + l) % max;
    }

    /** Grows the buffer to hold {@code needed} bytes (never beyond {@code max}). Only called while start is 0. */
    private void ensure(int needed) {
        if (buf.length >= needed) {
            return;
        }
        int n = (int) Math.min(max, Math.max(needed, (long) buf.length * 2));
        buf = Arrays.copyOf(buf, n);
    }

    /** @return true when more bytes were written than kept. */
    public synchronized boolean isTruncated() {
        return written > size;
    }

    /** @return the kept bytes, in order. */
    public synchronized byte[] toByteArray() {
        if (start == 0) {
            return Arrays.copyOf(buf, size);
        }
        byte[] out = new byte[size];
        int first = size - start;
        System.arraycopy(buf, start, out, 0, first);
        System.arraycopy(buf, 0, out, first, start);
        return out;
    }

    /** @return the kept bytes decoded as UTF-8 (invalid sequences replaced). */
    public String toUtf8() {
        return new String(toByteArray(), StandardCharsets.UTF_8);
    }
}
