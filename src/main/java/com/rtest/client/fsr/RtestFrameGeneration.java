package com.rtest.client.fsr;

import static org.lwjgl.vulkan.VK12.*;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuTexture;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import com.mojang.logging.LogUtils;
import com.rtest.client.RayTracingClientConfig;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceLayers;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;

/**
 * Native Vulkan Compute Frame Generation (FSR 3.1-style optical-flow + motion-vector
 * midpoint interpolation with automatic HUD/UI separation and swapchain double-present).
 *
 * <p>Architecture is structured around a pluggable interpolation stage so future FSR 4 ML FG
 * or ANR FG native Vulkan backends can share the same HUD separation and swapchain pacing layer.</p>
 */
public final class RtestFrameGeneration implements AutoCloseable {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int IMAGE_USAGE = VK_IMAGE_USAGE_STORAGE_BIT
        | VK_IMAGE_USAGE_SAMPLED_BIT
        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
        | VK_IMAGE_USAGE_TRANSFER_DST_BIT;

    private static volatile RtestFrameGeneration activeInstance;
    private static volatile long lastFrameDeltaNanos = 16_666_666L;

    private final RtestVulkanContext context;
    private final VulkanDevice vulkanDevice;
    private final int displayWidth;
    private final int displayHeight;
    private final int renderWidth;
    private final int renderHeight;
    private final int displayFormat;

    private final RtestVulkanImage prevWorld;
    private final RtestVulkanImage currWorld;
    private final RtestVulkanImage interpolatedWorld;
    private final RtestVulkanImage interpolatedWithHud;
    private final GpuTexture fgOutputTexture;
    private final GpuTextureView fgOutputView;

    private final long linearSampler;
    private final long interpSetLayout;
    private final long interpPipelineLayout;
    private final long interpPipeline;
    private final long hudSetLayout;
    private final long hudPipelineLayout;
    private final long hudPipeline;
    private final long descriptorPool;
    private final long interpDescriptorSet;
    private final long hudDescriptorSet;

    private boolean imagesInitialized;
    private boolean fgOutputInitialized;
    private boolean hasCurrentWorld;
    private boolean hasPreviousWorld;
    private boolean interpolatedReady;
    private long boundMainTargetView;
    private boolean closed;

