package com.rtest.client;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Immutable, sprite-aware snapshots of Sodium block quads before vertex compression.
 * No Sodium types escape into this cache or the scene consumer. Build tokens are taken
 * when a task is created, and only outputs accepted by Sodium may publish them.
 */
public final class SodiumTerrainMeshCache {
    private static final int SHARD_COUNT = 16;
    private static final int SHARD_MASK = SHARD_COUNT - 1;
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_GENERATIONS = 8192;
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final int MAX_ENTRIES_PER_SHARD = Math.max(1, MAX_ENTRIES / SHARD_COUNT);
    private static final int MAX_GENERATIONS_PER_SHARD = Math.max(1, MAX_GENERATIONS / SHARD_COUNT);
    private static final long MAX_BYTES_PER_SHARD = Math.max(1024L * 1024L, MAX_BYTES / SHARD_COUNT);
    public static final int MAX_SECTION_QUADS = 32768;
    private static final Shard[] SHARDS = createShards();
    private static final ThreadLocal<Build> ACTIVE = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicLong epoch =
        new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.LongAdder published = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder staleResults = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder evicted = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder invalidated = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder hits = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder misses = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder generationRollovers = new java.util.concurrent.atomic.LongAdder();

    private static Shard[] createShards() {
        Shard[] shards = new Shard[SHARD_COUNT];
        for (int i = 0; i < SHARD_COUNT; i++) {
            shards[i] = new Shard();
        }
        return shards;
    }

    private static Shard shardFor(long key) {
        int hash = (int)(key ^ (key >>> 32));
        return SHARDS[(hash ^ (hash >>> 16)) & SHARD_MASK];
    }

    private static final class Shard {
        final Map<Long, Mesh> meshes = new LinkedHashMap<>(32, 0.75F, true);
        final Map<Long, Long> generations = new java.util.HashMap<>();
        long cachedBytes;
    }
    public enum Failure { QUAD_LIMIT, MESH_APPENDER, INVALID_QUAD, CAPTURE_EXCEPTION, PARTIAL_EMISSION, TOPOLOGY, MODEL_EMISSION_CONTEXT }
    private static final java.util.concurrent.atomic.LongAdder[] FAILURES =
        java.util.Arrays.stream(Failure.values()).map(x -> new java.util.concurrent.atomic.LongAdder())
            .toArray(java.util.concurrent.atomic.LongAdder[]::new);

    private SodiumTerrainMeshCache() { }

    public record Token(long sectionKey, long epoch, long generation) { }

    public record Quad(BlockState state, BakedQuad geometry, int color0, int color1, int color2, int color3,
                       boolean modelHasAuthoredEmission) {
        public Quad(BlockState state, BakedQuad geometry, int color0, int color1, int color2, int color3) {
            this(state, geometry, color0, color1, color2, color3, false);
        }

        int triangleColor(int a, int b, int c) {
            return averageColor(color(a), color(b), color(c));
        }

        private int color(int vertex) {
            return switch (vertex) {
                case 0 -> color0; case 1 -> color1; case 2 -> color2; case 3 -> color3;
                default -> throw new IllegalArgumentException("Invalid quad vertex");
            };
        }
    }

    public record Mesh(List<Quad> quads) {
        public Mesh { quads = List.copyOf(quads); }
        // Conservative bound includes the copied positions, material info and quad objects.
        long byteSize() { return 256L + 512L * quads.size(); }
    }

    public record Pending(Token token, Mesh mesh) { }

    public static Token begin(SectionPos section) {
        long key = section.asLong();
        Shard shard = shardFor(key);
        synchronized (shard) {
            if (!shard.generations.containsKey(key) && shard.generations.size() >= MAX_GENERATIONS_PER_SHARD) {
                epoch.incrementAndGet();
                shard.generations.clear();
                generationRollovers.increment();
            }
            shard.generations.putIfAbsent(key, 0L);
            return new Token(key, epoch.get(), shard.generations.get(key));
        }
    }

    public static Build open(Token token) {
        if (ACTIVE.get() != null) throw new IllegalStateException("Nested Sodium terrain build");
        Build build = new Build(token);
        ACTIVE.set(build);
        return build;
    }

    public static Build active() { return ACTIVE.get(); }

    public static final class Build implements AutoCloseable {
        private final Token token;
        private final List<Quad> quads = new ArrayList<>();
        private boolean failed;
        private boolean modelHasAuthoredEmission;
        private boolean modelEmissionKnown;
        private int fluidDepth;
        private long fluidVertices;
        private long submittedVertices;

        private Build(Token token) { this.token = token; }

        public boolean accepting() { return !failed; }

        public void resetModelEmission() {
            modelHasAuthoredEmission = false;
            modelEmissionKnown = false;
        }

        public void setModelHasAuthoredEmission(boolean value) {
            modelHasAuthoredEmission = value;
            modelEmissionKnown = true;
        }

        public boolean modelHasAuthoredEmission() { return modelHasAuthoredEmission; }

        public boolean modelEmissionKnown() { return modelEmissionKnown; }

