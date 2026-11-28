package com.rtest.client;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

/** Exact packed-record differences; maximal runs minimize writes without copying clean records. */
final class PackedBufferDelta {
    record Range(int offset, int length) { }

    private PackedBufferDelta() { }

    static List<Range> ranges(byte[] previous, byte[] current, int length, int stride, boolean force) {
        if (stride <= 0 || length < 0 || length > current.length || length % stride != 0
                || (previous != null && length > previous.length)) {
            throw new IllegalArgumentException("Invalid packed record layout");
        }
        if (length == 0) return List.of();
        if (force || previous == null) return List.of(new Range(0, length));
        List<Range> ranges = null;
        int cursor = 0;
        while (cursor < length) {
            int mismatch = Arrays.mismatch(previous, cursor, length, current, cursor, length);
            if (mismatch < 0) break;
            int start = cursor + mismatch / stride * stride;
            int end = start + stride;
            while (end < length && !Arrays.equals(previous, end, end + stride,
                    current, end, end + stride)) end += stride;
            if (ranges == null) ranges = new ArrayList<>();
            ranges.add(new Range(start, end - start));
            cursor = end;
        }
        return ranges == null ? List.of() : ranges;
    }

    /** Register visibility coverage before each write; caller commits its snapshot after flushing. */
    static void write(ByteBuffer destination, int base, byte[] current, List<Range> ranges,
                      BiConsumer<Long, Long> dirtyRange) {
        for (Range range : ranges) {
            if (base < 0 || range.offset < 0 || range.length <= 0
                    || range.offset > current.length - range.length
                    || base > destination.limit() - range.offset
                    || range.length > destination.limit() - base - range.offset) {
                throw new IllegalArgumentException("Packed write exceeds buffer");
            }
        }
        for (Range range : ranges) {
            int offset = base + range.offset;
            dirtyRange.accept((long)offset, (long)range.length);
            destination.put(offset, current, range.offset, range.length);
        }
    }
}
