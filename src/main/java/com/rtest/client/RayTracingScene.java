package com.rtest.client;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Camera;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.core.registries.BuiltInRegistries;
import org.joml.Vector3fc;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

public final class RayTracingScene {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final class SceneGeometry {
        private static final int FLOATS_PER_TRIANGLE_MATERIAL = 28;
        private static final AtomicLong NEXT_REVISION = new AtomicLong();
        private static final AtomicInteger SECTION_WORKER_ID = new AtomicInteger();
        private static final ExecutorService SECTION_WORKERS = Executors.newFixedThreadPool(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() - 1)),
            task -> {
                Thread worker = new Thread(task, "rtest-section-mesh-" + SECTION_WORKER_ID.incrementAndGet());
                worker.setDaemon(true);
                return worker;
            });

        /** Geometry captured for one native Minecraft render section. */
        public static final class SectionGeometry {
            final int originX;
            final int originY;
            final int originZ;
            final float[] vertices;
            final float[] materialData;
            final int triangleCount;
            final int opaqueTriangleCount;
            final int vertexFingerprint;
            final int materialFingerprint;
            final boolean opaqueTerrain;
            final int[] emissiveTriangles;
            final RayTracingLightTree.SectionEmitters cachedEmitters;
            // Native sections are level 0; coarse sections retain the exact hierarchy key so
            // GPU traversal never has to infer level from an origin that may be 32/64 aligned.
            final RayTracingTerrainLod.NodeKey terrainNodeKey;
            final boolean coarseCompact;
            private volatile int[] compactMaterialData;

            int[] compactMaterialData() {
                int[] cached = this.compactMaterialData;
                if (cached == null) {
                    cached = MaterialPalette.global().packSection(this.materialData);
                    this.compactMaterialData = cached;
                }
                return cached;
            }

            private SectionGeometry(int originX, int originY, int originZ, float[] vertices, float[] materialData) {
                this(originX, originY, originZ, vertices, materialData,
                    new RayTracingTerrainLod.NodeKey(0,
                        Math.floorDiv(originX, RayTracingTerrainLod.SECTION_SIZE),
                        Math.floorDiv(originY, RayTracingTerrainLod.SECTION_SIZE),
                        Math.floorDiv(originZ, RayTracingTerrainLod.SECTION_SIZE)));
            }

            private SectionGeometry(int originX, int originY, int originZ, float[] vertices,
                                    float[] materialData, RayTracingTerrainLod.NodeKey terrainNodeKey) {
                this(originX, originY, originZ, vertices, materialData, terrainNodeKey, true);
            }

            private SectionGeometry(int originX, int originY, int originZ, float[] vertices,
                                    float[] materialData, RayTracingTerrainLod.NodeKey terrainNodeKey,
                                    boolean copyArrays) {
                this(originX, originY, originZ, vertices, materialData, terrainNodeKey, copyArrays, null, false);
            }

            private SectionGeometry(int originX, int originY, int originZ, float[] vertices,
                                    float[] materialData, RayTracingTerrainLod.NodeKey terrainNodeKey,
                                    boolean copyArrays, int[] prepackedCompact, boolean prepackedCoarse) {
                if (vertices.length == 0 || vertices.length % 9 != 0) {
                    throw new IllegalArgumentException("Section vertices must contain complete triangles");
                }
                if (prepackedCompact == null && materialData.length != vertices.length / 9 * FLOATS_PER_TRIANGLE_MATERIAL) {
                    throw new IllegalArgumentException("Section material data does not match the triangle count");
                }
                this.originX = originX;
                this.originY = originY;
                this.originZ = originZ;
                this.terrainNodeKey = java.util.Objects.requireNonNull(terrainNodeKey, "terrainNodeKey");
                // Compiled-cache arrays are copied at this boundary; fresh capture/build arrays
                // can be transferred directly to avoid two additional full-section copies.
                float[] copiedVertices = copyArrays ? vertices.clone() : vertices;
                float[] copiedMaterialData = copyArrays ? materialData.clone() : materialData;
                // LightTree derives emitter normals from the vertex cross product, while hit
                // shading uses materialData's geometric normal. Normalize their winding at the
                // immutable section boundary as a final guard for compiled meshes and custom
                // BakedQuads that bypass addOrientedTriangle(). Preserve the UV association when
                // exchanging the second and third vertices.
                SectionTraits traits = copiedMaterialData.length > 0
                    ? alignTriangleWinding(copiedVertices, copiedMaterialData)
                    : new SectionTraits(true, new int[0], 0);
                this.opaqueTerrain = traits.opaqueTerrain();
                this.emissiveTriangles = traits.emissiveTriangles();
                this.opaqueTriangleCount = traits.opaqueTriangleCount();
                this.cachedEmitters = RayTracingLightTree.extractSectionEmitters(
                    copiedVertices, copiedMaterialData, this.emissiveTriangles);
                this.vertices = copiedVertices;
                this.materialData = copiedMaterialData;
                this.triangleCount = vertices.length / 9;
                this.vertexFingerprint = java.util.Arrays.hashCode(this.vertices);
                int[] resolvedCompact = prepackedCompact;
                boolean resolvedCoarse = prepackedCompact != null && prepackedCoarse;
                if (resolvedCompact == null) {
                    if (this.terrainNodeKey.level() >= 1) {
                        int[] coarse = MaterialPalette.global().packCoarseSection(this.materialData);
                        if (coarse != null) {
                            resolvedCompact = coarse;
                            resolvedCoarse = true;
                        }
                    }
                    if (resolvedCompact == null) {
                        resolvedCompact = MaterialPalette.global().packSection(this.materialData);
                    }
                }
                this.compactMaterialData = resolvedCompact;
                this.coarseCompact = resolvedCoarse;
                this.materialFingerprint = copiedMaterialData.length > 0
                    ? java.util.Arrays.hashCode(copiedMaterialData)
                    : java.util.Arrays.hashCode(resolvedCompact);
            }

            private SectionGeometry(int originX, int originY, int originZ, float[] vertices,
                                    boolean opaqueTerrain, int opaqueTriangleCount, int[] emissiveTriangles,
                                    RayTracingLightTree.SectionEmitters cachedEmitters,
                                    RayTracingTerrainLod.NodeKey terrainNodeKey,
                                    int[] compactMaterialData, boolean coarseCompact) {
                this.originX = originX;
                this.originY = originY;
                this.originZ = originZ;
                this.vertices = vertices;
                this.materialData = new float[0];
                this.triangleCount = vertices.length / 9;
                this.opaqueTriangleCount = opaqueTriangleCount;
                this.vertexFingerprint = java.util.Arrays.hashCode(vertices);
                this.materialFingerprint = java.util.Arrays.hashCode(compactMaterialData);
                this.opaqueTerrain = opaqueTerrain;
                this.emissiveTriangles = emissiveTriangles;
                this.cachedEmitters = cachedEmitters;
                this.terrainNodeKey = java.util.Objects.requireNonNull(terrainNodeKey, "terrainNodeKey");
                this.compactMaterialData = compactMaterialData;
                this.coarseCompact = coarseCompact;
            }

            /** Package-private factory for Rust-built voxel section meshes entering the RT pipeline. */
            static SectionGeometry createFromMesh(int originX, int originY, int originZ,
                                                  float[] vertices, float[] materialData) {
                return new SectionGeometry(originX, originY, originZ, vertices, materialData,
                    new RayTracingTerrainLod.NodeKey(0,
                        Math.floorDiv(originX, RayTracingTerrainLod.SECTION_SIZE),
                        Math.floorDiv(originY, RayTracingTerrainLod.SECTION_SIZE),
                        Math.floorDiv(originZ, RayTracingTerrainLod.SECTION_SIZE)),
                    false);
            }

            /** Takes ownership of arrays that were just allocated by one capture/build step. */
            private static SectionGeometry takeOwnership(int originX, int originY, int originZ,
                                                         float[] vertices, float[] materialData,
                                                         RayTracingTerrainLod.NodeKey nodeKey) {
                return new SectionGeometry(originX, originY, originZ, vertices, materialData,
                    nodeKey, false);
            }

            private static SectionGeometry takeOwnership(int originX, int originY, int originZ,
                                                         float[] vertices, float[] materialData) {
                return takeOwnership(originX, originY, originZ, vertices, materialData,
                    new RayTracingTerrainLod.NodeKey(0,
                        Math.floorDiv(originX, RayTracingTerrainLod.SECTION_SIZE),
                        Math.floorDiv(originY, RayTracingTerrainLod.SECTION_SIZE),
                        Math.floorDiv(originZ, RayTracingTerrainLod.SECTION_SIZE)));
            }

            static boolean isHardwareOpaqueTriangle(float[] materialData, int materialOffset) {
                return materialData[materialOffset + 14] <= 0.5F
                    && materialData[materialOffset + 23] <= 1.0F
                    && materialData[materialOffset + 27] <= 1.001F;
            }

            private static int partitionOpaqueTriangles(float[] vertices, float[] materialData) {
                int triangleCount = vertices.length / 9;
                int writeOpaque = 0;
                for (int triangle = 0; triangle < triangleCount; triangle++) {
                    if (isHardwareOpaqueTriangle(materialData, triangle * FLOATS_PER_TRIANGLE_MATERIAL)) {
                        if (triangle != writeOpaque) {
                            swapTriangle(vertices, materialData, triangle, writeOpaque);
                        }
                        writeOpaque++;
                    }
                }
                return writeOpaque;
            }

            private static void swapTriangle(float[] vertices, float[] materialData, int first, int second) {
                int v1 = first * 9;
                int v2 = second * 9;
                for (int i = 0; i < 9; i++) {
                    float tmp = vertices[v1 + i];
                    vertices[v1 + i] = vertices[v2 + i];
                    vertices[v2 + i] = tmp;
                }
                int m1 = first * FLOATS_PER_TRIANGLE_MATERIAL;
                int m2 = second * FLOATS_PER_TRIANGLE_MATERIAL;
                for (int i = 0; i < FLOATS_PER_TRIANGLE_MATERIAL; i++) {
                    float tmp = materialData[m1 + i];
                    materialData[m1 + i] = materialData[m2 + i];
                    materialData[m2 + i] = tmp;
                }
            }

            private static SectionTraits alignTriangleWinding(float[] vertices, float[] materialData) {
                int opaqueTriangleCount = partitionOpaqueTriangles(vertices, materialData);
                int triangleCount = vertices.length / 9;
                boolean opaque = true;
                IntAccumulator emissive = new IntAccumulator();
                for (int triangle = 0; triangle < triangleCount; triangle++) {
                    int vertexOffset = triangle * 9;
                    int materialOffset = triangle * FLOATS_PER_TRIANGLE_MATERIAL;
                    opaque &= materialData[materialOffset + 3] >= 0.999F
                        && Math.abs(materialData[materialOffset + 7]) <= 0.5F
                        && materialData[materialOffset + 22] <= 1.0e-6F
                        && Math.abs(materialData[materialOffset + 24]) <= 1.0e-6F
                        && Math.abs(materialData[materialOffset + 25]) <= 1.0e-6F
                        && Math.abs(materialData[materialOffset + 26]) <= 1.0e-6F
                        && Math.abs(materialData[materialOffset + 27] - 1.0F) <= 1.0e-4F;
                    float emission = materialData[materialOffset + 22];
                    if (emission > 0.0F && Float.isFinite(emission)) {
                        emissive.add(triangle);
                    }
                    float normalX = materialData[materialOffset + 4];
                    float normalY = materialData[materialOffset + 5];
                    float normalZ = materialData[materialOffset + 6];
                    float normalLengthSquared = normalX * normalX
                        + normalY * normalY + normalZ * normalZ;
                    if (!(normalLengthSquared > 1.0E-10F)
                        || !Float.isFinite(normalLengthSquared)) {
                        continue;
                    }
                    float ax = vertices[vertexOffset + 3] - vertices[vertexOffset];
                    float ay = vertices[vertexOffset + 4] - vertices[vertexOffset + 1];
                    float az = vertices[vertexOffset + 5] - vertices[vertexOffset + 2];
                    float bx = vertices[vertexOffset + 6] - vertices[vertexOffset];
                    float by = vertices[vertexOffset + 7] - vertices[vertexOffset + 1];
                    float bz = vertices[vertexOffset + 8] - vertices[vertexOffset + 2];
                    float crossX = ay * bz - az * by;
                    float crossY = az * bx - ax * bz;
                    float crossZ = ax * by - ay * bx;
                    float areaSquared = crossX * crossX + crossY * crossY + crossZ * crossZ;
                    if (!(areaSquared > 1.0E-10F) || !Float.isFinite(areaSquared)
                        || crossX * normalX + crossY * normalY + crossZ * normalZ >= 0.0F) {
                        continue;
                    }
                    for (int component = 0; component < 3; component++) {
                        int first = vertexOffset + 3 + component;
                        int second = vertexOffset + 6 + component;
                        float swapped = vertices[first];
                        vertices[first] = vertices[second];
                        vertices[second] = swapped;
                    }
                    // UV01.xyzw stores UV0/UV1 and UV2.xy stores UV2. UV2.z/w are flags.
                    for (int component = 0; component < 2; component++) {
                        int first = materialOffset + 10 + component;
                        int second = materialOffset + 12 + component;
                        float swapped = materialData[first];
                        materialData[first] = materialData[second];
                        materialData[second] = swapped;
                    }
                }
                return new SectionTraits(triangleCount > 0 && opaque, emissive.toArray(), opaqueTriangleCount);
            }

            public int triangleCount() {
                return this.triangleCount;
            }

            public int opaqueTriangleCount() {
                return this.opaqueTriangleCount;
            }

            static SectionGeometry coarse(RayTracingTerrainLod.Node node) {
                RayTracingTerrainLod.Mesh mesh = node.mesh();
                if (mesh == null || mesh.triangleCount() == 0) {
                    return null;
                }
                RayTracingTerrainLod.Bounds bounds = node.bounds();
                int ox = (int) bounds.minX();
                int oy = (int) bounds.minY();
                int oz = (int) bounds.minZ();
                float[] world = mesh.vertices();
                for (int i = 0; i < world.length; i += 3) {
                    world[i] -= ox;
                    world[i + 1] -= oy;
                    world[i + 2] -= oz;
                }
                return takeOwnership(ox, oy, oz, world, mesh.materialData(), node.key());
            }

            static List<SectionGeometry> mergeRegions(
                    List<SectionGeometry> sections, int regionSizeBlocks, int regionNodeLevel) {
                if (sections.size() <= 1 || regionSizeBlocks <= 0) {
                    return sections;
                }
                int keyScale = Math.max(1, regionSizeBlocks / (RayTracingTerrainLod.SECTION_SIZE << regionNodeLevel));
                Map<RayTracingTerrainLod.NodeKey, List<SectionGeometry>> buckets = new LinkedHashMap<>();
                for (SectionGeometry section : sections) {
                    int rx = Math.floorDiv(section.originX, regionSizeBlocks);
                    int ry = Math.floorDiv(section.originY, regionSizeBlocks);
                    int rz = Math.floorDiv(section.originZ, regionSizeBlocks);
                    RayTracingTerrainLod.NodeKey regionKey = new RayTracingTerrainLod.NodeKey(
                        regionNodeLevel, rx * keyScale, ry * keyScale, rz * keyScale);
                    buckets.computeIfAbsent(regionKey, ignored -> new ArrayList<>()).add(section);
                }
                List<SectionGeometry> merged = new ArrayList<>(buckets.size());
                for (Map.Entry<RayTracingTerrainLod.NodeKey, List<SectionGeometry>> entry : buckets.entrySet()) {
                    List<SectionGeometry> group = entry.getValue();
                    if (group.size() == 1) {
                        merged.add(group.get(0));
                        continue;
                    }
                    RayTracingTerrainLod.NodeKey rKey = entry.getKey();
                    int regionOx = Math.floorDiv(rKey.x(), keyScale) * regionSizeBlocks;
                    int regionOy = Math.floorDiv(rKey.y(), keyScale) * regionSizeBlocks;
                    int regionOz = Math.floorDiv(rKey.z(), keyScale) * regionSizeBlocks;
                    int totalV = 0;
                    int totalEmissive = 0;
                    int totalOpaque = 0;
                    boolean allOpaque = true;
                    boolean allCoarse = regionNodeLevel >= 1;
                    int[] childOpaqueCounts = new int[group.size()];
                    byte[] childEmitterModes = new byte[group.size()]; // 0=none/opaque-only, 1=non-opaque-only, 2=mixed
                    for (int gIdx = 0; gIdx < group.size(); gIdx++) {
                        SectionGeometry s = group.get(gIdx);
                        totalV += s.vertices.length;
                        totalEmissive += s.emissiveTriangles.length;
                        allOpaque &= s.opaqueTerrain;
                        allCoarse &= s.coarseCompact;
                        boolean hasOpaqueEmitter = false;
                        boolean hasNonOpaqueEmitter = false;
                        for (int tri : s.emissiveTriangles) {
                            if (tri < s.opaqueTriangleCount) {
                                hasOpaqueEmitter = true;
                            } else {
                                hasNonOpaqueEmitter = true;
                            }
                        }
                        if (hasOpaqueEmitter && hasNonOpaqueEmitter) {
                            childOpaqueCounts[gIdx] = 0;
                            childEmitterModes[gIdx] = 2;
                        } else {
                            childOpaqueCounts[gIdx] = s.opaqueTriangleCount;
                            childEmitterModes[gIdx] = hasNonOpaqueEmitter ? (byte)1 : (byte)0;
                        }
                        totalOpaque += childOpaqueCounts[gIdx];
                    }
                    int stride = allCoarse ? MaterialPalette.COARSE_GPU_INTS_PER_TRIANGLE : MaterialPalette.GPU_INTS_PER_TRIANGLE;
                    int[] compactMats = new int[(totalV / 9) * stride];
                    float[] verts = new float[totalV];
                    int[] mergedEmissive = totalEmissive > 0 ? new int[totalEmissive] : new int[0];
                    List<RayTracingLightTree.SectionEmitters> childEmitters = new ArrayList<>(group.size());
                    float[] dxArr = new float[group.size()];
                    float[] dyArr = new float[group.size()];
                    float[] dzArr = new float[group.size()];
                    int[] triOffsets = new int[group.size()];
                    int opaqueTriBase = 0;
                    int nonOpaqueTriBase = totalOpaque;
                    int eo = 0;
                    for (int gIdx = 0; gIdx < group.size(); gIdx++) {
                        SectionGeometry s = group.get(gIdx);
                        float dx = s.originX - regionOx;
                        float dy = s.originY - regionOy;
                        float dz = s.originZ - regionOz;
                        dxArr[gIdx] = dx;
                        dyArr[gIdx] = dy;
                        dzArr[gIdx] = dz;
                        int childOpaque = childOpaqueCounts[gIdx];
                        int childNonOpaque = s.triangleCount - childOpaque;
                        int emitterOffset = switch (childEmitterModes[gIdx]) {
                            case 2 -> nonOpaqueTriBase;
                            case 1 -> nonOpaqueTriBase - childOpaque;
                            default -> opaqueTriBase;
                        };
                        triOffsets[gIdx] = emitterOffset;
                        childEmitters.add(s.cachedEmitters);
                        float[] sv = s.vertices;
                        int opaqueFloats = childOpaque * 9;
                        if (opaqueFloats > 0) {
                            int dstVo = opaqueTriBase * 9;
                            for (int i = 0; i < opaqueFloats; i += 3) {
                                verts[dstVo + i] = sv[i] + dx;
                                verts[dstVo + i + 1] = sv[i + 1] + dy;
                                verts[dstVo + i + 2] = sv[i + 2] + dz;
                            }
                        }
                        int nonOpaqueFloats = childNonOpaque * 9;
                        if (nonOpaqueFloats > 0) {
                            int dstVo = nonOpaqueTriBase * 9;
                            for (int i = 0; i < nonOpaqueFloats; i += 3) {
                                verts[dstVo + i] = sv[opaqueFloats + i] + dx;
                                verts[dstVo + i + 1] = sv[opaqueFloats + i + 1] + dy;
                                verts[dstVo + i + 2] = sv[opaqueFloats + i + 2] + dz;
                            }
                        }
                        if (allCoarse || !s.coarseCompact) {
                            int[] sc = s.compactMaterialData();
                            if (childOpaque > 0) {
                                System.arraycopy(sc, 0, compactMats, opaqueTriBase * stride, childOpaque * stride);
                            }
                            if (childNonOpaque > 0) {
                                System.arraycopy(sc, childOpaque * stride, compactMats, nonOpaqueTriBase * stride,
                                    childNonOpaque * stride);
                            }
                        } else {
                            if (childOpaque > 0) {
                                MaterialPalette.global().packTriangles(s.materialData, 0, childOpaque,
                                    compactMats, opaqueTriBase * stride);
                            }
                            if (childNonOpaque > 0) {
                                MaterialPalette.global().packTriangles(s.materialData,
                                    childOpaque * FLOATS_PER_TRIANGLE_MATERIAL, childNonOpaque,
                                    compactMats, nonOpaqueTriBase * stride);
                            }
                        }
                        for (int tri : s.emissiveTriangles) {
                            mergedEmissive[eo++] = tri + emitterOffset;
                        }
                        opaqueTriBase += childOpaque;
                        nonOpaqueTriBase += childNonOpaque;
                    }
                    RayTracingLightTree.SectionEmitters mergedEmitters = totalEmissive > 0
                        ? RayTracingLightTree.mergeSectionEmitters(childEmitters, dxArr, dyArr, dzArr, triOffsets)
                        : RayTracingLightTree.SectionEmitters.EMPTY;
                    merged.add(new SectionGeometry(
                        regionOx, regionOy, regionOz, verts,
                        allOpaque, totalOpaque, mergedEmissive, mergedEmitters,
                        rKey, compactMats, allCoarse));
                }
                return merged;
            }

            int vertexFingerprint() {
                return this.vertexFingerprint;
            }

            RayTracingTerrainLod.NodeKey terrainNodeKey() {
                return this.terrainNodeKey;
            }

            /** Coarse LOD may replace only the same opaque static terrain that feeds its mesh. */
            boolean isOpaqueTerrain() {
                return this.opaqueTerrain;
            }
        }

        private record SectionTraits(boolean opaqueTerrain, int[] emissiveTriangles, int opaqueTriangleCount) {
        }

        private static final class IntAccumulator {
            private int[] values = new int[4];
            private int size;

            void add(int value) {
                if (size == values.length) {
                    values = java.util.Arrays.copyOf(values, Math.multiplyExact(values.length, 2));
                }
                values[size++] = value;
            }

            int[] toArray() {
                return size == 0 ? new int[0] : java.util.Arrays.copyOf(values, size);
            }
        }

        final List<SectionGeometry> sections;
        final float[] vertices;
        final float[] materialData;
        final int[] pbrData;
        final int triangleCount;
        final int renderDistanceChunks;
        final long revision;
        final double originX;
        final double originY;
        final double originZ;
        final RayTracingMaterialBuffer.Layout materialLayout;
        final RayTracingLightTree.Data lightTree;
        private final long lightTreeBuildNanos;
        private final boolean lightTreeReused;

        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ
        ) {
            this(sections, vertices, materialData, pbrData, triangleCount, renderDistanceChunks,
                originX, originY, originZ, false, NEXT_REVISION.incrementAndGet());
        }

        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ,
            boolean allowEmpty
        ) {
            this(sections, vertices, materialData, pbrData, triangleCount, renderDistanceChunks,
                originX, originY, originZ, allowEmpty, NEXT_REVISION.incrementAndGet());
        }

        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ,
            boolean allowEmpty,
            long resetRevision
        ) {
            this(sections, vertices, materialData, pbrData, triangleCount, renderDistanceChunks,
                originX, originY, originZ, allowEmpty, resetRevision, true);
        }

        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ,
            boolean allowEmpty,
            long resetRevision,
            boolean buildLightTree
        ) {
            this(sections, vertices, materialData, pbrData, triangleCount, renderDistanceChunks,
                originX, originY, originZ, allowEmpty, resetRevision, buildLightTree, true);
        }

        /**
         * Creates a scene from immutable sections owned by the caller. GPU buffers are written
         * directly from each section so no scene-wide vertex/material duplicate is retained.
         */
        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ,
            boolean allowEmpty,
            long resetRevision,
            boolean buildLightTree,
            boolean copyArrays
        ) {
            this(sections, vertices, materialData, pbrData, triangleCount, renderDistanceChunks,
                originX, originY, originZ, allowEmpty, resetRevision, buildLightTree, copyArrays, null);
        }

        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ,
            boolean allowEmpty,
            long resetRevision,
            boolean buildLightTree,
            boolean copyArrays,
            RayTracingMaterialBuffer.Layout materialLayout
        ) {
            this(sections, vertices, materialData, pbrData, triangleCount, renderDistanceChunks,
                originX, originY, originZ, allowEmpty, resetRevision, buildLightTree, copyArrays,
                materialLayout, null);
        }

        private SceneGeometry(
            List<SectionGeometry> sections,
            float[] vertices,
            float[] materialData,
            int[] pbrData,
            int triangleCount,
            int renderDistanceChunks,
            double originX,
            double originY,
            double originZ,
            boolean allowEmpty,
            long resetRevision,
            boolean buildLightTree,
            boolean copyArrays,
            RayTracingMaterialBuffer.Layout materialLayout,
            SceneGeometry previousLightScene
        ) {
            boolean hasFlattenedPayload = vertices.length != 0 || materialData.length != 0;
            if (hasFlattenedPayload) {
                if (vertices.length % 9 != 0
                        || materialData.length != triangleCount * FLOATS_PER_TRIANGLE_MATERIAL
                        || vertices.length / 9 != triangleCount) {
                    throw new IllegalArgumentException("Flattened scene arrays do not match the triangle count");
                }
            } else {
                int sectionTriangles = sectionTriangleCount(sections);
                if (!allowEmpty && sections.isEmpty()) {
                    throw new IllegalArgumentException("Scene must contain section-backed geometry");
                }
                if (buildLightTree && sectionTriangles != triangleCount) {
                    throw new IllegalArgumentException("Section geometry does not match the triangle count");
                }
                if (!buildLightTree && triangleCount != 0 && sectionTriangles != triangleCount) {
                    throw new IllegalArgumentException("Partial section geometry has an invalid triangle count");
                }
            }
            if (renderDistanceChunks < 2) {
                throw new IllegalArgumentException("Render distance must contain at least two chunks");
            }
            // SceneGeometry is the immutable hand-off between the render thread and the single
            // merge worker. List.copyOf alone is insufficient because the array elements are
            // mutable Java arrays.
            this.sections = List.copyOf(sections);
            // Static GPU upload and light sampling walk immutable section arrays directly.
            // Retaining a second flattened copy doubled RD32's multi-gigabyte CPU payload.
            this.vertices = new float[0];
            this.materialData = new float[0];
            this.pbrData = copyArrays ? pbrData.clone() : pbrData;
            this.triangleCount = triangleCount;
            this.renderDistanceChunks = renderDistanceChunks;
            this.revision = resetRevision;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.materialLayout = materialLayout == null
                ? RayTracingMaterialBuffer.Layout.compact(this.sections) : materialLayout;
            // Prime builds its emissive-light hierarchy from the same immutable section snapshot
            // that feeds the TLAS. Stable material spans keep light-tree material indices aligned
            // with the instanceCustomIndex values even when a section is removed or replaced.
            if (buildLightTree) {
                long lightTreeStart = System.nanoTime();
                boolean bdaLightTree = Boolean.getBoolean("rtest.bdaLightTree");
                this.lightTree = RayTracingLightTree.buildOrReuse(previousLightScene,
                    this.sections, originX, originY, originZ, this.materialLayout, bdaLightTree);
                this.lightTreeBuildNanos = System.nanoTime() - lightTreeStart;
                this.lightTreeReused = previousLightScene != null && this.lightTree == previousLightScene.lightTree;
            } else {
                // Partial deltas are consumed only for their sections/materials by
                // replaceSections(); constructing a second emitter tree here would be pure
                // duplicate work. The merged immutable scene builds the one tree that reaches
                // Vulkan.
                this.lightTree = RayTracingLightTree.Data.empty();
                this.lightTreeBuildNanos = 0;
                this.lightTreeReused = false;
            }
        }

        public int triangleCount() {
            return this.triangleCount;
        }

        /** Builds an immutable render snapshot from native sections and disjoint coarse nodes. */
        static SceneGeometry compose(List<SectionGeometry> nativeSections,
                                     List<SectionGeometry> coarseSections,
                                     SceneGeometry source) {
            return compose(nativeSections, coarseSections, source, source.renderDistanceChunks);
        }

        /**
         * Composes a terrain variant whose trace horizon may exceed the native ClientLevel
         * capture window. The extra distance is valid only when every extra triangle came from
         * an immutable proxy store; it never changes the native capture contract.
         */
        static SceneGeometry compose(List<SectionGeometry> nativeSections,
                                     List<SectionGeometry> coarseSections,
                                     SceneGeometry source,
                                     int renderDistanceChunks) {
            return compose(nativeSections, coarseSections, source, renderDistanceChunks, source);
        }

        /** Composes terrain while retaining material spans from the currently published scene. */
        static SceneGeometry compose(List<SectionGeometry> nativeSections,
                                     List<SectionGeometry> coarseSections,
                                     SceneGeometry source,
                                     int renderDistanceChunks,
                                     SceneGeometry previousActive) {
            if (renderDistanceChunks < source.renderDistanceChunks) {
                throw new IllegalArgumentException("composed render distance cannot shrink the source horizon");
            }
            List<SectionGeometry> sections = new ArrayList<>(nativeSections.size() + coarseSections.size());
            sections.addAll(nativeSections);
            sections.addAll(coarseSections);
            return new SceneGeometry(sections, new float[0], new float[0], source.pbrData,
                sectionTriangleCount(sections), renderDistanceChunks,
                source.originX, source.originY, source.originZ, false,
                source.revision(), true, false,
                previousActive.materialLayout.updatePreservingAddresses(sections), previousActive);
        }

        /**
         * Epoch for temporal consumers. Partial section commits preserve it because depth,
         * normal and motion rejection invalidate changed pixels locally; unrelated full scenes
         * receive a new epoch.
         */
        public long revision() {
            return this.revision;
        }

        public boolean requiresRecapture(Camera camera, int renderDistanceChunks) {
            // Section vertices are local to their Section and TLAS instances carry their
            // world transforms. Camera-window movement is handled by RayTracingProbe through
            // an incremental added/removed Section delta; this method remains the compatibility
            // check for a full snapshot when the configured render distance changes.
            return this.renderDistanceChunks != renderDistanceChunks;
        }

        /** Replaces only sections invalidated by a client-world block update. */
        SceneGeometry replaceSections(Collection<Long> dirtySectionOrigins, SceneGeometry replacements, Camera camera) {
            return replaceSections(dirtySectionOrigins, replacements, camera.position());
        }

        /** Merges an immutable capture result on the geometry worker. */
        SceneGeometry replaceSections(Collection<Long> dirtySectionOrigins, SceneGeometry replacements, Vec3 cameraPosition) {
            long startNanos = System.nanoTime();
            int previousSectionCount = this.sections.size();
            // Chunk/window invalidations can name sections that were already evicted or were
            // empty in the published scene. A zero-section delta for those keys is a no-op; do
            // not flatten and copy the entire world just to publish the same object again.
            if (replacements.sections.isEmpty() && !dirtySectionOrigins.isEmpty()) {
                boolean removesPublishedSection = false;
                for (SectionGeometry section : this.sections) {
                    if (dirtySectionOrigins.contains(sectionOriginKey(section))) {
                        removesPublishedSection = true;
                        break;
                    }
                }
                if (!removesPublishedSection) {
                    return this;
                }
            }
            Map<Long, SectionGeometry> merged = new LinkedHashMap<>();
            for (SectionGeometry section : this.sections) {
                merged.put(sectionOriginKey(section), section);
            }
            java.util.Set<Long> replacementOrigins = new java.util.HashSet<>();
            for (SectionGeometry section : replacements.sections) {
                replacementOrigins.add(sectionOriginKey(section));
            }
            for (long origin : dirtySectionOrigins) {
                if (!replacementOrigins.contains(origin)) merged.remove(origin);
            }
            for (SectionGeometry section : replacements.sections) {
                long key = sectionOriginKey(section);
                SectionGeometry previous = merged.get(key);
                // Keep existing insertion order and identity for equal recaptures. Moving a
                // section to the end also reorders emitter IDs and unnecessarily rebuilds the tree.
                boolean identical = previous != null
                    && previous.vertexFingerprint == section.vertexFingerprint
                    && previous.materialFingerprint == section.materialFingerprint
                    && previous.terrainNodeKey.equals(section.terrainNodeKey)
                    && java.util.Arrays.equals(previous.vertices, section.vertices)
                    && ((previous.materialData.length > 0 && section.materialData.length > 0)
                        ? java.util.Arrays.equals(previous.materialData, section.materialData)
                        : java.util.Arrays.equals(previous.compactMaterialData(), section.compactMaterialData()));
                merged.put(key, identical ? previous : section);
            }

            List<SectionGeometry> mergedSections = new ArrayList<>(merged.values());
            if (mergedSections.equals(this.sections)
                && (replacements.pbrData.length == 0 || java.util.Arrays.equals(this.pbrData, replacements.pbrData))) {
                return this;
            }
            if (mergedSections.isEmpty()) {
                addFallbackGeometry(mergedSections, cameraPosition);
            }
            int mergedTriangleCount = sectionTriangleCount(mergedSections);
            long layoutStart = System.nanoTime();
            RayTracingMaterialBuffer.Layout nextLayout = this.materialLayout.update(mergedSections);
            long layoutNanos = System.nanoTime() - layoutStart;
            SceneGeometry result = new SceneGeometry(
                mergedSections,
                new float[0],
                new float[0],
                replacements.pbrData.length == 0 ? this.pbrData : replacements.pbrData,
                mergedTriangleCount,
                this.renderDistanceChunks,
                this.originX,
                this.originY,
                this.originZ,
                false,
                this.revision,
                true,
                false,
                nextLayout,
                this
            );
            LOGGER.info(
                "RTest geometry CPU merge: dirty={}, oldSections={}, replacementSections={}, newSections={}, duration={} ms, layout={} ms, lightTree={} ms, emitters={}, lightTreeReused={}",
                dirtySectionOrigins.size(), previousSectionCount, replacements.sections.size(),
                mergedSections.size(), (System.nanoTime() - startNanos) / 1_000_000L,
                layoutNanos / 1_000_000L, result.lightTreeBuildNanos / 1_000_000L,
                result.lightTree.emitterCount(), result.lightTreeReused);
            return result;
        }

        private static int sectionTriangleCount(List<SectionGeometry> sections) {
            int triangleCount = 0;
            for (SectionGeometry section : sections) {
                triangleCount = Math.addExact(triangleCount, section.triangleCount());
            }
            return triangleCount;
        }

        private static long sectionOriginKey(SectionGeometry section) {
            return new BlockPos(section.originX, section.originY, section.originZ).asLong();
        }

        /**
         * Incremental CPU capture session. The public interface deliberately exposes only
         * begin/step/build, so callers cannot accidentally rebuild the whole world in one render
         * callback. The implementation keeps the PBR cache alive across steps.
         */
        private static final class FloatAccumulator {
            private float[] values = new float[1024];
            private int size;

            void add(float value) {
                if (this.size == this.values.length) {
                    this.values = java.util.Arrays.copyOf(this.values,
                        Math.max(16, Math.multiplyExact(this.values.length, 2)));
                }
                this.values[this.size++] = value;
            }

            float[] toArray() {
                return java.util.Arrays.copyOf(this.values, this.size);
            }

            int size() {
                return this.size;
            }

            void clear() {
                this.values = new float[0];
                this.size = 0;
            }
        }

        public static final class CaptureSession implements AutoCloseable {
            private final ClientLevel level;
            private final Vec3 cameraPosition;
            private final BlockStateModelSet modelSet;
            private final FluidStateModelSet fluidModelSet;
            private final BlockColors blockColors;
            private final int renderDistanceChunks;
            private final List<BlockPos> sectionOrigins;
            private final List<BlockPos> windowOrigins;
            private final List<SectionGeometry> sections = new ArrayList<>();
            private final List<CompletableFuture<SectionGeometry>> pendingSections = new ArrayList<>();
            private final RayTracingPbrMaterials pbrMaterials;
            private final boolean ownsPbrMaterials;
            private int cursor;
            private int compiledMeshSections;
            private int sodiumMeshSections;
            private int sodiumHybridFluidSections;
            private int cpuFallbackSections;
            private int fluidSections;
            private boolean closed;

            private CaptureSession(
                ClientLevel level,
                Camera camera,
                BlockStateModelSet modelSet,
                FluidStateModelSet fluidModelSet,
                BlockColors blockColors,
                int renderDistanceChunks,
                List<BlockPos> sectionOrigins,
                List<BlockPos> windowOrigins,
                RayTracingPbrMaterials pbrMaterials,
                boolean ownsPbrMaterials
            ) {
                this.level = level;
                this.cameraPosition = camera.position();
                this.modelSet = modelSet;
                this.fluidModelSet = fluidModelSet;
                this.blockColors = blockColors;
                this.renderDistanceChunks = renderDistanceChunks;
                this.sectionOrigins = List.copyOf(sectionOrigins);
                this.windowOrigins = List.copyOf(windowOrigins);
                this.pbrMaterials = pbrMaterials;
                this.ownsPbrMaterials = ownsPbrMaterials;
                LOGGER.info("RTest queued incremental capture of {} sections within {} chunks", this.sectionOrigins.size(), renderDistanceChunks);
            }

            public static CaptureSession begin(
                ClientLevel level,
                ResourceManager resourceManager,
                Camera camera,
                BlockStateModelSet modelSet,
                FluidStateModelSet fluidModelSet,
                BlockColors blockColors,
                int renderDistanceChunks
            ) {
                List<BlockPos> windowOrigins = requestedSectionOrigins(level, camera, renderDistanceChunks);
                return new CaptureSession(
                    level,
                    camera,
                    modelSet,
                    fluidModelSet,
                    blockColors,
                    renderDistanceChunks,
                    captureSectionOrigins(level, windowOrigins),
                    windowOrigins,
                    new RayTracingPbrMaterials(resourceManager),
                    true
                );
            }

            static CaptureSession beginShared(
                ClientLevel level,
                Camera camera,
                BlockStateModelSet modelSet,
                FluidStateModelSet fluidModelSet,
                BlockColors blockColors,
                int renderDistanceChunks,
                List<BlockPos> sectionOrigins,
                List<BlockPos> windowOrigins,
                RayTracingPbrMaterials pbrMaterials
            ) {
                return new CaptureSession(
                    level,
                    camera,
                    modelSet,
                    fluidModelSet,
                    blockColors,
                    renderDistanceChunks,
                    sectionOrigins,
                    windowOrigins,
                    pbrMaterials,
                    false
                );
            }

            /** Captures at most {@code sectionBudget} sections on this call. */
            public boolean step(int sectionBudget) {
                return step(sectionBudget, Long.MAX_VALUE);
            }

            /** Captures up to {@code sectionBudget} sections within {@code timeBudgetNanos}. */
            public boolean step(int sectionBudget, long timeBudgetNanos) {
                if (this.closed) {
                    throw new IllegalStateException("Scene capture session is closed");
                }
                if (sectionBudget <= 0) {
                    throw new IllegalArgumentException("Section capture budget must be positive");
                }
                long startedNanos = System.nanoTime();
                int end = Math.min(this.sectionOrigins.size(), this.cursor + sectionBudget);
                while (this.cursor < end) {
                    BlockPos origin = this.sectionOrigins.get(this.cursor++);
                    LevelChunkSection capturedSection = section(this.level, origin);
                    boolean dirtyIncremental = !this.ownsPbrMaterials && this.sectionOrigins.size() <= 32 && capturedSection != null;
                    CompiledSectionMeshCache.CompiledMesh compiled = dirtyIncremental ? null : CompiledSectionMeshCache.get(origin);
                    SodiumTerrainMeshCache.Mesh sodium = SodiumTerrainMeshCache.get(origin);
                    boolean fluidEnabled = RayTracingClientConfig.INSTANCE.fluidRtEnabled.get();
                    boolean containsFluid = fluidEnabled
                        && capturedSection != null
                        && capturedSection.hasFluid();
                    boolean pbrNeedsSpriteCapture = RayTracingClientConfig.INSTANCE.pbrTerrainCpuCaptureEnabled.get();
                    // Vanilla's compiled mesh has only a render-layer bit; it cannot carry the
                    // block/biome tint and IOR needed by colored glass. Rewalk glass sections so
                    // the CPU path emits the complete optical material instead of the generic
                    // translucent fallback used by CompiledSectionMeshCache.
                    // These checks cannot change the source selection while sprite-aware PBR
                    // capture is enabled, so skip the extra section scans in that mode.
                    boolean hasGlass = !pbrNeedsSpriteCapture
                        && capturedSection != null
                        && containsGlass(capturedSection);
                    boolean containsEmitter;
                    if (pbrNeedsSpriteCapture) {
                        containsEmitter = false;
                    } else {
                        containsEmitter = capturedSection != null
                            && containsEmissiveBlock(capturedSection);
                    }
                    // MeshData contains UVs but no sprite/material identity. Once PBR is enabled,
                    // using it would silently discard companion maps for ordinary terrain. Keep
                    // the sprite-aware CPU path as the correctness default; the opt-out is an
                    // explicit performance trade-off for users who accept neutral PBR defaults.
                    // Compiled MeshData has no block identity for vegetation lighting.
                    boolean containsVegetation = !pbrNeedsSpriteCapture && capturedSection != null
                        && capturedSection.maybeHas(state -> RayTracingVegetation.kind(
                            BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath(),
                            state.is(BlockTags.LEAVES)) != 0);
                    CompiledSectionMeshCache.CompiledMesh source = pbrNeedsSpriteCapture
                        || containsFluid || hasGlass || containsEmitter || containsVegetation
                        ? null : compiled;
                    if (sodium != null && (capturedSection == null || !fluidEnabled || !capturedSection.hasFluid())) {
                        this.sodiumMeshSections++;
                        final SodiumTerrainMeshCache.Mesh sodiumMesh = sodium;
                        final RayTracingPbrMaterials pbr = this.pbrMaterials;
                        this.pendingSections.add(CompletableFuture.supplyAsync(
                            () -> captureSodiumSection(origin, sodiumMesh, pbr), SECTION_WORKERS));
                    } else if (source != null) {
                        this.compiledMeshSections++;
                        final CompiledSectionMeshCache.CompiledMesh compiledMesh = source;
                        this.pendingSections.add(CompletableFuture.supplyAsync(
                            () -> new SectionGeometry(origin.getX(), origin.getY(), origin.getZ(),
                                compiledMesh.vertices, compiledMesh.materialData),
                            SECTION_WORKERS));
                    } else {
                        SectionGeometry section = captureSection(
                            this.level, this.modelSet, this.fluidModelSet, this.blockColors,
                            this.pbrMaterials, origin, capturedSection, null, fluidEnabled,
                            capturedSection != null ? sodium : null);
                        if (containsFluid) {
                            this.fluidSections++;
                        }
                        if (sodium != null && capturedSection != null) {
                            this.sodiumMeshSections++;
                            if (containsFluid) this.sodiumHybridFluidSections++;
                        } else {
                            this.cpuFallbackSections++;
                        }
                        if (section != null) {
                            this.sections.add(section);
                        }
                    }
                    if (timeBudgetNanos != Long.MAX_VALUE
                            && System.nanoTime() - startedNanos >= timeBudgetNanos) {
                        break;
                    }
                }
                return this.isComplete();
            }

            public boolean isComplete() {
                return this.cursor >= this.sectionOrigins.size();
            }

            public int processedSections() {
                return this.cursor;
            }

            public int totalSections() {
                return this.sectionOrigins.size();
            }

            /** The requested window, including sections that captured as empty. */
            List<BlockPos> sectionOrigins() {
                return this.sectionOrigins;
            }

            /** The requested loaded-chunk window, including empty sections. */
            List<BlockPos> windowOrigins() {
                return this.windowOrigins;
            }

            public int renderDistanceChunks() {
                return this.renderDistanceChunks;
            }

            public SceneGeometry build() {
                return buildInternal(true);
            }

            SceneGeometry buildPartial() {
                return buildInternal(false);
            }

            private SceneGeometry buildInternal(boolean allowFallback) {
                if (!this.isComplete()) {
                    throw new IllegalStateException("Scene capture is not complete");
                }
                if (this.closed) {
                    throw new IllegalStateException("Scene capture session is closed");
                }
                if (!this.pendingSections.isEmpty()) {
                    for (CompletableFuture<SectionGeometry> future : this.pendingSections) {
                        SectionGeometry built = future.join();
                        if (built != null) {
                            this.sections.add(built);
                        }
                    }
                    this.pendingSections.clear();
                }
                if (allowFallback && this.sections.isEmpty()) {
                    addFallbackGeometry(this.sections, this.cameraPosition);
                }
                // A partial capture is only a section delta consumed by replaceSections(); it
                // never needs scene-wide arrays or the static PBR table.
                LOGGER.info("RTest terrain reuse: capture={} processed={} sodium={} hybridFluid={} compiled={} cpu={}; {}",
                    allowFallback ? "full" : "incremental", this.cursor, this.sodiumMeshSections,
                    this.sodiumHybridFluidSections, this.compiledMeshSections, this.cpuFallbackSections,
                    SodiumTerrainMeshCache.diagnostics());
                if (!allowFallback) {
                    return new SceneGeometry(
                        this.sections,
                        new float[0],
                        new float[0],
                        new int[0],
                        0,
                        this.renderDistanceChunks,
                        this.cameraPosition.x,
                        this.cameraPosition.y,
                        this.cameraPosition.z,
                        true,
                        NEXT_REVISION.incrementAndGet(),
                        false,
                        false
                    );
                }
                int[] pbrData = this.pbrMaterials.packedData();
                LOGGER.info("RTest loaded {} PBR companion texture sets during scene capture", this.pbrMaterials.loadedMapCount());
                LOGGER.info("RTest scene capture used {} compiled MeshData sections and {} CPU fallback sections",
                    this.compiledMeshSections, this.cpuFallbackSections);
                LOGGER.info("RTest scene capture reused {} sprite-aware Sodium sections", this.sodiumMeshSections);
                if (this.fluidSections > 0) {
                    LOGGER.info("RTest fluid capture inspected {} sections; fluid-aware CPU path={} (fallback={})",
                        this.fluidSections, RayTracingClientConfig.INSTANCE.fluidRtEnabled.get(),
                        !RayTracingClientConfig.INSTANCE.fluidRtEnabled.get());
                }
                var origin = this.cameraPosition;
                return new SceneGeometry(
                    this.sections,
                    new float[0],
                    new float[0],
                    pbrData,
                    sectionTriangleCount(this.sections),
                    this.renderDistanceChunks,
                    origin.x,
                    origin.y,
                    origin.z,
                    !allowFallback,
                    NEXT_REVISION.incrementAndGet(),
                    allowFallback,
                    false
                );
            }

            @Override
            public void close() {
                if (!this.closed) {
                    this.closed = true;
                    for (CompletableFuture<SectionGeometry> future : this.pendingSections) {
                        future.cancel(false);
                    }
                    this.pendingSections.clear();
                    this.sections.clear();
                    if (this.ownsPbrMaterials) {
                        this.pbrMaterials.close();
                    }
                }
            }
        }

        static SceneGeometry fromVoxelSections(
                List<SectionGeometry> sections,
                Vec3 cameraPosition,
                int renderDistanceChunks,
                RayTracingPbrMaterials pbrMaterials) {
            Map<Long, SectionGeometry> unique = new LinkedHashMap<>(sections.size());
            for (SectionGeometry sec : sections) {
                unique.put(sectionOriginKey(sec), sec);
            }
            List<SectionGeometry> copy = new ArrayList<>(unique.values());
            if (copy.isEmpty()) {
                addFallbackGeometry(copy, cameraPosition);
            }
            int[] pbrData = pbrMaterials != null ? pbrMaterials.packedData() : new int[0];
            return new SceneGeometry(
                copy,
                new float[0],
                new float[0],
                pbrData,
                sectionTriangleCount(copy),
                renderDistanceChunks,
                cameraPosition.x,
                cameraPosition.y,
                cameraPosition.z,
                false,
                NEXT_REVISION.incrementAndGet(),
                true,
                false);
        }

        static SceneGeometry fromVoxelDelta(
                List<SectionGeometry> sections,
                Vec3 cameraPosition,
                int renderDistanceChunks) {
            Map<Long, SectionGeometry> unique = new LinkedHashMap<>(sections.size());
            for (SectionGeometry sec : sections) {
                unique.put(sectionOriginKey(sec), sec);
            }
            return new SceneGeometry(
                new ArrayList<>(unique.values()),
                new float[0],
                new float[0],
                new int[0],
                0,
                renderDistanceChunks,
                cameraPosition.x,
                cameraPosition.y,
                cameraPosition.z,
                true,
                NEXT_REVISION.incrementAndGet(),
                false,
                false);
        }

        public static SceneGeometry capture(
            ClientLevel level,
            ResourceManager resourceManager,
            Camera camera,
            BlockStateModelSet modelSet,
            FluidStateModelSet fluidModelSet,
            BlockColors blockColors,
            int renderDistanceChunks
        ) {
            try (CaptureSession session = CaptureSession.begin(
                level, resourceManager, camera, modelSet, fluidModelSet, blockColors, renderDistanceChunks)) {
                while (!session.step(Math.max(1, session.totalSections()))) {
                    // Synchronous compatibility wrapper for the smoke-test API.
                }
                return session.build();
            }
        }

        private static boolean containsEmissiveBlock(LevelChunkSection section) {
            return section.maybeHas(state -> state.getLightEmission() > 0);
        }

        private static boolean containsGlass(LevelChunkSection section) {
            return section.maybeHas(state -> {
                var key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                return key != null && key.getPath().contains("glass");
            });
        }

        private static LevelChunkSection section(ClientLevel level, BlockPos sectionOrigin) {
            LevelChunk chunk = level.getChunkSource().getChunk(
                sectionOrigin.getX() >> 4,
                sectionOrigin.getZ() >> 4,
                ChunkStatus.FULL,
                false);
            if (chunk == null) {
                return null;
            }
            int sectionIndex = level.getSectionIndexFromSectionY(sectionOrigin.getY() >> 4);
            LevelChunkSection[] sections = chunk.getSections();
            return sectionIndex >= 0 && sectionIndex < sections.length ? sections[sectionIndex] : null;
        }

        private static SectionGeometry captureSection(
            ClientLevel level,
            BlockStateModelSet modelSet,
            FluidStateModelSet fluidModelSet,
            BlockColors blockColors,
            RayTracingPbrMaterials pbrMaterials,
            BlockPos sectionOrigin,
            LevelChunkSection capturedSection,
            CompiledSectionMeshCache.CompiledMesh compiled,
            boolean fluidRtEnabled,
            SodiumTerrainMeshCache.Mesh sodium
        ) {
            if (sodium != null && (capturedSection == null || !fluidRtEnabled || !capturedSection.hasFluid())) {
                return captureSodiumSection(sectionOrigin, sodium, pbrMaterials);
            }
            if (compiled != null) {
                return new SectionGeometry(
                    sectionOrigin.getX(), sectionOrigin.getY(), sectionOrigin.getZ(),
                    compiled.vertices, compiled.materialData);
            }
            if (capturedSection == null) {
                return null;
            }
            FloatAccumulator sectionVertices = new FloatAccumulator();
            FloatAccumulator sectionMaterialData = new FloatAccumulator();
            if (sodium != null) appendSodiumBlocks(sectionVertices, sectionMaterialData, sectionOrigin, sodium, pbrMaterials);
            List<BlockStateModelPart> parts = new ArrayList<>();
            // Reuse mutable block and neighbor positions plus one RandomSource per Section,
            // avoiding millions of short-lived BlockPos allocations in the face-culling loop.
            BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos();
            BlockPos.MutableBlockPos neighborPosition = new BlockPos.MutableBlockPos();
            RandomSource random = RandomSource.create();
            for (int localX = 0; localX < 16; localX++) {
                int x = sectionOrigin.getX() + localX;
                for (int localY = 0; localY < 16; localY++) {
                    int y = sectionOrigin.getY() + localY;
                    for (int localZ = 0; localZ < 16; localZ++) {
                        int z = sectionOrigin.getZ() + localZ;
                        position.set(x, y, z);
                        // This section is already resolved once for fluid/material admission.
                        // Read its palette directly instead of routing all 4096 positions through
                        // ClientLevel's chunk lookup on every capture.
                        BlockState state = capturedSection.getBlockState(localX, localY, localZ);
                        FluidState fluidState = state.getFluidState();
                        if (fluidRtEnabled && !fluidState.isEmpty()) {
                            addFluidGeometry(sectionVertices, sectionMaterialData, sectionOrigin, level, fluidModelSet, position, state, fluidState);
                        }
                        // The Sodium component contains all ordinary blocks, including those
                        // with waterlogging. Only reconstruct fluids in a hybrid section.
                        if (sodium != null || state.getRenderShape() != RenderShape.MODEL) {
                            continue;
                        }
                        // Fast-path interior neighbors directly from the already-resolved section
                        // palette instead of routing 6x4096 neighbor lookups through ClientLevel.
                        boolean interior = localX > 0 && localX < 15
                            && localY > 0 && localY < 15
                            && localZ > 0 && localZ < 15;
                        Direction[] directions = Direction.values();
                        BlockState[] neighbors = new BlockState[directions.length];
                        boolean anyFaceVisible = false;
                        for (int d = 0; d < directions.length; d++) {
                            Direction direction = directions[d];
                            BlockState neighbor;
                            if (interior) {
                                neighbor = capturedSection.getBlockState(
                                    localX + direction.getStepX(),
                                    localY + direction.getStepY(),
                                    localZ + direction.getStepZ());
                            } else {
                                neighborPosition.set(x + direction.getStepX(),
                                    y + direction.getStepY(), z + direction.getStepZ());
                                neighbor = level.getBlockState(neighborPosition);
                            }
                            neighbors[d] = neighbor;
                            if (Block.shouldRenderFace(level, position, state, neighbor, direction)) {
                                anyFaceVisible = true;
                            }
                        }
                        if (!anyFaceVisible && state.canOcclude() && state.isSolidRender()) {
                            continue;
                        }
                        BlockStateModel model = modelSet.get(state);
                        parts.clear();
                        // setSeed matches RandomSource.create(seed) while reusing one instance.
                        random.setSeed(state.getSeed(position));
                        model.collectParts(level, position, state, random, parts);
                        boolean modelHasAuthoredEmission = RayTracingModelEmission.hasAuthoredEmission(parts);
                        for (BlockStateModelPart part : parts) {
                            for (int d = 0; d < directions.length; d++) {
                                Direction direction = directions[d];
                                if (!Block.shouldRenderFace(level, position, state, neighbors[d], direction)) {
                                    continue;
                                }
                                addQuads(sectionVertices, sectionMaterialData, sectionOrigin, position, state,
                                    part.getQuads(direction), pbrMaterials, blockColors, level, modelHasAuthoredEmission);
                            }
                            addQuads(sectionVertices, sectionMaterialData, sectionOrigin, position, state,
                                part.getQuads(null), pbrMaterials, blockColors, level, modelHasAuthoredEmission);
                        }
                    }
                }
            }
            if (sectionVertices.size() == 0) {
                return null;
            }
            return SectionGeometry.takeOwnership(
                sectionOrigin.getX(), sectionOrigin.getY(), sectionOrigin.getZ(),
                toFloatArray(sectionVertices), toFloatArray(sectionMaterialData));
        }

        /** Reuses Sodium's transformed geometry and pre-lighting tint with RTest's material ABI. */
        static SectionGeometry captureSodiumSection(BlockPos origin, SodiumTerrainMeshCache.Mesh mesh,
                                                     RayTracingPbrMaterials pbrMaterials) {
            FloatAccumulator vertices = new FloatAccumulator();
            FloatAccumulator materials = new FloatAccumulator();
            appendSodiumBlocks(vertices, materials, origin, mesh, pbrMaterials);
            return vertices.size() == 0 ? null : SectionGeometry.takeOwnership(
                origin.getX(), origin.getY(), origin.getZ(), vertices.toArray(), materials.toArray());
        }

        private static void appendSodiumBlocks(FloatAccumulator vertices, FloatAccumulator materials,
                                                BlockPos origin, SodiumTerrainMeshCache.Mesh mesh,
                                                RayTracingPbrMaterials pbrMaterials) {
            SodiumTerrainMeshCache.PrimitiveQuads primitives = mesh.primitives();
            if (primitives != null) {
                Direction[] directions = Direction.values();
                for (int q = 0; q < primitives.count; q++) {
                    BlockState state = primitives.states[q];
                    net.minecraft.client.renderer.texture.TextureAtlasSprite sprite = primitives.sprites[q];
                    byte flags = primitives.flags[q];
                    boolean layerTranslucent = (flags & 1) != 0;
                    boolean authoredEmission = (flags & 2) != 0;
                    int emission = (flags >>> 2) & 0xF;
                    String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
                    boolean translucent = layerTranslucent || name.contains("glass") || name.contains("water");
                    MaterialProperties properties = materialProperties(state, layerTranslucent, emission, authoredEmission);
                    int faceIdx = primitives.faces[q];
                    Direction direction = faceIdx >= 0 && faceIdx < directions.length ? directions[faceIdx] : null;
                    int p = q * 12;
                    int u = q * 8;
                    addOrientedTriangleRaw(vertices, materials, origin, origin,
                        primitives.positions[p], primitives.positions[p + 1], primitives.positions[p + 2],
                        primitives.positions[p + 3], primitives.positions[p + 4], primitives.positions[p + 5],
                        primitives.positions[p + 6], primitives.positions[p + 7], primitives.positions[p + 8],
                        direction, primitives.triangleColor(q, 0, 1, 2), properties, translucent, !translucent,
                        sprite, pbrMaterials,
                        primitives.uvs[u], primitives.uvs[u + 1],
                        primitives.uvs[u + 2], primitives.uvs[u + 3],
                        primitives.uvs[u + 4], primitives.uvs[u + 5]);
                    addOrientedTriangleRaw(vertices, materials, origin, origin,
                        primitives.positions[p], primitives.positions[p + 1], primitives.positions[p + 2],
                        primitives.positions[p + 6], primitives.positions[p + 7], primitives.positions[p + 8],
                        primitives.positions[p + 9], primitives.positions[p + 10], primitives.positions[p + 11],
                        direction, primitives.triangleColor(q, 0, 2, 3), properties, translucent, !translucent,
                        sprite, pbrMaterials,
                        primitives.uvs[u], primitives.uvs[u + 1],
                        primitives.uvs[u + 4], primitives.uvs[u + 5],
                        primitives.uvs[u + 6], primitives.uvs[u + 7]);
                }
            }
            for (var captured : mesh.quads()) {
                BakedQuad quad = captured.geometry();
                BlockState state = captured.state();
                String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
                boolean translucent = quad.materialInfo().layer().translucent()
                    || name.contains("glass") || name.contains("water");
                MaterialProperties properties = materialProperties(state, quad, captured.modelHasAuthoredEmission());
                // Positions already include Sodium's section-local model offset. The block
                // position is the section origin so it is not applied a second time.
                addOrientedTriangle(vertices, materials, origin, origin,
                    quad.position0(), quad.position1(), quad.position2(), quad.direction(),
                    captured.triangleColor(0, 1, 2), properties, translucent, !translucent,
                    quad, pbrMaterials, 0, 1, 2);
                addOrientedTriangle(vertices, materials, origin, origin,
                    quad.position0(), quad.position2(), quad.position3(), quad.direction(),
                    captured.triangleColor(0, 2, 3), properties, translucent, !translucent,
                    quad, pbrMaterials, 0, 2, 3);
            }
        }

        private static void addFallbackGeometry(List<SectionGeometry> sections, Vec3 cameraPosition) {
            sections.add(fallbackGeometry(cameraPosition));
        }

        private static SectionGeometry fallbackGeometry(Vec3 cameraPosition) {
            BlockPos fallbackOrigin = new BlockPos(
                (int)Math.floor(cameraPosition.x / 16.0) * 16,
                (int)Math.floor(cameraPosition.y / 16.0) * 16,
                (int)Math.floor(cameraPosition.z / 16.0) * 16);
            FloatAccumulator fallbackVertices = new FloatAccumulator();
            FloatAccumulator fallbackMaterials = new FloatAccumulator();
            fallbackVertices.add(-1.0F); fallbackVertices.add(-1.0F); fallbackVertices.add(4.0F);
            fallbackVertices.add(1.0F); fallbackVertices.add(-1.0F); fallbackVertices.add(4.0F);
            fallbackVertices.add(0.0F); fallbackVertices.add(1.0F); fallbackVertices.add(4.0F);
            addMaterial(fallbackMaterials, 0x808080, 0.0F, 0.0F, -1.0F);
            return SectionGeometry.takeOwnership(
                fallbackOrigin.getX(), fallbackOrigin.getY(), fallbackOrigin.getZ(),
                toFloatArray(fallbackVertices), toFloatArray(fallbackMaterials));
        }

        /** Origins that are cheap to capture: loaded sections containing at least one block. */
        static List<BlockPos> loadedSectionOrigins(ClientLevel level, Camera camera, int renderDistanceChunks) {
            return collectSectionOrigins(level, camera, renderDistanceChunks, true);
        }

        /** Membership for the requested window, including loaded-but-empty sections. */
        static List<BlockPos> requestedSectionOrigins(ClientLevel level, Camera camera, int renderDistanceChunks) {
            return collectSectionOrigins(level, camera, renderDistanceChunks, false);
        }

        private static List<BlockPos> captureSectionOrigins(ClientLevel level, List<BlockPos> windowOrigins) {
            List<BlockPos> origins = new ArrayList<>();
            Map<Long, LevelChunk> chunks = new HashMap<>();
            for (BlockPos origin : windowOrigins) {
                long chunkKey = new net.minecraft.world.level.ChunkPos(
                    origin.getX() >> 4, origin.getZ() >> 4).pack();
                LevelChunk chunk = chunks.computeIfAbsent(chunkKey, ignored -> level.getChunkSource().getChunk(
                    origin.getX() >> 4, origin.getZ() >> 4, ChunkStatus.FULL, false));
                if (chunk == null) {
                    continue;
                }
                int sectionIndex = level.getSectionIndexFromSectionY(origin.getY() >> 4);
                LevelChunkSection[] sections = chunk.getSections();
                if (sectionIndex >= 0 && sectionIndex < sections.length
                    && !sections[sectionIndex].hasOnlyAir()) {
                    origins.add(origin);
                }
            }
            return origins;
        }

        private static List<BlockPos> collectSectionOrigins(
            ClientLevel level, Camera camera, int renderDistanceChunks, boolean nonEmptyOnly) {
            int cameraChunkX = (int)Math.floor(camera.position().x / 16.0);
            int cameraChunkZ = (int)Math.floor(camera.position().z / 16.0);
            List<BlockPos> origins = new ArrayList<>();
            int radius = Math.max(2, renderDistanceChunks);
            for (int chunkX = cameraChunkX - radius; chunkX <= cameraChunkX + radius; chunkX++) {
                for (int chunkZ = cameraChunkZ - radius; chunkZ <= cameraChunkZ + radius; chunkZ++) {
                    LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                    if (chunk == null) {
                        continue;
                    }
                    LevelChunkSection[] sections = chunk.getSections();
                    for (int index = 0; index < sections.length; index++) {
                        if (nonEmptyOnly && sections[index].hasOnlyAir()) {
                            continue;
                        }
                        int sectionY = level.getSectionYFromSectionIndex(index);
                        origins.add(new BlockPos(chunkX * 16, sectionY * 16, chunkZ * 16));
                    }
                }
            }
            return origins;
        }


        private static float[] toFloatArray(FloatAccumulator values) {
            return values.toArray();
        }

        private record FluidVertex(float x, float y, float z, float u, float v) {
        }

        private static void addFluidGeometry(
            FloatAccumulator vertices,
            FloatAccumulator materialData,
            BlockPos sectionOrigin,
            ClientLevel level,
            FluidStateModelSet fluidModelSet,
            BlockPos blockPos,
            BlockState blockState,
            FluidState fluidState
        ) {
            Fluid fluid = fluidState.getType();
            FluidModel model = fluidModelSet.get(fluidState);
            if (model == null) {
                return;
            }
            BlockState aboveState = level.getBlockState(blockPos.above());
            BlockState belowState = level.getBlockState(blockPos.below());
            FluidState aboveFluid = aboveState.getFluidState();
            FluidState belowFluid = belowState.getFluidState();
            float height = fluidHeight(level, fluid, blockPos);
            if (height < 0.0F) {
                return;
            }
            float north = fluidHeight(level, fluid, blockPos.north());
            float south = fluidHeight(level, fluid, blockPos.south());
            float west = fluidHeight(level, fluid, blockPos.west());
            float east = fluidHeight(level, fluid, blockPos.east());
            float northWest = averageFluidHeight(level, fluid, height, north, west, blockPos.north().west());
            float northEast = averageFluidHeight(level, fluid, height, north, east, blockPos.north().east());
            float southWest = averageFluidHeight(level, fluid, height, south, west, blockPos.south().west());
            float southEast = averageFluidHeight(level, fluid, height, south, east, blockPos.south().east());
            int tint = model.fluidTintSource() == null
                ? 0xFFFFFF
                : model.fluidTintSource().colorInWorld(fluidState, blockState, level, blockPos) & 0xFFFFFF;
            MaterialProperties properties = fluidMaterialProperties(fluid);
            TextureAtlasSprite still = model.stillMaterial().sprite();
            TextureAtlasSprite flowing = model.flowingMaterial().sprite();

            boolean renderBottom = !fluid.isSame(belowFluid.getType())
                && !fluidFaceOccludedByNeighbor(Direction.DOWN, height,
                    belowState.getFaceOcclusionShape(Direction.UP));
            float bottomOffset = renderBottom ? 0.001F : 0.0F;
            if (!fluid.isSame(aboveFluid.getType())
                    && !fluidFaceOccludedByNeighbor(Direction.UP,
                        Math.min(Math.min(northWest, southWest), Math.min(southEast, northEast)),
                        aboveState.getFaceOcclusionShape(Direction.DOWN))) {
                // Match vanilla's inset; a full-height corner must not coincide with the
                // underside of a neighboring glass/slab face and swallow that interface.
                northWest -= 0.001F;
                northEast -= 0.001F;
                southWest -= 0.001F;
                southEast -= 0.001F;
                Vec3 flow = fluidState.getFlow(level, blockPos);
                TextureAtlasSprite topSprite = flow.x == 0.0 && flow.z == 0.0 ? still : flowing;
                float[] topUv = FluidGeometryCapture.topUv(flow.x, flow.z);
                addFluidQuad(
                    vertices,
                    materialData,
                    sectionOrigin,
                    blockPos,
                    new FluidVertex(0.0F, northWest, 0.0F, topSprite.getU(topUv[0]), topSprite.getV(topUv[1])),
                    new FluidVertex(0.0F, southWest, 1.0F, topSprite.getU(topUv[2]), topSprite.getV(topUv[3])),
                    new FluidVertex(1.0F, southEast, 1.0F, topSprite.getU(topUv[4]), topSprite.getV(topUv[5])),
                    new FluidVertex(1.0F, northEast, 0.0F, topSprite.getU(topUv[6]), topSprite.getV(topUv[7])),
                    tint,
                    Float.NaN,
                    Float.NaN,
                    Float.NaN,
                    properties
                );
            }

            if (renderBottom) {
                addFluidQuad(
                    vertices,
                    materialData,
                    sectionOrigin,
                    blockPos,
                    new FluidVertex(0.0F, bottomOffset, 0.0F, still.getU0(), still.getV0()),
                    new FluidVertex(1.0F, bottomOffset, 0.0F, still.getU1(), still.getV0()),
                    new FluidVertex(1.0F, bottomOffset, 1.0F, still.getU1(), still.getV1()),
                    new FluidVertex(0.0F, bottomOffset, 1.0F, still.getU0(), still.getV1()),
                    tint,
                    0.0F,
                    -1.0F,
                    0.0F,
                    properties
                );
            }

            for (Direction direction : Direction.Plane.HORIZONTAL) {
                BlockPos neighborPos = blockPos.relative(direction);
                // Do not emit vertical water walls facing unloaded chunks where LOD terrain continues.
                if (!level.getChunkSource().hasChunk(neighborPos.getX() >> 4, neighborPos.getZ() >> 4)) {
                    continue;
                }
                BlockState neighborState = level.getBlockState(neighborPos);
                if (!FluidRenderer.shouldRenderFace(fluidState, blockState, direction, neighborState)) {
                    continue;
                }
                float h0 = switch (direction) {
                    case NORTH -> northWest;
                    case SOUTH -> southEast;
                    case WEST -> southWest;
                    case EAST -> northEast;
                    default -> throw new AssertionError(direction);
                };
                float h1 = switch (direction) {
                    case NORTH -> northEast;
                    case SOUTH -> southWest;
                    case WEST -> northWest;
                    case EAST -> southEast;
                    default -> throw new AssertionError(direction);
                };
                if (fluidFaceOccludedByNeighbor(direction, Math.max(h0, h1),
                        neighborState.getFaceOcclusionShape(direction.getOpposite()))) {
                    continue;
                }
                FluidVertex v0;
                FluidVertex v1;
                FluidVertex v2;
                FluidVertex v3;
                switch (direction) {
                    case NORTH -> {
                        v0 = new FluidVertex(0.0F, h0, 0.001F, flowing.getU(0.0F), flowing.getV((1.0F - h0) * 0.5F));
                        v1 = new FluidVertex(1.0F, h1, 0.001F, flowing.getU(0.5F), flowing.getV((1.0F - h1) * 0.5F));
                        v2 = new FluidVertex(1.0F, bottomOffset, 0.001F, flowing.getU(0.5F), flowing.getV(0.5F));
                        v3 = new FluidVertex(0.0F, bottomOffset, 0.001F, flowing.getU(0.0F), flowing.getV(0.5F));
                    }
                    case SOUTH -> {
                        v0 = new FluidVertex(1.0F, h0, 0.999F, flowing.getU(0.0F), flowing.getV((1.0F - h0) * 0.5F));
                        v1 = new FluidVertex(0.0F, h1, 0.999F, flowing.getU(0.5F), flowing.getV((1.0F - h1) * 0.5F));
                        v2 = new FluidVertex(0.0F, bottomOffset, 0.999F, flowing.getU(0.5F), flowing.getV(0.5F));
                        v3 = new FluidVertex(1.0F, bottomOffset, 0.999F, flowing.getU(0.0F), flowing.getV(0.5F));
                    }
                    case WEST -> {
                        v0 = new FluidVertex(0.001F, h0, 1.0F, flowing.getU(0.0F), flowing.getV((1.0F - h0) * 0.5F));
                        v1 = new FluidVertex(0.001F, h1, 0.0F, flowing.getU(0.5F), flowing.getV((1.0F - h1) * 0.5F));
                        v2 = new FluidVertex(0.001F, bottomOffset, 0.0F, flowing.getU(0.5F), flowing.getV(0.5F));
                        v3 = new FluidVertex(0.001F, bottomOffset, 1.0F, flowing.getU(0.0F), flowing.getV(0.5F));
                    }
                    case EAST -> {
                        v0 = new FluidVertex(0.999F, h0, 0.0F, flowing.getU(0.0F), flowing.getV((1.0F - h0) * 0.5F));
                        v1 = new FluidVertex(0.999F, h1, 1.0F, flowing.getU(0.5F), flowing.getV((1.0F - h1) * 0.5F));
                        v2 = new FluidVertex(0.999F, bottomOffset, 1.0F, flowing.getU(0.5F), flowing.getV(0.5F));
                        v3 = new FluidVertex(0.999F, bottomOffset, 0.0F, flowing.getU(0.0F), flowing.getV(0.5F));
                    }
                    default -> throw new AssertionError(direction);
                }
                addFluidQuad(vertices, materialData, sectionOrigin, blockPos, v0, v1, v2, v3, tint,
                    direction.getStepX(), direction.getStepY(), direction.getStepZ(), properties);
            }
        }

        private static boolean fluidFaceOccludedByNeighbor(Direction direction, float height, VoxelShape occluder) {
            // Match FluidRenderer's separate neighbor-shape step. shouldRenderFace only
            // checks the fluid identity/overlay policy and the fluid cell's own occlusion.
            if (occluder == Shapes.empty()) {
                return false;
            }
            if (occluder == Shapes.block()) {
                return direction != Direction.UP || height == 1.0F;
            }
            return Shapes.blockOccludes(Shapes.box(0.0, 0.0, 0.0, 1.0, height, 1.0), occluder, direction);
        }

        private static MaterialProperties fluidMaterialProperties(Fluid fluid) {
            var key = BuiltInRegistries.FLUID.getKey(fluid);
            String name = key == null ? "" : key.getPath();
            FluidGeometryCapture.Surface surface = FluidGeometryCapture.surface(name);
            // Fixed fluid radiance predates the configurable block-light scale. Preserve its
            // historical calibration while letting the non-PBR control scale it, including zero.
            float emission = surface.emission()
                * (RayTracingClientConfig.INSTANCE.emissionScale.get().floatValue()
                    / RayTracingEmission.LEGACY_REFERENCE_SCALE);
            return new MaterialProperties(
                surface.roughness(), surface.metallic(), emission, surface.reflectivity(), 0.0F,
                new OpticalProperties(surface.ior(), surface.absorptionR(), surface.absorptionG(),
                    surface.absorptionB(), surface.opacity(), 0.0F));
        }

        private static float fluidHeight(ClientLevel level, Fluid fluid, BlockPos pos) {
            if (!level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
                // Treat unloaded neighbor chunks as neutral so ocean edges stay flat at 8/9
                // instead of dipping down toward air at the native/LOD seam.
                return -1.0F;
            }
            BlockState state = level.getBlockState(pos);
            FluidState fluidState = state.getFluidState();
            if (fluid.isSame(fluidState.getType())) {
                return fluid.isSame(level.getFluidState(pos.above()).getType()) ? 1.0F : fluidState.getOwnHeight();
            }
            return state.isSolid() ? -1.0F : 0.0F;
        }

        private static float averageFluidHeight(ClientLevel level, Fluid fluid, float self, float first, float second, BlockPos corner) {
            if (self >= 1.0F || first >= 1.0F || second >= 1.0F) return 1.0F;
            // Native FluidRenderer queries the diagonal only when a horizontal neighbor has fluid.
            float cornerHeight = first > 0.0F || second > 0.0F ? fluidHeight(level, fluid, corner) : -1.0F;
            return FluidGeometryCapture.cornerHeight(self, first, second, cornerHeight);
        }

        private static void addFluidQuad(
            FloatAccumulator vertices,
            FloatAccumulator materialData,
            BlockPos sectionOrigin,
            BlockPos blockPos,
            FluidVertex v0,
            FluidVertex v1,
            FluidVertex v2,
            FluidVertex v3,
            int color,
            float normalX,
            float normalY,
            float normalZ,
            MaterialProperties properties
        ) {
            addFluidTriangle(vertices, materialData, sectionOrigin, blockPos, v0, v1, v2, color, normalX, normalY, normalZ, properties);
            addFluidTriangle(vertices, materialData, sectionOrigin, blockPos, v0, v2, v3, color, normalX, normalY, normalZ, properties);
        }

        private static void addFluidTriangle(
            FloatAccumulator vertices,
            FloatAccumulator materialData,
            BlockPos sectionOrigin,
            BlockPos blockPos,
            FluidVertex v0,
            FluidVertex v1,
            FluidVertex v2,
            int color,
            float normalX,
            float normalY,
            float normalZ,
            MaterialProperties properties
        ) {
            if (Float.isNaN(normalX)) {
                float ax = v1.x() - v0.x();
                float ay = v1.y() - v0.y();
                float az = v1.z() - v0.z();
                float bx = v2.x() - v0.x();
                float by = v2.y() - v0.y();
                float bz = v2.z() - v0.z();
                normalX = ay * bz - az * by;
                normalY = az * bx - ax * bz;
                normalZ = ax * by - ay * bx;
                float length = (float)Math.sqrt(normalX * normalX + normalY * normalY + normalZ * normalZ);
                if (length > 1.0E-5F) {
                    normalX /= length;
                    normalY /= length;
                    normalZ /= length;
                }
            }
            addVertex(vertices, sectionOrigin, blockPos, v0.x(), v0.y(), v0.z());
            addVertex(vertices, sectionOrigin, blockPos, v1.x(), v1.y(), v1.z());
            addVertex(vertices, sectionOrigin, blockPos, v2.x(), v2.y(), v2.z());
            addFluidMaterial(materialData, color, properties, normalX, normalY, normalZ,
                v0.u(), v0.v(), v1.u(), v1.v(), v2.u(), v2.v());
        }

        private static void addFluidMaterial(
            FloatAccumulator materialData,
            int color,
            MaterialProperties properties,
            float normalX,
            float normalY,
            float normalZ,
            float u0,
            float v0,
            float u1,
            float v1,
            float u2,
            float v2
        ) {
            materialData.add(((color >> 16) & 0xff) / 255.0F);
            materialData.add(((color >> 8) & 0xff) / 255.0F);
            materialData.add((color & 0xff) / 255.0F);
            // Tint alpha carries the fluid opacity through the existing material ABI.
            materialData.add(properties.optical().opacity());
            materialData.add(normalX);
            materialData.add(normalY);
            materialData.add(normalZ);
            materialData.add(0.0F);
            materialData.add(u0);
            materialData.add(v0);
            materialData.add(u1);
            materialData.add(v1);
            materialData.add(u2);
            materialData.add(v2);
            materialData.add(0.0F);
            // UV2.w remains the texture-kind flag; lighting.y stores optical dispersion.
            materialData.add(1.0F);
            materialData.add(properties.optical().dispersionScale());
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(properties.roughness());
            materialData.add(properties.metallic());
            materialData.add(properties.emission());
            materialData.add(1.0F + properties.reflectivity());
            materialData.add(properties.optical().absorptionR());
            materialData.add(properties.optical().absorptionG());
            materialData.add(properties.optical().absorptionB());
            materialData.add(properties.optical().ior());
        }

        private static void addQuads(
            FloatAccumulator vertices,
            FloatAccumulator materialData,
            BlockPos sectionOrigin,
            BlockPos blockPos,
            BlockState state,
            List<BakedQuad> quads,
            RayTracingPbrMaterials pbrMaterials,
            BlockColors blockColors,
            ClientLevel level,
            boolean modelHasAuthoredEmission
        ) {
            String blockName = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
            for (BakedQuad quad : quads) {
                // Resource packs can incorrectly classify glass as cutout/solid. The optical
                // material must remain transmissive even when the render-layer metadata lies;
                // otherwise the ray tracer paints the pane but never carries its RGB filter.
                boolean knownTransmissive = blockName.contains("glass") || blockName.contains("water");
                boolean translucent = quad.materialInfo().layer().translucent() || knownTransmissive;
                // Treat every non-translucent quad as alpha-testable. Some Minecraft foliage
                // materials are exposed as SOLID by the model layer even though their atlas
                // sprite contains transparent pixels; the shader still applies the 0.5 cutoff.
                boolean alphaTest = !translucent;
                int tint = 0xFFFFFF;
                MaterialProperties properties = materialProperties(state, quad, modelHasAuthoredEmission);
                int tintIndex = quad.materialInfo().tintIndex();
                if (tintIndex >= 0) {
                    BlockTintSource tintSource = blockColors.getTintSource(state, tintIndex);
                    if (tintSource != null) {
                        tint = tintSource.colorInWorld(state, level, blockPos) & 0xFFFFFF;
                    }
                }
                Vector3fc p0 = quad.position0();
                Vector3fc p1 = quad.position1();
                Vector3fc p2 = quad.position2();
                Vector3fc p3 = quad.position3();
                // FaceBakery normally emits a winding that agrees with direction(), but a
                // resource-pack face rotation can leave those two contracts opposite. The BLAS
                // is intentionally two-sided, while the emissive LightTree derives its normal
                // from the triangle cross product and sampleAreaLight rejects a back-facing
                // emitter. Keep the triangle winding, material normal, UVs and tangent frame in
                // the same orientation so a visible lamp cannot become a zero-power light only
                // because the model was rotated.
                addOrientedTriangle(vertices, materialData, sectionOrigin, blockPos,
                    p0, p1, p2, quad.direction(), tint, properties, translucent, alphaTest,
                    quad, pbrMaterials, 0, 1, 2);
                addOrientedTriangle(vertices, materialData, sectionOrigin, blockPos,
                    p0, p2, p3, quad.direction(), tint, properties, translucent, alphaTest,
                    quad, pbrMaterials, 0, 2, 3);
            }
        }

        private static void addOrientedTriangle(
            FloatAccumulator vertices,
            FloatAccumulator materialData,
            BlockPos sectionOrigin,
            BlockPos blockPos,
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Direction direction,
            int tint,
            MaterialProperties properties,
            boolean translucent,
            boolean alphaTest,
            BakedQuad quad,
            RayTracingPbrMaterials pbrMaterials,
            int uv0Index,
            int uv1Index,
            int uv2Index
        ) {
            long puv0 = quad.packedUV(uv0Index);
            long puv1 = quad.packedUV(uv1Index);
            long puv2 = quad.packedUV(uv2Index);
            addOrientedTriangleRaw(vertices, materialData, sectionOrigin, blockPos,
                p0.x(), p0.y(), p0.z(),
                p1.x(), p1.y(), p1.z(),
                p2.x(), p2.y(), p2.z(),
                direction, tint, properties, translucent, alphaTest,
                quad.materialInfo().sprite(), pbrMaterials,
                UVPair.unpackU(puv0), UVPair.unpackV(puv0),
                UVPair.unpackU(puv1), UVPair.unpackV(puv1),
                UVPair.unpackU(puv2), UVPair.unpackV(puv2));
        }

        private static void addOrientedTriangleRaw(
            FloatAccumulator vertices,
            FloatAccumulator materialData,
            BlockPos sectionOrigin,
            BlockPos blockPos,
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p2x, float p2y, float p2z,
            Direction direction,
            int tint,
            MaterialProperties properties,
            boolean translucent,
            boolean alphaTest,
            net.minecraft.client.renderer.texture.TextureAtlasSprite sprite,
            RayTracingPbrMaterials pbrMaterials,
            float u0, float v0,
            float u1, float v1,
            float u2, float v2
        ) {
            if (direction != null && hasOppositeWinding(p0x, p0y, p0z, p1x, p1y, p1z, p2x, p2y, p2z, direction)) {
                float sx = p1x, sy = p1y, sz = p1z;
                p1x = p2x; p1y = p2y; p1z = p2z;
                p2x = sx; p2y = sy; p2z = sz;
                float su = u1, sv = v1;
                u1 = u2; v1 = v2;
                u2 = su; v2 = sv;
            }
            addVertex(vertices, sectionOrigin, blockPos, p0x, p0y, p0z);
            addVertex(vertices, sectionOrigin, blockPos, p1x, p1y, p1z);
            addVertex(vertices, sectionOrigin, blockPos, p2x, p2y, p2z);
            addMaterialRaw(materialData, tint, properties, translucent, alphaTest, direction,
                sprite, pbrMaterials,
                p0x, p0y, p0z, p1x, p1y, p1z, p2x, p2y, p2z,
                u0, v0, u1, v1, u2, v2);
        }

        private static boolean hasOppositeWinding(float p0x, float p0y, float p0z,
                                                  float p1x, float p1y, float p1z,
                                                  float p2x, float p2y, float p2z,
                                                  Direction direction) {
            float ax = p1x - p0x;
            float ay = p1y - p0y;
            float az = p1z - p0z;
            float bx = p2x - p0x;
            float by = p2y - p0y;
            float bz = p2z - p0z;
            float crossX = ay * bz - az * by;
            float crossY = az * bx - ax * bz;
            float crossZ = ax * by - ay * bx;
            float areaSquared = crossX * crossX + crossY * crossY + crossZ * crossZ;
            if (!(areaSquared > 1.0E-10F) || !Float.isFinite(areaSquared)) {
                return false;
            }
            float directionDot = crossX * direction.getStepX()
                + crossY * direction.getStepY()
                + crossZ * direction.getStepZ();
            return directionDot < 0.0F;
        }

        private static MaterialProperties materialProperties(BlockState state, BakedQuad quad,
                                                             boolean modelHasAuthoredEmission) {
            return materialProperties(state, quad.materialInfo().layer().translucent(),
                quad.materialInfo().lightEmission(), modelHasAuthoredEmission);
        }

        private static MaterialProperties materialProperties(BlockState state, boolean layerTranslucent,
                                                             int quadLightEmission, boolean modelHasAuthoredEmission) {
            String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
            boolean metal = name.contains("iron")
                || name.contains("gold")
                || name.contains("copper")
                || name.contains("netherite")
                || name.contains("anvil");
            boolean translucent = layerTranslucent
                || name.contains("glass") || name.contains("water");
            // Prime treats vanilla glass and water as exact smooth dielectric interfaces. A
            // non-zero GGX lobe turns colored transmission into a noisy optional branch.
            float roughness = translucent ? 0.0F : (metal ? 0.38F : 0.88F);
            float metallic = metal ? 0.72F : 0.0F;
            // Models with authored emission opt into surface-level lighting: a lampshade may
            // share the bulb's atlas without emitting. Legacy/vanilla models with no authored
            // emission still need their world-light fallback (torch, glowstone, lantern, ...).
            int blockLightLevel = RayTracingModelEmission.materialLevel(state.getLightEmission(),
                quadLightEmission, modelHasAuthoredEmission);
            // Block light feeds both the visible glow and the light-tree emitters. The scalar map
            // alone is far below the sun's effective irradiance scale, so an indoor scene renders
            // nearly black next to clipped lamps; emissionScale recalibrates it.
            float emission = RayTracingEmission.fromMinecraftLevel(blockLightLevel)
                * RayTracingClientConfig.INSTANCE.emissionScale.get().floatValue();
            float reflectivity = metal ? 0.72F : 0.04F;
            return new MaterialProperties(roughness, metallic, emission, reflectivity, RayTracingVegetation.kind(name, state.is(BlockTags.LEAVES)), opticalProperties(name, translucent));
        }

        private static OpticalProperties opticalProperties(String name, boolean transmissive) {
            if (name.contains("water")) {
                // RGB absorption: water removes red fastest and preserves blue longest.
                return new OpticalProperties(1.333F, 0.09F, 0.045F, 0.015F, 1.0F, 0.0F);
            }
            if (name.contains("glass")) {
                float absorption = name.contains("stained_glass") ? 0.08F : 0.015F;
                return new OpticalProperties(1.5F, absorption, absorption, absorption, 1.0F, 0.0F);
            }
            return transmissive
                ? new OpticalProperties(1.5F, 0.02F, 0.02F, 0.02F, 1.0F, 0.0F)
                : new OpticalProperties(1.0F, 0.0F, 0.0F, 0.0F, 1.0F, 0.0F);
        }

        private record MaterialProperties(float roughness, float metallic, float emission, float reflectivity, float vegetationKind, OpticalProperties optical) {
        }

        private record OpticalProperties(float ior, float absorptionR, float absorptionG, float absorptionB,
                                         float opacity, float dispersionScale) {
        }

        private static void addMaterialRaw(
            FloatAccumulator materialData,
            int color,
            MaterialProperties properties,
            boolean translucent,
            boolean alphaTest,
            Direction direction,
            net.minecraft.client.renderer.texture.TextureAtlasSprite sprite,
            RayTracingPbrMaterials pbrMaterials,
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p2x, float p2y, float p2z,
            float u0, float v0,
            float u1, float v1,
            float u2, float v2
        ) {
            RayTracingPbrMaterials.Sample pbr = pbrMaterials.sample(sprite, u0, v0, u1, v1, u2, v2);
            // Keep the geometric face normal in the material; GPU PBR sampling applies the normal map per hit.
            float ax = p1x - p0x, ay = p1y - p0y, az = p1z - p0z;
            float bx = p2x - p0x, by = p2y - p0y, bz = p2z - p0z;
            float nx = ay * bz - az * by;
            float ny = az * bx - ax * bz;
            float nz = ax * by - ay * bx;
            float lengthSquared = nx * nx + ny * ny + nz * nz;
            float normalX, normalY, normalZ;
            if (Float.isFinite(lengthSquared) && lengthSquared > 1.0E-20F) {
                float inv = 1.0F / (float)Math.sqrt(lengthSquared);
                normalX = nx * inv;
                normalY = ny * inv;
                normalZ = nz * inv;
            } else if (direction != null) {
                normalX = direction.getStepX();
                normalY = direction.getStepY();
                normalZ = direction.getStepZ();
            } else {
                normalX = 0.0F; normalY = 1.0F; normalZ = 0.0F;
            }
            RayTracingTangent.Frame tangent = RayTracingTangent.fromTriangle(
                p0x, p0y, p0z, p1x, p1y, p1z, p2x, p2y, p2z,
                u0, v0, u1, v1, u2, v2,
                normalX, normalY, normalZ);
            float roughness = pbr.hasSpecular() ? pbr.roughness() : properties.roughness();
            float metallic = pbr.hasSpecular() ? Math.max(properties.metallic(), pbr.metallic()) : properties.metallic();
            float reflectivity = pbr.hasSpecular() ? pbr.reflectivity() : properties.reflectivity();
            float emission = RayTracingPbrMaterials.resolveLightTreeEmission(
                properties.emission(), pbr.emission(), pbr.hasEmission());
            materialData.add(((color >> 16) & 0xff) / 255.0F);
            materialData.add(((color >> 8) & 0xff) / 255.0F);
            materialData.add((color & 0xff) / 255.0F);
            materialData.add(1.0F);
            materialData.add(normalX);
            materialData.add(normalY);
            materialData.add(normalZ);
            // Reserved normal.w: 0 ordinary, 1 thin grass/fern, 2 leaves.
            materialData.add(properties.vegetationKind());
            materialData.add(u0);
            materialData.add(v0);
            materialData.add(u1);
            materialData.add(v1);
            materialData.add(u2);
            materialData.add(v2);
            materialData.add(alphaTest ? 1.0F : 0.0F);
            // UV2.w remains the texture-kind flag; lighting.x stores the UV tangent rotation,
            // lighting.y stores optical dispersion, lighting.z stores tangent handedness, and
            // lighting.w remains the PBR map index.
            materialData.add(1.0F);
            materialData.add(tangent.angle());
            materialData.add(properties.optical().dispersionScale());
            materialData.add(tangent.handedness());
            materialData.add((float)pbr.mapIndex());
            materialData.add(roughness);
            materialData.add(metallic);
            // Surface emission is the CPU-decoded LabPBR _s alpha scalar when authored;
            // vanilla block light remains the fallback. Do not put alpha in lighting metadata.
            materialData.add(emission);
            materialData.add((translucent ? 1.0F : 0.0F) + reflectivity);
            materialData.add(properties.optical().absorptionR());
            materialData.add(properties.optical().absorptionG());
            materialData.add(properties.optical().absorptionB());
            materialData.add(properties.optical().ior());
        }

        private static void addMaterial(FloatAccumulator materialData, int color, float normalX, float normalY, float normalZ) {
            materialData.add(((color >> 16) & 0xff) / 255.0F);
            materialData.add(((color >> 8) & 0xff) / 255.0F);
            materialData.add((color & 0xff) / 255.0F);
            materialData.add(1.0F);
            materialData.add(normalX);
            materialData.add(normalY);
            materialData.add(normalZ);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            // Slot 14 is the alpha-test flag and must not be skipped: the fallback material
            // previously emitted 27 floats, which violates the 28-float per-triangle ABI and
            // makes SectionGeometry construction throw whenever the fallback path runs.
            materialData.add(0.0F);
            // UV2.w remains the texture-kind flag; reserved lighting metadata is neutral.
            materialData.add(1.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.88F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(0.04F);
            materialData.add(0.0F);
            materialData.add(0.0F);
            materialData.add(1.0F);
        }

        private static void addUv(FloatAccumulator materialData, long packedUv) {
            materialData.add(UVPair.unpackU(packedUv));
            materialData.add(UVPair.unpackV(packedUv));
        }

        private static void addVertex(FloatAccumulator vertices, BlockPos sectionOrigin, BlockPos blockPos, Vector3fc local) {
            addVertex(vertices, sectionOrigin, blockPos, local.x(), local.y(), local.z());
        }

        private static void addVertex(FloatAccumulator vertices, BlockPos sectionOrigin, BlockPos blockPos, float x, float y, float z) {
            vertices.add((float)(blockPos.getX() + x - sectionOrigin.getX()));
            vertices.add((float)(blockPos.getY() + y - sectionOrigin.getY()));
            vertices.add((float)(blockPos.getZ() + z - sectionOrigin.getZ()));
        }
    }


    private RayTracingScene() {
    }
}
