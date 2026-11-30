package com.rtest.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Captures lightweight public-API voxel snapshots from {@link ClientLevel} sections and builds
 * {@link RayTracingTerrainLod.Node} meshes via Rust {@link NativeSceneBridge} Binary Greedy Meshing.
 */
public final class NativeVoxelLodBuilder {
    private static final int SECTION_SIZE = 16;

    private NativeVoxelLodBuilder() {
    }

    public record SectionVoxelSnapshot(
        int localSectionX,
        int localSectionY,
        int localSectionZ,
        short[] voxels,
        int[] paletteRgba,
        int[] paletteFlags
    ) {
    }

    public record NodeVoxelSnapshot(List<SectionVoxelSnapshot> sections) {
        public boolean isEmpty() {
            return this.sections.isEmpty();
        }
    }

    /** Captures a thread-safe voxel snapshot for {@code key} on the render thread using public APIs. */
    public static NodeVoxelSnapshot captureNode(ClientLevel level, RayTracingTerrainLod.NodeKey key) {
        if (level == null || key == null || key.level() <= 0) {
            return null;
        }
        int span = key.sectionsPerAxis();
        int baseSx = key.x() * span;
        int baseSy = key.y() * span;
        int baseSz = key.z() * span;
        List<SectionVoxelSnapshot> snapshots = new ArrayList<>();
        BlockPos.MutableBlockPos samplePos = new BlockPos.MutableBlockPos();

        for (int lx = 0; lx < span; lx++) {
            int sx = baseSx + lx;
            for (int lz = 0; lz < span; lz++) {
                int sz = baseSz + lz;
                LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                LevelChunkSection[] chunkSections = chunk.getSections();
                for (int ly = 0; ly < span; ly++) {
                    int sy = baseSy + ly;
                    int sectionIndex = level.getSectionIndexFromSectionY(sy);
                    if (sectionIndex < 0 || sectionIndex >= chunkSections.length) {
                        continue;
                    }
                    LevelChunkSection section = chunkSections[sectionIndex];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    SectionVoxelSnapshot snap = captureSection(level, section, sx, sy, sz, lx, ly, lz, samplePos);
                    if (snap != null) {
                        snapshots.add(snap);
                    }
                }
            }
        }
        return snapshots.isEmpty() ? null : new NodeVoxelSnapshot(List.copyOf(snapshots));
    }

