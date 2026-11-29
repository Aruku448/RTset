package com.rtest.client.fsr;

import com.rtest.client.atmosphere.WeatherState;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

/**
 * Near-to-mid-field 3D temporal froxel volumetric fog & local-light scattering pass
 * (160x90x64 exponential Z slices, 0.5m..160m), executed between aerial perspective
 * and volumetric clouds.
 */
final class FroxelVolumePass implements AutoCloseable {
    static final int GRID_W = 160;
    static final int GRID_H = 90;
    static final int GRID_D = 64;
    static final float NEAR_Z = 0.5F;
    static final float FAR_Z = 160.0F;

    private static final int UBO_BYTES = 240;
    private static final int INJECT_BINDINGS = 5;
    private static final int INTEGRATE_BINDINGS = 2;
    private static final int COMPOSITE_BINDINGS = 3;

    private final RtestVulkanContext context;
    private final RtestVulkanImage sceneColor;
    private final RtestVulkanImage depth;
    private final RtestVulkanImage shadowMap;
    private final long shadowSampler;
    private final RtestVulkanImage[] injectVol;
    private final RtestVulkanImage integratedVol;
    private final RtestVulkanBuffer ubo;
    private final RtestVulkanBuffer fallbackLightBuffer;
    private final long sampler3DClamp;

    private long injectSetLayout, injectLayout, injectPipeline, injectPool;
    private final long[] injectSets = new long[2];
    private long integrateSetLayout, integrateLayout, integratePipeline, integratePool;
    private final long[] integrateSets = new long[2];
    private long compositeSetLayout, compositeLayout, compositePipeline, compositePool, compositeSet;

    private long boundLightBuffer;
    private long boundLightSize;
    private RtestFsrCamera prevCamera;
    private int pingPong;
    private int frameIndex;
    private float flashPosX, flashPosY, flashPosZ, flashIntensity;
    private float flashDirX, flashDirY, flashDirZ = 1.0F, flashCosInner = 0.98F;
    private float flashColR = 1.0F, flashColG = 0.955F, flashColB = 0.885F, flashCosOuter = 0.857F;

    void setFlashlight(float posX, float posY, float posZ, float intensity,
                       float dirX, float dirY, float dirZ, float cosInner,
                       float colR, float colG, float colB, float cosOuter) {
        this.flashPosX = posX;
        this.flashPosY = posY;
        this.flashPosZ = posZ;
        this.flashIntensity = intensity;
        this.flashDirX = dirX;
        this.flashDirY = dirY;
        this.flashDirZ = dirZ;
        this.flashCosInner = cosInner;
        this.flashColR = colR;
        this.flashColG = colG;
        this.flashColB = colB;
        this.flashCosOuter = cosOuter;
    }
    private boolean initialized;
    private boolean destroyed;

    private FroxelVolumePass(RtestVulkanContext context, RtestVulkanImage sceneColor,
                             RtestVulkanImage depth, RtestVulkanImage shadowMap, long shadowSampler,
                             RtestVulkanImage[] injectVol, RtestVulkanImage integratedVol,
                             RtestVulkanBuffer ubo, RtestVulkanBuffer fallbackLightBuffer,
                             long sampler3DClamp) {
        this.context = context;
        this.sceneColor = sceneColor;
        this.depth = depth;
        this.shadowMap = shadowMap;
        this.shadowSampler = shadowSampler;
        this.injectVol = injectVol;
        this.integratedVol = integratedVol;
        this.ubo = ubo;
        this.fallbackLightBuffer = fallbackLightBuffer;
        this.sampler3DClamp = sampler3DClamp;
    }

