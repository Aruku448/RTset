package com.rtest.client;

import java.util.Arrays;

/** End-to-end Java 25 FFM <-> Rust rtest_scene Binary Greedy Meshing verification. */
public final class NativeSceneBridgeTest {
    public static void main(String[] args) {
        try (NativeSceneBridge bridge = NativeSceneBridge.tryCreate()) {
            if (bridge == null) {
                throw new AssertionError("Expected librtest_scene to load from native/scene/target/release");
            }
            short[] voxels = new short[4096];
            Arrays.fill(voxels, (short)1);
            int[] rgba = new int[] { 0, 0xFF708090 };
            int[] flags = new int[] { 0, 1 };

            NativeSceneBridge.VoxelMesh mesh = bridge.buildVoxelLod(voxels, rgba, flags, 0);
            if (mesh.vertices().length != 12 * 9) {
                throw new AssertionError("Expected 12 triangles (108 vertex floats) for solid 16^3 cube, got "
                    + mesh.vertices().length);
            }
            if (mesh.materials().length != 12 * 28) {
                throw new AssertionError("Expected 12 * 28 material floats, got " + mesh.materials().length);
            }
            var batch = bridge.buildVoxelBatch(java.util.List.of(
                new NativeSceneBridge.BatchInput(voxels, rgba, flags, 0),
                new NativeSceneBridge.BatchInput(voxels, rgba, flags, 2)
            ));
            if (batch.size() != 2 || batch.get(0).vertices().length != 108 || batch.get(1).vertices().length != 108) {
                throw new AssertionError("Expected 2 batch meshes of 12 triangles each");
            }
            verifyRustMcaImport(bridge);
            verifyRegionStoreFfi(bridge);
            verifyBatchVoxelLodBuilder(bridge);
            verifyLodCacheFfiAndJavaInterop(bridge);
            verifyMaterialPaletteParity();
            verifyLightTreeParity(bridge);
            verifyDeltaWordsParity(bridge);
            System.out.println("NativeSceneBridge Java FFM <-> Rust rtest_scene passed (single + batch + mca + region + lod_cache + material + light_tree + delta)");
        }
    }

    private static void verifyRegionStoreFfi(NativeSceneBridge bridge) {
        bridge.clearRegions();
        float[] v1 = new float[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 };
        float[] m1 = new float[28];
        Arrays.fill(m1, 1.0F);
        float[] v2 = new float[] { 10, 11, 12, 13, 14, 15, 16, 17, 18 };
        float[] m2 = new float[28];
        Arrays.fill(m2, 2.0F);

        NativeSceneBridge.RegionKey k1 = bridge.upsertRegionSection(-1, 0, -1, v1, m1);
        NativeSceneBridge.RegionKey k2 = bridge.upsertRegionSection(-4, 3, -4, v2, m2);
        if (!k1.equals(new NativeSceneBridge.RegionKey(-1, 0, -1)) || !k1.equals(k2)) {
            throw new AssertionError("Expected both sections in region (-1, 0, -1), got " + k1 + " and " + k2);
        }
        NativeSceneBridge.VoxelMesh merged = bridge.mergeRegion(-1, 0, -1);
        if (merged == null || merged.vertices().length != 18 || merged.materials().length != 56) {
            throw new AssertionError("Expected 18 vertex floats and 56 material floats after merge");
        }
        bridge.removeRegionSection(-1, 0, -1);
        NativeSceneBridge.VoxelMesh afterOneRemove = bridge.mergeRegion(-1, 0, -1);
        if (afterOneRemove == null || afterOneRemove.vertices().length != 9
                || afterOneRemove.vertices()[0] != 10.0F || afterOneRemove.materials()[0] != 2.0F) {
            throw new AssertionError("Expected remaining section (-4, 3, -4) after removing (-1, 0, -1)");
        }
        bridge.removeRegionSection(-4, 3, -4);
        if (bridge.mergeRegion(-1, 0, -1) != null) {
            throw new AssertionError("Expected null mesh after removing all sections from region");
        }
        if (bridge.mergeRegion(99, 99, 99) != null) {
            throw new AssertionError("Expected null mesh for missing region");
        }
    }

