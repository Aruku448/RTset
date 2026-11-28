package com.rtest.mixin;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.rtest.client.HdrSupport;
import java.util.List;
import java.util.Optional;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Adapts native graphics pipelines to the HDR main render target at the render-pass boundary. */
@Mixin(RenderPass.class)
public abstract class RenderPassMixin {
    @Shadow
    @Final
    private List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorAttachments;

    @ModifyVariable(method = "setPipeline", at = @At("HEAD"), argsOnly = true)
    private RenderPipeline rtest$adaptHdrPipeline(RenderPipeline pipeline) {
        if (!HdrSupport.isActive() || pipeline == null) {
            return pipeline;
        }

        ColorTargetState[] states = pipeline.getColorTargetStates();
        int count = Math.min(states.length, Math.min(this.colorAttachments.size(), Integer.SIZE));
        int hdrMask = 0;
        for (int index = 0; index < count; index++) {
            ColorTargetState state = states[index];
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment = this.colorAttachments.get(index);
            if (state == null || attachment == null || attachment.textureView() == null) {
                continue;
            }
            if (attachment.textureView().texture().getFormat() == GpuFormat.RGBA16_FLOAT
                    && state.format() == GpuFormat.RGBA8_UNORM) {
                hdrMask |= (1 << index);
            }
        }
        return hdrMask == 0 ? pipeline : HdrSupport.adaptPipeline(pipeline, hdrMask);
    }
}
