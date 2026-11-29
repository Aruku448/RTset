package com.rtest.mixin.sodium;

import com.rtest.compat.sodium.SodiumQuadEmissionView;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.caffeinemc.mods.sodium.client.render.model.QuadViewImpl;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Preserves the 0..15 authored block light emission across Sodium quad population. */
@Pseudo
@Mixin(value = MutableQuadViewImpl.class, remap = false)
public abstract class SodiumMutableQuadMixin implements SodiumQuadEmissionView {
    @Unique private int rtest$lightEmission;

    @Override
    public int rtest$getLightEmission() {
        return this.rtest$lightEmission;
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void rtest$clearEmission(CallbackInfo ci) {
        this.rtest$lightEmission = 0;
    }

    @Inject(method = "setEmissive", at = @At("HEAD"))
    private void rtest$setEmissiveEmission(boolean emissive, CallbackInfoReturnable<MutableQuadViewImpl> ci) {
        this.rtest$lightEmission = emissive ? 15 : 0;
    }

    @Inject(method = "copyFrom", at = @At("HEAD"))
    private void rtest$copyEmission(QuadViewImpl source, CallbackInfoReturnable<MutableQuadViewImpl> ci) {
        this.rtest$lightEmission = source instanceof SodiumQuadEmissionView view ? view.rtest$getLightEmission() : 0;
    }

    @Inject(method = "fromBakedQuad", at = @At("RETURN"))
    private void rtest$preservePartialEmission(BakedQuad quad,
                                              CallbackInfoReturnable<MutableQuadViewImpl> ci) {
        this.rtest$lightEmission = Math.clamp(quad.materialInfo().lightEmission(), 0, 15);
    }
}
