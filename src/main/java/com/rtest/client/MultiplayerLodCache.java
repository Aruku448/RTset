package com.rtest.client;

import com.mojang.logging.LogUtils;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.slf4j.Logger;

/**
 * Persistent disk cache for multiplayer LOD proxy nodes, keyed by server identity and dimension.
 *
 * <p>In singleplayer, {@link SaveRegionLodLoader} reads Anvil (.mca) files directly; in
 * multiplayer where no local world save exists, explored LOD nodes are persisted to
 * {@code <gameDir>/rtest_lod_cache/} and reloaded asynchronously across sessions.</p>
 */
public final class MultiplayerLodCache {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int FILE_MAGIC = 0x52544C31;
    private static final AtomicInteger THREAD_ID = new AtomicInteger();

    private final ExecutorService executor = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "rtest-mp-lod-cache-" + THREAD_ID.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });
    private final Set<RayTracingTerrainLod.NodeKey> persistedOrLoaded = ConcurrentHashMap.newKeySet();
    private volatile String activeBucket = "";

    public void reset() {
        this.persistedOrLoaded.clear();
        this.activeBucket = "";
    }

    public static String serverDimensionKey(Minecraft minecraft, ClientLevel level) {
        String serverPart = "unknown";
        if (minecraft.getCurrentServer() != null) {
            serverPart = minecraft.getCurrentServer().ip;
        }
        String dimPart = level == null ? "overworld" : level.dimension().identifier().toString();
        String raw = serverPart + "_" + dimPart;
        return raw.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    public void saveNodeAsync(
        Minecraft minecraft,
        ClientLevel level,
        RayTracingTerrainLod.NodeKey key,
        long fingerprint,
        RayTracingTerrainProxyStore.OpaqueNodeMesh mesh
    ) {
        if (minecraft == null || level == null || key == null || mesh == null || minecraft.getSingleplayerServer() != null) {
            return;
        }
        String bucket = serverDimensionKey(minecraft, level);
        if (!bucket.equals(this.activeBucket)) {
            this.persistedOrLoaded.clear();
            this.activeBucket = bucket;
        }
        if (!this.persistedOrLoaded.add(key)) {
            return;
        }
        Path file = cacheFile(minecraft, bucket, key);
        float[] verts = mesh.vertices();
        float[] mats = mesh.materialData();
        this.executor.submit(() -> {
            try {
                Files.createDirectories(file.getParent());
                try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                    out.writeInt(FILE_MAGIC);
                    out.writeLong(fingerprint);
                    out.writeInt(verts.length);
                    out.writeInt(mats.length);
                    for (float v : verts) out.writeFloat(v);
                    for (float m : mats) out.writeFloat(m);
                }
            } catch (IOException ignored) {
            }
        });
    }

    public void loadNearbyAsync(
        Minecraft minecraft,
        ClientLevel level,
        int camChunkX,
        int camChunkZ,
        int farRadiusChunks,
        RayTracingTerrainProxyStore store,
        RayTracingTerrainProxyStore.WorldIdentity identity,
        long worldGeneration
    ) {
        if (minecraft == null || level == null || store == null || identity == null
                || minecraft.getSingleplayerServer() != null) {
            return;
        }
        String bucket = serverDimensionKey(minecraft, level);
        if (!bucket.equals(this.activeBucket)) {
            this.persistedOrLoaded.clear();
            this.activeBucket = bucket;
        }
        Path dir = minecraft.gameDirectory.toPath().resolve("rtest_lod_cache").resolve(bucket);
        if (!Files.isDirectory(dir)) {
            return;
        }
        this.executor.submit(() -> {
            try (var stream = Files.list(dir)) {
                int loaded = 0;
                for (Path file : (Iterable<Path>)stream::iterator) {
                    if (loaded >= 64) {
                        break;
                    }
                    String name = file.getFileName().toString();
                    if (!name.endsWith(".bin")) {
                        continue;
                    }
                    RayTracingTerrainLod.NodeKey key = parseFileName(name);
                    if (key == null || this.persistedOrLoaded.contains(key)) {
                        continue;
                    }
                    int span = key.sectionsPerAxis();
                    int cx = key.x() * span + span / 2;
                    int cz = key.z() * span + span / 2;
                    if (Math.abs(cx - camChunkX) > farRadiusChunks || Math.abs(cz - camChunkZ) > farRadiusChunks) {
                        continue;
                    }
                    try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                        if (in.readInt() != FILE_MAGIC) {
                            continue;
                        }
                        long fp = in.readLong();
                        int vLen = in.readInt();
                        int mLen = in.readInt();
                        if (vLen <= 0 || vLen % 9 != 0 || mLen != (vLen / 9) * 28) {
                            continue;
                        }
                        float[] verts = new float[vLen];
                        float[] mats = new float[mLen];
                        for (int i = 0; i < vLen; i++) verts[i] = in.readFloat();
                        for (int i = 0; i < mLen; i++) mats[i] = in.readFloat();
                        RayTracingTerrainLod.Node node = RayTracingTerrainLod.Node.fromMesh(key, verts, mats);
                        if (node.ready()) {
                            if (store.load(identity, key, worldGeneration, fp,
                                    RayTracingTerrainProxyStore.OpaqueNodeMesh.from(node.mesh()))) {
                                this.persistedOrLoaded.add(key);
                                loaded++;
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }
                if (loaded > 0) {
                    LOGGER.debug("RTest multiplayer LOD cache restored {} nodes from {}", loaded, dir);
                }
            } catch (IOException ignored) {
            }
        });
    }

    private static Path cacheFile(Minecraft minecraft, String bucket, RayTracingTerrainLod.NodeKey key) {
        return minecraft.gameDirectory.toPath()
            .resolve("rtest_lod_cache")
            .resolve(bucket)
            .resolve(key.level() + "_" + key.x() + "_" + key.y() + "_" + key.z() + ".bin");
    }

    private static RayTracingTerrainLod.NodeKey parseFileName(String name) {
        String base = name.substring(0, name.length() - 4);
        String[] parts = base.split("_");
        if (parts.length != 4) {
            return null;
        }
        try {
            int level = Integer.parseInt(parts[0]);
            int x = Integer.parseInt(parts[1]);
            int y = Integer.parseInt(parts[2]);
            int z = Integer.parseInt(parts[3]);
            return new RayTracingTerrainLod.NodeKey(level, x, y, z);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
