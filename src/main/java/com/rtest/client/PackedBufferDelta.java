package com.rtest.client;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

/** Exact packed-record differences; maximal runs minimize writes without copying clean records. */
final class PackedBufferDelta {
    record Range(int offset, int length) { }

    static final int NATIVE_DIFF_WORDS_THRESHOLD = 1024;
    private static volatile NativeSceneBridge nativeBridge;

    private PackedBufferDelta() { }

    static void setNativeBridge(NativeSceneBridge bridge) {
        nativeBridge = bridge;
    }

    /** Word-slice delta scanner with configurable gap merging (word indices: offset = start, length = end - start). */
    static List<Range> diffWords(int[] previous, int[] current, int length, int maxGapWords) {
        if (length < 0 || length > current.length || (previous != null && length > previous.length) || maxGapWords < 0) {
            throw new IllegalArgumentException("Invalid word delta layout");
        }
        if (length == 0) return List.of();
        if (previous == null) return List.of(new Range(0, length));
        NativeSceneBridge bridge = nativeBridge;
        if (bridge != null && !bridge.isClosed() && length >= NATIVE_DIFF_WORDS_THRESHOLD) {
            return diffWordsNative(bridge, previous, current, length, maxGapWords);
        }
        List<Range> ranges = null;
        int i = 0;
        while (i < length) {
            int mismatch = Arrays.mismatch(previous, i, length, current, i, length);
            if (mismatch < 0) break;
            int start = i + mismatch;
            int end = start + 1;
            i = end;
            while (true) {
                while (i < length && previous[i] != current[i]) {
                    i++;
                    end = i;
                }
                if (i >= length || maxGapWords == 0) break;
                int limit = Math.min(length, i + maxGapWords);
                int j = i;
                while (j < limit && previous[j] == current[j]) j++;
                if (j < length && previous[j] != current[j]) {
                    i = j + 1;
                    end = i;
                } else {
                    i = j;
                    break;
                }
            }
            if (ranges == null) ranges = new ArrayList<>();
            ranges.add(new Range(start, end - start));
        }
        return ranges == null ? List.of() : ranges;
    }

    static List<Range> diffWordsNative(
        NativeSceneBridge bridge,
        int[] previous,
        int[] current,
        int length,
        int maxGapWords
    ) {
        int[] flat = bridge.diffWords(previous, current, length, maxGapWords);
        if (flat.length == 0) return List.of();
        List<Range> ranges = new ArrayList<>(flat.length / 2);
        for (int i = 0; i < flat.length; i += 2) {
            ranges.add(new Range(flat[i], flat[i + 1] - flat[i]));
        }
        return ranges;
    }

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