    static FroxelVolumePass create(RtestVulkanContext context, RtestVulkanImage sceneColor,
                                   RtestVulkanImage depth, RtestVulkanImage shadowMap, long shadowSampler) {
        RtestVulkanImage vol0 = null;
        RtestVulkanImage vol1 = null;
        RtestVulkanImage integrated = null;
        RtestVulkanBuffer ubo = null;
        RtestVulkanBuffer fallbackLight = null;
        long sampler3D = 0L;
        try {
            int usage = VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT;
            vol0 = context.createImage3D(GRID_W, GRID_H, GRID_D, VK12.VK_FORMAT_R16G16B16A16_SFLOAT, usage, "froxel inject 0");
            vol1 = context.createImage3D(GRID_W, GRID_H, GRID_D, VK12.VK_FORMAT_R16G16B16A16_SFLOAT, usage, "froxel inject 1");
            integrated = context.createImage3D(GRID_W, GRID_H, GRID_D, VK12.VK_FORMAT_R16G16B16A16_SFLOAT, usage, "froxel integrated");
            ubo = context.createBuffer(UBO_BYTES, VK12.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "froxel UBO");
            fallbackLight = context.createBuffer(64, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, "froxel fallback light");
            ByteBuffer zero = MemoryUtil.memCalloc(64);
            try {
                fallbackLight.put(0L, zero);
            } finally {
                MemoryUtil.memFree(zero);
            }
            sampler3D = context.createSampler(false, 0);
            FroxelVolumePass pass = new FroxelVolumePass(context, sceneColor, depth, shadowMap, shadowSampler,
                    new RtestVulkanImage[]{vol0, vol1}, integrated, ubo, fallbackLight, sampler3D);
            pass.createPipelines();
            return pass;
        } catch (RuntimeException | Error error) {
            if (sampler3D != 0L) VK12.vkDestroySampler(context.vkDevice(), sampler3D, null);
            closeQuietly(fallbackLight, error);
            closeQuietly(ubo, error);
            closeQuietly(integrated, error);
            closeQuietly(vol1, error);
            closeQuietly(vol0, error);
            throw error;
        }
    }

