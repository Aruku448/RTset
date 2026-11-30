package com.rtest.client;

import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Deduplicated static-terrain GPU material palette and compact 32-byte/16-byte packer.
 *
 * <p>Stores palette words as raw 32-bit integers ({@code uvec4} on GPU) so packed integer payloads
 * such as coarse RGBA8 tints never pass through floating-point bit casts that could canonicalize
 * {@code 0xFF80xxxx..0xFFFFFFFF} values as NaN.</p>
 */
final class MaterialPalette {
    static final int GPU_INTS_PER_TRIANGLE = 8;
    static final int COARSE_GPU_INTS_PER_TRIANGLE = 4;
    static final int PALETTE_FLOATS_PER_ENTRY = 20;
    private static final MaterialPalette GLOBAL = new MaterialPalette();

    private final Map<PaletteKey, Integer> indexByKey = new HashMap<>(1024);
    private int[] entries = new int[1024 * PALETTE_FLOATS_PER_ENTRY];
    private int count;
    private volatile NativeSceneBridge nativeBridge;

    static MaterialPalette global() {
        return GLOBAL;
    }

    /**
     * Attaches a native Rust palette store when no Java entries have been interned yet.
     * Pass {@code null} to detach. Returns {@code false} if Java entries already exist.
     */
    synchronized boolean attachNativeBridge(NativeSceneBridge bridge) {
        if (bridge == null) {
            this.nativeBridge = null;
            return true;
        }
        if (this.count != 0) {
            return false;
        }
        this.nativeBridge = bridge;
        return true;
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

    private static int quantize16(float v) {
        if (!(v > 0.0F)) return 0;
        if (v >= 1.0F) return 65535;
        return Math.round(v * 65535.0F) & 0xFFFF;
    }

    static int packUnorm2x16(float u, float v) {
        return quantize16(u) | (quantize16(v) << 16);
    }

    int[] packSection(float[] materialData) {
        if (materialData.length == 0) return new int[0];
        if (materialData.length % RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE != 0) {
            throw new IllegalArgumentException("Invalid material data length: " + materialData.length);
        }
        NativeSceneBridge bridge = this.nativeBridge;
        if (bridge != null && !bridge.isClosed()) {
            return bridge.packSectionMaterials(materialData, false);
        }
        int triangles = materialData.length / RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        int[] packed = new int[triangles * GPU_INTS_PER_TRIANGLE];
        packTriangles(materialData, 0, triangles, packed, 0);
        return packed;
    }

    /** Packs coarse LOD triangles into 16 B/tri when UVs fit [0, 1], or returns null to fall back to 32 B/tri. */
    int[] packCoarseSection(float[] materialData) {
        if (materialData.length == 0) return new int[0];
        final int stride = RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        if (materialData.length % stride != 0) {
            throw new IllegalArgumentException("Invalid material data length: " + materialData.length);
        }
        NativeSceneBridge bridge = this.nativeBridge;
        if (bridge != null && !bridge.isClosed()) {
            return bridge.packSectionMaterials(materialData, true);
        }
        int triangles = materialData.length / stride;
        for (int t = 0; t < triangles; t++) {
            int s = t * stride;
            for (int i = 8; i < 14; i++) {
                float uv = materialData[s + i];
                if (!Float.isFinite(uv) || uv < 0.0F || uv > 1.0F) {
                    return null;
                }
            }
            if (!Float.isFinite(materialData[s + 14]) || materialData[s + 14] > 1.5F) {
                return null;
            }
        }
        int[] packed = new int[triangles * COARSE_GPU_INTS_PER_TRIANGLE];
        int[] scratch = new int[19];
        int[] lastScratch = new int[19];
        int lastHash = 0;
        int lastIdx = -1;
        boolean hasLast = false;
        for (int t = 0; t < triangles; t++) {
            int s = t * stride;
            int d = t * COARSE_GPU_INTS_PER_TRIANGLE;
            packed[d] = packUnorm2x16(materialData[s + 8], materialData[s + 9]);
            packed[d + 1] = packUnorm2x16(materialData[s + 10], materialData[s + 11]);
            packed[d + 2] = packUnorm2x16(materialData[s + 12], materialData[s + 13]);
            fillScratch(materialData, s, scratch);
            int tintRgba = packUnorm4x8(materialData[s], materialData[s + 1], materialData[s + 2], materialData[s + 3]);
            scratch[18] = tintRgba;
            int hash = Arrays.hashCode(scratch);
            if (hasLast && hash == lastHash && Arrays.equals(scratch, lastScratch)) {
                packed[d + 3] = lastIdx;
                continue;
            }
            int idx = internScratch(scratch, hash, tintRgba);
            packed[d + 3] = idx;
            lastIdx = idx;
            lastHash = hash;
            System.arraycopy(scratch, 0, lastScratch, 0, 19);
            hasLast = true;
        }
        return packed;
    }

    void packTriangles(float[] src, int srcFloatOffset, int triangleCount, int[] dst, int dstIntOffset) {
        final int stride = RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        NativeSceneBridge bridge = this.nativeBridge;
        if (bridge != null && !bridge.isClosed()) {
            if (triangleCount <= 0) return;
            float[] slice = (srcFloatOffset == 0 && src.length == triangleCount * stride)
                ? src
                : Arrays.copyOfRange(src, srcFloatOffset, srcFloatOffset + triangleCount * stride);
            int[] packed = bridge.packSectionMaterials(slice, false);
            System.arraycopy(packed, 0, dst, dstIntOffset, packed.length);
            return;
        }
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
            int idx = internScratch(scratch, hash, 0);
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

    private synchronized int internScratch(int[] scratch, int hash, int extraWord18) {
        PaletteKey lookup = new PaletteKey(scratch, hash);
        Integer existing = indexByKey.get(lookup);
        if (existing != null) return existing;

        int idx = count++;
        int required = Math.multiplyExact(count, PALETTE_FLOATS_PER_ENTRY);
        if (required > entries.length) {
            entries = Arrays.copyOf(entries, Math.max(required, entries.length * 2));
        }
        int base = idx * PALETTE_FLOATS_PER_ENTRY;
        System.arraycopy(scratch, 0, entries, base, 18);
        entries[base + 18] = extraWord18;
        entries[base + 19] = 0;
        indexByKey.put(new PaletteKey(scratch.clone(), hash), idx);
        return idx;
    }

    synchronized int entryCount() {
        NativeSceneBridge bridge = this.nativeBridge;
        if (bridge != null && !bridge.isClosed()) {
            return bridge.paletteCount();
        }
        return count;
    }

    synchronized void copyRange(int startEntry, int endEntry, IntBuffer dst) {
        NativeSceneBridge bridge = this.nativeBridge;
        if (bridge != null && !bridge.isClosed()) {
            bridge.copyPaletteRange(startEntry, endEntry, dst);
            return;
        }
        if (startEntry < 0 || endEntry < startEntry || endEntry > count) {
            throw new IllegalArgumentException("Invalid palette range: " + startEntry + ".." + endEntry);
        }
        int startWord = startEntry * PALETTE_FLOATS_PER_ENTRY;
        int wordCount = (endEntry - startEntry) * PALETTE_FLOATS_PER_ENTRY;
        dst.position(startWord);
        dst.put(entries, startWord, wordCount);
    }

    static long allocationBytes(long requiredBytes, long currentBytes) {
        if (requiredBytes <= currentBytes) return currentBytes;
        long limit = Integer.MAX_VALUE - 15L;
        if (requiredBytes > limit) return requiredBytes;
        long doubled = currentBytes > 0 ? currentBytes * 2L : 64L * 1024L;
        return Math.min(limit, Math.max(requiredBytes, doubled));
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