        public void append(Quad quad) {
            if (failed) return;
            if (quads.size() >= MAX_SECTION_QUADS) {
                fail(Failure.QUAD_LIMIT);
                return;
            }
            quads.add(quad);
        }

        public void beginFluid() { fluidDepth++; }

        public void endFluid() { fluidDepth--; }

        public void submitted(int vertices) {
            submittedVertices += vertices;
            if (fluidDepth > 0) fluidVertices += vertices;
        }

        public void fail(Failure reason) {
            if (!failed) FAILURES[reason.ordinal()].increment();
            failed = true;
            quads.clear();
        }

        /** Validate all submitted vertices, while retaining only the complete block component. */
        public Pending finish(long uploadedVertices) {
            if (failed) return null;
            if (fluidDepth != 0 || uploadedVertices != submittedVertices
                || 4L * quads.size() + fluidVertices != submittedVertices) {
                fail(Failure.TOPOLOGY);
                return null;
            }
            return new Pending(token, new Mesh(quads));
        }

        @Override public void close() {
            if (ACTIVE.get() == this) ACTIVE.remove();
            quads.clear();
        }
    }

    public static boolean publish(Pending pending) {
        if (pending == null) return false;
        Token token = pending.token();
        Shard shard = shardFor(token.sectionKey());
        synchronized (shard) {
            if (token.epoch() != epoch.get()
                || token.generation() != shard.generations.getOrDefault(token.sectionKey(), 0L)) {
                staleResults.increment();
                return false;
            }
            published.increment();
            remove(shard, token.sectionKey());
            Mesh mesh = pending.mesh();
            shard.meshes.put(token.sectionKey(), mesh);
            shard.cachedBytes += mesh.byteSize();
            while (shard.meshes.size() > MAX_ENTRIES_PER_SHARD || shard.cachedBytes > MAX_BYTES_PER_SHARD) {
                evicted.increment();
                remove(shard, shard.meshes.entrySet().iterator().next().getKey());
            }
            return true;
        }
    }

    static Mesh get(BlockPos origin) {
        long key = SectionPos.asLong(origin);
        Shard shard = shardFor(key);
        Mesh mesh;
        synchronized (shard) {
            mesh = shard.meshes.get(key);
        }
        if (mesh == null) misses.increment(); else hits.increment();
        return mesh;
    }

    static String diagnostics() {
        StringBuilder reasons = new StringBuilder();
        for (Failure reason : Failure.values()) {
            long count = FAILURES[reason.ordinal()].sum();
            if (count > 0) reasons.append(reason).append('=').append(count).append(' ');
        }
        int totalEntries = 0;
        long totalBytes = 0L;
        for (Shard shard : SHARDS) {
            synchronized (shard) {
                totalEntries += shard.meshes.size();
                totalBytes += shard.cachedBytes;
            }
        }
        return "cached=" + totalEntries + " estimatedMiB=" + totalBytes / (1024 * 1024)
            + " published=" + published.sum() + " stale=" + staleResults.sum() + " evicted=" + evicted.sum()
            + " invalidated=" + invalidated.sum() + " hits=" + hits.sum() + " misses=" + misses.sum()
            + " generationRollovers=" + generationRollovers.sum() + " rejected={" + reasons + "}";
    }

    public static void invalidate(BlockPos origin) {
        long key = SectionPos.asLong(origin);
        Shard shard = shardFor(key);
        synchronized (shard) {
            // An unseen section cannot have an in-flight token: begin() registers every task.
            // Avoid filling the generation table with air/unbuilt layers on chunk events.
            if (!shard.generations.containsKey(key) && !shard.meshes.containsKey(key)) return;
            shard.generations.put(key, shard.generations.getOrDefault(key, 0L) + 1L);
            if (shard.meshes.containsKey(key)) invalidated.increment();
            remove(shard, key);
            if (shard.generations.size() > MAX_GENERATIONS_PER_SHARD) {
                epoch.incrementAndGet();
                shard.generations.clear();
                // Epoch rejects older in-flight tasks. Unrelated published meshes remain valid.
                generationRollovers.increment();
            }
        }
    }

    static void invalidateChunk(ChunkPos chunk, int minY, int maxY) {
        for (int y = minY; y <= maxY; y++) invalidate(new BlockPos(chunk.x() * 16, y * 16, chunk.z() * 16));
    }

    public static void invalidateAll() {
        epoch.incrementAndGet();
        for (Shard shard : SHARDS) {
            synchronized (shard) {
                shard.generations.clear();
                shard.meshes.clear();
                shard.cachedBytes = 0L;
            }
        }
    }

    private static void remove(Shard shard, long key) {
        Mesh old = shard.meshes.remove(key);
        if (old != null) shard.cachedBytes -= old.byteSize();
    }

    static int averageColor(int a, int b, int c) {
        int r = ((a >>> 16 & 255) + (b >>> 16 & 255) + (c >>> 16 & 255)) / 3;
        int g = ((a >>> 8 & 255) + (b >>> 8 & 255) + (c >>> 8 & 255)) / 3;
        int blue = ((a & 255) + (b & 255) + (c & 255)) / 3;
        return r << 16 | g << 8 | blue;
    }
}
