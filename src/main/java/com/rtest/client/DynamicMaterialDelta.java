package com.rtest.client;

import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.function.BiConsumer;

/** Writes maximal consecutive runs of changed triangle rows as compact 32-byte GPU records. */
final class DynamicMaterialDelta {
    static long write(IntBuffer target, int baseTriangle, float[] previous, float[] current,
                      boolean force, BiConsumer<Long, Long> dirtyRange) {
        return write(target, baseTriangle, previous, current, force, dirtyRange, null);
    }

    record Upload(long bytes, float[] snapshot) { }

    /** Retain an owned snapshot, updating only the rows already copied to the mapped target. */
    static Upload writeAndRemember(IntBuffer target, int baseTriangle, float[] previous,
                                   float[] current, boolean force, BiConsumer<Long, Long> dirtyRange) {
        float[] snapshot = previous != null && previous.length == current.length
            ? previous : new float[current.length];
        long bytes = write(target, baseTriangle, previous, current, force, dirtyRange, snapshot);
        return new Upload(bytes, snapshot);
    }

    private static long write(IntBuffer target, int baseTriangle, float[] previous, float[] current,
                              boolean force, BiConsumer<Long, Long> dirtyRange, float[] snapshot) {
        int stride = RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        int gpuStride = MaterialPalette.GPU_INTS_PER_TRIANGLE;
        if (baseTriangle < 0 || current.length % stride != 0)
            throw new IllegalArgumentException("Invalid material triangle layout");
        int base = Math.multiplyExact(baseTriangle, gpuStride);
        int gpuTotal = Math.multiplyExact(current.length / stride, gpuStride);
        if (base > target.limit() || gpuTotal > target.limit() - base)
            throw new IllegalArgumentException("Material write exceeds buffer");
        boolean full = force || previous == null || previous.length != current.length;
        long written = 0;
        int cursor = 0;
        while (cursor < current.length) {
            int start = cursor;
            int end = current.length;
            if (!full) {
                // Skip a whole unchanged prefix with the JDK array comparison intrinsic.
                int mismatch = Arrays.mismatch(previous, cursor, current.length,
                    current, cursor, current.length);
                if (mismatch < 0) break;
                start = cursor + (mismatch / stride) * stride;
                end = start + stride;
                while (end < current.length && !Arrays.equals(previous, end, end + stride,
                    current, end, end + stride)) end += stride;
            }
            int count = end - start;
            int triStart = start / stride;
            int triCount = count / stride;
            int gpuCount = Math.multiplyExact(triCount, gpuStride);
            int[] packed = new int[gpuCount];
            MaterialPalette.global().packTriangles(current, start, triCount, packed, 0);
            long byteOffset = (long)(base + triStart * gpuStride) * Integer.BYTES;
            long byteCount = (long)gpuCount * Integer.BYTES;
            // Register coverage before writing so exceptional exits still flush it.
            dirtyRange.accept(byteOffset, byteCount);
            target.position(base + triStart * gpuStride);
            target.put(packed);
            if (snapshot != null) System.arraycopy(current, start, snapshot, start, count);
            written += byteCount;
            cursor = end;
        }
        return written;
    }
}
