package com.rtest.mixin.sodium;

import com.rtest.client.RayTracingModelEmission;
import com.rtest.client.SodiumTerrainMeshCache;
import java.util.List;
import net.caffeinemc.mods.sodium.client.render.helper.ListStorage;
import net.caffeinemc.mods.sodium.client.services.DefaultModelEmitter;
import net.caffeinemc.mods.sodium.client.services.PlatformModelAccess;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Inspect the complete, already-selected model before Sodium applies face culling. */
@Pseudo
@Mixin(value = DefaultModelEmitter.class, remap = false)
public abstract class SodiumDefaultModelEmitterMixin {
    @Redirect(method = "emitModel", at = @At(value = "INVOKE", target =
        "Lnet/caffeinemc/mods/sodium/client/services/PlatformModelAccess;collectPartsOf(Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/util/RandomSource;Lnet/caffeinemc/mods/sodium/client/render/helper/ListStorage;)Ljava/util/List;"))
    private List<BlockStateModelPart> rtest$captureModelEmission(PlatformModelAccess access,
            BlockStateModel model, BlockAndTintGetter level, BlockPos pos, BlockState state,
            RandomSource random, ListStorage storage) {
        // Preserve the original collection call, list identity and random-source consumption.
        List<BlockStateModelPart> parts = access.collectPartsOf(model, level, pos, state, random, storage);
        var build = SodiumTerrainMeshCache.active();
        if (build != null && build.accepting()) {
            build.setModelHasAuthoredEmission(RayTracingModelEmission.hasAuthoredEmission(parts));
        }
        return parts;
    }
}
