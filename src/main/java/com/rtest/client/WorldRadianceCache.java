package com.rtest.client;

import java.util.Objects;

/**
 * Production host helper and GLSL ABI generator for the spatial-hash world-space diffuse
 * irradiance cache (productionizing {@code RadianceCacheExperiment}).
 *
 * <p>Cell positions must be provided in a stable caller-owned spatial anchor. The generation
 * counter represents scene/material/light topology validity rather than render-frame index.</p>
 */
public final class WorldRadianceCache {
    public static final int MAGIC = 0x52434331; // "RCC1"
    public static final int STATIC_OPAQUE_DIFFUSE = 7;
    public static final int HEADER_WORDS = 16;
    public static final int ENTRY_WORDS = 8;
    public static final int RECORD_WORDS = 16;

    public static final int MIN_SLOTS = 1024;
    public static final int DEFAULT_SLOTS = 1 << 16;
    public static final int MAX_SLOTS = 1 << 20;

    public static final float DEFAULT_CELL_SIZE = 0.5f;
    public static final int DEFAULT_MINIMUM_SAMPLES = 4;
    public static final float DEFAULT_MAX_RELATIVE_VARIANCE = 0.25f;
    public static final float MAX_TRAINING_IRRADIANCE = 64.0f;

    public static final float Q_MEAN_SCALE = 1024.0f;
    public static final float Q_MOMENT_SCALE = 16.0f;

    public record Config(
        boolean enabled,
        int slots,
        float cellSize,
        int minimumSamples,
        float maxRelativeVariance
    ) {
        public Config {
            validateSlots(slots);
            if (!Float.isFinite(cellSize) || cellSize <= 0.0f) {
                throw new IllegalArgumentException("cellSize must be finite and positive: " + cellSize);
            }
            if (minimumSamples < 1) {
                throw new IllegalArgumentException("minimumSamples must be >= 1: " + minimumSamples);
            }
            if (!Float.isFinite(maxRelativeVariance) || maxRelativeVariance < 0.0f) {
                throw new IllegalArgumentException("maxRelativeVariance must be finite and >= 0: " + maxRelativeVariance);
            }
        }

        public long cacheBufferBytes() {
            return ((long) HEADER_WORDS + (long) slots * ENTRY_WORDS) * Integer.BYTES;
        }
    }

    public record CellKey(int x, int y, int z, int packedNormal, int material) { }

    private Config config;
    private int generation = 1;
    private long lastSceneVersion = Long.MIN_VALUE;
    private long lastLightVersion = Long.MIN_VALUE;

    public WorldRadianceCache() {
        this(defaultConfig(false));
    }

