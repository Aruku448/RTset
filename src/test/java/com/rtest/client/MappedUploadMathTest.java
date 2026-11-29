package com.rtest.client;

import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.rtest.client.RayTracingScene.SceneGeometry;
import com.rtest.client.RayTracingScene.SceneGeometry.SectionGeometry;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** Actual sparse material writer and Mapped range accounting, with Java memory and no native allocation. */
public final class MappedUploadMathTest {
    private static void verifyLightPageUpload() throws Exception {
        var mapped = view(16384);
        int[] previous = new int[2048];
        java.util.Arrays.fill(previous, 123);
        mapped.buffer().asIntBuffer().put(previous);
        int[] next = java.util.Arrays.copyOf(previous, 2200);
        next[1100] = 456;
        RayTracingMaterialBuffer.writeChangedLightWords(mapped, previous, next);
        for (int i = 0; i < next.length; i++)
            if (mapped.buffer().asIntBuffer().get(i) != next[i]) throw new AssertionError("Sparse light upload mismatch");
        if (covered(mapped, 0) || !covered(mapped, 1100 * 4) || !covered(mapped, 2199 * 4))
            throw new AssertionError("Unchanged light page flushed or changed page missed");
        var restored = view(16384);
        restored.buffer().asIntBuffer().put(next);
        RayTracingMaterialBuffer.writeChangedLightWords(restored, next, previous);
        for (int i = 0; i < previous.length; i++)
            if (restored.buffer().asIntBuffer().get(i) != previous[i]) throw new AssertionError("Light rollback mismatch");
        var noOp = view(16384);
        RayTracingMaterialBuffer.writeChangedLightWords(noOp, previous, previous);
        if (covered(noOp, 0) || whole(noOp)) throw new AssertionError("No-op light upload flushed bytes");
    }

    public static void main(String[] args) throws Exception {
        verifyLightPageUpload();
        verifyPbrAppendUpload();
        verifyCoarseCompactMaterialAndZeroCopyMerge();
        Constructor<SectionGeometry> section = SectionGeometry.class.getDeclaredConstructor(
            int.class, int.class, int.class, float[].class, float[].class);
        section.setAccessible(true);
        float[] triangle = {0, 1, 0, 1, 1, 0, 1, 1, 1};
        float[] material = new float[28];
        material[3] = material[5] = material[27] = 1;
        SectionGeometry a = section.newInstance(0, 0, 0, triangle, material);
        SectionGeometry b = section.newInstance(16, 0, 0, triangle, material);
        SceneGeometry old = scene(List.of(a)), next = scene(List.of(a, b));
        int placeholders = RayTracingDynamicInstances.DYNAMIC_PLACEHOLDER_TRIANGLES
            + RayTracingDynamicInstances.DYNAMIC_ITEM_MATERIAL_TRIANGLES;
        int bytes = (2 + placeholders) * MaterialPalette.GPU_INTS_PER_TRIANGLE * Integer.BYTES;
        NativeBuffer.Mapped mapped = view(bytes);
        RayTracingMaterialBuffer.writeChangedSectionMaterials(mapped, old, next, false);
        long placeholderStart = 2L * MaterialPalette.GPU_INTS_PER_TRIANGLE * Integer.BYTES;
        long placeholderTriangles = (RayTracingDynamicInstances.DYNAMIC_PLAYER_PLACEHOLDER_MATERIAL.length
            + RayTracingDynamicInstances.DYNAMIC_ITEM_PLACEHOLDER_MATERIAL.length)
            / RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
        long placeholderBytes = placeholderTriangles * MaterialPalette.GPU_INTS_PER_TRIANGLE * Integer.BYTES;
        for (long offset = placeholderStart; offset < placeholderStart + placeholderBytes; offset++) {
            if (!covered(mapped, offset)) throw new AssertionError("placeholder write missing from visibility flush at byte " + offset);
        }
        NativeBuffer.Mapped rollback = view(bytes);
        RayTracingMaterialBuffer.writeChangedSectionMaterials(rollback, old, next, true);
        long rollbackStart = (long)MaterialPalette.GPU_INTS_PER_TRIANGLE * Integer.BYTES;
        for (long offset = rollbackStart; offset < rollbackStart + placeholderBytes; offset++) {
            if (!covered(rollback, offset)) throw new AssertionError("rollback placeholder flush missing at " + offset);
        }
        NativeBuffer.Mapped unchanged = view(bytes);
        RayTracingMaterialBuffer.writeChangedSectionMaterials(unchanged, old, old, false);
        if (whole(unchanged)) throw new AssertionError("no-op sparse upload must not flush the entire allocation");
        for (long[] invalid : new long[][] {{-1, 1}, {0, 0}, {bytes, 1}, {Long.MAX_VALUE, 2}}) {
            try { mapped.flushOnlyRange(invalid[0], invalid[1]); throw new AssertionError("invalid range accepted"); }
            catch (IllegalArgumentException expected) { }
        }
        java.util.Random random = new java.util.Random(321);
        for (int iteration = 0; iteration < 300; iteration++) {
            java.util.ArrayList<long[]> ranges = new java.util.ArrayList<>();
            boolean[] expected = new boolean[4096];
            for (int i = 0; i < 100; i++) {
                int start = random.nextInt(4000), length = 1 + random.nextInt(96);
                ranges.add(new long[] {start, length});
                java.util.Arrays.fill(expected, start, start + length, true);
            }
            NativeBuffer.coalesceFlushRanges(ranges);
            boolean[] actual = new boolean[4096];
            long previousEnd = -1;
            for (long[] range : ranges) {
                if (range[0] <= previousEnd) throw new AssertionError("unmerged or unordered flush interval");
                previousEnd = range[0] + range[1];
                java.util.Arrays.fill(actual, (int)range[0], (int)previousEnd, true);
            }
            if (!java.util.Arrays.equals(expected, actual)) throw new AssertionError("flush union changes coverage");
        }
        java.util.ArrayList<long[]> adjacent = new java.util.ArrayList<>();
        for (int i = 0; i < 256; i++) adjacent.add(new long[] {i * 112L, 112});
        NativeBuffer.coalesceFlushRanges(adjacent);
        if (adjacent.size() != 1 || adjacent.getFirst()[1] != 256L * 112) throw new AssertionError("adjacent upload batching");
        System.out.println("Mapped material write/flush coverage passed (no Vulkan allocation or GPU flush performed)");
        if (java.util.Arrays.asList(args).contains("--gpu")) MappedUploadGpuTest.run();
    }