    private static void verifyBatchVoxelLodBuilder(NativeSceneBridge bridge) {
        short[] voxels = new short[4096];
        Arrays.fill(voxels, (short)1);
        int[] rgba = new int[] { 0, 0xFF607080 };
        int[] flags = new int[] { 0, 1 };

        var s0 = new NativeVoxelLodBuilder.SectionVoxelSnapshot(0, 0, 0, voxels, rgba, flags);
        var s1 = new NativeVoxelLodBuilder.SectionVoxelSnapshot(1, 0, 1, voxels, rgba, flags);
        var snapshot = new NativeVoxelLodBuilder.NodeVoxelSnapshot(java.util.List.of(s0, s1));
        var key = new RayTracingTerrainLod.NodeKey(1, 2, 0, -1);
        RayTracingTerrainLod.Node node = NativeVoxelLodBuilder.buildNode(bridge, key, snapshot);
        if (node == null || !node.ready()) {
            throw new AssertionError("Expected ready LOD node from NativeVoxelLodBuilder.buildNode");
        }
        if (node.mesh().triangleCount() != 24) {
            throw new AssertionError("Expected 24 triangles across 2 solid sections, got " + node.mesh().triangleCount());
        }
        RayTracingTerrainLod.Bounds bounds = RayTracingTerrainLod.boundsFor(key);
        float[] verts = node.mesh().vertices();
        float minX = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < verts.length; i += 3) {
            minX = Math.min(minX, verts[i]);
            maxX = Math.max(maxX, verts[i]);
        }
        if (Math.abs(minX - bounds.minX()) > 1e-3F || Math.abs(maxX - (bounds.minX() + 32.0F)) > 1e-3F) {
            throw new AssertionError("Unexpected node X bounds: [" + minX + ", " + maxX + "] vs minX=" + bounds.minX());
        }
    }

    private static void verifyLodCacheFfiAndJavaInterop(NativeSceneBridge bridge) {
        try {
            float[] v1 = new float[] { 1.5F, -2.25F, 3.75F, 4.0F, 5.0F, 6.0F, 7.0F, 8.0F, 9.0F };
            float[] m1 = new float[28];
            for (int i = 0; i < m1.length; i++) {
                m1[i] = i * 0.25F;
            }
            float[] v2 = new float[] { -10.0F, 20.0F, -30.0F, 0.5F, 1.5F, 2.5F, 3.5F, 4.5F, 5.5F };
            float[] m2 = new float[28];
            Arrays.fill(m2, 0.75F);
            var nodes = java.util.List.of(
                new NativeSceneBridge.McaNodeMesh(1, -2, 3, -4, v1, m1),
                new NativeSceneBridge.McaNodeMesh(2, 5, -1, 6, v2, m2)
            );
            long mtime = 1_735_000_123_456L;
            java.nio.file.Path tmp = java.nio.file.Files.createTempFile("rtest-lod-cache-test-", ".lod");
            try {
                // 1. Rust write -> Rust read & Java read
                if (!bridge.writeLodCache(tmp, mtime, nodes)) {
                    throw new AssertionError("Rust writeLodCache failed");
                }
                var rustRead = bridge.readLodCache(tmp, mtime);
                assertMcaNodeListsEqual(nodes, rustRead, "Rust write -> Rust read");

                var javaRead = SaveRegionLodLoader.tryReadRegionCache(null, tmp, mtime);
                assertMcaNodeListsEqual(nodes, javaRead, "Rust write -> Java read");

                // 2. Java write -> Rust read
                SaveRegionLodLoader.writeRegionCache(null, tmp, mtime + 7, nodes);
                var rustReadFromJava = SaveRegionLodLoader.tryReadRegionCache(bridge, tmp, mtime + 7);
                assertMcaNodeListsEqual(nodes, rustReadFromJava, "Java write -> Rust read");

                // 3. Mtime mismatch -> null
                if (bridge.readLodCache(tmp, mtime + 999) != null) {
                    throw new AssertionError("Expected null on mtime mismatch");
                }

                // 4. Empty list roundtrip
                if (!bridge.writeLodCache(tmp, mtime, java.util.List.of())) {
                    throw new AssertionError("Rust writeLodCache empty list failed");
                }
                var emptyHit = bridge.readLodCache(tmp, mtime);
                if (emptyHit == null || !emptyHit.isEmpty()) {
                    throw new AssertionError("Expected empty list hit on 0-node cache");
                }

                // 5. Corrupt file -> null
                java.nio.file.Files.writeString(tmp, "corrupt-lod-cache-data");
                if (bridge.readLodCache(tmp, mtime) != null) {
                    throw new AssertionError("Expected null on corrupt cache file");
                }
            } finally {
                java.nio.file.Files.deleteIfExists(tmp);
                java.nio.file.Files.deleteIfExists(tmp.resolveSibling(tmp.getFileName() + ".tmp"));
            }

            // 6. Missing file -> null
            if (bridge.readLodCache(tmp, mtime) != null) {
                throw new AssertionError("Expected null on missing cache file");
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void assertMcaNodeListsEqual(
        java.util.List<NativeSceneBridge.McaNodeMesh> expected,
        java.util.List<NativeSceneBridge.McaNodeMesh> actual,
        String label
    ) {
        if (actual == null || actual.size() != expected.size()) {
            throw new AssertionError(label + ": expected " + expected.size() + " nodes, got "
                + (actual == null ? "null" : actual.size()));
        }
        for (int i = 0; i < expected.size(); i++) {
            var e = expected.get(i);
            var a = actual.get(i);
            if (e.level() != a.level() || e.nx() != a.nx() || e.ny() != a.ny() || e.nz() != a.nz()
                    || !Arrays.equals(e.vertices(), a.vertices())
                    || !Arrays.equals(e.materials(), a.materials())) {
                throw new AssertionError(label + ": node mismatch at index " + i);
            }
        }
    }

    private static void verifyRustMcaImport(NativeSceneBridge bridge) {
        try {
            byte[] nameBytes = "minecraft:stone".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.ByteBuffer tbl = java.nio.ByteBuffer.allocate(4 + 2 + nameBytes.length + 8)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            tbl.putInt(1);
            tbl.putShort((short)nameBytes.length);
            tbl.put(nameBytes);
            tbl.putInt(0xFF808080);
            tbl.putInt(1);
            bridge.setBlockTable(tbl.array());

            java.io.ByteArrayOutputStream nbtOut = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream dos = new java.io.DataOutputStream(nbtOut);
            dos.writeByte(10); dos.writeUTF("");
            dos.writeByte(9); dos.writeUTF("sections");
            dos.writeByte(10); dos.writeInt(1);
            dos.writeByte(1); dos.writeUTF("Y"); dos.writeByte(0);
            dos.writeByte(10); dos.writeUTF("block_states");
            dos.writeByte(9); dos.writeUTF("palette");
            dos.writeByte(10); dos.writeInt(1);
            dos.writeByte(8); dos.writeUTF("Name"); dos.writeUTF("minecraft:stone");
            dos.writeByte(0);
            dos.writeByte(0);
            dos.writeByte(0);
            dos.writeByte(0);
            dos.flush();

            java.io.ByteArrayOutputStream compOut = new java.io.ByteArrayOutputStream();
            try (java.util.zip.DeflaterOutputStream def = new java.util.zip.DeflaterOutputStream(compOut)) {
                def.write(nbtOut.toByteArray());
            }
            byte[] comp = compOut.toByteArray();
            byte[] mca = new byte[8192 + 4096];
            java.nio.ByteBuffer hdr = java.nio.ByteBuffer.wrap(mca);
            hdr.putInt(0, (2 << 8) | 1);
            hdr.putInt(8192, comp.length + 1);
            mca[8196] = 2;
            System.arraycopy(comp, 0, mca, 8197, comp.length);

            java.nio.file.Path tmp = java.nio.file.Files.createTempFile("rtest-mca-test-", ".mca");
            try {
                java.nio.file.Files.write(tmp, mca);
                var nodes = bridge.importMcaRegion(tmp, 0, 0, 0, 0, 32, 2);
                if (nodes.size() != 1 || nodes.get(0).vertices().length != 108) {
                    throw new AssertionError("Expected 1 MCA node with 108 vertex floats, got " + nodes.size());
                }
            } finally {
                java.nio.file.Files.deleteIfExists(tmp);
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void verifyMaterialPaletteParity() {
        try (NativeSceneBridge palBridge = NativeSceneBridge.tryCreate()) {
            MaterialPalette javaPal = new MaterialPalette();
            MaterialPalette rustPal = new MaterialPalette();
            if (!rustPal.attachNativeBridge(palBridge)) {
                throw new AssertionError("Expected attachNativeBridge to succeed on fresh MaterialPalette");
            }

            // Build 6 triangles: repeated keys, distinct tints, edge-case floats, emission differences
            float[] fineSection = new float[6 * 28];
            java.util.Random rng = new java.util.Random(20261130L);
            for (int t = 0; t < 6; t++) {
                int s = t * 28;
                if (t == 0 || t == 1) {
                    // Same 18-word material key, different tint & UV
                    fineSection[s] = t == 0 ? 1.0F : 0.25F;
                    fineSection[s + 1] = t == 0 ? 0.5F : 0.75F;
                    fineSection[s + 2] = t == 0 ? 0.0F : 1.0F;
                    fineSection[s + 3] = 1.0F;
                    fineSection[s + 5] = 1.0F;
                    for (int i = 8; i < 14; i++) fineSection[s + i] = (i - 8) * 0.15F + t * 0.05F;
                    fineSection[s + 14] = 1.0F;
                    fineSection[s + 15] = 1.0F;
                } else if (t == 2) {
                    // Edge-case tint floats (NaN, -inf, +inf, 1.5)
                    fineSection[s] = Float.NaN;
                    fineSection[s + 1] = Float.NEGATIVE_INFINITY;
                    fineSection[s + 2] = Float.POSITIVE_INFINITY;
                    fineSection[s + 3] = 1.5F;
                    fineSection[s + 4] = 0.0F;
                    fineSection[s + 5] = 0.0F;
                    fineSection[s + 6] = 1.0F;
                    for (int i = 8; i < 14; i++) fineSection[s + i] = 0.5F;
                    fineSection[s + 22] = 4.0F;
                } else {
                    for (int i = 0; i < 28; i++) fineSection[s + i] = rng.nextFloat();
                    if (t == 4) {
                        // Exact duplicate of triangle 3 to exercise last-key cache
                        System.arraycopy(fineSection, 3 * 28, fineSection, s, 28);
                    }
                }
            }

            int[] jFine = javaPal.packSection(fineSection);
            int[] rFine = rustPal.packSection(fineSection);
            if (!Arrays.equals(jFine, rFine)) {
                throw new AssertionError("Fine material packing mismatch between Java and Rust");
            }

            // Coarse section with valid [0, 1] UVs and flag14 <= 1.5 (including same 18 words as fine tri 0!)
            float[] coarseSection = new float[3 * 28];
            System.arraycopy(fineSection, 0, coarseSection, 0, 28);
            System.arraycopy(fineSection, 0, coarseSection, 28, 28);
            System.arraycopy(fineSection, 28, coarseSection, 56, 28);
            int[] jCoarse = javaPal.packCoarseSection(coarseSection);
            int[] rCoarse = rustPal.packCoarseSection(coarseSection);
            if (jCoarse == null || !Arrays.equals(jCoarse, rCoarse)) {
                throw new AssertionError("Coarse material packing mismatch between Java and Rust");
            }

            // Coarse fallback on out-of-range UV and flag14 > 1.5
            float[] badUv = Arrays.copyOf(coarseSection, 28);
            badUv[10] = 1.05F;
            if (javaPal.packCoarseSection(badUv) != null || rustPal.packCoarseSection(badUv) != null) {
                throw new AssertionError("Expected coarse fallback null on UV > 1.0");
            }
            float[] badFlag = Arrays.copyOf(coarseSection, 28);
            badFlag[14] = 2.0F;
            if (javaPal.packCoarseSection(badFlag) != null || rustPal.packCoarseSection(badFlag) != null) {
                throw new AssertionError("Expected coarse fallback null on flag14 > 1.5");
            }

            // Verify entryCount and copyRange (full and partial)
            int count = javaPal.entryCount();
            if (count != rustPal.entryCount()) {
                throw new AssertionError("Palette entry count mismatch: java=" + count + " rust=" + rustPal.entryCount());
            }
            java.nio.IntBuffer jBuf = java.nio.IntBuffer.allocate(count * MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
            java.nio.IntBuffer rBuf = java.nio.IntBuffer.allocate(count * MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
            javaPal.copyRange(0, count, jBuf);
            rustPal.copyRange(0, count, rBuf);
            if (!Arrays.equals(jBuf.array(), rBuf.array())) {
                throw new AssertionError("Palette copyRange(0..count) mismatch between Java and Rust");
            }
            java.nio.IntBuffer jSub = java.nio.IntBuffer.allocate(count * MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
            java.nio.IntBuffer rSub = java.nio.IntBuffer.allocate(count * MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
            javaPal.copyRange(1, count, jSub);
            rustPal.copyRange(1, count, rSub);
            if (!Arrays.equals(jSub.array(), rSub.array()) || jSub.position() != rSub.position()) {
                throw new AssertionError("Palette copyRange(1..count) mismatch between Java and Rust");
            }
        }
    }

    private static void verifyLightTreeParity(NativeSceneBridge bridge) {
        int triCount = 96;
        float[] vertices = new float[triCount * 9];
        float[] materials = new float[triCount * 28];
        int[] emissiveTris = new int[triCount];
        java.util.Random rng = new java.util.Random(424242L);
        for (int t = 0; t < triCount; t++) {
            emissiveTris[t] = t;
            int v = t * 9;
            int m = t * 28;
            float ox = (rng.nextFloat() - 0.5F) * 32.0F;
            float oy = (rng.nextFloat() - 0.5F) * 32.0F;
            float oz = (rng.nextFloat() - 0.5F) * 32.0F;
            if (t % 11 == 0) {
                // Degenerate zero-area triangle -> skipped
                for (int i = 0; i < 9; i += 3) {
                    vertices[v + i] = ox;
                    vertices[v + i + 1] = oy;
                    vertices[v + i + 2] = oz;
                }
            } else {
                vertices[v] = ox; vertices[v + 1] = oy; vertices[v + 2] = oz;
                vertices[v + 3] = ox + 0.5F + rng.nextFloat(); vertices[v + 4] = oy; vertices[v + 5] = oz;
                vertices[v + 6] = ox; vertices[v + 7] = oy + 0.5F + rng.nextFloat(); vertices[v + 8] = oz + 0.25F;
            }
            materials[m] = rng.nextFloat();
            materials[m + 1] = rng.nextFloat();
            materials[m + 2] = rng.nextFloat();
            if (t % 3 != 0) {
                materials[m + 4] = rng.nextFloat() - 0.5F;
                materials[m + 5] = rng.nextFloat() - 0.5F;
                materials[m + 6] = rng.nextFloat() - 0.5F;
            }
            materials[m + 15] = (t % 2 == 0) ? 1.0F : 0.0F; // test both sRGB and linear
            materials[m + 22] = (t % 13 == 0) ? 0.0F : (0.5F + rng.nextFloat() * 10.0F);
        }

        RayTracingLightTree.setNativeBridge(null);
        RayTracingLightTree.SectionEmitters javaRes =
            RayTracingLightTree.extractSectionEmitters(vertices, materials, emissiveTris);
        RayTracingLightTree.SectionEmitters rustDirect =
            RayTracingLightTree.extractSectionEmittersNative(bridge, vertices, materials, emissiveTris);
        RayTracingLightTree.SectionEmitters rustHook;
        try {
            RayTracingLightTree.setNativeBridge(bridge);
            rustHook = RayTracingLightTree.extractSectionEmitters(vertices, materials, emissiveTris);
        } finally {
            RayTracingLightTree.setNativeBridge(null);
        }

        assertSectionEmittersParity(javaRes, rustDirect, "direct");
        assertSectionEmittersParity(javaRes, rustHook, "hook");

        // Also verify top-level light tree builder parity (Java vs Rust) in both inline and topLevelOnly modes
        verifyTopLightTreeParity(bridge, vertices, materials, emissiveTris);
    }

    private static void verifyTopLightTreeParity(
        NativeSceneBridge bridge,
        float[] vertices,
        float[] materials,
        int[] emissiveTris
    ) {
        try {
            java.lang.reflect.Constructor<RayTracingScene.SceneGeometry.SectionGeometry> ctor =
                RayTracingScene.SceneGeometry.SectionGeometry.class.getDeclaredConstructor(
                    int.class, int.class, int.class, float[].class, float[].class);
            ctor.setAccessible(true);
            java.util.List<RayTracingScene.SceneGeometry.SectionGeometry> sections = new java.util.ArrayList<>();
            RayTracingLightTree.setNativeBridge(null);
            for (int i = 0; i < 12; i++) {
                sections.add(ctor.newInstance(i * 16, (i % 3) * 16, (i / 3) * 16, vertices, materials));
            }
            RayTracingMaterialBuffer.Layout layout = RayTracingMaterialBuffer.Layout.compact(sections);
            RayTracingLightTree.Data javaInline = RayTracingLightTree.build(sections, 4.0, 2.0, -3.0, layout, false);
            RayTracingLightTree.Data javaTopOnly = RayTracingLightTree.buildTopLevelOnly(sections, 4.0, 2.0, -3.0, layout, false);

            RayTracingLightTree.Data rustInline;
            RayTracingLightTree.Data rustTopOnly;
            try {
                RayTracingLightTree.setNativeBridge(bridge);
                if (!bridge.supportsTopLightTree()) {
                    throw new AssertionError("NativeSceneBridge missing rtest_scene_build_top_light_tree symbol");
                }
                rustInline = RayTracingLightTree.build(sections, 4.0, 2.0, -3.0, layout, false);
                rustTopOnly = RayTracingLightTree.buildTopLevelOnly(sections, 4.0, 2.0, -3.0, layout, false);
            } finally {
                RayTracingLightTree.setNativeBridge(null);
            }

            if (javaInline.emitterCount() != rustInline.emitterCount()
                    || javaInline.words().length != rustInline.words().length) {
                throw new AssertionError("TopLightTree inline size mismatch");
            }
            if (javaTopOnly.emitterCount() != rustTopOnly.emitterCount()
                    || javaTopOnly.words().length != rustTopOnly.words().length) {
                throw new AssertionError("TopLightTree topLevelOnly size mismatch");
            }
            assertTopWordsParity(javaInline.words(), rustInline.words(), "inline");
            assertTopWordsParity(javaTopOnly.words(), rustTopOnly.words(), "topLevelOnly");
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError("TopLightTree parity check failed", e);
        }
    }

    private static void assertTopWordsParity(int[] expected, int[] actual, String label) {
        int topForwardOff = expected[2];
        int sectionMetaOff = expected[4];
        int sectionLookupOff = expected[5];
        for (int i = 0; i < expected.length; i++) {
            int ew = expected[i];
            int aw = actual[i];
            if (ew == aw) continue;
            // Word 7 of each top node is packedCone (allow <= 1 quantization step from libm acos/cos/sin)
            if (i >= 8 && i < topForwardOff && ((i - 8) % 8) == 7) {
                assertConeClose(ew, aw, label + " top node cone @" + i);
                continue;
            }
            boolean isFloatWord = (i >= 8 && i < topForwardOff)
                || (i >= sectionMetaOff && i < sectionLookupOff
                    && (((i - sectionMetaOff) % 16) < 7 || (((i - sectionMetaOff) % 16) >= 8 && ((i - sectionMetaOff) % 16) <= 10)));
            if (!isFloatWord) {
                throw new AssertionError("TopLightTree " + label + " word mismatch at " + i
                    + ": expected=" + ew + " actual=" + aw);
            }
            assertFloatClose(Float.intBitsToFloat(ew), Float.intBitsToFloat(aw), label + " word@" + i);
        }
    }

    private static void assertConeClose(int expected, int actual, String label) {
        float[] e = RayTracingLightTree.unpackCone(expected);
        float[] a = RayTracingLightTree.unpackCone(actual);
        if (Math.abs(e[3] - a[3]) > 0.015F) {
            throw new AssertionError(label + " cone thetaO mismatch: " + e[3] + " vs " + a[3]);
        }
        if (e[3] < (float)Math.PI - 0.01F) {
            float dot = e[0] * a[0] + e[1] * a[1] + e[2] * a[2];
            if (dot < 0.999F) {
                throw new AssertionError(label + " cone axis mismatch, dot=" + dot);
            }
        }
    }

    private static void assertSectionEmittersParity(
        RayTracingLightTree.SectionEmitters expected,
        RayTracingLightTree.SectionEmitters actual,
        String label
    ) {
        if (expected.count != actual.count || expected.localWords.length != actual.localWords.length) {
            throw new AssertionError("LightTree " + label + " size mismatch: expected count=" + expected.count
                + " words=" + expected.localWords.length + ", actual count=" + actual.count
                + " words=" + actual.localWords.length);
        }
        assertFloatClose(expected.minX, actual.minX, label + ".minX");
        assertFloatClose(expected.minY, actual.minY, label + ".minY");
        assertFloatClose(expected.minZ, actual.minZ, label + ".minZ");
        assertFloatClose(expected.maxX, actual.maxX, label + ".maxX");
        assertFloatClose(expected.maxY, actual.maxY, label + ".maxY");
        assertFloatClose(expected.maxZ, actual.maxZ, label + ".maxZ");
        assertFloatClose(expected.totalPower, actual.totalPower, label + ".totalPower");

        int k = expected.count;
        int localNodeCount = expected.localWords[0];
        int localForwardOff = expected.localWords[2];
        int localReverseOff = expected.localWords[3];
        int localEmittersOff = localReverseOff + localNodeCount;
        int localLeafOff = localEmittersOff + k * 16;

        for (int i = 0; i < expected.localWords.length; i++) {
            int ew = expected.localWords[i];
            int aw = actual.localWords[i];
            if (ew == aw) continue;
            // Word 7 of each local node is packedCone (allow <= 1 quantization step)
            if (i >= 4 && i < localForwardOff && ((i - 4) % 8) == 7) {
                assertConeClose(ew, aw, label + " local cone@" + i);
                continue;
            }
            // Allow <= 2 ULP float difference only in power/float fields (due to pow() libm vs StrictMath)
            boolean isFloatWord = (i >= 4 && i < localForwardOff)
                || (i >= localEmittersOff && i < localLeafOff && ((i - localEmittersOff) % 16) != 15);
            if (!isFloatWord) {
                throw new AssertionError("LightTree " + label + " integer word mismatch at " + i
                    + ": expected=" + ew + " actual=" + aw);
            }
            float ef = Float.intBitsToFloat(ew);
            float af = Float.intBitsToFloat(aw);
            if (Math.abs(ef - af) > Math.max(1e-6F, Math.ulp(ef) * 4.0F)) {
                throw new AssertionError("LightTree " + label + " float word mismatch at " + i
                    + ": expected=" + ef + " actual=" + af);
            }
        }
    }

    private static void assertFloatClose(float expected, float actual, String name) {
        if (Float.floatToRawIntBits(expected) == Float.floatToRawIntBits(actual)) return;
        if (Math.abs(expected - actual) > Math.max(1e-5F, Math.ulp(expected) * 8.0F)) {
            throw new AssertionError("Float mismatch for " + name + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void verifyDeltaWordsParity(NativeSceneBridge bridge) {
        int len = 2048;
        int[] prev = new int[len];
        int[] curr = new int[len];
        for (int i = 0; i < len; i++) {
            prev[i] = i * 31 + 7;
            curr[i] = prev[i];
        }
        // Identical
        if (bridge.diffWords(prev, curr, len, 0).length != 0) {
            throw new AssertionError("Expected 0 diff ranges for identical buffers");
        }
        // Null previous -> single full range [0, len)
        int[] full = bridge.diffWords(null, curr, len, 0);
        if (!Arrays.equals(full, new int[] { 0, len })) {
            throw new AssertionError("Expected [0, len] when previous is null, got " + Arrays.toString(full));
        }

        // Introduce scattered diffs with various gaps
        curr[0] ^= 1;
        curr[5] ^= 1;
        curr[6] ^= 1;
        curr[9] ^= 1;   // gap 2 from [5, 7)
        curr[100] ^= 1;
        curr[105] ^= 1; // gap 4 from [100, 101)
        curr[2047] ^= 1;

        // 1. Exact parity with PackedBufferDelta.ranges (stride = 4 bytes) when maxGapWords = 0
        byte[] prevBytes = new byte[len * 4];
        byte[] currBytes = new byte[len * 4];
        java.nio.ByteBuffer.wrap(prevBytes).order(java.nio.ByteOrder.nativeOrder()).asIntBuffer().put(prev);
        java.nio.ByteBuffer.wrap(currBytes).order(java.nio.ByteOrder.nativeOrder()).asIntBuffer().put(curr);
        var byteRanges = PackedBufferDelta.ranges(prevBytes, currBytes, len * 4, 4, false);
        var rustZeroGap = PackedBufferDelta.diffWordsNative(bridge, prev, curr, len, 0);
        if (byteRanges.size() != rustZeroGap.size()) {
            throw new AssertionError("Delta range count mismatch vs PackedBufferDelta.ranges: java="
                + byteRanges.size() + " rust=" + rustZeroGap.size());
        }
        for (int i = 0; i < byteRanges.size(); i++) {
            var br = byteRanges.get(i);
            var rr = rustZeroGap.get(i);
            if (br.offset() != rr.offset() * 4 || br.length() != rr.length() * 4) {
                throw new AssertionError("Delta range mismatch at " + i + ": byte=" + br + " word=" + rr);
            }
        }

        // 2. Parity across multiple gap thresholds between Java diffWords and Rust diffWords
        for (int gap : new int[] { 0, 1, 2, 4, 16 }) {
            PackedBufferDelta.setNativeBridge(null);
            var javaGap = PackedBufferDelta.diffWords(prev, curr, len, gap);
            var rustGap = PackedBufferDelta.diffWordsNative(bridge, prev, curr, len, gap);
            if (!javaGap.equals(rustGap)) {
                throw new AssertionError("diffWords mismatch for gap=" + gap + ": java=" + javaGap + " rust=" + rustGap);
            }
        }
    }
}
