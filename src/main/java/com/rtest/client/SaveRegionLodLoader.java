package com.rtest.client;

import com.mojang.logging.LogUtils;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

/**
 * Singleplayer Anvil (.mca) save reader backed by Rust {@link NativeSceneBridge#importMcaRegion}.
 *
 * <p>Block appearances are uploaded to Rust once; all .mca reading, zlib/gzip decompression,
 * streaming NBT {@code block_states} parsing, downsampling, and multi-section node-level Binary
 * Greedy Meshing execute off-heap on Rust's Rayon thread pool.</p>
 */
public final class SaveRegionLodLoader {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int CACHE_MAGIC = 0x52544D39;
    private static final int MAX_MCA_SCAN_RADIUS_CHUNKS = 1024;
    private static final int MAX_CACHED_REGIONS = 4096;
    private static final int MAX_REGIONS_PER_SCAN = 64;
    private static final int SUBMIT_THREADS = 6;
    private static final AtomicInteger THREAD_ID = new AtomicInteger();

    private final ExecutorService executor = Executors.newFixedThreadPool(SUBMIT_THREADS, task -> {
        Thread thread = new Thread(task, "rtest-save-lod-" + THREAD_ID.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentHashMap<Long, Integer> regionTiers = new ConcurrentHashMap<>();
    private final AtomicInteger activeTasks = new AtomicInteger();
    private volatile NativeSceneBridge uploadedBridge;
    private volatile long generation;

    public void reset() {
        this.generation++;
        this.regionTiers.clear();
    }

    public void scheduleAroundCamera(
        MinecraftServer server,
        ResourceKey<Level> dimension,
        int camChunkX,
        int camChunkZ,
        int nativeRadiusChunks,
        int farRadiusChunks,
        int maxLevel,
        NativeSceneBridge bridge,
        RayTracingTerrainProxyStore store,
        RayTracingTerrainProxyStore.WorldIdentity identity,
        long worldGeneration
    ) {
        if (server == null || bridge == null || store == null || identity == null) {
            return;
        }
        if (this.activeTasks.get() >= SUBMIT_THREADS) {
            return;
        }
        Path regionDir = resolveRegionDir(server, dimension);
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return;
        }
        ensureBlockTableUploaded(bridge);

        int effectiveScanRadius = Math.min(farRadiusChunks, MAX_MCA_SCAN_RADIUS_CHUNKS);
        if (this.regionTiers.size() >= MAX_CACHED_REGIONS * 2) {
            this.regionTiers.clear();
        }
        int minRx = Math.floorDiv(camChunkX - effectiveScanRadius, 32);
        int maxRx = Math.floorDiv(camChunkX + effectiveScanRadius, 32);
        int minRz = Math.floorDiv(camChunkZ - effectiveScanRadius, 32);
        int maxRz = Math.floorDiv(camChunkZ + effectiveScanRadius, 32);
        int camRx = Math.floorDiv(camChunkX, 32);
        int camRz = Math.floorDiv(camChunkZ, 32);
        double tierOneRadius = Math.max(16.0, nativeRadiusChunks + 6.0);
        double tierTwoRadius = Math.max(tierOneRadius + 20.0, effectiveScanRadius > 256 ? 48.0 : 64.0);
        double tierThreeRadius = Math.max(tierTwoRadius + 48.0, effectiveScanRadius > 256 ? 128.0 : 144.0);

        List<long[]> candidates = new ArrayList<>();
        for (int rx = minRx; rx <= maxRx; rx++) {
            for (int rz = minRz; rz <= maxRz; rz++) {
                long regionKey = ((long)rx << 32) | (rz & 0xffffffffL);
                int minCx = rx * 32;
                int maxCx = minCx + 31;
                int minCz = rz * 32;
                int maxCz = minCz + 31;
                int dx = camChunkX < minCx ? minCx - camChunkX : camChunkX > maxCx ? camChunkX - maxCx : 0;
                int dz = camChunkZ < minCz ? minCz - camChunkZ : camChunkZ > maxCz ? camChunkZ - maxCz : 0;
                double chunkDist = Math.hypot(dx, dz);
                int desiredTier;
                if (chunkDist <= tierOneRadius || maxLevel < 2) {
                    desiredTier = Math.min(1, maxLevel);
                } else if (chunkDist <= tierTwoRadius || maxLevel < 3) {
                    desiredTier = Math.min(2, maxLevel);
                } else if (chunkDist <= tierThreeRadius || maxLevel < 4) {
                    desiredTier = Math.min(3, maxLevel);
                } else {
                    desiredTier = Math.min(4, maxLevel);
                }
                Integer existingTier = this.regionTiers.get(regionKey);
                if (existingTier != null && existingTier <= desiredTier) {
                    continue;
                }
                Path mca = regionDir.resolve("r." + rx + "." + rz + ".mca");
                if (Files.isRegularFile(mca)) {
                    long distSq = (long)(rx - camRx) * (rx - camRx) + (long)(rz - camRz) * (rz - camRz);
                    candidates.add(new long[] { rx, rz, regionKey, distSq, desiredTier });
                } else {
                    this.regionTiers.put(regionKey, 0);
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        candidates.sort((a, b) -> {
            int tierCmp = Long.compare(a[4], b[4]);
            return tierCmp != 0 ? tierCmp : Long.compare(a[3], b[3]);
        });
        int limit = Math.min(MAX_REGIONS_PER_SCAN, candidates.size());
        long gen = this.generation;
        for (int i = 0; i < limit; i++) {
            long[] item = candidates.get(i);
            int rx = (int)item[0];
            int rz = (int)item[1];
            long regionKey = item[2];
            int desiredTier = (int)item[4];
            Integer prev = this.regionTiers.put(regionKey, desiredTier);
            if (prev != null && prev <= desiredTier) {
                continue;
            }
            Path mca = regionDir.resolve("r." + rx + "." + rz + ".mca");
            Path cacheFile = resolveCacheFile(server, dimension, rx, rz, desiredTier);
            this.activeTasks.incrementAndGet();
            this.executor.submit(() -> {
                try {
                    if (this.generation != gen) {
                        return;
                    }
                    long mcaMtime = Files.getLastModifiedTime(mca).toMillis();
                    List<NativeSceneBridge.McaNodeMesh> nodes = tryReadRegionCache(bridge, cacheFile, mcaMtime);
                    boolean fromCache = nodes != null;
                    if (!fromCache) {
                        nodes = bridge.importMcaRegion(
                            mca, rx, rz, camChunkX, camChunkZ, 4096, desiredTier);
                        if (this.generation == gen && !nodes.isEmpty()) {
                            writeRegionCache(bridge, cacheFile, mcaMtime, nodes);
                        }
                    }
                    if (this.generation != gen || nodes.isEmpty()) {
                        return;
                    }
                    int loadedCount = 0;
                    for (NativeSceneBridge.McaNodeMesh nm : nodes) {
                        if (this.generation != gen) {
                            return;
                        }
                        RayTracingTerrainLod.NodeKey key = new RayTracingTerrainLod.NodeKey(
                            nm.level(), nm.nx(), nm.ny(), nm.nz());
                        RayTracingTerrainLod.Node node = RayTracingTerrainLod.Node.adoptMesh(
                            key, nm.vertices(), nm.materials());
                        if (node.ready()) {
                            store.load(identity, key, worldGeneration, node.mesh().fingerprint(),
                                RayTracingTerrainProxyStore.OpaqueNodeMesh.from(node.mesh()));
                            loadedCount++;
                        }
                    }
                    if (loadedCount > 0) {
                        LOGGER.info("RTest {} LOD r.{}.{}.mca -> {} proxy nodes (store={})",
                            fromCache ? "cached" : "Rust", rx, rz, loadedCount, store.size());
                    }
                } catch (Throwable throwable) {
                    LOGGER.warn("RTest Rust save LOD skipped r.{}.{}.mca: {}", rx, rz, throwable.toString());
                } finally {
                    this.activeTasks.decrementAndGet();
                }
            });
        }
    }

    private void ensureBlockTableUploaded(NativeSceneBridge bridge) {
        if (this.uploadedBridge == bridge) {
            return;
        }
        synchronized (this) {
            if (this.uploadedBridge == bridge) {
                return;
            }
            List<byte[]> entries = new ArrayList<>();
            int totalBytes = 4;
            for (var entry : BuiltInRegistries.BLOCK.entrySet()) {
                Identifier id = entry.getKey().identifier();
                String name = id.toString();
                if ("minecraft:air".equals(name)
                        || "minecraft:cave_air".equals(name)
                        || "minecraft:void_air".equals(name)) {
                    continue;
                }
                Block block = entry.getValue();
                BlockState state = block.defaultBlockState();
                LodBlockAppearance.Packed packed = LodBlockAppearance.resolveStatic(name, state);
                if (packed.isEmpty()) {
                    continue;
                }
                int rgba = packed.rgba();
                int flags = packed.flags();
                byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
                if (nameBytes.length > 65535) {
                    continue;
                }
                ByteBuffer bb = ByteBuffer.allocate(2 + nameBytes.length + 8).order(ByteOrder.LITTLE_ENDIAN);
                bb.putShort((short)nameBytes.length);
                bb.put(nameBytes);
                bb.putInt(rgba);
                bb.putInt(flags);
                byte[] rec = bb.array();
                entries.add(rec);
                totalBytes += rec.length;
            }
            ByteBuffer full = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
            full.putInt(entries.size());
            for (byte[] rec : entries) {
                full.put(rec);
            }
            bridge.setBlockTable(full.array());
            this.uploadedBridge = bridge;
        }
    }

    private static Path resolveRegionDir(MinecraftServer server, ResourceKey<Level> dimension) {
        Path root = server.getWorldPath(LevelResource.ROOT);
        Identifier id = dimension.identifier();
        Path modern = root.resolve("dimensions").resolve(id.getNamespace()).resolve(id.getPath()).resolve("region");
        if (Files.isDirectory(modern)) {
            return modern;
        }
        if (dimension == Level.OVERWORLD) {
            return root.resolve("region");
        }
        if (dimension == Level.NETHER) {
            return root.resolve("DIM-1").resolve("region");
        }
        if (dimension == Level.END) {
            return root.resolve("DIM1").resolve("region");
        }
        return modern;
    }

    private static Path resolveCacheFile(
            MinecraftServer server, ResourceKey<Level> dimension, int rx, int rz, int tier) {
        Path root = server.getWorldPath(LevelResource.ROOT);
        String dimSafe = dimension.identifier().toString().replaceAll("[^a-zA-Z0-9._-]", "_");
        return root.resolve("rtest_lod_cache").resolve(dimSafe).resolve("r." + rx + "." + rz + ".t" + tier + ".lod");
    }

    static List<NativeSceneBridge.McaNodeMesh> tryReadRegionCache(
        NativeSceneBridge bridge,
        Path cacheFile,
        long expectedMtime
    ) {
        if (bridge != null) {
            try {
                return bridge.readLodCache(cacheFile, expectedMtime);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return tryReadRegionCacheJava(cacheFile, expectedMtime);
    }

    static List<NativeSceneBridge.McaNodeMesh> tryReadRegionCacheJava(Path cacheFile, long expectedMtime) {
        if (!Files.isRegularFile(cacheFile)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new InflaterInputStream(Files.newInputStream(cacheFile))))) {
            if (in.readInt() != CACHE_MAGIC) {
                return null;
            }
            long cachedMtime = in.readLong();
            if (cachedMtime != expectedMtime) {
                return null;
            }
            int count = in.readInt();
            if (count < 0 || count > 65536) {
                return null;
            }
            List<NativeSceneBridge.McaNodeMesh> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int level = in.readInt();
                int nx = in.readInt();
                int ny = in.readInt();
                int nz = in.readInt();
                int vLen = in.readInt();
                int mLen = in.readInt();
                if (vLen < 0 || mLen < 0 || vLen > 8_000_000 || mLen > 32_000_000) {
                    return null;
                }
                byte[] vBytes = in.readNBytes(vLen * Float.BYTES);
                byte[] mBytes = in.readNBytes(mLen * Float.BYTES);
                if (vBytes.length != vLen * Float.BYTES || mBytes.length != mLen * Float.BYTES) {
                    return null;
                }
                float[] verts = new float[vLen];
                float[] mats = new float[mLen];
                ByteBuffer.wrap(vBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(verts);
                ByteBuffer.wrap(mBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(mats);
                list.add(new NativeSceneBridge.McaNodeMesh(level, nx, ny, nz, verts, mats));
            }
            return list;
        } catch (IOException ignored) {
            return null;
        }
    }

    static void writeRegionCache(
        NativeSceneBridge bridge,
        Path cacheFile,
        long mcaMtime,
        List<NativeSceneBridge.McaNodeMesh> nodes
    ) {
        if (bridge != null) {
            try {
                bridge.writeLodCache(cacheFile, mcaMtime, nodes);
            } catch (Throwable ignored) {
            }
            return;
        }
        writeRegionCacheJava(cacheFile, mcaMtime, nodes);
    }

    static void writeRegionCacheJava(
        Path cacheFile,
        long mcaMtime,
        List<NativeSceneBridge.McaNodeMesh> nodes
    ) {
        try {
            Files.createDirectories(cacheFile.getParent());
            Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                    new DeflaterOutputStream(Files.newOutputStream(tmp))))) {
                out.writeInt(CACHE_MAGIC);
                out.writeLong(mcaMtime);
                out.writeInt(nodes.size());
                for (NativeSceneBridge.McaNodeMesh nm : nodes) {
                    out.writeInt(nm.level());
                    out.writeInt(nm.nx());
                    out.writeInt(nm.ny());
                    out.writeInt(nm.nz());
                    float[] verts = nm.vertices();
                    float[] mats = nm.materials();
                    out.writeInt(verts.length);
                    out.writeInt(mats.length);
                    byte[] vBytes = new byte[verts.length * Float.BYTES];
                    ByteBuffer.wrap(vBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(verts);
                    out.write(vBytes);
                    byte[] mBytes = new byte[mats.length * Float.BYTES];
                    ByteBuffer.wrap(mBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(mats);
                    out.write(mBytes);
                }
            }
            Files.move(tmp, cacheFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
    }
}