    public WorldRadianceCache(Config config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public static Config defaultConfig(boolean enabled) {
        return new Config(enabled, DEFAULT_SLOTS, DEFAULT_CELL_SIZE,
            DEFAULT_MINIMUM_SAMPLES, DEFAULT_MAX_RELATIVE_VARIANCE);
    }

    public static Config fromClientConfig() {
        boolean enabled = RayTracingClientConfig.INSTANCE != null
            && RayTracingClientConfig.INSTANCE.radianceCacheEnabled.get();
        return defaultConfig(enabled);
    }

    public Config config() {
        return config;
    }

    public void updateConfig(Config next) {
        Objects.requireNonNull(next, "next");
        boolean layoutChanged = next.slots() != config.slots()
            || Float.compare(next.cellSize(), config.cellSize()) != 0;
        this.config = next;
        if (layoutChanged) {
            invalidate();
        }
    }

    public int generation() {
        return generation;
    }

    /** Advances generation (never 0) to logically invalidate all cached entries. */
    public int invalidate() {
        generation++;
        if (generation == 0) {
            generation = 1;
        }
        return generation;
    }

    /**
     * Tracks scene and emitter topology versions; invalidates the cache generation whenever
     * either changes. Returns {@code true} if an invalidation occurred.
     */
    public boolean syncSceneVersions(long sceneVersion, long lightVersion) {
        if (lastSceneVersion == sceneVersion && lastLightVersion == lightVersion) {
            return false;
        }
        lastSceneVersion = sceneVersion;
        lastLightVersion = lightVersion;
        invalidate();
        return true;
    }

    /**
     * Encodes the 16-word GPU buffer header matching {@link #glslFunctions(int, int)}.
     *
     * <p>Word layout:
     * {@code [0]=MAGIC, [1]=slots, [2]=HEADER_WORDS (cacheOffset), [3]=generation,
     * [4]=minimumSamples, [5]=floatBits(maxRelativeVariance), [6]=floatBits(cellSize),
     * [7]=enabled?1:0, [8..15]=0}.</p>
     */
    public int[] encodeHeader() {
        return encodeHeader(config, generation);
    }

    public static int[] encodeHeader(Config config, int generation) {
        Objects.requireNonNull(config, "config");
        int[] header = new int[HEADER_WORDS];
        header[0] = MAGIC;
        header[1] = config.slots();
        header[2] = HEADER_WORDS;
        header[3] = generation;
        header[4] = config.minimumSamples();
        header[5] = Float.floatToRawIntBits(config.maxRelativeVariance());
        header[6] = Float.floatToRawIntBits(config.cellSize());
        header[7] = config.enabled() ? 1 : 0;
        return header;
    }

    public static void validateSlots(int slots) {
        if (slots < MIN_SLOTS || slots > MAX_SLOTS || (slots & (slots - 1)) != 0) {
            throw new IllegalArgumentException(
                "slots must be a power of two in [" + MIN_SLOTS + ", " + MAX_SLOTS + "]: " + slots);
        }
    }

    public static int packNormal(double nx, double ny, double nz) {
        double length = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (!Double.isFinite(length) || length < 1e-10) {
            throw new IllegalArgumentException("normal must be finite and non-zero");
        }
        return normalComponent(nx / length)
            | (normalComponent(ny / length) << 10)
            | (normalComponent(nz / length) << 20);
    }

    public static CellKey quantize(double x, double y, double z, double cellSize,
                                   double nx, double ny, double nz, int material) {
        if (!Double.isFinite(cellSize) || cellSize <= 0.0) {
            throw new IllegalArgumentException("cellSize must be finite and positive: " + cellSize);
        }
        return new CellKey(
            cell(x, cellSize),
            cell(y, cellSize),
            cell(z, cellSize),
            packNormal(nx, ny, nz),
            material);
    }

    /** FNV-1a + Murmur3 finalizer matching GLSL {@code worldRadianceCacheHash} bit-for-bit. */
    public static int hashKey(CellKey key) {
        Objects.requireNonNull(key, "key");
        int h = 0x811c9dc5;
        h = (h ^ key.x()) * 16777619;
        h = (h ^ key.y()) * 16777619;
        h = (h ^ key.z()) * 16777619;
        h = (h ^ key.packedNormal()) * 16777619;
        h = (h ^ key.material()) * 16777619;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        h ^= h >>> 16;
        return h;
    }

    public static int slot(CellKey key, int slots) {
        validateSlots(slots);
        return hashKey(key) & (slots - 1);
    }

    /** Converts Lambertian outgoing radiance to incident irradiance; rejects near-zero albedo. */
    public static double[] lambertianIrradiance(double[] outgoing, double[] albedo) {
        if (outgoing == null || albedo == null || outgoing.length != 3 || albedo.length != 3) {
            throw new IllegalArgumentException("RGB arrays of length 3 required");
        }
        double[] result = new double[3];
        for (int c = 0; c < 3; c++) {
            if (!Double.isFinite(outgoing[c]) || outgoing[c] < 0.0
                || !Double.isFinite(albedo[c]) || albedo[c] <= 1e-4 || albedo[c] > 1.0) {
                throw new IllegalArgumentException("unidentifiable irradiance at channel " + c);
            }
            result[c] = outgoing[c] * Math.PI / albedo[c];
            if (!Double.isFinite(result[c])) {
                throw new IllegalArgumentException("irradiance overflow at channel " + c);
            }
        }
        return result;
    }

    /** Checks variance convergence including fixed-point quantization uncertainty bounds. */
    public static boolean isVarianceConverged(float mean, float secondMoment, float maxRelativeVariance) {
        if (!Float.isFinite(mean) || !Float.isFinite(secondMoment) || !Float.isFinite(maxRelativeVariance)) {
            return false;
        }
        float uncertainty = 0.03125f + (2.0f * mean + 0.00048828125f) * 0.00048828125f;
        float variance = Math.max(secondMoment - mean * mean, 0.0f) + uncertainty;
        return variance <= maxRelativeVariance * (mean * mean + 1.0f);
    }

    private static int normalComponent(double x) {
        double clamped = Math.max(-1.0, Math.min(1.0, x));
        return (int) Math.floor((clamped * 0.5 + 0.5) * 1023.0 + 0.5);
    }

    private static int cell(double coord, double cellSize) {
        double value = Math.floor(coord / cellSize);
        if (!Double.isFinite(value) || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("cell coordinate overflow: " + coord);
        }
        return (int) value;
    }

    /**
     * Generates self-contained GLSL 460 spatial-hash diffuse irradiance lookup and update
     * functions ready to be included into raygen or compute shaders at the given descriptor
     * set and binding slot.
     */
    public static String glslFunctions(int descriptorSet, int binding) {
        return """
            // Spatial-hash world-space diffuse irradiance cache (Vulkan 1.2 uint atomics).
            // Header (16 words): [0]=magic, [1]=slots, [2]=cacheOffset, [3]=generation,
            // [4]=minSamples, [5]=maxRelVarBits, [6]=cellSizeBits, [7]=enabled.
            // Entry stride (8 words): [0]=tagHash (keyHash ^ generation), [1]=sampleCount,
            // [2..4]=sumRGB (Q1024), [5..7]=secondMomentRGB (Q16).
            layout(set = %d, binding = %d, std430) buffer WorldRadianceCacheBuffer {
                uint words[];
            } worldRadianceCache;
            uint worldRadianceCachePackNormalComponent(float c) {
                return uint(floor((clamp(c, -1.0, 1.0) * 0.5 + 0.5) * 1023.0 + 0.5));
            }
            uint worldRadianceCachePackNormal(vec3 n) {
                vec3 unit = normalize(n);
                return worldRadianceCachePackNormalComponent(unit.x)
                    | (worldRadianceCachePackNormalComponent(unit.y) << 10u)
                    | (worldRadianceCachePackNormalComponent(unit.z) << 20u);
            }
            uint worldRadianceCacheHash(vec3 pos, vec3 normal, uint materialId, float cellSize) {
                ivec3 c = ivec3(floor(pos / max(cellSize, 1.0e-4)));
                uint packedNormal = worldRadianceCachePackNormal(normal);
                uint h = 2166136261u;
                h = (h ^ uint(c.x)) * 16777619u;
                h = (h ^ uint(c.y)) * 16777619u;
                h = (h ^ uint(c.z)) * 16777619u;
                h = (h ^ packedNormal) * 16777619u;
                h = (h ^ materialId) * 16777619u;
                h ^= h >> 16u;
                h *= 0x7feb352du;
                h ^= h >> 15u;
                h *= 0x846ca68bu;
                h ^= h >> 16u;
                return h;
            }
            uint worldRadianceCacheTag(uint keyHash, uint generation) {
                uint tag = keyHash ^ (generation * 0x9e3779b9u);
                return tag == 0xffffffffu ? 0xfffffffeu : tag;
            }
            bool worldRadianceCacheQuery(vec3 pos, vec3 normal, uint materialId, uint flags,
                    vec3 diffuseAlbedo, vec3 beta, out vec3 contribution) {
                contribution = vec3(0.0);
                if (worldRadianceCache.words[7] == 0u || flags != 7u) return false;
                uint slots = worldRadianceCache.words[1];
                if (slots == 0u) return false;
                uint cacheBase = worldRadianceCache.words[2];
                uint generation = worldRadianceCache.words[3];
                uint minSamples = worldRadianceCache.words[4];
                float varianceLimit = uintBitsToFloat(worldRadianceCache.words[5]);
                float cellSize = uintBitsToFloat(worldRadianceCache.words[6]);
                uint keyHash = worldRadianceCacheHash(pos, normal, materialId, cellSize);
                uint slotIndex = keyHash & (slots - 1u);
                uint entry = cacheBase + slotIndex * 8u;
                uint expectedTag = worldRadianceCacheTag(keyHash, generation);
                uint tag = worldRadianceCache.words[entry];
                uint n = worldRadianceCache.words[entry + 1u];
                if (tag != expectedTag || n < minSamples) return false;
                vec3 mean;
                for (uint j = 0u; j < 3u; j++) {
                    mean[j] = float(worldRadianceCache.words[entry + 2u + j]) / (1024.0 * float(n));
                    float moment = float(worldRadianceCache.words[entry + 5u + j]) / (16.0 * float(n));
                    float uncertainty = 0.03125 + (2.0 * mean[j] + 0.00048828125) * 0.00048828125;
                    float variance = max(moment - mean[j] * mean[j], 0.0) + uncertainty;
                    if (variance > varianceLimit * (mean[j] * mean[j] + 1.0)) return false;
                    if (isnan(diffuseAlbedo[j]) || isinf(diffuseAlbedo[j])
                        || diffuseAlbedo[j] < 0.0 || diffuseAlbedo[j] > 1.0
                        || isnan(beta[j]) || isinf(beta[j])
                        || beta[j] < 0.0 || beta[j] > 65504.0) return false;
                }
                contribution = beta * diffuseAlbedo * mean * (1.0 / 3.141592653589793);
                return true;
            }
            void worldRadianceCacheAccumulate(vec3 pos, vec3 normal, uint materialId,
                    uint flags, vec3 irradiance) {
                if (worldRadianceCache.words[7] == 0u || flags != 7u) return;
                for (uint j = 0u; j < 3u; j++) {
                    if (isnan(irradiance[j]) || isinf(irradiance[j])
                        || irradiance[j] < 0.0 || irradiance[j] > 64.0) return;
                }
                uint slots = worldRadianceCache.words[1];
                if (slots == 0u) return;
                uint cacheBase = worldRadianceCache.words[2];
                uint generation = worldRadianceCache.words[3];
                float cellSize = uintBitsToFloat(worldRadianceCache.words[6]);
                uint keyHash = worldRadianceCacheHash(pos, normal, materialId, cellSize);
                uint slotIndex = keyHash & (slots - 1u);
                uint entry = cacheBase + slotIndex * 8u;
                uint desiredTag = worldRadianceCacheTag(keyHash, generation);
                uint prev = atomicCompSwap(worldRadianceCache.words[entry], 0xffffffffu, desiredTag);
                if (prev != 0xffffffffu && prev != desiredTag) return;
                atomicAdd(worldRadianceCache.words[entry + 1u], 1u);
                for (uint j = 0u; j < 3u; j++) {
                    float x = irradiance[j];
                    atomicAdd(worldRadianceCache.words[entry + 2u + j], uint(floor(x * 1024.0 + 0.5)));
                    atomicAdd(worldRadianceCache.words[entry + 5u + j], uint(floor(x * x * 16.0 + 0.5)));
                }
            }
            """.formatted(descriptorSet, binding);
    }

    /**
     * Complete Vulkan 1.2 compute shader for clearing/invalidating {@link WorldRadianceCache}
     * slots (phase 0 = full clear, phase 1 = halving temporal decay for active cells).
     */
    public static String computeMaintenanceShader(int descriptorSet, int binding) {
        return """
            #version 460
            layout(local_size_x = 128) in;
            """ + glslFunctions(descriptorSet, binding) + """
            layout(push_constant) uniform RadianceCacheDispatch {
                uint phase;
                uint slotCount;
            } rcDispatch;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i >= rcDispatch.slotCount) return;
                uint cacheBase = worldRadianceCache.words[2];
                uint entry = cacheBase + i * 8u;
                if (rcDispatch.phase == 0u) {
                    worldRadianceCache.words[entry] = 0xffffffffu;
                    for (uint j = 1u; j < 8u; j++) {
                        worldRadianceCache.words[entry + j] = 0u;
                    }
                    return;
                }
                uint n = worldRadianceCache.words[entry + 1u];
                if (n > 256u) {
                    worldRadianceCache.words[entry + 1u] = n >> 1u;
                    for (uint j = 2u; j < 8u; j++) {
                        worldRadianceCache.words[entry + j] >>= 1u;
                    }
                }
            }
            """;
    }
}
