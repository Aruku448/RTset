package com.rtest.client;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import org.slf4j.Logger;

/**
 * Java 25 FFM bridge to the Rust {@code rtest_scene} native engine.
 *
 * <p>Executes Binary Greedy Meshing voxel LOD and Region management off the JVM heap on
 * native Rayon worker threads.</p>
 */
public final class NativeSceneBridge implements AutoCloseable {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final StructLayout MESH_OUTPUT_LAYOUT = MemoryLayout.structLayout(
        ValueLayout.ADDRESS.withName("vertices_ptr"),
        ValueLayout.JAVA_LONG.withName("vertices_len"),
        ValueLayout.ADDRESS.withName("materials_ptr"),
        ValueLayout.JAVA_LONG.withName("materials_len"),
        ValueLayout.JAVA_LONG.withName("_vertices_cap"),
        ValueLayout.JAVA_LONG.withName("_materials_cap")
    );
    private static final long OFFSET_VERTICES_PTR =
        MESH_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("vertices_ptr"));
    private static final long OFFSET_VERTICES_LEN =
        MESH_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("vertices_len"));
    private static final long OFFSET_MATERIALS_PTR =
        MESH_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("materials_ptr"));
    private static final long OFFSET_MATERIALS_LEN =
        MESH_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("materials_len"));
    private static final long OFFSET_VERTICES_CAP =
        MESH_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("_vertices_cap"));
    private static final long OFFSET_MATERIALS_CAP =
        MESH_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("_materials_cap"));

    private static final StructLayout BATCH_INPUT_LAYOUT = MemoryLayout.structLayout(
        ValueLayout.ADDRESS.withName("voxels_ptr"),
        ValueLayout.ADDRESS.withName("palette_ptr"),
        ValueLayout.JAVA_LONG.withName("palette_len"),
        ValueLayout.JAVA_INT.withName("lod_level"),
        MemoryLayout.paddingLayout(4)
    );
    private static final long BATCH_INPUT_SIZE = BATCH_INPUT_LAYOUT.byteSize();
    private static final long OFFSET_BATCH_VOXELS_PTR =
        BATCH_INPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("voxels_ptr"));
    private static final long OFFSET_BATCH_PALETTE_PTR =
        BATCH_INPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("palette_ptr"));
    private static final long OFFSET_BATCH_PALETTE_LEN =
        BATCH_INPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("palette_len"));
    private static final long OFFSET_BATCH_LOD_LEVEL =
        BATCH_INPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("lod_level"));
    private static final long MESH_OUTPUT_SIZE = MESH_OUTPUT_LAYOUT.byteSize();

    private static final StructLayout MCA_NODE_OUTPUT_LAYOUT = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("level"),
        ValueLayout.JAVA_INT.withName("nx"),
        ValueLayout.JAVA_INT.withName("ny"),
        ValueLayout.JAVA_INT.withName("nz"),
        MESH_OUTPUT_LAYOUT.withName("mesh")
    );
    private static final long MCA_NODE_OUTPUT_SIZE = MCA_NODE_OUTPUT_LAYOUT.byteSize();
    private static final long OFFSET_MCA_LEVEL =
        MCA_NODE_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("level"));
    private static final long OFFSET_MCA_NX =
        MCA_NODE_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("nx"));
    private static final long OFFSET_MCA_NY =
        MCA_NODE_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("ny"));
    private static final long OFFSET_MCA_NZ =
        MCA_NODE_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("nz"));
    private static final long OFFSET_MCA_MESH =
        MCA_NODE_OUTPUT_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("mesh"));

    public record VoxelMesh(float[] vertices, float[] materials) {
    }

    public record McaNodeMesh(int level, int nx, int ny, int nz, float[] vertices, float[] materials) {
    }

    public record BatchInput(short[] voxels16, int[] paletteRgba, int[] paletteFlags, int lodLevel) {
    }

    public record RegionKey(int rx, int ry, int rz) {
    }

    public record NativeSectionEmitters(
        int count,
        int[] localWords,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ,
        float totalPower,
        int packedCone
    ) {
        public NativeSectionEmitters(
            int count,
            int[] localWords,
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ,
            float totalPower
        ) {
            this(count, localWords, minX, minY, minZ, maxX, maxY, maxZ, totalPower,
                localWords.length > 11 ? localWords[11] : RayTracingLightTree.FULL_SPHERE_CONE);
        }
    }

    public record NativeTopLightTree(
        int[] words,
        int[] packedSrc,
        int totalEmitters
    ) {
    }

    private final Arena libraryArena;
    private final MethodHandle fnCreate;
    private final MethodHandle fnDestroy;
    private final MethodHandle fnBuildVoxelLod;
    private final MethodHandle fnFreeMesh;
    private final MethodHandle fnBuildVoxelBatch;
    private final MethodHandle fnFreeBatch;
    private final MethodHandle fnClearRegions;
    private final MethodHandle fnUpsertRegionSection;
    private final MethodHandle fnRemoveRegionSection;
    private final MethodHandle fnMergeRegion;
    private final MethodHandle fnSetBlockTable;
    private final MethodHandle fnImportMcaRegion;
    private final MethodHandle fnFreeMcaNodes;
    private final MethodHandle fnReadLodCache;
    private final MethodHandle fnWriteLodCache;
    private final MethodHandle fnFreeU32Buf;
    private final MethodHandle fnPackSectionMaterials;
    private final MethodHandle fnPaletteCount;
    private final MethodHandle fnPaletteCopyRange;
    private final MethodHandle fnExtractSectionEmitters;
    private final MethodHandle fnBuildTopLightTree;
    private final MethodHandle fnDiffWords;
    private MemorySegment engine;

    private NativeSceneBridge(Arena libraryArena, SymbolLookup lookup) {
        this.libraryArena = libraryArena;
        Linker linker = Linker.nativeLinker();
        this.fnCreate = linker.downcallHandle(
            lookup.find("rtest_scene_create").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        this.fnDestroy = linker.downcallHandle(
            lookup.find("rtest_scene_destroy").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.fnBuildVoxelLod = linker.downcallHandle(
            lookup.find("rtest_scene_build_voxel_lod").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS));
        this.fnFreeMesh = linker.downcallHandle(
            lookup.find("rtest_scene_free_mesh").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.fnBuildVoxelBatch = linker.downcallHandle(
            lookup.find("rtest_scene_build_voxel_batch").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS));
        this.fnFreeBatch = linker.downcallHandle(
            lookup.find("rtest_scene_free_batch").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        this.fnClearRegions = linker.downcallHandle(
            lookup.find("rtest_scene_clear_regions").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.fnUpsertRegionSection = linker.downcallHandle(
            lookup.find("rtest_scene_upsert_region_section").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
        this.fnRemoveRegionSection = linker.downcallHandle(
            lookup.find("rtest_scene_remove_region_section").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT));
        this.fnMergeRegion = linker.downcallHandle(
            lookup.find("rtest_scene_merge_region").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS));
        this.fnSetBlockTable = linker.downcallHandle(
            lookup.find("rtest_scene_set_block_table").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG));
        this.fnImportMcaRegion = linker.downcallHandle(
            lookup.find("rtest_scene_import_mca_region").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
        this.fnFreeMcaNodes = linker.downcallHandle(
            lookup.find("rtest_scene_free_mca_nodes").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        this.fnReadLodCache = linker.downcallHandle(
            lookup.find("rtest_scene_read_lod_cache").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
        this.fnWriteLodCache = linker.downcallHandle(
            lookup.find("rtest_scene_write_lod_cache").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG));
        this.fnFreeU32Buf = linker.downcallHandle(
            lookup.find("rtest_scene_free_u32_buf").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        this.fnPackSectionMaterials = linker.downcallHandle(
            lookup.find("rtest_scene_pack_section_materials").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
        this.fnPaletteCount = linker.downcallHandle(
            lookup.find("rtest_scene_palette_count").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        this.fnPaletteCopyRange = linker.downcallHandle(
            lookup.find("rtest_scene_palette_copy_range").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG));
        this.fnExtractSectionEmitters = linker.downcallHandle(
            lookup.find("rtest_scene_extract_section_emitters").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
        this.fnBuildTopLightTree = lookup.find("rtest_scene_build_top_light_tree")
            .map(sym -> linker.downcallHandle(
                sym,
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS)))
            .orElse(null);
        this.fnDiffWords = linker.downcallHandle(
            lookup.find("rtest_scene_diff_words").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
        try {
            this.engine = (MemorySegment)this.fnCreate.invokeExact(0);
        } catch (Throwable throwable) {
            throw new IllegalStateException("Failed to create rtest_scene engine", throwable);
        }
        if (this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("rtest_scene_create returned null");
        }
    }

    public static NativeSceneBridge tryCreate() {
        Path libPath = resolveLibraryPath();
        if (libPath == null) {
            return null;
        }
        Arena arena = Arena.ofShared();
        try {
            SymbolLookup lookup = SymbolLookup.libraryLookup(libPath, arena);
            return new NativeSceneBridge(arena, lookup);
        } catch (Throwable throwable) {
            arena.close();
            LOGGER.warn("RTest could not load native rtest_scene library from {}", libPath, throwable);
            return null;
        }
    }

    public VoxelMesh buildVoxelLod(short[] voxels16, int[] paletteRgba, int[] paletteFlags, int lodLevel) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (voxels16.length != 4096 || paletteRgba.length != paletteFlags.length) {
            throw new IllegalArgumentException("Invalid voxel or palette dimensions");
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment voxelSeg = scratch.allocateFrom(ValueLayout.JAVA_SHORT, voxels16);
            MemorySegment paletteSeg = scratch.allocate(8L * paletteRgba.length, 4L);
            for (int i = 0; i < paletteRgba.length; i++) {
                paletteSeg.set(ValueLayout.JAVA_INT, (long)i * 8L, paletteRgba[i]);
                paletteSeg.set(ValueLayout.JAVA_INT, (long)i * 8L + 4L, paletteFlags[i]);
            }
            MemorySegment outMesh = scratch.allocate(MESH_OUTPUT_LAYOUT);
            int status = (int)this.fnBuildVoxelLod.invokeExact(
                this.engine,
                voxelSeg,
                (long)voxels16.length,
                paletteSeg,
                (long)paletteRgba.length,
                lodLevel,
                outMesh);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_build_voxel_lod failed with status " + status);
            }
            try {
                long vLen = outMesh.get(ValueLayout.JAVA_LONG, OFFSET_VERTICES_LEN);
                long mLen = outMesh.get(ValueLayout.JAVA_LONG, OFFSET_MATERIALS_LEN);
                float[] vertices = new float[(int)vLen];
                float[] materials = new float[(int)mLen];
                if (vLen > 0) {
                    MemorySegment vPtr = outMesh.get(ValueLayout.ADDRESS, OFFSET_VERTICES_PTR)
                        .reinterpret(vLen * Float.BYTES, scratch, null);
                    MemorySegment.copy(vPtr, ValueLayout.JAVA_FLOAT, 0L, vertices, 0, (int)vLen);
                }
                if (mLen > 0) {
                    MemorySegment mPtr = outMesh.get(ValueLayout.ADDRESS, OFFSET_MATERIALS_PTR)
                        .reinterpret(mLen * Float.BYTES, scratch, null);
                    MemorySegment.copy(mPtr, ValueLayout.JAVA_FLOAT, 0L, materials, 0, (int)mLen);
                }
                return new VoxelMesh(vertices, materials);
            } finally {
                this.fnFreeMesh.invokeExact(outMesh);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene FFM invocation failed", t);
        }
    }

    public java.util.List<VoxelMesh> buildVoxelBatch(java.util.List<BatchInput> batch) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        int count = batch.size();
        if (count == 0) {
            return java.util.List.of();
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment inputsSeg = scratch.allocate(BATCH_INPUT_SIZE * count, 8L);
            MemorySegment outputsSeg = scratch.allocate(MESH_OUTPUT_SIZE * count, 8L);
            for (int i = 0; i < count; i++) {
                BatchInput item = batch.get(i);
                MemorySegment voxelSeg = scratch.allocateFrom(ValueLayout.JAVA_SHORT, item.voxels16());
                int pLen = item.paletteRgba().length;
                MemorySegment paletteSeg = scratch.allocate(8L * pLen, 4L);
                for (int p = 0; p < pLen; p++) {
                    paletteSeg.set(ValueLayout.JAVA_INT, (long)p * 8L, item.paletteRgba()[p]);
                    paletteSeg.set(ValueLayout.JAVA_INT, (long)p * 8L + 4L, item.paletteFlags()[p]);
                }
                long base = (long)i * BATCH_INPUT_SIZE;
                inputsSeg.set(ValueLayout.ADDRESS, base + OFFSET_BATCH_VOXELS_PTR, voxelSeg);
                inputsSeg.set(ValueLayout.ADDRESS, base + OFFSET_BATCH_PALETTE_PTR, paletteSeg);
                inputsSeg.set(ValueLayout.JAVA_LONG, base + OFFSET_BATCH_PALETTE_LEN, (long)pLen);
                inputsSeg.set(ValueLayout.JAVA_INT, base + OFFSET_BATCH_LOD_LEVEL, item.lodLevel());
            }
            int status = (int)this.fnBuildVoxelBatch.invokeExact(
                this.engine, inputsSeg, (long)count, outputsSeg);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_build_voxel_batch failed with status " + status);
            }
            try {
                java.util.List<VoxelMesh> results = new java.util.ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    long base = (long)i * MESH_OUTPUT_SIZE;
                    long vLen = outputsSeg.get(ValueLayout.JAVA_LONG, base + OFFSET_VERTICES_LEN);
                    long mLen = outputsSeg.get(ValueLayout.JAVA_LONG, base + OFFSET_MATERIALS_LEN);
                    float[] vertices = new float[(int)vLen];
                    float[] materials = new float[(int)mLen];
                    if (vLen > 0) {
                        MemorySegment vPtr = outputsSeg.get(ValueLayout.ADDRESS, base + OFFSET_VERTICES_PTR)
                            .reinterpret(vLen * Float.BYTES, scratch, null);
                        MemorySegment.copy(vPtr, ValueLayout.JAVA_FLOAT, 0L, vertices, 0, (int)vLen);
                    }
                    if (mLen > 0) {
                        MemorySegment mPtr = outputsSeg.get(ValueLayout.ADDRESS, base + OFFSET_MATERIALS_PTR)
                            .reinterpret(mLen * Float.BYTES, scratch, null);
                        MemorySegment.copy(mPtr, ValueLayout.JAVA_FLOAT, 0L, materials, 0, (int)mLen);
                    }
                    results.add(new VoxelMesh(vertices, materials));
                }
                return results;
            } finally {
                this.fnFreeBatch.invokeExact(outputsSeg, (long)count);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene batch FFM invocation failed", t);
        }
    }

    public void setBlockTable(byte[] encodedTable) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (encodedTable == null || encodedTable.length < 4) {
            return;
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment seg = scratch.allocateFrom(ValueLayout.JAVA_BYTE, encodedTable);
            int status = (int)this.fnSetBlockTable.invokeExact(this.engine, seg, (long)encodedTable.length);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_set_block_table failed with status " + status);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene setBlockTable FFM failed", t);
        }
    }

    public java.util.List<McaNodeMesh> importMcaRegion(
        Path mcaPath,
        int rx,
        int rz,
        int camCx,
        int camCz,
        int farRadiusChunks,
        int maxLevel
    ) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        byte[] pathUtf8 = mcaPath.toAbsolutePath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment pathSeg = scratch.allocateFrom(ValueLayout.JAVA_BYTE, pathUtf8);
            MemorySegment outPtrSeg = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outLenSeg = scratch.allocate(ValueLayout.JAVA_LONG);
            int status = (int)this.fnImportMcaRegion.invokeExact(
                this.engine,
                pathSeg,
                (long)pathUtf8.length,
                rx,
                rz,
                camCx,
                camCz,
                farRadiusChunks,
                maxLevel,
                outPtrSeg,
                outLenSeg);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_import_mca_region failed with status " + status);
            }
            long count = outLenSeg.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment nodesPtr = outPtrSeg.get(ValueLayout.ADDRESS, 0L);
            return readAndFreeMcaNodes(nodesPtr, count, scratch);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene importMcaRegion FFM failed", t);
        }
    }

    private java.util.List<McaNodeMesh> readAndFreeMcaNodes(
        MemorySegment nodesPtr,
        long count,
        Arena scratch
    ) throws Throwable {
        if (count <= 0 || nodesPtr.equals(MemorySegment.NULL)) {
            return java.util.List.of();
        }
        try {
            MemorySegment nodesArray = nodesPtr.reinterpret(count * MCA_NODE_OUTPUT_SIZE, scratch, null);
            java.util.List<McaNodeMesh> results = new java.util.ArrayList<>((int)count);
            for (long i = 0; i < count; i++) {
                long base = i * MCA_NODE_OUTPUT_SIZE;
                int level = nodesArray.get(ValueLayout.JAVA_INT, base + OFFSET_MCA_LEVEL);
                int nx = nodesArray.get(ValueLayout.JAVA_INT, base + OFFSET_MCA_NX);
                int ny = nodesArray.get(ValueLayout.JAVA_INT, base + OFFSET_MCA_NY);
                int nz = nodesArray.get(ValueLayout.JAVA_INT, base + OFFSET_MCA_NZ);
                long meshBase = base + OFFSET_MCA_MESH;
                long vLen = nodesArray.get(ValueLayout.JAVA_LONG, meshBase + OFFSET_VERTICES_LEN);
                long mLen = nodesArray.get(ValueLayout.JAVA_LONG, meshBase + OFFSET_MATERIALS_LEN);
                float[] vertices = new float[(int)vLen];
                float[] materials = new float[(int)mLen];
                if (vLen > 0) {
                    MemorySegment vPtr = nodesArray.get(ValueLayout.ADDRESS, meshBase + OFFSET_VERTICES_PTR)
                        .reinterpret(vLen * Float.BYTES, scratch, null);
                    MemorySegment.copy(vPtr, ValueLayout.JAVA_FLOAT, 0L, vertices, 0, (int)vLen);
                }
                if (mLen > 0) {
                    MemorySegment mPtr = nodesArray.get(ValueLayout.ADDRESS, meshBase + OFFSET_MATERIALS_PTR)
                        .reinterpret(mLen * Float.BYTES, scratch, null);
                    MemorySegment.copy(mPtr, ValueLayout.JAVA_FLOAT, 0L, materials, 0, (int)mLen);
                }
                results.add(new McaNodeMesh(level, nx, ny, nz, vertices, materials));
            }
            return results;
        } finally {
            this.fnFreeMcaNodes.invokeExact(nodesPtr, count);
        }
    }

    public RegionKey upsertRegionSection(int sx, int sy, int sz, float[] vertices, float[] materials) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        try (Arena scratch = Arena.ofConfined()) {
            long vLen = vertices == null ? 0L : vertices.length;
            long mLen = materials == null ? 0L : materials.length;
            MemorySegment vSeg = vLen > 0 ? scratch.allocateFrom(ValueLayout.JAVA_FLOAT, vertices) : MemorySegment.NULL;
            MemorySegment mSeg = mLen > 0 ? scratch.allocateFrom(ValueLayout.JAVA_FLOAT, materials) : MemorySegment.NULL;
            MemorySegment outRx = scratch.allocate(ValueLayout.JAVA_INT);
            MemorySegment outRy = scratch.allocate(ValueLayout.JAVA_INT);
            MemorySegment outRz = scratch.allocate(ValueLayout.JAVA_INT);
            int status = (int)this.fnUpsertRegionSection.invokeExact(
                this.engine, sx, sy, sz, vSeg, vLen, mSeg, mLen, outRx, outRy, outRz);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_upsert_region_section failed with status " + status);
            }
            return new RegionKey(
                outRx.get(ValueLayout.JAVA_INT, 0L),
                outRy.get(ValueLayout.JAVA_INT, 0L),
                outRz.get(ValueLayout.JAVA_INT, 0L));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene upsertRegionSection FFM failed", t);
        }
    }

    public void removeRegionSection(int sx, int sy, int sz) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        try {
            int status = (int)this.fnRemoveRegionSection.invokeExact(this.engine, sx, sy, sz);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_remove_region_section failed with status " + status);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene removeRegionSection FFM failed", t);
        }
    }

    /** Merges all sections in Region {@code (rx, ry, rz)}, or returns {@code null} if missing/empty. */
    public VoxelMesh mergeRegion(int rx, int ry, int rz) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment outMesh = scratch.allocate(MESH_OUTPUT_LAYOUT);
            int status = (int)this.fnMergeRegion.invokeExact(this.engine, rx, ry, rz, outMesh);
            if (status == 1) {
                return null;
            }
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_merge_region failed with status " + status);
            }
            try {
                long vLen = outMesh.get(ValueLayout.JAVA_LONG, OFFSET_VERTICES_LEN);
                long mLen = outMesh.get(ValueLayout.JAVA_LONG, OFFSET_MATERIALS_LEN);
                float[] vertices = new float[(int)vLen];
                float[] materials = new float[(int)mLen];
                if (vLen > 0) {
                    MemorySegment vPtr = outMesh.get(ValueLayout.ADDRESS, OFFSET_VERTICES_PTR)
                        .reinterpret(vLen * Float.BYTES, scratch, null);
                    MemorySegment.copy(vPtr, ValueLayout.JAVA_FLOAT, 0L, vertices, 0, (int)vLen);
                }
                if (mLen > 0) {
                    MemorySegment mPtr = outMesh.get(ValueLayout.ADDRESS, OFFSET_MATERIALS_PTR)
                        .reinterpret(mLen * Float.BYTES, scratch, null);
                    MemorySegment.copy(mPtr, ValueLayout.JAVA_FLOAT, 0L, materials, 0, (int)mLen);
                }
                return new VoxelMesh(vertices, materials);
            } finally {
                this.fnFreeMesh.invokeExact(outMesh);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene mergeRegion FFM failed", t);
        }
    }

    /** Reads a `.lod` region cache file in Rust, or returns {@code null} on miss/mtime mismatch/corrupt data. */
    public java.util.List<McaNodeMesh> readLodCache(Path cacheFile, long expectedMtime) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (cacheFile == null) {
            return null;
        }
        byte[] pathUtf8 = cacheFile.toAbsolutePath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment pathSeg = scratch.allocateFrom(ValueLayout.JAVA_BYTE, pathUtf8);
            MemorySegment outPtrSeg = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outLenSeg = scratch.allocate(ValueLayout.JAVA_LONG);
            int status = (int)this.fnReadLodCache.invokeExact(
                pathSeg, (long)pathUtf8.length, expectedMtime, outPtrSeg, outLenSeg);
            if (status == 1) {
                return null;
            }
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_read_lod_cache failed with status " + status);
            }
            long count = outLenSeg.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment nodesPtr = outPtrSeg.get(ValueLayout.ADDRESS, 0L);
            return readAndFreeMcaNodes(nodesPtr, count, scratch);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene readLodCache FFM failed", t);
        }
    }

    /** Writes a `.lod` region cache file atomically in Rust. Returns {@code true} on success. */
    public boolean writeLodCache(Path cacheFile, long mtime, java.util.List<McaNodeMesh> nodes) {
        if (this.engine == null || this.engine.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (cacheFile == null || nodes == null) {
            return false;
        }
        byte[] pathUtf8 = cacheFile.toAbsolutePath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int count = nodes.size();
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment pathSeg = scratch.allocateFrom(ValueLayout.JAVA_BYTE, pathUtf8);
            MemorySegment nodesSeg = count > 0
                ? scratch.allocate(MCA_NODE_OUTPUT_SIZE * count, 8L)
                : MemorySegment.NULL;
            for (int i = 0; i < count; i++) {
                McaNodeMesh nm = nodes.get(i);
                float[] verts = nm.vertices();
                float[] mats = nm.materials();
                long vLen = verts == null ? 0L : verts.length;
                long mLen = mats == null ? 0L : mats.length;
                MemorySegment vSeg = vLen > 0 ? scratch.allocateFrom(ValueLayout.JAVA_FLOAT, verts) : MemorySegment.NULL;
                MemorySegment mSeg = mLen > 0 ? scratch.allocateFrom(ValueLayout.JAVA_FLOAT, mats) : MemorySegment.NULL;
                long base = (long)i * MCA_NODE_OUTPUT_SIZE;
                nodesSeg.set(ValueLayout.JAVA_INT, base + OFFSET_MCA_LEVEL, nm.level());
                nodesSeg.set(ValueLayout.JAVA_INT, base + OFFSET_MCA_NX, nm.nx());
                nodesSeg.set(ValueLayout.JAVA_INT, base + OFFSET_MCA_NY, nm.ny());
                nodesSeg.set(ValueLayout.JAVA_INT, base + OFFSET_MCA_NZ, nm.nz());
                long meshBase = base + OFFSET_MCA_MESH;
                nodesSeg.set(ValueLayout.ADDRESS, meshBase + OFFSET_VERTICES_PTR, vSeg);
                nodesSeg.set(ValueLayout.JAVA_LONG, meshBase + OFFSET_VERTICES_LEN, vLen);
                nodesSeg.set(ValueLayout.ADDRESS, meshBase + OFFSET_MATERIALS_PTR, mSeg);
                nodesSeg.set(ValueLayout.JAVA_LONG, meshBase + OFFSET_MATERIALS_LEN, mLen);
                nodesSeg.set(ValueLayout.JAVA_LONG, meshBase + OFFSET_VERTICES_CAP, 0L);
                nodesSeg.set(ValueLayout.JAVA_LONG, meshBase + OFFSET_MATERIALS_CAP, 0L);
            }
            int status = (int)this.fnWriteLodCache.invokeExact(
                pathSeg, (long)pathUtf8.length, mtime, nodesSeg, (long)count);
            return status == 0;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene writeLodCache FFM failed", t);
        }
    }

    public boolean isClosed() {
        return this.engine == null || this.engine.equals(MemorySegment.NULL);
    }

    /**
     * Packs section material floats into compact GPU words (8 ints/tri fine, 4 ints/tri coarse)
     * in Rust, interning into this bridge's native material palette.
     * Returns {@code null} when {@code coarse} is true and any UV/flag is out of coarse range.
     */
    public int[] packSectionMaterials(float[] materialData, boolean coarse) {
        if (isClosed()) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (materialData.length == 0) {
            return new int[0];
        }
        if (materialData.length % RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE != 0) {
            throw new IllegalArgumentException("Invalid material data length: " + materialData.length);
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment floatsSeg = scratch.allocateFrom(ValueLayout.JAVA_FLOAT, materialData);
            MemorySegment outPtrSeg = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outLenSeg = scratch.allocate(ValueLayout.JAVA_LONG);
            int status = (int)this.fnPackSectionMaterials.invokeExact(
                this.engine,
                floatsSeg,
                (long)materialData.length,
                coarse ? 1 : 0,
                outPtrSeg,
                outLenSeg);
            if (status == 1 && coarse) {
                return null;
            }
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_pack_section_materials failed with status " + status);
            }
            long len = outLenSeg.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment bufPtr = outPtrSeg.get(ValueLayout.ADDRESS, 0L);
            if (len <= 0 || bufPtr.equals(MemorySegment.NULL)) {
                return new int[0];
            }
            try {
                int[] packed = new int[(int)len];
                MemorySegment view = bufPtr.reinterpret(len * Integer.BYTES, scratch, null);
                MemorySegment.copy(view, ValueLayout.JAVA_INT, 0L, packed, 0, (int)len);
                return packed;
            } finally {
                this.fnFreeU32Buf.invokeExact(bufPtr, len);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene packSectionMaterials FFM failed", t);
        }
    }

    public int paletteCount() {
        if (isClosed()) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        try {
            return Math.toIntExact((long)this.fnPaletteCount.invokeExact(this.engine));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene paletteCount FFM failed", t);
        }
    }

    public void copyPaletteRange(int startEntry, int endEntry, java.nio.IntBuffer dst) {
        if (isClosed()) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (startEntry < 0 || endEntry < startEntry) {
            throw new IllegalArgumentException("Invalid palette range: " + startEntry + ".." + endEntry);
        }
        int startWord = Math.multiplyExact(startEntry, MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
        int wordCount = Math.multiplyExact(endEntry - startEntry, MaterialPalette.PALETTE_FLOATS_PER_ENTRY);
        if (wordCount == 0) {
            dst.position(startWord);
            return;
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment dstSeg = scratch.allocate((long)wordCount * Integer.BYTES, Integer.BYTES);
            int status = (int)this.fnPaletteCopyRange.invokeExact(
                this.engine,
                (long)startEntry,
                (long)endEntry,
                dstSeg,
                (long)wordCount);
            if (status != 0) {
                throw new IllegalArgumentException("Invalid palette range: " + startEntry + ".." + endEntry);
            }
            int[] tmp = new int[wordCount];
            MemorySegment.copy(dstSeg, ValueLayout.JAVA_INT, 0L, tmp, 0, wordCount);
            dst.position(startWord);
            dst.put(tmp);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene copyPaletteRange FFM failed", t);
        }
    }

    /** Extracts emitting triangles and builds the local Morton-ordered light subtree in Rust. */
    public NativeSectionEmitters extractSectionEmitters(
        float[] vertices,
        float[] materialData,
        int[] emissiveTriangles
    ) {
        if (isClosed()) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (emissiveTriangles.length == 0) {
            return new NativeSectionEmitters(0, new int[0], 0F, 0F, 0F, 0F, 0F, 0F, 0F);
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment vSeg = vertices.length > 0
                ? scratch.allocateFrom(ValueLayout.JAVA_FLOAT, vertices)
                : MemorySegment.NULL;
            MemorySegment mSeg = materialData.length > 0
                ? scratch.allocateFrom(ValueLayout.JAVA_FLOAT, materialData)
                : MemorySegment.NULL;
            MemorySegment tSeg = scratch.allocateFrom(ValueLayout.JAVA_INT, emissiveTriangles);
            MemorySegment outWordsPtr = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outWordsLen = scratch.allocate(ValueLayout.JAVA_LONG);
            MemorySegment outBounds = scratch.allocate(7L * Float.BYTES, Float.BYTES);
            MemorySegment outCount = scratch.allocate(ValueLayout.JAVA_INT);
            int status = (int)this.fnExtractSectionEmitters.invokeExact(
                vSeg,
                (long)vertices.length,
                mSeg,
                (long)materialData.length,
                tSeg,
                (long)emissiveTriangles.length,
                outWordsPtr,
                outWordsLen,
                outBounds,
                outCount);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_extract_section_emitters failed with status " + status);
            }
            int count = outCount.get(ValueLayout.JAVA_INT, 0L);
            long wordsLen = outWordsLen.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment wordsPtr = outWordsPtr.get(ValueLayout.ADDRESS, 0L);
            int[] words;
            if (wordsLen <= 0 || wordsPtr.equals(MemorySegment.NULL)) {
                words = new int[0];
            } else {
                try {
                    words = new int[(int)wordsLen];
                    MemorySegment view = wordsPtr.reinterpret(wordsLen * Integer.BYTES, scratch, null);
                    MemorySegment.copy(view, ValueLayout.JAVA_INT, 0L, words, 0, (int)wordsLen);
                } finally {
                    this.fnFreeU32Buf.invokeExact(wordsPtr, wordsLen);
                }
            }
            return new NativeSectionEmitters(
                count,
                words,
                outBounds.get(ValueLayout.JAVA_FLOAT, 0L),
                outBounds.get(ValueLayout.JAVA_FLOAT, 4L),
                outBounds.get(ValueLayout.JAVA_FLOAT, 8L),
                outBounds.get(ValueLayout.JAVA_FLOAT, 12L),
                outBounds.get(ValueLayout.JAVA_FLOAT, 16L),
                outBounds.get(ValueLayout.JAVA_FLOAT, 20L),
                outBounds.get(ValueLayout.JAVA_FLOAT, 24L),
                words.length > 11 ? words[11] : RayTracingLightTree.FULL_SPHERE_CONE);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene extractSectionEmitters FFM failed", t);
        }
    }

    public boolean supportsTopLightTree() {
        return !isClosed() && this.fnBuildTopLightTree != null;
    }

    /**
     * Builds the top-level Morton-ordered light tree in Rust.
     * Each section occupies 16 32-bit words in {@code RtestTopSectionInput} layout (64 bytes/section).
     */
    public NativeTopLightTree buildTopLightTree(
        float[] minX,
        float[] minY,
        float[] minZ,
        float[] maxX,
        float[] maxY,
        float[] maxZ,
        float[] totalPower,
        int[] packedCone,
        float[] sx,
        float[] sy,
        float[] sz,
        int[] emitterCount,
        int[] materialBase,
        int[] triangleCount,
        int[] sectionIndex,
        int[] localWordLen,
        int sectionCount,
        boolean gpuBuild,
        boolean topLevelOnly
    ) {
        if (isClosed()) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (this.fnBuildTopLightTree == null) {
            throw new UnsupportedOperationException("rtest_scene_build_top_light_tree symbol unavailable");
        }
        try (Arena scratch = Arena.ofConfined()) {
            final long stride = 64L;
            MemorySegment inputSeg = sectionCount > 0
                ? scratch.allocate((long)sectionCount * stride, 4L)
                : MemorySegment.NULL;
            for (int i = 0; i < sectionCount; i++) {
                long off = (long)i * stride;
                inputSeg.set(ValueLayout.JAVA_FLOAT, off, minX[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 4L, minY[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 8L, minZ[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 12L, maxX[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 16L, maxY[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 20L, maxZ[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 24L, totalPower[i]);
                inputSeg.set(ValueLayout.JAVA_INT, off + 28L, packedCone[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 32L, sx[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 36L, sy[i]);
                inputSeg.set(ValueLayout.JAVA_FLOAT, off + 40L, sz[i]);
                inputSeg.set(ValueLayout.JAVA_INT, off + 44L, emitterCount[i]);
                inputSeg.set(ValueLayout.JAVA_INT, off + 48L, materialBase[i]);
                inputSeg.set(ValueLayout.JAVA_INT, off + 52L, triangleCount[i]);
                inputSeg.set(ValueLayout.JAVA_INT, off + 56L, sectionIndex[i]);
                inputSeg.set(ValueLayout.JAVA_INT, off + 60L, localWordLen[i]);
            }
            MemorySegment outWordsPtr = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outWordsLen = scratch.allocate(ValueLayout.JAVA_LONG);
            MemorySegment outPackedSrcPtr = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outPackedSrcLen = scratch.allocate(ValueLayout.JAVA_LONG);
            MemorySegment outTotalEmitters = scratch.allocate(ValueLayout.JAVA_INT);
            int status = (int)this.fnBuildTopLightTree.invokeExact(
                inputSeg,
                (long)sectionCount,
                gpuBuild ? 1 : 0,
                topLevelOnly ? 1 : 0,
                outWordsPtr,
                outWordsLen,
                outPackedSrcPtr,
                outPackedSrcLen,
                outTotalEmitters);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_build_top_light_tree failed with status " + status);
            }
            long wordsLen = outWordsLen.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment wordsPtr = outWordsPtr.get(ValueLayout.ADDRESS, 0L);
            long packedSrcLen = outPackedSrcLen.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment packedSrcPtr = outPackedSrcPtr.get(ValueLayout.ADDRESS, 0L);
            int totalEmitters = outTotalEmitters.get(ValueLayout.JAVA_INT, 0L);
            int[] words;
            int[] packedSrc;
            try {
                if (wordsLen <= 0 || wordsPtr.equals(MemorySegment.NULL)) {
                    words = new int[0];
                } else {
                    words = new int[(int)wordsLen];
                    MemorySegment view = wordsPtr.reinterpret(wordsLen * Integer.BYTES, scratch, null);
                    MemorySegment.copy(view, ValueLayout.JAVA_INT, 0L, words, 0, (int)wordsLen);
                }
            } finally {
                if (wordsLen > 0 && !wordsPtr.equals(MemorySegment.NULL)) {
                    this.fnFreeU32Buf.invokeExact(wordsPtr, wordsLen);
                }
            }
            try {
                if (packedSrcLen <= 0 || packedSrcPtr.equals(MemorySegment.NULL)) {
                    packedSrc = new int[0];
                } else {
                    packedSrc = new int[(int)packedSrcLen];
                    MemorySegment view = packedSrcPtr.reinterpret(packedSrcLen * Integer.BYTES, scratch, null);
                    MemorySegment.copy(view, ValueLayout.JAVA_INT, 0L, packedSrc, 0, (int)packedSrcLen);
                }
            } finally {
                if (packedSrcLen > 0 && !packedSrcPtr.equals(MemorySegment.NULL)) {
                    this.fnFreeU32Buf.invokeExact(packedSrcPtr, packedSrcLen);
                }
            }
            return new NativeTopLightTree(words, packedSrc, totalEmitters);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene buildTopLightTree FFM failed", t);
        }
    }

    /**
     * Diffs two 32-bit word arrays in Rust, returning flat {@code [start0, end0, start1, end1, ...]}
     * half-open word ranges with gaps {@code <= maxGapWords} merged.
     */
    public int[] diffWords(int[] previous, int[] current, int len, int maxGapWords) {
        if (isClosed()) {
            throw new IllegalStateException("NativeSceneBridge is closed");
        }
        if (len < 0 || len > current.length || (previous != null && len > previous.length) || maxGapWords < 0) {
            throw new IllegalArgumentException("Invalid diffWords arguments");
        }
        if (len == 0) {
            return new int[0];
        }
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment prevSeg = MemorySegment.NULL;
            if (previous != null) {
                prevSeg = scratch.allocate((long)len * Integer.BYTES, Integer.BYTES);
                MemorySegment.copy(previous, 0, prevSeg, ValueLayout.JAVA_INT, 0L, len);
            }
            MemorySegment currSeg = scratch.allocate((long)len * Integer.BYTES, Integer.BYTES);
            MemorySegment.copy(current, 0, currSeg, ValueLayout.JAVA_INT, 0L, len);
            MemorySegment outPtrSeg = scratch.allocate(ValueLayout.ADDRESS);
            MemorySegment outCountSeg = scratch.allocate(ValueLayout.JAVA_LONG);
            int status = (int)this.fnDiffWords.invokeExact(
                prevSeg,
                currSeg,
                (long)len,
                maxGapWords,
                outPtrSeg,
                outCountSeg);
            if (status != 0) {
                throw new IllegalStateException("rtest_scene_diff_words failed with status " + status);
            }
            long rangeCount = outCountSeg.get(ValueLayout.JAVA_LONG, 0L);
            MemorySegment rangesPtr = outPtrSeg.get(ValueLayout.ADDRESS, 0L);
            if (rangeCount <= 0 || rangesPtr.equals(MemorySegment.NULL)) {
                return new int[0];
            }
            long totalWords = rangeCount * 2L;
            try {
                int[] flat = new int[(int)totalWords];
                MemorySegment view = rangesPtr.reinterpret(totalWords * Integer.BYTES, scratch, null);
                MemorySegment.copy(view, ValueLayout.JAVA_INT, 0L, flat, 0, (int)totalWords);
                return flat;
            } finally {
                this.fnFreeU32Buf.invokeExact(rangesPtr, totalWords);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene diffWords FFM failed", t);
        }
    }

    public void clearRegions() {
        if (this.engine != null && !this.engine.equals(MemorySegment.NULL)) {
            try {
                this.fnClearRegions.invokeExact(this.engine);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void close() {
        if (this.engine != null && !this.engine.equals(MemorySegment.NULL)) {
            try {
                this.fnDestroy.invokeExact(this.engine);
            } catch (Throwable ignored) {
            }
            this.engine = MemorySegment.NULL;
        }
        this.libraryArena.close();
    }

    private static Path resolveLibraryPath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean windows = os.contains("win");
        String fileName = windows ? "rtest_scene.dll" : "librtest_scene.so";
        Path devPath = Path.of("native", "scene", "target", "release", fileName);
        if (Files.isRegularFile(devPath)) {
            return devPath.toAbsolutePath();
        }
        String platformDir = windows ? "windows-x86_64" : "linux-x86_64";
        String resource = "/rtest/natives/" + platformDir + "/" + fileName;
        try (InputStream stream = NativeSceneBridge.class.getResourceAsStream(resource)) {
            if (stream == null) {
                return null;
            }
            Path temp = Files.createTempFile("rtest_scene-", windows ? ".dll" : ".so");
            temp.toFile().deleteOnExit();
            Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING);
            return temp;
        } catch (IOException e) {
            return null;
        }
    }
}