    private static SectionVoxelSnapshot captureSection(
        ClientLevel level,
        LevelChunkSection section,
        int sx,
        int sy,
        int sz,
        int lx,
        int ly,
        int lz,
        BlockPos.MutableBlockPos samplePos
    ) {
        short[] voxels = new short[4096];
        Map<BlockState, Short> stateToId = new HashMap<>();
        List<Integer> rgbaList = new ArrayList<>();
        List<Integer> flagList = new ArrayList<>();
        // Index 0 = air/empty
        rgbaList.add(0);
        flagList.add(0);

        int originX = sx * SECTION_SIZE;
        int originY = sy * SECTION_SIZE;
        int originZ = sz * SECTION_SIZE;
        boolean hasSolid = false;

        for (int y = 0; y < SECTION_SIZE; y++) {
            for (int z = 0; z < SECTION_SIZE; z++) {
                for (int x = 0; x < SECTION_SIZE; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) {
                        continue;
                    }
                    Short id = stateToId.get(state);
                    if (id == null) {
                        samplePos.set(originX + x, originY + y, originZ + z);
                        LodBlockAppearance.Packed packed = LodBlockAppearance.resolveLive(level, samplePos, state);
                        if (packed.isEmpty()) {
                            stateToId.put(state, (short)0);
                            continue;
                        }
                        int rgba = packed.rgba();
                        int flags = packed.flags();
                        int nextIndex = rgbaList.size();
                        if (nextIndex >= 65535) {
                            continue;
                        }
                        id = (short)nextIndex;
                        stateToId.put(state, id);
                        rgbaList.add(rgba);
                        flagList.add(flags);
                    }
                    if (id != 0) {
                        voxels[(y * SECTION_SIZE + z) * SECTION_SIZE + x] = id;
                        hasSolid = true;
                    }
                }
            }
        }
        if (!hasSolid) {
            return null;
        }
        int[] rgba = new int[rgbaList.size()];
        int[] flags = new int[flagList.size()];
        for (int i = 0; i < rgba.length; i++) {
            rgba[i] = rgbaList.get(i);
            flags[i] = flagList.get(i);
        }
        return new SectionVoxelSnapshot(lx, ly, lz, voxels, rgba, flags);
    }

    /** Executes Rust Binary Greedy Meshing in a single parallel batch FFI call and assembles a {@link RayTracingTerrainLod.Node}. */
    public static RayTracingTerrainLod.Node buildNode(
        NativeSceneBridge bridge,
        RayTracingTerrainLod.NodeKey key,
        NodeVoxelSnapshot snapshot
    ) {
        if (bridge == null || key == null || snapshot == null || snapshot.isEmpty()) {
            return null;
        }
        List<SectionVoxelSnapshot> sections = snapshot.sections();
        List<SectionVoxelSnapshot> validSections = new ArrayList<>(sections.size());
        List<NativeSceneBridge.BatchInput> batchInputs = new ArrayList<>(sections.size());
        int lodLevel = key.level();
        for (SectionVoxelSnapshot sec : sections) {
            if (sec == null || sec.voxels() == null || sec.voxels().length != 4096
                    || sec.paletteRgba() == null || sec.paletteFlags() == null
                    || sec.paletteRgba().length != sec.paletteFlags().length) {
                continue;
            }
            validSections.add(sec);
            batchInputs.add(new NativeSceneBridge.BatchInput(
                sec.voxels(), sec.paletteRgba(), sec.paletteFlags(), lodLevel));
        }
        if (batchInputs.isEmpty()) {
            return null;
        }

        List<NativeSceneBridge.VoxelMesh> builtMeshes = bridge.buildVoxelBatch(batchInputs);
        int totalVertexFloats = 0;
        int totalMaterialFloats = 0;
        for (NativeSceneBridge.VoxelMesh mesh : builtMeshes) {
            if (mesh != null && mesh.vertices().length > 0) {
                totalVertexFloats += mesh.vertices().length;
                totalMaterialFloats += mesh.materials().length;
            }
        }
        if (totalVertexFloats == 0) {
            return null;
        }

        float[] vertices = new float[totalVertexFloats];
        float[] materials = new float[totalMaterialFloats];
        int vOffset = 0;
        int mOffset = 0;

        RayTracingTerrainLod.Bounds nodeBounds = RayTracingTerrainLod.boundsFor(key);
        for (int i = 0; i < validSections.size(); i++) {
            NativeSceneBridge.VoxelMesh mesh = builtMeshes.get(i);
            if (mesh == null || mesh.vertices().length == 0) {
                continue;
            }
            SectionVoxelSnapshot sec = validSections.get(i);
            float ox = (float)nodeBounds.minX() + sec.localSectionX() * (float)SECTION_SIZE;
            float oy = (float)nodeBounds.minY() + sec.localSectionY() * (float)SECTION_SIZE;
            float oz = (float)nodeBounds.minZ() + sec.localSectionZ() * (float)SECTION_SIZE;
            float[] srcV = mesh.vertices();
            for (int v = 0; v < srcV.length; v += 3) {
                vertices[vOffset + v] = srcV[v] + ox;
                vertices[vOffset + v + 1] = srcV[v + 1] + oy;
                vertices[vOffset + v + 2] = srcV[v + 2] + oz;
            }
            vOffset += srcV.length;

            float[] srcM = mesh.materials();
            System.arraycopy(srcM, 0, materials, mOffset, srcM.length);
            mOffset += srcM.length;
        }

        return RayTracingTerrainLod.Node.fromMesh(key, vertices, materials);
    }
}
