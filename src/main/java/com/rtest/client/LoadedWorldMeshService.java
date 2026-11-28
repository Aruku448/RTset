package com.rtest.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Voxy-inspired loaded-world ingestion and background meshing service.
 *
 * <p>Independently ingests loaded {@link LevelChunkSection}s from {@link ClientLevel} as soon as
 * chunks are available, sorts them nearest-first to the camera, and compiles Binary Greedy
 * Meshing {@link RayTracingScene.SceneGeometry.SectionGeometry} via Rust {@link NativeSceneBridge}
 * on multi-core workers so the loaded world enters the RT render pipeline immediately without
 * waiting for vanilla compilation or slow per-block model walks.</p>
 */
public final class LoadedWorldMeshService {
    private static final int SECTION_SIZE = 16;
    private static final AtomicInteger WORKER_ID = new AtomicInteger();
    private final ExecutorService workers = Executors.newFixedThreadPool(
        Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() - 1)),
        task -> {
            Thread thread = new Thread(task, "rtest-world-mesher-" + WORKER_ID.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });

    private final Set<Long> knownSections = ConcurrentHashMap.newKeySet();
    private final List<Long> pendingQueue = new ArrayList<>();
    private final ConcurrentLinkedQueue<RayTracingScene.SceneGeometry.SectionGeometry> completed =
        new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<BlockState, Long> stateAppearanceCache = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile long generation;

    private record SectionSnapshot(
        int originX,
        int originY,
        int originZ,
        short[] voxels,
        int[] paletteRgba,
        int[] paletteFlags
    ) {
    }

    public void reset() {
        this.generation++;
        this.knownSections.clear();
        this.pendingQueue.clear();
        this.completed.clear();
    }

    public void markSectionDirty(long sectionKey) {
        if (this.knownSections.remove(sectionKey)) {
            this.pendingQueue.add(sectionKey);
        }
    }

    /** Evicts sections outside the active chunk window so they can be re-ingested if revisited. */
    public void evictOutsideWindow(int camChunkX, int camChunkZ, int radiusChunks) {
        this.knownSections.removeIf(key ->
            Math.abs(SectionPos.x(key) - camChunkX) > radiusChunks
                || Math.abs(SectionPos.z(key) - camChunkZ) > radiusChunks);
        this.pendingQueue.removeIf(key ->
            Math.abs(SectionPos.x(key) - camChunkX) > radiusChunks
                || Math.abs(SectionPos.z(key) - camChunkZ) > radiusChunks);
    }

    /** Enqueues all non-empty loaded sections in the camera window not yet ingested. */
    public void ingestLoadedWindow(ClientLevel level, Camera camera, int renderDistanceChunks) {
        if (level == null || camera == null) {
            return;
        }
        int camCx = (int)Math.floor(camera.position().x / 16.0);
        int camCz = (int)Math.floor(camera.position().z / 16.0);
        int radius = Math.max(2, renderDistanceChunks);
        boolean added = false;

        for (int cx = camCx - radius; cx <= camCx + radius; cx++) {
            for (int cz = camCz - radius; cz <= camCz + radius; cz++) {
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                LevelChunkSection[] sections = chunk.getSections();
                for (int idx = 0; idx < sections.length; idx++) {
                    LevelChunkSection sec = sections[idx];
                    if (sec == null || sec.hasOnlyAir()) {
                        continue;
                    }
                    int sy = level.getSectionYFromSectionIndex(idx);
                    long key = SectionPos.asLong(cx, sy, cz);
                    if (this.knownSections.add(key)) {
                        this.pendingQueue.add(key);
                        added = true;
                    }
                }
            }
        }
        if (added) {
            sortNearestFirst(camera);
        }
    }

    public void ingestChunk(ClientLevel level, ChunkPos chunkPos, Camera camera) {
        if (level == null || chunkPos == null) {
            return;
        }
        LevelChunk chunk = level.getChunkSource().getChunk(chunkPos.x(), chunkPos.z(), ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        boolean added = false;
        for (int idx = 0; idx < sections.length; idx++) {
            LevelChunkSection sec = sections[idx];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            int sy = level.getSectionYFromSectionIndex(idx);
            long key = SectionPos.asLong(chunkPos.x(), sy, chunkPos.z());
            if (this.knownSections.add(key)) {
                this.pendingQueue.add(key);
                added = true;
            }
        }
        if (added && camera != null) {
            sortNearestFirst(camera);
        }
    }

    private void sortNearestFirst(Camera camera) {
        double camX = camera.position().x;
        double camY = camera.position().y;
        double camZ = camera.position().z;
        this.pendingQueue.sort(Comparator.comparingDouble(key -> {
            double dx = (SectionPos.x(key) * 16.0 + 8.0) - camX;
            double dy = (SectionPos.y(key) * 16.0 + 8.0) - camY;
            double dz = (SectionPos.z(key) * 16.0 + 8.0) - camZ;
            return dx * dx + dy * dy + dz * dz;
        }));
    }

    /** Snapshots up to {@code maxSections} nearest sections and meshes them in parallel on Rust workers. */
    public void dispatch(ClientLevel level, NativeSceneBridge bridge, int maxSections) {
        if (level == null || bridge == null || this.pendingQueue.isEmpty() || maxSections <= 0) {
            return;
        }
        int count = Math.min(maxSections, this.pendingQueue.size());
        long currentGen = this.generation;
        BlockPos.MutableBlockPos samplePos = new BlockPos.MutableBlockPos();
        List<SectionSnapshot> batch = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            long key = this.pendingQueue.remove(0);
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
            if (chunk == null) {
                continue;
            }
            int idx = level.getSectionIndexFromSectionY(sy);
            LevelChunkSection[] sections = chunk.getSections();
            if (idx < 0 || idx >= sections.length) {
                continue;
            }
            LevelChunkSection sec = sections[idx];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            SectionSnapshot snap = captureSnapshot(level, sec, sx, sy, sz, samplePos);
            if (snap != null) {
                batch.add(snap);
            }
        }
        if (batch.isEmpty()) {
            return;
        }
        this.inFlight.addAndGet(batch.size());
        CompletableFuture.runAsync(() -> {
            try {
                if (this.generation != currentGen) {
                    return;
                }
                List<NativeSceneBridge.BatchInput> inputs = new ArrayList<>(batch.size());
                for (SectionSnapshot snap : batch) {
                    inputs.add(new NativeSceneBridge.BatchInput(
                        snap.voxels(), snap.paletteRgba(), snap.paletteFlags(), 0));
                }
                List<NativeSceneBridge.VoxelMesh> meshes = bridge.buildVoxelBatch(inputs);
                if (this.generation != currentGen) {
                    return;
                }
                for (int i = 0; i < batch.size(); i++) {
                    NativeSceneBridge.VoxelMesh mesh = meshes.get(i);
                    if (mesh.vertices().length > 0) {
                        SectionSnapshot snap = batch.get(i);
                        this.completed.add(RayTracingScene.SceneGeometry.SectionGeometry.createFromMesh(
                            snap.originX(), snap.originY(), snap.originZ(),
                            mesh.vertices(), mesh.materials()));
                    }
                }
            } finally {
                this.inFlight.addAndGet(-batch.size());
            }
        }, this.workers);
    }

    public List<RayTracingScene.SceneGeometry.SectionGeometry> drainCompleted() {
        Map<Long, RayTracingScene.SceneGeometry.SectionGeometry> latestByOrigin = new java.util.LinkedHashMap<>();
        RayTracingScene.SceneGeometry.SectionGeometry item;
        while ((item = this.completed.poll()) != null) {
            long key = SectionPos.asLong(item.originX >> 4, item.originY >> 4, item.originZ >> 4);
            latestByOrigin.put(key, item);
        }
        return new ArrayList<>(latestByOrigin.values());
    }

    public boolean isIdle() {
        return this.pendingQueue.isEmpty() && this.inFlight.get() == 0 && this.completed.isEmpty();
    }

    private SectionSnapshot captureSnapshot(
        ClientLevel level,
        LevelChunkSection section,
        int sx,
        int sy,
        int sz,
        BlockPos.MutableBlockPos samplePos
    ) {
        short[] voxels = new short[4096];
        Map<BlockState, Short> stateToId = new java.util.HashMap<>();
        List<Integer> rgbaList = new ArrayList<>();
        List<Integer> flagList = new ArrayList<>();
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
                        Long packed = this.stateAppearanceCache.get(state);
                        if (packed == null) {
                            samplePos.set(originX + x, originY + y, originZ + z);
                            int mapRgb = state.getMapColor(level, samplePos).col;
                            boolean translucent = !state.canOcclude() || !state.getFluidState().isEmpty();
                            if (mapRgb == 0 && !state.isSolidRender() && state.getFluidState().isEmpty()) {
                                packed = 0L;
                            } else {
                                int alpha = translucent ? 0xA0 : 0xFF;
                                int rgba = (alpha << 24) | (mapRgb & 0xFFFFFF);
                                int flags = (state.canOcclude() ? 1 : 0)
                                    | (state.getLightEmission() > 0 ? 2 : 0)
                                    | (translucent ? 4 : 0);
                                packed = (Integer.toUnsignedLong(rgba) << 32) | Integer.toUnsignedLong(flags);
                            }
                            this.stateAppearanceCache.putIfAbsent(state, packed);
                        }
                        if (packed == 0L) {
                            stateToId.put(state, (short)0);
                            continue;
                        }
                        int rgba = (int)(packed >>> 32);
                        int flags = (int)(long)packed;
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
        return new SectionSnapshot(originX, originY, originZ, voxels, rgba, flags);
    }
}
