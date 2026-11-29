package com.rtest.client;

import java.util.List;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.neoforged.neoforge.client.model.quad.BakedColors;
import net.neoforged.neoforge.client.model.quad.BakedNormals;
import org.joml.Vector3f;

/** Exercises the emission policy and Sodium snapshots without a Vulkan device. */
public final class ModelEmissionTest {
    public static void main(String[] args) {
        BakedQuad shade = quad(0);
        BakedQuad bulb = quad(15);
        var lampParts = List.<BlockStateModelPart>of(
            new Part(null, List.of(shade)), new Part(null, List.of(bulb)));
        boolean authored = RayTracingModelEmission.hasAuthoredEmission(lampParts);
        require(authored, "complete lamp model must opt into authored emission");
        require(level(15, shade, authored) == 0,
            "world light 15 must not make a non-emissive lampshade glow");
        require(level(15, bulb, authored) == 15, "bulb must retain authored emission 15");
        require(level(0, bulb, authored) == 15, "authored surface emission is independent of world light");
        require(RayTracingEmission.fromMinecraftLevel(level(15, shade, authored)) == 0.0F,
            "lampshade must contribute zero radiance and no light-tree emitter");

        // The bulb may be in a neighbor-culled face bucket or a different model part.
        boolean hiddenBulb = RayTracingModelEmission.hasAuthoredEmission(List.of(
            new Part(null, List.of(shade)), new Part(Direction.NORTH, List.of(bulb))));
        require(hiddenBulb && level(15, shade, hiddenBulb) == 0,
            "culling the bulb must not turn the remaining shade into an emitter");
        for (int authoredLevel = 1; authoredLevel <= 15; authoredLevel++) {
            BakedQuad partial = quad(authoredLevel);
            boolean partialModel = RayTracingModelEmission.hasAuthoredEmission(
                List.of(new Part(Direction.SOUTH, List.of(partial))));
            require(partialModel, "partial emission must opt into model-level policy");
            require(level(15, partial, partialModel) == authoredLevel,
                "world light must not raise authored partial emission");
            require(level(15, shade, partialModel) == 0, "partial emitter must not light other faces");
        }

        boolean legacy = RayTracingModelEmission.hasAuthoredEmission(List.of(new Part(null, List.of(shade))));
        require(!legacy && !RayTracingModelEmission.hasAuthoredEmission(List.of()),
            "unannotated models must keep the world-light fallback");
        for (int worldLight = 0; worldLight <= 15; worldLight++) {
            require(level(worldLight, shade, legacy) == worldLight,
                "unannotated vanilla/legacy light sources must retain emission");
        }
        snapshots(shade, bulb, authored, legacy);
        missingSodiumContextFallsBack();
        System.out.println("Model emission passed: local bulb, dark shade, culled/partial emitters, legacy fallback and Sodium snapshot isolation (not GPU validation)");
    }

    private static void snapshots(BakedQuad shade, BakedQuad bulb, boolean authored, boolean legacy) {
        SodiumTerrainMeshCache.Pending pending;
        try (var build = SodiumTerrainMeshCache.open(new SodiumTerrainMeshCache.Token(0, 0, 0))) {
            build.resetModelEmission();
            require(!build.modelEmissionKnown(), "new block must require complete-model classification");
            build.setModelHasAuthoredEmission(authored);
            require(build.modelEmissionKnown(), "classification must distinguish a known policy from missing hooks");
            build.append(snapshot(shade, build));
            build.append(snapshot(bulb, build));
            build.resetModelEmission();
            require(!build.modelHasAuthoredEmission(), "next block must not inherit the lamp's context");
            require(!build.modelEmissionKnown(), "reset must not silently guess legacy emission");
            build.setModelHasAuthoredEmission(legacy);
            require(build.modelEmissionKnown(), "non-emissive model classification is still a known result");
            build.append(snapshot(shade, build));
            build.submitted(12);
            pending = build.finish(12);
            require(pending != null, "complete Sodium model capture must publish");
        }
        require(SodiumTerrainMeshCache.active() == null, "build context must not escape its thread scope");
        var quads = pending.mesh().quads();
        require(quads.size() == 3, "published quad snapshot must survive build cleanup");
        int[] expected = {0, 15, 15};
        for (int i = 0; i < quads.size(); i++) {
            var captured = quads.get(i);
            require(level(15, captured.geometry(), captured.modelHasAuthoredEmission()) == expected[i],
                "Sodium model emission context must be immutable per captured quad: " + i);
        }
        var oldConstructor = new SodiumTerrainMeshCache.Quad(null, shade, 0, 0, 0, 0);
        require(!oldConstructor.modelHasAuthoredEmission(), "legacy capture constructor retains fallback");
    }

