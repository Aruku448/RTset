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

    private final Arena libraryArena;
    private final MethodHandle fnCreate;
    private final MethodHandle fnDestroy;
    private final MethodHandle fnBuildVoxelLod;
    private final MethodHandle fnFreeMesh;
    private final MethodHandle fnBuildVoxelBatch;
    private final MethodHandle fnFreeBatch;
    private final MethodHandle fnClearRegions;
    private final MethodHandle fnSetBlockTable;
    private final MethodHandle fnImportMcaRegion;
    private final MethodHandle fnFreeMcaNodes;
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
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("rtest_scene importMcaRegion FFM failed", t);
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