    void setLightDataBuffer(long buffer, long size) {
        long handle = buffer != 0L && size >= 32L ? buffer : fallbackLightBuffer.handle();
        long range = buffer != 0L && size >= 32L ? size : 64L;
        if (handle == this.boundLightBuffer && range == this.boundLightSize) {
            return;
        }
        this.boundLightBuffer = handle;
        this.boundLightSize = range;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(handle).offset(0L).range(range);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            for (int i = 0; i < 2; i++) {
                writes.get(i).sType$Default().dstSet(injectSets[i]).dstBinding(4).descriptorCount(1)
                        .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
            }
            VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
        }
    }

    void record(VkCommandBuffer commandBuffer, RtestFsrCamera camera,
                float sunX, float sunY, float sunZ, float daylight, float seconds,
                WeatherState weatherState, float sceneOriginX, float sceneOriginY, float sceneOriginZ,
                float strength) {
        WeatherState ws = weatherState != null ? weatherState : WeatherState.clearDefaults();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!initialized) {
                transitionInit(commandBuffer, stack, injectVol[0].image());
                transitionInit(commandBuffer, stack, injectVol[1].image());
                transitionInit(commandBuffer, stack, integratedVol.image());
                initialized = true;
            }
            boolean historyValid = prevCamera != null && !RtestFsrCamera.isCut(prevCamera, camera);
            RtestFsrCamera prev = historyValid ? prevCamera : camera;
            float tanX = 1.0F / Math.max(camera.projectionM00(), 1.0e-6F);
            float tanY = 1.0F / Math.max(camera.projectionM11(), 1.0e-6F);
            float prevTanX = 1.0F / Math.max(prev.projectionM00(), 1.0e-6F);
            float prevTanY = 1.0F / Math.max(prev.projectionM11(), 1.0e-6F);

            ByteBuffer uboBuf = stack.malloc(UBO_BYTES).order(ByteOrder.nativeOrder());
            put(uboBuf, 0, (float) camera.x(), (float) camera.y(), (float) camera.z(), seconds);
            put(uboBuf, 16, camera.forwardX(), camera.forwardY(), camera.forwardZ(), tanX);
            put(uboBuf, 32, camera.rightX(), camera.rightY(), camera.rightZ(), tanY);
            put(uboBuf, 48, camera.upX(), camera.upY(), camera.upZ(), NEAR_Z);
            put(uboBuf, 64, (float) prev.x(), (float) prev.y(), (float) prev.z(), FAR_Z);
            put(uboBuf, 80, prev.forwardX(), prev.forwardY(), prev.forwardZ(), prevTanX);
            put(uboBuf, 96, prev.rightX(), prev.rightY(), prev.rightZ(), prevTanY);
            put(uboBuf, 112, prev.upX(), prev.upY(), prev.upZ(), historyValid ? 1.0F : 0.0F);
            put(uboBuf, 128, sunX, sunY, sunZ, daylight);
            put(uboBuf, 144, ws.rainMistDensity(), ws.rainMistHeightFalloff(), ws.sunDirectAtten(), ws.lightningFlash());
            put(uboBuf, 160, ws.wetness(), ws.overcast(), ws.overcast(), ws.cloudMidY());
            put(uboBuf, 176, sceneOriginX, sceneOriginY, sceneOriginZ, (float) (frameIndex & 0xFFFF));
            put(uboBuf, 192, flashPosX, flashPosY, flashPosZ, flashIntensity);
            put(uboBuf, 208, flashDirX, flashDirY, flashDirZ, flashCosInner);
            put(uboBuf, 224, flashColR, flashColG, flashColB, flashCosOuter);
            uboBuf.position(0);
            ubo.put(0L, uboBuf);

            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, injectPipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, injectLayout,
                    0, stack.longs(injectSets[pingPong]), null);
            VK12.vkCmdDispatch(commandBuffer, (GRID_W + 3) / 4, (GRID_H + 3) / 4, (GRID_D + 3) / 4);
            computeBarrier(commandBuffer, stack);

            ByteBuffer intPush = stack.malloc(16).order(ByteOrder.nativeOrder());
            put(intPush, 0, NEAR_Z, FAR_Z, 0.0F, 0.0F);
            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, integratePipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, integrateLayout,
                    0, stack.longs(integrateSets[pingPong]), null);
            VK12.vkCmdPushConstants(commandBuffer, integrateLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, intPush);
            VK12.vkCmdDispatch(commandBuffer, (GRID_W + 7) / 8, (GRID_H + 7) / 8, 1);
            computeBarrier(commandBuffer, stack);

            ByteBuffer compPush = stack.malloc(16).order(ByteOrder.nativeOrder());
            put(compPush, 0, 1.0F, NEAR_Z, FAR_Z, Math.clamp(strength, 0.0F, 2.0F));
            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, compositePipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, compositeLayout,
                    0, stack.longs(compositeSet), null);
            VK12.vkCmdPushConstants(commandBuffer, compositeLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, compPush);
            VK12.vkCmdDispatch(commandBuffer, (sceneColor.width() + 7) / 8, (sceneColor.height() + 7) / 8, 1);
            computeBarrier(commandBuffer, stack);

            prevCamera = camera;
            pingPong = 1 - pingPong;
            frameIndex++;
        }
    }

    private void createPipelines() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer ptr = stack.mallocLong(1);
            VkDescriptorSetLayoutBinding.Buffer injectB = VkDescriptorSetLayoutBinding.calloc(INJECT_BINDINGS, stack);
            injectB.get(0).binding(0).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            injectB.get(1).binding(1).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            injectB.get(2).binding(2).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            injectB.get(3).binding(3).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
            injectB.get(4).binding(4).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(injectB), null, ptr);
            injectSetLayout = ptr.get(0);
            injectLayout = createPipelineLayout(stack, injectSetLayout, 0);
            injectPipeline = createPipeline(stack, injectLayout, "/rtest/shaders/froxel_inject.comp.spv");

            VkDescriptorSetLayoutBinding.Buffer intB = VkDescriptorSetLayoutBinding.calloc(INTEGRATE_BINDINGS, stack);
            for (int i = 0; i < INTEGRATE_BINDINGS; i++) {
                intB.get(i).binding(i).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                        .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            }
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(intB), null, ptr);
            integrateSetLayout = ptr.get(0);
            integrateLayout = createPipelineLayout(stack, integrateSetLayout, 16);
            integratePipeline = createPipeline(stack, integrateLayout, "/rtest/shaders/froxel_integrate.comp.spv");

            VkDescriptorSetLayoutBinding.Buffer compB = VkDescriptorSetLayoutBinding.calloc(COMPOSITE_BINDINGS, stack);
            compB.get(0).binding(0).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            compB.get(1).binding(1).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            compB.get(2).binding(2).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(compB), null, ptr);
            compositeSetLayout = ptr.get(0);
            compositeLayout = createPipelineLayout(stack, compositeSetLayout, 16);
            compositePipeline = createPipeline(stack, compositeLayout, "/rtest/shaders/froxel_composite.comp.spv");

            injectPool = createPool(stack, 4, 4, 2, 2, 2);
            integratePool = createPool(stack, 4, 0, 0, 0, 2);
            compositePool = createPool(stack, 2, 1, 0, 0, 1);

            for (int p = 0; p < 2; p++) {
                injectSets[p] = allocateSet(stack, injectPool, injectSetLayout);
                integrateSets[p] = allocateSet(stack, integratePool, integrateSetLayout);
                writeInjectDescriptors(stack, p);
                writeIntegrateDescriptors(stack, p);
            }
            compositeSet = allocateSet(stack, compositePool, compositeSetLayout);
            writeCompositeDescriptors(stack);
            boundLightBuffer = fallbackLightBuffer.handle();
            boundLightSize = 64L;
        }
    }

    private void writeInjectDescriptors(MemoryStack stack, int ping) {
        int hist = 1 - ping;
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(INJECT_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer imgs = VkDescriptorImageInfo.calloc(3, stack);
        imgs.get(0).imageView(injectVol[ping].view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        imgs.get(1).sampler(sampler3DClamp).imageView(injectVol[hist].view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        imgs.get(2).sampler(shadowSampler).imageView(shadowMap.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        writes.get(0).sType$Default().dstSet(injectSets[ping]).dstBinding(0).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(VkDescriptorImageInfo.create(imgs.get(0).address(), 1));
        writes.get(1).sType$Default().dstSet(injectSets[ping]).dstBinding(1).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(VkDescriptorImageInfo.create(imgs.get(1).address(), 1));
        writes.get(2).sType$Default().dstSet(injectSets[ping]).dstBinding(2).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(VkDescriptorImageInfo.create(imgs.get(2).address(), 1));
        VkDescriptorBufferInfo.Buffer uboInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(ubo.handle()).offset(0L).range(UBO_BYTES);
        writes.get(3).sType$Default().dstSet(injectSets[ping]).dstBinding(3).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(uboInfo);
        VkDescriptorBufferInfo.Buffer lightInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(fallbackLightBuffer.handle()).offset(0L).range(64L);
        writes.get(4).sType$Default().dstSet(injectSets[ping]).dstBinding(4).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(lightInfo);
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private void writeIntegrateDescriptors(MemoryStack stack, int ping) {
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(INTEGRATE_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer imgs = VkDescriptorImageInfo.calloc(2, stack);
        imgs.get(0).imageView(integratedVol.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        imgs.get(1).imageView(injectVol[ping].view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        for (int i = 0; i < 2; i++) {
            writes.get(i).sType$Default().dstSet(integrateSets[ping]).dstBinding(i).descriptorCount(1)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(imgs.get(i).address(), 1));
        }
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private void writeCompositeDescriptors(MemoryStack stack) {
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(COMPOSITE_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer imgs = VkDescriptorImageInfo.calloc(3, stack);
        imgs.get(0).imageView(sceneColor.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        imgs.get(1).imageView(depth.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        imgs.get(2).sampler(sampler3DClamp).imageView(integratedVol.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        writes.get(0).sType$Default().dstSet(compositeSet).dstBinding(0).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(VkDescriptorImageInfo.create(imgs.get(0).address(), 1));
        writes.get(1).sType$Default().dstSet(compositeSet).dstBinding(1).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(VkDescriptorImageInfo.create(imgs.get(1).address(), 1));
        writes.get(2).sType$Default().dstSet(compositeSet).dstBinding(2).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(VkDescriptorImageInfo.create(imgs.get(2).address(), 1));
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private long createPipelineLayout(MemoryStack stack, long setLayout, int pushBytes) {
        VkPushConstantRange.Buffer range = pushBytes > 0
                ? VkPushConstantRange.calloc(1, stack).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(pushBytes)
                : null;
        LongBuffer ptr = stack.mallocLong(1);
        RtestVulkanContext.check(VK12.vkCreatePipelineLayout(context.vkDevice(),
                VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                        .pSetLayouts(stack.longs(setLayout)).pPushConstantRanges(range), null, ptr),
                "create froxel pipeline layout");
        return ptr.get(0);
    }

    private long createPipeline(MemoryStack stack, long layout, String resource) {
        byte[] bytes;
        try (InputStream input = FroxelVolumePass.class.getResourceAsStream(resource)) {
            if (input == null) throw new IllegalStateException("Missing froxel SPIR-V " + resource);
            bytes = input.readAllBytes();
        } catch (IOException error) {
            throw new IllegalStateException("Unable to read " + resource, error);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length);
        long module = 0L;
        try {
            code.put(bytes).flip();
            LongBuffer ptr = stack.mallocLong(1);
            RtestVulkanContext.check(VK12.vkCreateShaderModule(context.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, ptr), "create froxel module");
            module = ptr.get(0);
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
            info.get(0).sType$Default().stage(stage).layout(layout);
            ptr.put(0, 0L);
            RtestVulkanContext.check(VK12.vkCreateComputePipelines(context.vkDevice(), 0L, info, null, ptr),
                    "create froxel pipeline");
            return ptr.get(0);
        } finally {
            if (module != 0L) VK12.vkDestroyShaderModule(context.vkDevice(), module, null);
            MemoryUtil.memFree(code);
        }
    }

    private long createPool(MemoryStack stack, int storageImg, int samplerImg, int uniformBuf, int storageBuf, int maxSets) {
        int count = (storageImg > 0 ? 1 : 0) + (samplerImg > 0 ? 1 : 0) + (uniformBuf > 0 ? 1 : 0) + (storageBuf > 0 ? 1 : 0);
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(count, stack);
        int idx = 0;
        if (storageImg > 0) sizes.get(idx++).type(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(storageImg);
        if (samplerImg > 0) sizes.get(idx++).type(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(samplerImg);
        if (uniformBuf > 0) sizes.get(idx++).type(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(uniformBuf);
        if (storageBuf > 0) sizes.get(idx++).type(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(storageBuf);
        LongBuffer ptr = stack.mallocLong(1);
        RtestVulkanContext.check(VK12.vkCreateDescriptorPool(context.vkDevice(),
                VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(maxSets).pPoolSizes(sizes), null, ptr),
                "create froxel pool");
        return ptr.get(0);
    }

    private long allocateSet(MemoryStack stack, long pool, long layout) {
        LongBuffer ptr = stack.mallocLong(1);
        RtestVulkanContext.check(VK12.vkAllocateDescriptorSets(context.vkDevice(),
                VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool)
                        .pSetLayouts(stack.longs(layout)), ptr), "allocate froxel set");
        return ptr.get(0);
    }

    private static void transitionInit(VkCommandBuffer cmd, MemoryStack stack, long image) {
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack)
                .sType$Default()
                .oldLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
                .srcAccessMask(0)
                .dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT)
                .srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                .image(image);
        barrier.subresourceRange(VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1)
                .baseArrayLayer(0).layerCount(1));
        VK12.vkCmdPipelineBarrier(cmd, VK12.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, barrier);
    }

    private static void computeBarrier(VkCommandBuffer cmd, MemoryStack stack) {
        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
        VK12.vkCmdPipelineBarrier(cmd, VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
    }

    private static void put(ByteBuffer buf, int offset, float x, float y, float z, float w) {
        buf.putFloat(offset, x).putFloat(offset + 4, y).putFloat(offset + 8, z).putFloat(offset + 12, w);
    }

    private static void closeQuietly(AutoCloseable resource, Throwable error) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Throwable closeError) {
            error.addSuppressed(closeError);
        }
    }

    @Override
    public void close() {
        if (destroyed) return;
        destroyed = true;
        var vk = context.vkDevice();
        if (injectPipeline != 0L) VK12.vkDestroyPipeline(vk, injectPipeline, null);
        if (integratePipeline != 0L) VK12.vkDestroyPipeline(vk, integratePipeline, null);
        if (compositePipeline != 0L) VK12.vkDestroyPipeline(vk, compositePipeline, null);
        if (injectLayout != 0L) VK12.vkDestroyPipelineLayout(vk, injectLayout, null);
        if (integrateLayout != 0L) VK12.vkDestroyPipelineLayout(vk, integrateLayout, null);
        if (compositeLayout != 0L) VK12.vkDestroyPipelineLayout(vk, compositeLayout, null);
        if (injectPool != 0L) VK12.vkDestroyDescriptorPool(vk, injectPool, null);
        if (integratePool != 0L) VK12.vkDestroyDescriptorPool(vk, integratePool, null);
        if (compositePool != 0L) VK12.vkDestroyDescriptorPool(vk, compositePool, null);
        if (injectSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, injectSetLayout, null);
        if (integrateSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, integrateSetLayout, null);
        if (compositeSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, compositeSetLayout, null);
        if (sampler3DClamp != 0L) VK12.vkDestroySampler(vk, sampler3DClamp, null);
        fallbackLightBuffer.close();
        ubo.close();
        integratedVol.close();
        injectVol[1].close();
        injectVol[0].close();
    }
}
