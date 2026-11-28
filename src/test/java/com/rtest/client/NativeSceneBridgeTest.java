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
            System.out.println("NativeSceneBridge Java FFM <-> Rust rtest_scene passed (single + batch + mca)");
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
}
