package com.rtest.compat.sodium;

import com.rtest.client.SodiumTerrainMeshCache;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.caffeinemc.mods.sodium.client.render.texture.SpriteFinderCache;
import net.minecraft.world.level.block.state.BlockState;

/** Optional adapter; only the gated Sodium mixins load this class. */
public final class SodiumTerrainCapture {
    private static final java.util.concurrent.atomic.AtomicBoolean REPORTED_FAILURE = new java.util.concurrent.atomic.AtomicBoolean();

    private SodiumTerrainCapture() { }

    public static void capture(BlockState state, MutableQuadViewImpl quad,
                               ChunkVertexEncoder.Vertex[] vertices) {
        var build = SodiumTerrainMeshCache.active();
        if (build == null || !build.accepting()) return;
        // A custom model emitter may bypass DefaultModelEmitter. Do not guess from visible
        // quads or leak the preceding block's policy; let the complete CPU path classify it.
        if (!build.modelEmissionKnown()) {
            build.fail(SodiumTerrainMeshCache.Failure.MODEL_EMISSION_CONTEXT);
            return;
        }
        try {
            var sprite = quad.sprite(SpriteFinderCache.forBlockAtlas());
            var layer = quad.getRenderType();
            if (state == null || sprite == null || layer == null || vertices.length != 4
                || !sprite.atlasLocation().equals(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS)) {
                build.fail(SodiumTerrainMeshCache.Failure.INVALID_QUAD);
                return;
            }
            ChunkVertexEncoder.Vertex v0 = vertices[0], v1 = vertices[1], v2 = vertices[2], v3 = vertices[3];
            validateVertex(v0);
            validateVertex(v1);
            validateVertex(v2);
            validateVertex(v3);
            int emission = quad instanceof SodiumQuadEmissionView view
                ? view.rtest$getLightEmission()
                : (quad.emissive() ? 15 : 0);
            build.appendPrimitive(
                state,
                sprite,
                quad.getLightFace(),
                layer.translucent(),
                build.modelHasAuthoredEmission(),
                emission,
                v0.x, v0.y, v0.z, v0.u, v0.v, rgb(v0.color),
                v1.x, v1.y, v1.z, v1.u, v1.v, rgb(v1.color),
                v2.x, v2.y, v2.z, v2.u, v2.v, rgb(v2.color),
                v3.x, v3.y, v3.z, v3.u, v3.v, rgb(v3.color));
        } catch (RuntimeException | LinkageError exception) {
            build.fail(SodiumTerrainMeshCache.Failure.CAPTURE_EXCEPTION);
            if (REPORTED_FAILURE.compareAndSet(false, true)) {
                com.mojang.logging.LogUtils.getLogger().warn(
                    "RTest could not capture a Sodium block quad; using complete CPU terrain capture", exception);
            }
        }
    }

    private static void validateVertex(ChunkVertexEncoder.Vertex v) {
        if (!Float.isFinite(v.x) || !Float.isFinite(v.y) || !Float.isFinite(v.z)
            || !Float.isFinite(v.u) || !Float.isFinite(v.v)) {
            throw new IllegalArgumentException("Non-finite Sodium vertex");
        }
    }

    private static int rgb(int abgr) {
        return (abgr & 255) << 16 | abgr & 0xFF00 | abgr >>> 16 & 255;
    }
}