    private static void missingSodiumContextFallsBack() {
        try (var build = SodiumTerrainMeshCache.open(new SodiumTerrainMeshCache.Token(0, 0, 0))) {
            // The guard must run before any optional Sodium quad or sprite is dereferenced.
            com.rtest.compat.sodium.SodiumTerrainCapture.capture(null, null, null);
            require(!build.accepting() && build.finish(0) == null,
                "missing complete-model context must reject the cache and use CPU capture");
        }
        try (var build = SodiumTerrainMeshCache.open(new SodiumTerrainMeshCache.Token(0, 0, 0))) {
            build.setModelHasAuthoredEmission(true);
            build.fail(SodiumTerrainMeshCache.Failure.PARTIAL_EMISSION);
            require(build.finish(0) == null, "partial Sodium emission must retain its exact CPU fallback");
        }
        try (var build = SodiumTerrainMeshCache.open(new SodiumTerrainMeshCache.Token(0, 0, 0))) {
            build.setModelHasAuthoredEmission(true);
            build.appendPrimitive(null, null, Direction.UP, false, true, 7,
                0, 0, 0, 0, 0, 0xFFFFFF,
                1, 0, 0, 1, 0, 0xFFFFFF,
                1, 0, 1, 1, 1, 0xFFFFFF,
                0, 0, 1, 0, 1, 0xFFFFFF);
            build.submitted(4);
            var primPending = build.finish(4);
            require(primPending != null && primPending.mesh().primitives() != null
                && ((primPending.mesh().primitives().flags[0] >>> 2) & 0xF) == 7,
                "primitive Sodium snapshot must preserve intermediate 0..15 emission");
        }
    }

    private static SodiumTerrainMeshCache.Quad snapshot(BakedQuad quad, SodiumTerrainMeshCache.Build build) {
        return new SodiumTerrainMeshCache.Quad(null, quad, 0, 0, 0, 0, build.modelHasAuthoredEmission());
    }

    private static int level(int worldLight, BakedQuad quad, boolean authored) {
        return RayTracingModelEmission.materialLevel(worldLight, quad.materialInfo().lightEmission(), authored);
    }

    private record Part(Direction side, List<BakedQuad> quads) implements BlockStateModelPart {
        @Override public List<BakedQuad> getQuads(Direction direction) {
            return side == direction ? quads : List.of();
        }
        @Override public boolean useAmbientOcclusion() { return true; }
        @Override public Material.Baked particleMaterial() { return null; }
        @Override public int materialFlags() { return 0; }
    }

    private static BakedQuad quad(int emission) {
        return new BakedQuad(
            new Vector3f(0, 0, 0), new Vector3f(1, 0, 0), new Vector3f(1, 1, 0), new Vector3f(0, 1, 0),
            UVPair.pack(0, 0), UVPair.pack(1, 0), UVPair.pack(1, 1), UVPair.pack(0, 1), Direction.SOUTH,
            new BakedQuad.MaterialInfo(null, ChunkSectionLayer.CUTOUT, Sheets.cutoutItemSheet(), -1, true, emission),
            BakedNormals.UNSPECIFIED, BakedColors.DEFAULT);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
