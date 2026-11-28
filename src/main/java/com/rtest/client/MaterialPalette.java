package com.rtest.client;

import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Deduplicated GPU material palette and compact 32-byte/triangle packer.
 *
 * <p>Each triangle on the GPU stores 8 32-bit words (2 {@code uvec4}s = 32 bytes):
 * <ul>
 *   <li>{@code uvec4[0]}: {@code uv0.x, uv0.y, uv1.x, uv1.y} (FP32 bits)</li>
 *   <li>{@code uvec4[1].xy}: {@code uv2.x, uv2.y} (FP32 bits)</li>
 *   <li>{@code uvec4[1].z}: {@code packUnorm4x8(tint.rgba)}</li>
 *   <li>{@code uvec4[1].w}: {@code paletteIndex} into {@code MaterialPalette}</li>
 * </ul>
 * Each palette entry stores 20 floats (5 {@code vec4}s = 80 bytes) containing the
 * normal, vegetation kind, cutout/texture flags, tangent, PBR map index, surface
 * parameters, and optical properties.
 */
final class MaterialPalette {
    static final int GPU_INTS_PER_TRIANGLE = 8;
    static final int PALETTE_FLOATS_PER_ENTRY = 20;
    private static final MaterialPalette GLOBAL = new MaterialPalette();

    private final Map<PaletteKey, Integer> indexByKey = new HashMap<>(1024);
    private float[] entries = new float[1024 * PALETTE_FLOATS_PER_ENTRY];
    private int count;

    static MaterialPalette global() {
        return GLOBAL;
    }

    static int packUnorm4x8(float r, float g, float b, float a) {
        return quantize8(r)
            | (quantize8(g) << 8)
            | (quantize8(b) << 16)
            | (quantize8(a) << 24);
    }

    private static int quantize8(float v) {
        if (!(v > 0.0F)) return 0;
        if (v >= 1.0F) return 255;
        return Math.round(v * 255.0F) & 0xFF;
    }

    int[] packSection(float[] materialData) {
        if (materialData.length == 0) return new int[0];
        if (materialData.length % RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE != 0) {
            throw new IllegalArgumentException("Invalid material data length: " + materialData.length);
        }
        int triangles = materialData.length / RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        int[] packed = new int[triangles * GPU_INTS_PER_TRIANGLE];
        packTriangles(materialData, 0, triangles, packed, 0);
        return packed;
    }

    void packTriangles(float[] src, int srcFloatOffset, int triangleCount, int[] dst, int dstIntOffset) {
        final int stride = RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        int lastHash = 0;
        int lastIdx = -1;
        boolean hasLast = false;
        int[] scratch = new int[18];
        int[] lastScratch = new int[18];
        for (int t = 0; t < triangleCount; t++) {
            int s = srcFloatOffset + t * stride;
            int d = dstIntOffset + t * GPU_INTS_PER_TRIANGLE;
            dst[d]     = Float.floatToRawIntBits(src[s + 8]);
            dst[d + 1] = Float.floatToRawIntBits(src[s + 9]);
            dst[d + 2] = Float.floatToRawIntBits(src[s + 10]);
            dst[d + 3] = Float.floatToRawIntBits(src[s + 11]);
            dst[d + 4] = Float.floatToRawIntBits(src[s + 12]);
            dst[d + 5] = Float.floatToRawIntBits(src[s + 13]);
            dst[d + 6] = packUnorm4x8(src[s], src[s + 1], src[s + 2], src[s + 3]);

            fillScratch(src, s, scratch);
            int hash = Arrays.hashCode(scratch);
            if (hasLast && hash == lastHash && Arrays.equals(scratch, lastScratch)) {
                dst[d + 7] = lastIdx;
                continue;
            }
            int idx = internScratch(scratch, hash, src, s);
            dst[d + 7] = idx;
            lastIdx = idx;
            lastHash = hash;
            System.arraycopy(scratch, 0, lastScratch, 0, 18);
            hasLast = true;
        }
    }

    private static void fillScratch(float[] src, int s, int[] scratch) {
        scratch[0] = Float.floatToRawIntBits(src[s + 4]);
        scratch[1] = Float.floatToRawIntBits(src[s + 5]);
        scratch[2] = Float.floatToRawIntBits(src[s + 6]);
        scratch[3] = Float.floatToRawIntBits(src[s + 7]);
        for (int i = 0; i < 14; i++) {
            scratch[4 + i] = Float.floatToRawIntBits(src[s + 14 + i]);
        }
    }

    private synchronized boolean matchesEntry(int idx, int[] scratch) {
        int base = idx * PALETTE_FLOATS_PER_ENTRY;
        for (int i = 0; i < 18; i++) {
            if (Float.floatToRawIntBits(entries[base + i]) != scratch[i]) return false;
        }
        return true;
    }

    private synchronized int internScratch(int[] scratch, int hash, float[] src, int s) {
        PaletteKey lookup = new PaletteKey(scratch, hash);
        Integer existing = indexByKey.get(lookup);
        if (existing != null) return existing;

        int idx = count++;
        int required = count * PALETTE_FLOATS_PER_ENTRY;
        if (required > entries.length) {
            entries = Arrays.copyOf(entries, Math.max(required, entries.length * 2));
        }
        int base = idx * PALETTE_FLOATS_PER_ENTRY;
        entries[base]     = src[s + 4];
        entries[base + 1] = src[s + 5];
        entries[base + 2] = src[s + 6];
        entries[base + 3] = src[s + 7];
        System.arraycopy(src, s + 14, entries, base + 4, 14);
        entries[base + 18] = 0.0F;
        entries[base + 19] = 0.0F;
        indexByKey.put(new PaletteKey(scratch.clone(), hash), idx);
        return idx;
    }

    synchronized int entryCount() {
        return count;
    }

    synchronized void copyRange(int startEntry, int endEntry, FloatBuffer dst) {
        if (startEntry < 0 || endEntry < startEntry || endEntry > count) {
            throw new IllegalArgumentException("Invalid palette range: " + startEntry + ".." + endEntry);
        }
        int startFloat = startEntry * PALETTE_FLOATS_PER_ENTRY;
        int floatCount = (endEntry - startEntry) * PALETTE_FLOATS_PER_ENTRY;
        dst.position(startFloat);
        dst.put(entries, startFloat, floatCount);
    }

    static long allocationBytes(long requiredBytes, long currentBytes) {
        if (requiredBytes <= currentBytes) return currentBytes;
        long doubled = currentBytes > 0 ? currentBytes * 2L : 64L * 1024L;
        return Math.max(requiredBytes, doubled);
    }

    private static final class PaletteKey {
        final int[] bits;
        final int hash;

        PaletteKey(int[] bits, int hash) {
            this.bits = bits;
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof PaletteKey other && other.hash == hash && Arrays.equals(bits, other.bits);
        }
    }
}