    private static void verifyCoarseCompactMaterialAndZeroCopyMerge() throws Exception {
        float[] coarseMat = new float[28];
        coarseMat[0] = 1.0F; coarseMat[1] = 1.0F; coarseMat[2] = 1.0F; coarseMat[3] = 1.0F;
        coarseMat[5] = 1.0F;
        coarseMat[8] = 0.1F; coarseMat[9] = 0.2F;
        coarseMat[10] = 0.3F; coarseMat[11] = 0.4F;
        coarseMat[12] = 0.5F; coarseMat[13] = 0.6F;
        coarseMat[15] = 1.0F;
        coarseMat[22] = 1.25F;
        coarseMat[27] = 1.0F;
        int[] packedCoarse = MaterialPalette.global().packCoarseSection(coarseMat);
        if (packedCoarse == null || packedCoarse.length != MaterialPalette.COARSE_GPU_INTS_PER_TRIANGLE) {
            throw new AssertionError("Expected 4 ints/tri for coarse material");
        }
        int palIdx = packedCoarse[3];
        var entriesBuf = java.nio.IntBuffer.allocate((palIdx + 1) * MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
        MaterialPalette.global().copyRange(0, palIdx + 1, entriesBuf);
        int unpackedTint = entriesBuf.get(palIdx * MaterialPalette.PALETTE_FLOATS_PER_ENTRY + 18);
        if (unpackedTint != 0xFFFFFFFF) {
            throw new AssertionError("Coarse palette entry did not preserve 0xFFFFFFFF tint in pal4.z");
        }
        Constructor<SectionGeometry> sectionCtor = SectionGeometry.class.getDeclaredConstructor(
            int.class, int.class, int.class, float[].class, float[].class);
        sectionCtor.setAccessible(true);
        float[] triA = {0, 0, 0, 1, 0, 0, 0, 0, 1};
        float[] matA = coarseMat.clone();
        SectionGeometry s0 = sectionCtor.newInstance(0, 0, 0, triA, matA);
        SectionGeometry s1 = sectionCtor.newInstance(16, 0, 0, triA, matA);
        List<SectionGeometry> merged = SectionGeometry.mergeRegions(List.of(s0, s1), 64, 0);
        if (merged.size() != 1 || merged.getFirst().materialData.length != 0
            || merged.getFirst().triangleCount() != 2
            || merged.getFirst().cachedEmitters.count != 2) {
            throw new AssertionError("Merged region must drop float[totalM] and merge child emitters");
        }
    }

    private static void verifyPbrAppendUpload() throws Exception {
        var mapped = view(1024 * 1024);
        var words = mapped.buffer().asIntBuffer();
        for (int i = 0; i < words.capacity(); i++) words.put(i, 0x12345678);
        int[] metadata = {901, 902, 903, 904, 905, 906, 907, 908, 909, 910};
        int[] normal = new int[1024], specular = new int[256];
        java.util.Arrays.fill(normal, 0x23456789);
        java.util.Arrays.fill(specular, 0x3456789a);
        var update = new RayTracingPbrMaterials.GpuUpdate(2, 11, metadata,
            81920, normal, 82944, specular);
        var metadataOnly = new RayTracingPbrMaterials.GpuUpdate(3, 21, metadata,
            0, null, 0, null);
        RayTracingMaterialBuffer.writePbrUpdates(mapped, List.of(update, metadataOnly), 3);
        if (whole(mapped) || words.get(0) != 3) throw new AssertionError("PBR sparse header publication");
        for (int word = 0; word < words.capacity(); word++) {
            int expected = 0x12345678;
            boolean dirty = false;
            if (word == 0) { expected = 3; dirty = true; }
            if (word >= 11 && word < 21) { expected = metadata[word - 11]; dirty = true; }
            if (word >= 21 && word < 31) { expected = metadata[word - 21]; dirty = true; }
            if (word >= 81920 && word < 82944) { expected = normal[word - 81920]; dirty = true; }
            if (word >= 82944 && word < 83200) { expected = specular[word - 82944]; dirty = true; }
            if (words.get(word) != expected || covered(mapped, word * 4L) != dirty)
                throw new AssertionError("PBR append changed/flushed a clean span or missed payload at " + word);
        }
        NativeBuffer.Mapped empty = view(1024);
        RayTracingMaterialBuffer.writePbrUpdates(empty, List.of(), 0);
        if (whole(empty) || !covered(empty, 0) || covered(empty, 4))
            throw new AssertionError("Empty PBR payload must only publish its header");
    }

    private static SceneGeometry scene(List<SectionGeometry> sections) throws Exception {
        var constructor = SceneGeometry.class.getDeclaredConstructor(List.class, float[].class, float[].class,
            int[].class, int.class, int.class, double.class, double.class, double.class);
        constructor.setAccessible(true);
        int triangles = sections.stream().mapToInt(SectionGeometry::triangleCount).sum();
        return constructor.newInstance(sections, new float[0], new float[0], new int[0], triangles, 2, 0, 0, 0);
    }

    static NativeBuffer.Mapped view(int bytes) throws Exception {
        Constructor<NativeBuffer> owner = NativeBuffer.class.getDeclaredConstructor(
            VulkanDevice.class, long.class, long.class, long.class);
        owner.setAccessible(true);
        NativeBuffer buffer = owner.newInstance(null, 0, 0, (long)bytes);
        var constructor = NativeBuffer.Mapped.class.getDeclaredConstructor(NativeBuffer.class, ByteBuffer.class);
        constructor.setAccessible(true);
        // Deliberately not closed: this is Java-owned test memory, not an actual VMA mapping.
        return constructor.newInstance(buffer, ByteBuffer.allocate(bytes).order(ByteOrder.nativeOrder()));
    }

    private static boolean whole(NativeBuffer.Mapped mapped) throws Exception {
        var field = NativeBuffer.Mapped.class.getDeclaredField("flushWhole");
        field.setAccessible(true);
        return field.getBoolean(mapped);
    }

    @SuppressWarnings("unchecked")
    static boolean covered(NativeBuffer.Mapped mapped, long offset) throws Exception {
        if (whole(mapped)) return true;
        var field = NativeBuffer.Mapped.class.getDeclaredField("flushRanges");
        field.setAccessible(true);
        for (long[] range : (List<long[]>)field.get(mapped)) {
            if (offset >= range[0] && offset - range[0] < range[1]) return true;
        }
        return false;
    }
}