    private RtestFrameGeneration(
        RtestVulkanContext context,
        VulkanDevice vulkanDevice,
        RtestVulkanImage displayOutput,
        RtestVulkanImage motion,
        RtestVulkanImage depth
    ) {
        this.context = context;
        this.vulkanDevice = vulkanDevice;
        this.displayWidth = displayOutput.width();
        this.displayHeight = displayOutput.height();
        this.renderWidth = motion.width();
        this.renderHeight = motion.height();
        this.displayFormat = displayOutput.format();

        RtestVulkanImage prev = null;
        RtestVulkanImage curr = null;
        RtestVulkanImage interp = null;
        RtestVulkanImage withHud = null;
        GpuTexture outTex = null;
        GpuTextureView outView = null;
        long sampler = 0L;
        long iSetLayout = 0L;
        long iPipeLayout = 0L;
        long iPipe = 0L;
        long hSetLayout = 0L;
        long hPipeLayout = 0L;
        long hPipe = 0L;
        long pool = 0L;
        try {
            prev = context.createImage2D(displayWidth, displayHeight, displayFormat, IMAGE_USAGE, "RTest FG prevWorld");
            curr = context.createImage2D(displayWidth, displayHeight, displayFormat, IMAGE_USAGE, "RTest FG currWorld");
            interp = context.createImage2D(displayWidth, displayHeight, displayFormat, IMAGE_USAGE, "RTest FG interpolatedWorld");
            withHud = context.createImage2D(displayWidth, displayHeight, displayFormat, IMAGE_USAGE, "RTest FG interpolatedWithHud");

            GpuFormat gpuFormat = displayFormat == VK_FORMAT_R16G16B16A16_SFLOAT
                ? GpuFormat.RGBA16_FLOAT
                : GpuFormat.RGBA8_UNORM;
            outTex = vulkanDevice.createTexture(
                "RTest FG Swapchain Output",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING,
                gpuFormat, displayWidth, displayHeight, 1, 1);
            outView = vulkanDevice.createTextureView(outTex);

            String imageQualifier = displayFormat == VK_FORMAT_R16G16B16A16_SFLOAT ? "rgba16f" : "rgba8";
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var out = stack.mallocLong(1);
                RtestVulkanContext.check(vkCreateSampler(context.vkDevice(),
                    VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(VK_FILTER_LINEAR)
                        .minFilter(VK_FILTER_LINEAR)
                        .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                        .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE),
                    null, out), "FG linear sampler");
                sampler = out.get(0);

                // Interpolate pipeline layout: 4 sampled images + 1 storage image + 1 sampler
                var iBindings = VkDescriptorSetLayoutBinding.calloc(6, stack);
                for (int b = 0; b < 4; b++) {
                    iBindings.get(b).binding(b).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                        .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                }
                iBindings.get(4).binding(4).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                iBindings.get(5).binding(5).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_SAMPLER)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                RtestVulkanContext.check(vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(iBindings),
                    null, out), "FG interp set layout");
                iSetLayout = out.get(0);

                var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0)
                    .size(16);
                RtestVulkanContext.check(vkCreatePipelineLayout(context.vkDevice(),
                    VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                        .pSetLayouts(stack.longs(iSetLayout))
                        .pPushConstantRanges(pushRange),
                    null, out), "FG interp pipeline layout");
                iPipeLayout = out.get(0);
                iPipe = createComputePipeline(context, iPipeLayout, buildInterpolateShader(imageQualifier), "fg_interpolate.comp");

                // HUD composite pipeline layout: 3 sampled images + 1 storage image + 1 sampler
                var hBindings = VkDescriptorSetLayoutBinding.calloc(5, stack);
                for (int b = 0; b < 3; b++) {
                    hBindings.get(b).binding(b).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                        .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                }
                hBindings.get(3).binding(3).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                hBindings.get(4).binding(4).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_SAMPLER)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                RtestVulkanContext.check(vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(hBindings),
                    null, out), "FG hud set layout");
                hSetLayout = out.get(0);

                RtestVulkanContext.check(vkCreatePipelineLayout(context.vkDevice(),
                    VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                        .pSetLayouts(stack.longs(hSetLayout))
                        .pPushConstantRanges(pushRange),
                    null, out), "FG hud pipeline layout");
                hPipeLayout = out.get(0);
                hPipe = createComputePipeline(context, hPipeLayout, buildHudCompositeShader(imageQualifier), "fg_hud_composite.comp");

                var poolSizes = VkDescriptorPoolSize.calloc(3, stack);
                poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(7);
                poolSizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2);
                poolSizes.get(2).type(VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(2);
                RtestVulkanContext.check(vkCreateDescriptorPool(context.vkDevice(),
                    VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                        .maxSets(2)
                        .pPoolSizes(poolSizes),
                    null, out), "FG descriptor pool");
                pool = out.get(0);

                var setsOut = stack.mallocLong(2);
                RtestVulkanContext.check(vkAllocateDescriptorSets(context.vkDevice(),
                    VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                        .descriptorPool(pool)
                        .pSetLayouts(stack.longs(iSetLayout, hSetLayout)),
                    setsOut), "FG descriptor sets");
                this.interpDescriptorSet = setsOut.get(0);
                this.hudDescriptorSet = setsOut.get(1);

                // Write static bindings for interpolate set.
                var iInfos = VkDescriptorImageInfo.calloc(6, stack);
                iInfos.get(0).imageView(prev.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                iInfos.get(1).imageView(curr.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                iInfos.get(2).imageView(motion.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                iInfos.get(3).imageView(depth.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                iInfos.get(4).imageView(interp.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                iInfos.get(5).sampler(sampler);

                var iWrites = VkWriteDescriptorSet.calloc(6, stack);
                for (int b = 0; b < 6; b++) {
                    int type = b < 4 ? VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE
                        : (b == 4 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_SAMPLER);
                    iWrites.get(b).sType$Default()
                        .dstSet(this.interpDescriptorSet)
                        .dstBinding(b)
                        .descriptorCount(1)
                        .descriptorType(type)
                        .pImageInfo(VkDescriptorImageInfo.create(iInfos.get(b).address(), 1));
                }
                vkUpdateDescriptorSets(context.vkDevice(), iWrites, null);

                // Write static bindings (0, 1, 3, 4) for HUD composite set; binding 2 is updated when MainTarget view changes.
                var hInfos = VkDescriptorImageInfo.calloc(4, stack);
                hInfos.get(0).imageView(interp.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                hInfos.get(1).imageView(curr.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                hInfos.get(2).imageView(withHud.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                hInfos.get(3).sampler(sampler);

                var hWrites = VkWriteDescriptorSet.calloc(4, stack);
                int[] hBindingsIdx = {0, 1, 3, 4};
                int[] hTypes = {
                    VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                    VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK_DESCRIPTOR_TYPE_SAMPLER
                };
                for (int i = 0; i < 4; i++) {
                    hWrites.get(i).sType$Default()
                        .dstSet(this.hudDescriptorSet)
                        .dstBinding(hBindingsIdx[i])
                        .descriptorCount(1)
                        .descriptorType(hTypes[i])
                        .pImageInfo(VkDescriptorImageInfo.create(hInfos.get(i).address(), 1));
                }
                vkUpdateDescriptorSets(context.vkDevice(), hWrites, null);
            }

            this.prevWorld = prev;
            this.currWorld = curr;
            this.interpolatedWorld = interp;
            this.interpolatedWithHud = withHud;
            this.fgOutputTexture = outTex;
            this.fgOutputView = outView;
            this.linearSampler = sampler;
            this.interpSetLayout = iSetLayout;
            this.interpPipelineLayout = iPipeLayout;
            this.interpPipeline = iPipe;
            this.hudSetLayout = hSetLayout;
            this.hudPipelineLayout = hPipeLayout;
            this.hudPipeline = hPipe;
            this.descriptorPool = pool;
            LOGGER.info("RTest FSR3 Vulkan Compute Frame Generation initialized ({}x{}, format={})",
                displayWidth, displayHeight, displayFormat);
        } catch (RuntimeException | Error error) {
            if (pool != 0L) vkDestroyDescriptorPool(context.vkDevice(), pool, null);
            if (hPipe != 0L) vkDestroyPipeline(context.vkDevice(), hPipe, null);
            if (hPipeLayout != 0L) vkDestroyPipelineLayout(context.vkDevice(), hPipeLayout, null);
            if (hSetLayout != 0L) vkDestroyDescriptorSetLayout(context.vkDevice(), hSetLayout, null);
            if (iPipe != 0L) vkDestroyPipeline(context.vkDevice(), iPipe, null);
            if (iPipeLayout != 0L) vkDestroyPipelineLayout(context.vkDevice(), iPipeLayout, null);
            if (iSetLayout != 0L) vkDestroyDescriptorSetLayout(context.vkDevice(), iSetLayout, null);
            if (sampler != 0L) vkDestroySampler(context.vkDevice(), sampler, null);
            if (outView != null) outView.close();
            if (outTex != null) outTex.close();
            if (withHud != null) withHud.destroy();
            if (interp != null) interp.destroy();
            if (curr != null) curr.destroy();
            if (prev != null) prev.destroy();
            throw error;
        }
    }

    public static boolean isEnabled() {
        String mode = RayTracingClientConfig.INSTANCE.frameGeneration.get();
        return mode != null && !"off".equalsIgnoreCase(mode.trim());
    }

    public static RtestFrameGeneration create(
        RtestVulkanContext context,
        VulkanDevice vulkanDevice,
        RtestVulkanImage displayOutput,
        RtestVulkanImage motion,
        RtestVulkanImage depth
    ) {
        return new RtestFrameGeneration(context, vulkanDevice, displayOutput, motion, depth);
    }

    /**
     * Records midpoint interpolation on the active RT command buffer using the pre-HUD
     * display image, previous world frame, motion vectors, and depth.
     */
    public void recordInterpolate(
        VkCommandBuffer cmd,
        RtestVulkanImage displayOutput,
        boolean reset,
        float deltaSeconds
    ) {
        if (this.closed) return;
        if (deltaSeconds > 0.001F && deltaSeconds < 0.25F) {
            lastFrameDeltaNanos = (long)(deltaSeconds * 1_000_000_000.0F);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!this.imagesInitialized) {
                transitionToGeneral(cmd, stack, this.prevWorld.image(), VK_IMAGE_LAYOUT_UNDEFINED);
                transitionToGeneral(cmd, stack, this.currWorld.image(), VK_IMAGE_LAYOUT_UNDEFINED);
                transitionToGeneral(cmd, stack, this.interpolatedWorld.image(), VK_IMAGE_LAYOUT_UNDEFINED);
                transitionToGeneral(cmd, stack, this.interpolatedWithHud.image(), VK_IMAGE_LAYOUT_UNDEFINED);
                this.imagesInitialized = true;
            }

            // 1. Shift currWorld -> prevWorld before overwriting currWorld with displayOutput.
            if (this.hasCurrentWorld && !reset) {
                barrierGeneral(cmd, stack, this.currWorld.image(),
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    VK_ACCESS_SHADER_READ_BIT | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
                barrierGeneral(cmd, stack, this.prevWorld.image(),
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
                copyFullImage(cmd, stack, this.currWorld.image(), this.prevWorld.image(),
                    this.displayWidth, this.displayHeight);
                this.hasPreviousWorld = true;
            } else if (reset) {
                this.hasPreviousWorld = false;
            }

            // 2. Snapshot current pre-HUD displayOutput -> currWorld.
            barrierGeneral(cmd, stack, displayOutput.image(),
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
            barrierGeneral(cmd, stack, this.currWorld.image(),
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
            copyFullImage(cmd, stack, displayOutput.image(), this.currWorld.image(),
                this.displayWidth, this.displayHeight);
            this.hasCurrentWorld = true;

            // 3. Dispatch FSR3-style midpoint interpolation if we have a valid previous frame.
            if (this.hasPreviousWorld && !reset) {
                barrierGeneral(cmd, stack, this.prevWorld.image(),
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
                barrierGeneral(cmd, stack, this.currWorld.image(),
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
                barrierGeneral(cmd, stack, this.interpolatedWorld.image(),
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT);

                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, this.interpPipeline);
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, this.interpPipelineLayout,
                    0, stack.longs(this.interpDescriptorSet), null);
                vkCmdPushConstants(cmd, this.interpPipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    stack.ints(this.displayWidth, this.displayHeight, this.renderWidth, this.renderHeight));
                vkCmdDispatch(cmd, (this.displayWidth + 7) / 8, (this.displayHeight + 7) / 8, 1);

                barrierGeneral(cmd, stack, this.interpolatedWorld.image(),
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);

                this.interpolatedReady = true;
                activeInstance = this;
            } else {
                this.interpolatedReady = false;
            }
        }
    }

    /**
     * Called from {@code VulkanGpuSurfaceMixin.blitFromTexture} right before presenting the real frame.
     * Separates HUD pixels from {@code mainTargetView}, composites them over the interpolated 3D world,
     * and returns a {@link GpuTextureView} ready to be blitted to the swapchain.
     */
    public static GpuTextureView prepareInterpolatedFrameForPresent(
        VulkanDevice device,
        CommandEncoderBackend encoderBackend,
        GpuTextureView mainTargetView
    ) {
        if (!isEnabled()) return null;
        RtestFrameGeneration instance = activeInstance;
        if (instance == null || instance.closed || !instance.interpolatedReady) return null;
        if (instance.vulkanDevice != device) return null;
        if (!(encoderBackend instanceof VulkanCommandEncoder encoder)) return null;
        if (!(mainTargetView instanceof VulkanGpuTextureView vkView) || vkView.isClosed()) return null;
        // Skip interpolation while a GUI/pause screen is open so cursor & menus stay 1:1 native.
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || (mc.gui != null && mc.gui.screen() != null)) {
            instance.interpolatedReady = false;
            return null;
        }
        if (mainTargetView.getWidth(0) != instance.displayWidth
                || mainTargetView.getHeight(0) != instance.displayHeight) {
            instance.interpolatedReady = false;
            return null;
        }
        if (!(instance.fgOutputTexture instanceof VulkanGpuTexture outVkTex)) {
            instance.interpolatedReady = false;
            return null;
        }
        instance.interpolatedReady = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            long targetViewHandle = vkView.vkImageView();
            if (instance.boundMainTargetView != targetViewHandle) {
                var info = VkDescriptorImageInfo.calloc(1, stack)
                    .imageView(targetViewHandle)
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                var write = VkWriteDescriptorSet.calloc(1, stack).sType$Default()
                    .dstSet(instance.hudDescriptorSet)
                    .dstBinding(2)
                    .descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .pImageInfo(info);
                vkUpdateDescriptorSets(instance.context.vkDevice(), write, null);
                instance.boundMainTargetView = targetViewHandle;
            }

            VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
            if (vkView.texture() instanceof VulkanGpuTexture mainVkTex) {
                barrierGeneral(cmd, stack, mainVkTex.vkImage(),
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
            }
            barrierGeneral(cmd, stack, instance.interpolatedWithHud.image(),
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT);

            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, instance.hudPipeline);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, instance.hudPipelineLayout,
                0, stack.longs(instance.hudDescriptorSet), null);
            vkCmdPushConstants(cmd, instance.hudPipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                stack.ints(instance.displayWidth, instance.displayHeight, 0, 0));
            vkCmdDispatch(cmd, (instance.displayWidth + 7) / 8, (instance.displayHeight + 7) / 8, 1);

            barrierGeneral(cmd, stack, instance.interpolatedWithHud.image(),
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
            if (!instance.fgOutputInitialized) {
                transitionToGeneral(cmd, stack, outVkTex.vkImage(), VK_IMAGE_LAYOUT_UNDEFINED);
                instance.fgOutputInitialized = true;
            } else {
                barrierGeneral(cmd, stack, outVkTex.vkImage(),
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
            }

            copyFullImage(cmd, stack, instance.interpolatedWithHud.image(), outVkTex.vkImage(),
                instance.displayWidth, instance.displayHeight);

            barrierGeneral(cmd, stack, outVkTex.vkImage(),
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);

            RtestVulkanContext.check(vkEndCommandBuffer(cmd), "FG HUD composite end");
            encoder.execute(cmd);
            return instance.fgOutputView;
        } catch (RuntimeException failure) {
            LOGGER.warn("RTest Frame Generation HUD composite skipped: {}", failure.getMessage());
            return null;
        }
    }

    /** Gentle half-frame pacing between the interpolated present and the real present. */
    public static void paceBeforeRealFrame() {
        long halfNanos = Math.min(lastFrameDeltaNanos / 3L, 5_000_000L);
        if (halfNanos >= 500_000L) {
            java.util.concurrent.locks.LockSupport.parkNanos(halfNanos);
        }
    }

    @Override
    public void close() {
        if (this.closed) return;
        this.closed = true;
        if (activeInstance == this) {
            activeInstance = null;
        }
        vkDestroyDescriptorPool(this.context.vkDevice(), this.descriptorPool, null);
        vkDestroyPipeline(this.context.vkDevice(), this.hudPipeline, null);
        vkDestroyPipelineLayout(this.context.vkDevice(), this.hudPipelineLayout, null);
        vkDestroyDescriptorSetLayout(this.context.vkDevice(), this.hudSetLayout, null);
        vkDestroyPipeline(this.context.vkDevice(), this.interpPipeline, null);
        vkDestroyPipelineLayout(this.context.vkDevice(), this.interpPipelineLayout, null);
        vkDestroyDescriptorSetLayout(this.context.vkDevice(), this.interpSetLayout, null);
        vkDestroySampler(this.context.vkDevice(), this.linearSampler, null);
        this.fgOutputView.close();
        this.fgOutputTexture.close();
        this.interpolatedWithHud.destroy();
        this.interpolatedWorld.destroy();
        this.currWorld.destroy();
        this.prevWorld.destroy();
    }

    private static void transitionToGeneral(VkCommandBuffer cmd, MemoryStack stack, long image, int oldLayout) {
        var barrier = VkImageMemoryBarrier2.calloc(1, stack).sType$Default()
            .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT_KHR)
            .srcAccessMask(0L)
            .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
            .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR | VK_ACCESS_SHADER_WRITE_BIT)
            .oldLayout(oldLayout)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(image);
        barrier.subresourceRange(VkImageSubresourceRange.calloc(stack)
            .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
            .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd,
            VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(barrier));
    }

    private static void barrierGeneral(
        VkCommandBuffer cmd, MemoryStack stack, long image,
        long srcStage, long srcAccess, long dstStage, long dstAccess
    ) {
        var barrier = VkImageMemoryBarrier2.calloc(1, stack).sType$Default()
            .srcStageMask(srcStage)
            .srcAccessMask(srcAccess)
            .dstStageMask(dstStage)
            .dstAccessMask(dstAccess)
            .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(image);
        barrier.subresourceRange(VkImageSubresourceRange.calloc(stack)
            .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
            .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd,
            VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(barrier));
    }

    private static void copyFullImage(VkCommandBuffer cmd, MemoryStack stack, long src, long dst, int width, int height) {
        var copy = VkImageCopy.calloc(1, stack);
        copy.srcSubresource(VkImageSubresourceLayers.calloc(stack)
            .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1));
        copy.dstSubresource(VkImageSubresourceLayers.calloc(stack)
            .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1));
        copy.srcOffset().set(0, 0, 0);
        copy.dstOffset().set(0, 0, 0);
        copy.extent().set(width, height, 1);
        vkCmdCopyImage(cmd, src, VK_IMAGE_LAYOUT_GENERAL, dst, VK_IMAGE_LAYOUT_GENERAL, copy);
    }

    private static long createComputePipeline(RtestVulkanContext context, long pipelineLayout, String glsl, String name) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        long result = 0L;
        long module = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            Shaderc.shaderc_compile_options_set_source_language(options, Shaderc.shaderc_source_language_glsl);
            Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
            result = Shaderc.shaderc_compile_into_spv(compiler, glsl, Shaderc.shaderc_glsl_compute_shader, name, "main", options);
            if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("FG shader compile failed (" + name + "): "
                    + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);
            var out = stack.mallocLong(1);
            RtestVulkanContext.check(vkCreateShaderModule(context.vkDevice(),
                VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv), null, out),
                "FG shader module " + name);
            module = out.get(0);

            var stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                .stage(VK_SHADER_STAGE_COMPUTE_BIT)
                .module(module)
                .pName(stack.UTF8("main"));
            var info = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default()
                .stage(stage)
                .layout(pipelineLayout);
            RtestVulkanContext.check(vkCreateComputePipelines(context.vkDevice(), VK_NULL_HANDLE, info, null, out),
                "FG compute pipeline " + name);
            return out.get(0);
        } finally {
            if (module != 0L) vkDestroyShaderModule(context.vkDevice(), module, null);
            if (result != 0L) Shaderc.shaderc_result_release(result);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private static String buildInterpolateShader(String imageQualifier) {
        return """
            #version 460
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;

            layout(set = 0, binding = 0) uniform texture2D prevWorld;
            layout(set = 0, binding = 1) uniform texture2D currWorld;
            layout(set = 0, binding = 2) uniform texture2D motionTex;
            layout(set = 0, binding = 3) uniform texture2D depthTex;
            layout(set = 0, binding = 4, %s) uniform writeonly image2D outInterpolated;
            layout(set = 0, binding = 5) uniform sampler linearSampler;

            layout(push_constant) uniform Params {
                int displayWidth;
                int displayHeight;
                int renderWidth;
                int renderHeight;
            } params;

            float luma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            void main() {
                ivec2 pix = ivec2(gl_GlobalInvocationID.xy);
                if (pix.x >= params.displayWidth || pix.y >= params.displayHeight) return;

                vec2 invDisp = 1.0 / vec2(params.displayWidth, params.displayHeight);
                vec2 invRend = 1.0 / vec2(params.renderWidth, params.renderHeight);
                vec2 uv = (vec2(pix) + 0.5) * invDisp;

                // 3x3 motion vector dilation using largest-motion foreground candidate
                vec2 bestMv = texture(sampler2D(motionTex, linearSampler), uv).rg;
                float bestLen2 = dot(bestMv, bestMv);
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        vec2 sampleUv = clamp(uv + vec2(dx, dy) * invRend, vec2(0.0), vec2(1.0));
                        vec2 mv = texture(sampler2D(motionTex, linearSampler), sampleUv).rg;
                        float l2 = dot(mv, mv);
                        if (l2 > bestLen2) {
                            bestLen2 = l2;
                            bestMv = mv;
                        }
                    }
                }

                // Clamp extreme teleports/outliers
                if (bestLen2 > 0.25) {
                    vec4 fallbackColor = texture(sampler2D(currWorld, linearSampler), uv);
                    imageStore(outInterpolated, pix, fallbackColor);
                    return;
                }

                // Midpoint t = 0.5 bidirectional reprojection (motion = prevUv - currUv)
                vec2 halfMv = bestMv * 0.5;
                vec2 uvPrev = uv + halfMv;
                vec2 uvCurr = uv - halfMv;

                bool prevValid = all(greaterThanEqual(uvPrev, vec2(0.0))) && all(lessThanEqual(uvPrev, vec2(1.0)));
                bool currValid = all(greaterThanEqual(uvCurr, vec2(0.0))) && all(lessThanEqual(uvCurr, vec2(1.0)));

                // Local 3x3 optical-flow residual refinement when both endpoints are in-bounds
                if (prevValid && currValid && bestLen2 > 1e-7) {
                    vec2 refinedDelta = vec2(0.0);
                    float bestErr = 1e9;
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            vec2 d = vec2(dx, dy) * invDisp;
                            vec3 p = texture(sampler2D(prevWorld, linearSampler), clamp(uvPrev + d, vec2(0.0), vec2(1.0))).rgb;
                            vec3 c = texture(sampler2D(currWorld, linearSampler), clamp(uvCurr - d, vec2(0.0), vec2(1.0))).rgb;
                            float err = abs(luma(p) - luma(c));
                            if (err < bestErr) {
                                bestErr = err;
                                refinedDelta = d;
                            }
                        }
                    }
                    uvPrev = clamp(uvPrev + refinedDelta, vec2(0.0), vec2(1.0));
                    uvCurr = clamp(uvCurr - refinedDelta, vec2(0.0), vec2(1.0));
                }

                vec4 cPrev = texture(sampler2D(prevWorld, linearSampler), clamp(uvPrev, vec2(0.0), vec2(1.0)));
                vec4 cCurr = texture(sampler2D(currWorld, linearSampler), clamp(uvCurr, vec2(0.0), vec2(1.0)));

                vec4 blended;
                if (!prevValid && currValid) {
                    blended = cCurr;
                } else if (prevValid && !currValid) {
                    blended = cPrev;
                } else {
                    float diff = length(cPrev.rgb - cCurr.rgb) / (max(luma(cPrev.rgb), luma(cCurr.rgb)) + 0.15);
                    // Suppress ghosting on disoccluded edges by biasing toward fresher frame
                    float currWeight = mix(0.5, 0.88, smoothstep(0.25, 0.75, diff));
                    blended = mix(cPrev, cCurr, currWeight);
                }
                imageStore(outInterpolated, pix, vec4(blended.rgb, 1.0));
            }
            """.formatted(imageQualifier);
    }

    private static String buildHudCompositeShader(String imageQualifier) {
        return """
            #version 460
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;

            layout(set = 0, binding = 0) uniform texture2D interpolatedWorld;
            layout(set = 0, binding = 1) uniform texture2D currWorld;
            layout(set = 0, binding = 2) uniform texture2D mainTargetWithHud;
            layout(set = 0, binding = 3, %s) uniform writeonly image2D outWithHud;
            layout(set = 0, binding = 4) uniform sampler linearSampler;

            layout(push_constant) uniform Params {
                int displayWidth;
                int displayHeight;
                int pad0;
                int pad1;
            } params;

            void main() {
                ivec2 pix = ivec2(gl_GlobalInvocationID.xy);
                if (pix.x >= params.displayWidth || pix.y >= params.displayHeight) return;

                vec4 interp = texelFetch(interpolatedWorld, pix, 0);
                vec4 world  = texelFetch(currWorld, pix, 0);
                vec4 hudTex = texelFetch(mainTargetWithHud, pix, 0);

                // Detect HUD/UI pixels drawn by Minecraft after RT finished.
                vec3 diff = abs(hudTex.rgb - world.rgb);
                float maxDiff = max(diff.r, max(diff.g, diff.b));
                float hudWeight = smoothstep(0.012, 0.045, maxDiff);

                vec3 finalRgb = mix(interp.rgb, hudTex.rgb, hudWeight);
                imageStore(outWithHud, pix, vec4(finalRgb, 1.0));
            }
            """.formatted(imageQualifier);
    }
}
