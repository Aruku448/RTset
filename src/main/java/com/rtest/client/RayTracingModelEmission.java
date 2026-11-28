package com.rtest.client;

import java.util.List;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;

/** Separates authored surface emission from the block's world-light level. */
public final class RayTracingModelEmission {
    private static final Direction[] DIRECTIONS = Direction.values();

    private RayTracingModelEmission() { }

    /** Inspect the complete collected model before neighbor-face culling. */
    public static boolean hasAuthoredEmission(List<BlockStateModelPart> parts) {
        for (BlockStateModelPart part : parts) {
            if (hasEmission(part.getQuads(null))) return true;
            for (Direction direction : DIRECTIONS) {
                if (hasEmission(part.getQuads(direction))) return true;
            }
        }
        return false;
    }

    private static boolean hasEmission(List<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            if (quad.materialInfo().lightEmission() > 0) return true;
        }
        return false;
    }

    static int materialLevel(int blockLightLevel, int quadLightLevel, boolean modelHasAuthoredEmission) {
        // Once a model authors any emissive surface, zero on its other surfaces is meaningful.
        // Only unannotated models need the legacy block-light fallback.
        return modelHasAuthoredEmission ? quadLightLevel : Math.max(blockLightLevel, quadLightLevel);
    }
}
