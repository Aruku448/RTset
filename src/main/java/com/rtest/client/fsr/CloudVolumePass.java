package com.rtest.client.fsr;

import com.rtest.client.RayTracingClientConfig;
import com.rtest.client.atmosphere.WeatherState;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearColorValue;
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
import org.lwjgl.vulkan.VkImageSubresourceLayers;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

/**
 * Single-layer volumetric clouds recorded between NRD and FSR.
 *
 * <p>The march runs at half resolution and writes an RGB in-scatter / alpha
 * transmittance AOV. A second full-resolution pass upsamples it with a
 * depth-aware filter and composites it into the denoised scene color before
 * the temporal upscaler consumes it.
 */
final class CloudVolumePass implements AutoCloseable {
    private static final int MARCH_PUSH_BYTES = 128;
    private static final int SHADOW_PUSH_BYTES = 48;
    private static final int WEATHER_MAP_PUSH_BYTES = 48;
    private static final int COMPOSITE_PUSH_BYTES = 16;
    private static final int FRAME_UBO_BYTES = 176;
    private static final int MARCH_BINDINGS = 12;
    private static final int SHADOW_BINDINGS = 6;
    private static final int WEATHER_MAP_BINDINGS = 2;
    private static final int TEMPORAL_BINDINGS = 6;
    private static final int COMPOSITE_BINDINGS = 3;

    private static final int SHAPE_SIZE = 128;
    private static final int DETAIL_SIZE = 64;
    private static final int WEATHER_SIZE = 512;
    private static final int WEATHER_MAP_SIZE = 256;
    private static final float WEATHER_EXTENT = 36000.0F;
    static final int SHADOW_SIZE = 512;

    private final RtestVulkanContext context;
    private final RtestVulkanImage sceneColor;
    private final RtestVulkanImage depth;
    private final RtestVulkanImage aov;
    private final RtestVulkanImage cloudDepth;
    private final RtestVulkanImage[] resolvedAov;
    private final RtestVulkanImage shadowMap;
    private final RtestVulkanImage dynamicWeather;
    private final RtestVulkanImage shape;
    private final RtestVulkanImage detail;
    private final RtestVulkanImage cells;
    private final RtestVulkanImage weather;
    private final RtestVulkanImage skyFallback;
    private final RtestVulkanImage transmittanceFallback;
    private final RtestVulkanBuffer shapeUpload;
    private final RtestVulkanBuffer detailUpload;
    private final RtestVulkanBuffer cellsUpload;
    private final RtestVulkanBuffer weatherUpload;
    private final RtestVulkanBuffer frameUbo;
    private final long sampler3D;
    private final long sampler2D;
    private final long sampler2DClamp;
    private final int halfWidth;
    private final int halfHeight;

    private long weatherMapSetLayout, weatherMapLayout, weatherMapPipeline, weatherMapPool, weatherMapSet;
    private long marchSetLayout, marchLayout, marchPipeline, marchPool, marchSet;
    private long shadowSetLayout, shadowLayout, shadowPipeline, shadowPool, shadowSet;
    private long temporalSetLayout, temporalLayout, temporalPipeline, temporalPool;
    private final long[] temporalSets = new long[2];
    private long compositeSetLayout, compositeLayout, compositePipeline, compositePool;
    private final long[] compositeSets = new long[2];
    private long skyView;
    private long transmittanceView;
    private RtestFsrCamera prevCamera;
    private int frameIndex;
    private int pingPong;
    private boolean uploaded;
    private boolean destroyed;

    private CloudVolumePass(RtestVulkanContext context, RtestVulkanImage sceneColor, RtestVulkanImage depth,
                            RtestVulkanImage aov, RtestVulkanImage cloudDepth,
                            RtestVulkanImage[] resolvedAov, RtestVulkanImage shadowMap,
                            RtestVulkanImage dynamicWeather, RtestVulkanImage shape,
                            RtestVulkanImage detail, RtestVulkanImage cells, RtestVulkanImage weather,
                            RtestVulkanImage skyFallback, RtestVulkanImage transmittanceFallback,
                            RtestVulkanBuffer shapeUpload,
                            RtestVulkanBuffer detailUpload, RtestVulkanBuffer cellsUpload,
                            RtestVulkanBuffer weatherUpload, RtestVulkanBuffer frameUbo,
                            long sampler3D, long sampler2D, long sampler2DClamp,
                            int halfWidth, int halfHeight) {
        this.context = context;
        this.sceneColor = sceneColor;
        this.depth = depth;
        this.aov = aov;
        this.cloudDepth = cloudDepth;
        this.resolvedAov = resolvedAov;
        this.shadowMap = shadowMap;
        this.dynamicWeather = dynamicWeather;
        this.shape = shape;
        this.detail = detail;
        this.cells = cells;
        this.weather = weather;
        this.skyFallback = skyFallback;
        this.transmittanceFallback = transmittanceFallback;
        this.shapeUpload = shapeUpload;
        this.detailUpload = detailUpload;
        this.cellsUpload = cellsUpload;
        this.weatherUpload = weatherUpload;
        this.frameUbo = frameUbo;
        this.sampler3D = sampler3D;
        this.sampler2D = sampler2D;
        this.sampler2DClamp = sampler2DClamp;
        this.halfWidth = halfWidth;
        this.halfHeight = halfHeight;
    }

    static CloudVolumePass create(RtestVulkanContext context, RtestVulkanImage sceneColor,
                                  RtestVulkanImage depth, RtestVulkanImage shadowMap, long shadowSampler) {
        int halfWidth = Math.max(1, sceneColor.width() / 2);
        int halfHeight = Math.max(1, sceneColor.height() / 2);
        long sampler3D = 0L;
        long sampler2D = 0L;
        long sampler2DClamp = shadowSampler;
        RtestVulkanImage aov = null;
        RtestVulkanImage cloudDepth = null;
        RtestVulkanImage resolved0 = null;
        RtestVulkanImage resolved1 = null;
        RtestVulkanImage dynamicWeather = null;
        RtestVulkanImage shape = null;
        RtestVulkanImage detail = null;
        RtestVulkanImage cells = null;
        RtestVulkanImage weather = null;
        RtestVulkanImage skyFallback = null;
        RtestVulkanImage transmittanceFallback = null;
        RtestVulkanBuffer shapeUpload = null;
        RtestVulkanBuffer detailUpload = null;
        RtestVulkanBuffer cellsUpload = null;
        RtestVulkanBuffer weatherUpload = null;
        RtestVulkanBuffer frameUbo = null;
        try {
            aov = context.createImage2D(halfWidth, halfHeight, VK12.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT, "cloud AOV");
            cloudDepth = context.createImage2D(halfWidth, halfHeight, VK12.VK_FORMAT_R16_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT, "cloud depth");
            resolved0 = context.createImage2D(halfWidth, halfHeight, VK12.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud resolved AOV 0");
            resolved1 = context.createImage2D(halfWidth, halfHeight, VK12.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud resolved AOV 1");
            dynamicWeather = context.createImage2D(WEATHER_MAP_SIZE, WEATHER_MAP_SIZE, VK12.VK_FORMAT_R8G8B8A8_UNORM,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT, "cloud dynamic weather");
            shape = context.createImage3D(SHAPE_SIZE, SHAPE_SIZE, SHAPE_SIZE, VK12.VK_FORMAT_R8G8_UNORM,
                    VK12.VK_IMAGE_USAGE_SAMPLED_BIT | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud shape noise");
            detail = context.createImage3D(DETAIL_SIZE, DETAIL_SIZE, DETAIL_SIZE, VK12.VK_FORMAT_R8G8B8A8_UNORM,
                    VK12.VK_IMAGE_USAGE_SAMPLED_BIT | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud detail noise");
            cells = context.createImage2D(WEATHER_SIZE, WEATHER_SIZE, VK12.VK_FORMAT_R8G8B8A8_UNORM,
                    VK12.VK_IMAGE_USAGE_SAMPLED_BIT | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud cells");
            weather = context.createImage2D(WEATHER_SIZE, WEATHER_SIZE, VK12.VK_FORMAT_R8G8B8A8_UNORM,
                    VK12.VK_IMAGE_USAGE_SAMPLED_BIT | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud weather");
            // 1x1 placeholder keeps binding 7 valid when Prime atmosphere is disabled.
            skyFallback = context.createImage2D(1, 1, VK12.VK_FORMAT_R32G32B32A32_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud sky fallback");
            transmittanceFallback = context.createImage2D(1, 1, VK12.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT, "cloud transmittance fallback");
            shapeUpload = uploadBuffer(context, "/rtest/cloud/cloud_shape.rg8.bin", "cloud shape staging");
            detailUpload = uploadBuffer(context, "/rtest/cloud/cloud_detail.rgba8.bin", "cloud detail staging");
            cellsUpload = uploadBuffer(context, "/rtest/cloud/cloud_cells.rgba8.bin", "cloud cells staging");
            weatherUpload = uploadBuffer(context, "/rtest/cloud/cloud_weather.rgba8.bin", "cloud weather staging");
            frameUbo = context.createBuffer(FRAME_UBO_BYTES, VK12.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                    true, "cloud frame UBO");
            sampler3D = context.createSampler(true, 0);
            sampler2D = context.createSampler(true, 0);
            CloudVolumePass pass = new CloudVolumePass(context, sceneColor, depth, aov, cloudDepth,
                    new RtestVulkanImage[]{resolved0, resolved1}, shadowMap, dynamicWeather, shape, detail, cells, weather,
                    skyFallback, transmittanceFallback, shapeUpload, detailUpload, cellsUpload, weatherUpload, frameUbo,
                    sampler3D, sampler2D, sampler2DClamp, halfWidth, halfHeight);
            pass.createPipelines();
            return pass;
        } catch (RuntimeException | Error error) {
            if (sampler3D != 0L) VK12.vkDestroySampler(context.vkDevice(), sampler3D, null);
            if (sampler2D != 0L) VK12.vkDestroySampler(context.vkDevice(), sampler2D, null);
            closeQuietly(frameUbo, error);
            closeQuietly(weatherUpload, error);
            closeQuietly(cellsUpload, error);
            closeQuietly(detailUpload, error);
            closeQuietly(shapeUpload, error);
            closeQuietly(weather, error);
            closeQuietly(cells, error);
            closeQuietly(transmittanceFallback, error);
            closeQuietly(skyFallback, error);
            closeQuietly(detail, error);
            closeQuietly(shape, error);
            closeQuietly(dynamicWeather, error);
            closeQuietly(resolved1, error);
            closeQuietly(resolved0, error);
            closeQuietly(cloudDepth, error);
            closeQuietly(aov, error);
            throw error;
        }
    }

    private static void closeQuietly(AutoCloseable resource, Throwable error) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Throwable closeError) {
            error.addSuppressed(closeError);
        }
    }

    private static RtestVulkanBuffer uploadBuffer(RtestVulkanContext context, String resource, String label) {
        byte[] bytes;
        try (InputStream input = CloudVolumePass.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing cloud noise resource " + resource);
            }
            bytes = input.readAllBytes();
        } catch (IOException error) {
            throw new IllegalStateException("Unable to read " + resource, error);
        }
        if (bytes.length == 0) {
            throw new IllegalStateException("Empty cloud noise resource " + resource);
        }
        RtestVulkanBuffer buffer = context.createBuffer(bytes.length, VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                true, label);
        boolean uploadedOk = false;
        try {
            ByteBuffer source = MemoryUtil.memAlloc(bytes.length);
            try {
                source.put(bytes).flip();
                buffer.put(0L, source);
            } finally {
                MemoryUtil.memFree(source);
            }
            uploadedOk = true;
            return buffer;
        } finally {
            if (!uploadedOk) {
                buffer.close();
            }
        }
    }

    private void createPipelines() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer pointer = stack.mallocLong(1);
            VkDescriptorSetLayoutBinding.Buffer weatherMapBindings =
                    VkDescriptorSetLayoutBinding.calloc(WEATHER_MAP_BINDINGS, stack);
            weatherMapBindings.get(0).binding(0).descriptorCount(1)
                    .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            weatherMapBindings.get(1).binding(1).descriptorCount(1)
                    .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(weatherMapBindings),
                    null, pointer);
            weatherMapSetLayout = pointer.get(0);
            weatherMapLayout = createPipelineLayout(stack, weatherMapSetLayout, WEATHER_MAP_PUSH_BYTES);
            weatherMapPipeline = createPipeline(stack, weatherMapLayout, "/rtest/shaders/cloud_weather_map.comp.spv");

            VkDescriptorSetLayoutBinding.Buffer marchBindings = VkDescriptorSetLayoutBinding.calloc(MARCH_BINDINGS, stack);
            for (int index = 0; index < MARCH_BINDINGS; index++) {
                int type = index == 8 ? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                        : (index == 0 || (index >= 5 && index <= 7) || index == 10 || index == 11)
                                ? VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                                : VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                marchBindings.get(index).binding(index).descriptorCount(1)
                        .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT).descriptorType(type);
            }
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(marchBindings),
                    null, pointer);
            marchSetLayout = pointer.get(0);
            marchLayout = createPipelineLayout(stack, marchSetLayout, MARCH_PUSH_BYTES);
            marchPipeline = createPipeline(stack, marchLayout, "/rtest/shaders/cloud_march.comp.spv");

            VkDescriptorSetLayoutBinding.Buffer shadowBindings =
                    VkDescriptorSetLayoutBinding.calloc(SHADOW_BINDINGS, stack);
            for (int index = 0; index < SHADOW_BINDINGS; index++) {
                int type = index == 5 ? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                        : index == 0 ? VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                                : VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                shadowBindings.get(index).binding(index).descriptorCount(1)
                        .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT).descriptorType(type);
            }
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(shadowBindings),
                    null, pointer);
            shadowSetLayout = pointer.get(0);
            shadowLayout = createPipelineLayout(stack, shadowSetLayout, SHADOW_PUSH_BYTES);
            shadowPipeline = createPipeline(stack, shadowLayout, "/rtest/shaders/cloud_shadow.comp.spv");

            VkDescriptorSetLayoutBinding.Buffer temporalBindings =
                    VkDescriptorSetLayoutBinding.calloc(TEMPORAL_BINDINGS, stack);
            for (int index = 0; index < TEMPORAL_BINDINGS; index++) {
                int type = index == 4 ? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                        : index == 2 ? VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                                : VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
                temporalBindings.get(index).binding(index).descriptorCount(1)
                        .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT).descriptorType(type);
            }
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(temporalBindings),
                    null, pointer);
            temporalSetLayout = pointer.get(0);
            temporalLayout = createPipelineLayout(stack, temporalSetLayout, 0);
            temporalPipeline = createPipeline(stack, temporalLayout, "/rtest/shaders/cloud_temporal.comp.spv");

            VkDescriptorSetLayoutBinding.Buffer compositeBindings =
                    VkDescriptorSetLayoutBinding.calloc(COMPOSITE_BINDINGS, stack);
            for (int index = 0; index < COMPOSITE_BINDINGS; index++) {
                compositeBindings.get(index).binding(index).descriptorCount(1)
                        .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                        .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            }
            VK12.vkCreateDescriptorSetLayout(context.vkDevice(),
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(compositeBindings),
                    null, pointer);
            compositeSetLayout = pointer.get(0);
            compositeLayout = createPipelineLayout(stack, compositeSetLayout, COMPOSITE_PUSH_BYTES);
            compositePipeline = createPipeline(stack, compositeLayout, "/rtest/shaders/cloud_composite.comp.spv");

            weatherMapPool = createPool(stack, WEATHER_MAP_BINDINGS, 1);
            marchPool = createPool(stack, MARCH_BINDINGS, 1);
            shadowPool = createPool(stack, SHADOW_BINDINGS, 1);
            temporalPool = createPool(stack, TEMPORAL_BINDINGS * 2, 2);
            compositePool = createPool(stack, COMPOSITE_BINDINGS * 2, 2);
            weatherMapSet = allocateSet(stack, weatherMapPool, weatherMapSetLayout);
            marchSet = allocateSet(stack, marchPool, marchSetLayout);
            shadowSet = allocateSet(stack, shadowPool, shadowSetLayout);
            temporalSets[0] = allocateSet(stack, temporalPool, temporalSetLayout);
            temporalSets[1] = allocateSet(stack, temporalPool, temporalSetLayout);
            compositeSets[0] = allocateSet(stack, compositePool, compositeSetLayout);
            compositeSets[1] = allocateSet(stack, compositePool, compositeSetLayout);
            writeWeatherMapDescriptors(stack);
            writeMarchDescriptors(stack);
            writeShadowDescriptors(stack);
            writeTemporalDescriptors(stack, 0);
            writeTemporalDescriptors(stack, 1);
            writeCompositeDescriptors(stack, 0);
            writeCompositeDescriptors(stack, 1);
        }
    }

    private long createPipelineLayout(MemoryStack stack, long setLayout, int pushBytes) {
        VkPushConstantRange.Buffer range = pushBytes > 0
                ? VkPushConstantRange.calloc(1, stack)
                        .stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(pushBytes)
                : null;
        LongBuffer pointer = stack.mallocLong(1);
        RtestVulkanContext.check(VK12.vkCreatePipelineLayout(context.vkDevice(),
                VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                        .pSetLayouts(stack.longs(setLayout)).pPushConstantRanges(range),
                null, pointer), "create cloud pipeline layout");
        return pointer.get(0);
    }

    private long createPipeline(MemoryStack stack, long layout, String resource) {
        byte[] bytes;
        try (InputStream input = CloudVolumePass.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing cloud SPIR-V " + resource);
            }
            bytes = input.readAllBytes();
        } catch (IOException error) {
            throw new IllegalStateException("Unable to read " + resource, error);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length);
        long module = 0L;
        try {
            code.put(bytes).flip();
            LongBuffer pointer = stack.mallocLong(1);
            RtestVulkanContext.check(VK12.vkCreateShaderModule(context.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, pointer),
                    "create cloud shader module");
            module = pointer.get(0);
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT).module(module)
                    .pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
            info.get(0).sType$Default().stage(stage).layout(layout);
            pointer.put(0, 0L);
            RtestVulkanContext.check(VK12.vkCreateComputePipelines(
                    context.vkDevice(), 0L, info, null, pointer), "create cloud pipeline");
            return pointer.get(0);
        } finally {
            if (module != 0L) {
                VK12.vkDestroyShaderModule(context.vkDevice(), module, null);
            }
            MemoryUtil.memFree(code);
        }
    }

    private long createPool(MemoryStack stack, int count, int maxSets) {
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(3, stack);
        sizes.get(0).type(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(count);
        sizes.get(1).type(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(count);
        sizes.get(2).type(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(maxSets);
        LongBuffer pointer = stack.mallocLong(1);
        RtestVulkanContext.check(VK12.vkCreateDescriptorPool(context.vkDevice(),
                VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(maxSets).pPoolSizes(sizes),
                null, pointer), "create cloud descriptor pool");
        return pointer.get(0);
    }

    private long allocateSet(MemoryStack stack, long pool, long setLayout) {
        LongBuffer pointer = stack.mallocLong(1);
        RtestVulkanContext.check(VK12.vkAllocateDescriptorSets(context.vkDevice(),
                VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool)
                        .pSetLayouts(stack.longs(setLayout)), pointer),
                "allocate cloud descriptor set");
        return pointer.get(0);
    }

    private void writeWeatherMapDescriptors(MemoryStack stack) {
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(WEATHER_MAP_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(WEATHER_MAP_BINDINGS, stack);
        images.get(0).imageView(dynamicWeather.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        images.get(1).sampler(sampler2D).imageView(weather.view())
                .imageLayout(VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        writes.get(0).sType$Default().dstSet(weatherMapSet).dstBinding(0).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.create(images.get(0).address(), 1));
        writes.get(1).sType$Default().dstSet(weatherMapSet).dstBinding(1).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .pImageInfo(VkDescriptorImageInfo.create(images.get(1).address(), 1));
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private void writeMarchDescriptors(MemoryStack stack) {
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(MARCH_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(MARCH_BINDINGS - 1, stack);
        int imageWriteIndex = 0;
        for (int index = 0; index < MARCH_BINDINGS; index++) {
            if (index == 8) {
                continue;
            }
            VkDescriptorImageInfo info = images.get(imageWriteIndex++);
            info.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
            switch (index) {
                case 0 -> info.imageView(aov.view());
                case 1 -> info.sampler(sampler3D).imageView(shape.view());
                case 2 -> info.sampler(sampler3D).imageView(detail.view());
                case 3 -> info.sampler(sampler2D).imageView(cells.view());
                case 4 -> info.sampler(sampler2DClamp).imageView(dynamicWeather.view());
                case 5 -> info.imageView(depth.view());
                case 6 -> info.imageView(sceneColor.view());
                case 7 -> info.imageView(skyFallback.view());
                case 9 -> info.sampler(sampler2DClamp).imageView(shadowMap.view());
                case 10 -> info.imageView(cloudDepth.view());
                case 11 -> info.imageView(transmittanceFallback.view());
                default -> throw new AssertionError();
            }
            if (index >= 1 && index <= 3) {
                info.imageLayout(VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            writes.get(index).sType$Default().dstSet(marchSet).dstBinding(index).descriptorCount(1)
                    .descriptorType((index == 0 || (index >= 5 && index <= 7) || index == 10 || index == 11)
                            ? VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                            : VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(info.address(), 1));
        }
        VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(frameUbo.handle()).offset(0L).range(FRAME_UBO_BYTES);
        writes.get(8).sType$Default().dstSet(marchSet).dstBinding(8).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(bufferInfo);
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private void writeShadowDescriptors(MemoryStack stack) {
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(SHADOW_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(SHADOW_BINDINGS - 1, stack);
        for (int index = 0; index < SHADOW_BINDINGS - 1; index++) {
            VkDescriptorImageInfo info = images.get(index);
            switch (index) {
                case 0 -> info.imageView(shadowMap.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
                case 1 -> info.sampler(sampler3D).imageView(shape.view())
                        .imageLayout(VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                case 2 -> info.sampler(sampler3D).imageView(detail.view())
                        .imageLayout(VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                case 3 -> info.sampler(sampler2D).imageView(cells.view())
                        .imageLayout(VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                case 4 -> info.sampler(sampler2DClamp).imageView(dynamicWeather.view())
                        .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
                default -> throw new AssertionError();
            }
            writes.get(index).sType$Default().dstSet(shadowSet).dstBinding(index).descriptorCount(1)
                    .descriptorType(index == 0
                            ? VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                            : VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(info.address(), 1));
        }
        VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(frameUbo.handle()).offset(0L).range(FRAME_UBO_BYTES);
        writes.get(5).sType$Default().dstSet(shadowSet).dstBinding(5).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(bufferInfo);
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private void writeTemporalDescriptors(MemoryStack stack, int ping) {
        int historyIndex = 1 - ping;
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(TEMPORAL_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(5, stack);
        images.get(0).imageView(resolvedAov[ping].view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        images.get(1).imageView(aov.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        images.get(2).sampler(sampler2DClamp).imageView(resolvedAov[historyIndex].view())
                .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        images.get(3).imageView(depth.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        images.get(4).imageView(cloudDepth.view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
        for (int index = 0; index < 4; index++) {
            writes.get(index).sType$Default().dstSet(temporalSets[ping]).dstBinding(index).descriptorCount(1)
                    .descriptorType(index == 2
                            ? VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                            : VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.get(index).address(), 1));
        }
        VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(frameUbo.handle()).offset(0L).range(FRAME_UBO_BYTES);
        writes.get(4).sType$Default().dstSet(temporalSets[ping]).dstBinding(4).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(bufferInfo);
        writes.get(5).sType$Default().dstSet(temporalSets[ping]).dstBinding(5).descriptorCount(1)
                .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.create(images.get(4).address(), 1));
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    private void writeCompositeDescriptors(MemoryStack stack, int ping) {
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(COMPOSITE_BINDINGS, stack);
        VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(COMPOSITE_BINDINGS, stack);
        RtestVulkanImage[] targets = {sceneColor, depth, resolvedAov[ping]};
        for (int index = 0; index < COMPOSITE_BINDINGS; index++) {
            images.get(index).imageView(targets[index].view()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(index).sType$Default().dstSet(compositeSets[ping]).dstBinding(index).descriptorCount(1)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.get(index).address(), 1));
        }
        VK12.vkUpdateDescriptorSets(context.vkDevice(), writes, null);
    }

    /** Points the cloud pass at the current Prime SkyView LUT (0 restores the placeholder). */
    void setSkyLut(long view) {
        if (view == this.skyView) {
            return;
        }
        this.skyView = view;
        long imageView = view != 0L ? view : this.skyFallback.view();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo info = VkDescriptorImageInfo.calloc(stack)
                    .imageView(imageView).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack)
                    .sType$Default().dstSet(marchSet).dstBinding(7).descriptorCount(1)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(info.address(), 1));
            VK12.vkUpdateDescriptorSets(context.vkDevice(), write, null);
        }
    }

    /** Points the cloud pass at the Prime directional solar transmittance LUT (0 restores fallback). */
    void setTransmittanceLut(long view) {
        if (view == this.transmittanceView) {
            return;
        }
        this.transmittanceView = view;
        long imageView = view != 0L ? view : this.transmittanceFallback.view();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo info = VkDescriptorImageInfo.calloc(stack)
                    .imageView(imageView).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack)
                    .sType$Default().dstSet(marchSet).dstBinding(11).descriptorCount(1)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(info.address(), 1));
            VK12.vkUpdateDescriptorSets(context.vkDevice(), write, null);
        }
    }

    void record(VkCommandBuffer commandBuffer, RtestFsrCamera camera,
                float sunX, float sunY, float sunZ, float sunIntensity, float seconds,
                float atmosphereEyeRadiusKm, float rain, float thunder, WeatherState weatherState,
                float moonX, float moonY, float moonZ, float moonIrradiance) {
        WeatherState ws = weatherState != null ? weatherState : WeatherState.clearDefaults();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!uploaded) {
                uploadImages(commandBuffer, stack);
            }
            float tanX = 1.0F / Math.max(camera.projectionM00(), 1.0e-6F);
            float tanY = 1.0F / Math.max(camera.projectionM11(), 1.0e-6F);
            RayTracingClientConfig config = RayTracingClientConfig.INSTANCE;
            float coverage = ws.cloudCoverage();
            float density = ws.cloudDensity();
            float baseY = ws.cloudBaseY();
            float thickness = ws.cloudThickness();
            float brightness = config.cloudBrightness.get().floatValue();
            float ambient = config.cloudAmbient.get().floatValue();
            float viewSteps = config.cloudViewSteps.get().floatValue();
            float lightSteps = config.cloudLightSteps.get().floatValue();
            boolean historyValid = prevCamera != null && !RtestFsrCamera.isCut(prevCamera, camera);
            RtestFsrCamera prev = historyValid ? prevCamera : camera;
            float prevTanX = 1.0F / Math.max(prev.projectionM00(), 1.0e-6F);
            float prevTanY = 1.0F / Math.max(prev.projectionM11(), 1.0e-6F);

            ByteBuffer uboData = stack.malloc(FRAME_UBO_BYTES).order(ByteOrder.nativeOrder());
            put(uboData, 0, Math.clamp(rain, 0.0F, 1.0F), Math.clamp(thunder, 0.0F, 1.0F),
                    (float) (frameIndex & 0xFFFF), historyValid ? 1.0F : 0.0F);
            put(uboData, 16, camera.forwardX(), camera.forwardY(), camera.forwardZ(), tanX);
            put(uboData, 32, camera.rightX(), camera.rightY(), camera.rightZ(), tanY);
            put(uboData, 48, camera.upX(), camera.upY(), camera.upZ(), (float) camera.y());
            put(uboData, 64, prev.forwardX(), prev.forwardY(), prev.forwardZ(), prevTanX);
            put(uboData, 80, prev.rightX(), prev.rightY(), prev.rightZ(), prevTanY);
            put(uboData, 96, prev.upX(), prev.upY(), prev.upZ(), ws.cloudMidY());
            put(uboData, 112, (float) (camera.x() - prev.x()), (float) (camera.y() - prev.y()),
                    (float) (camera.z() - prev.z()), 0.0F);
            put(uboData, 128, ws.windX(), ws.windZ(), ws.cirrusCoverage(), ws.lightningFlash());
            put(uboData, 144, ws.cloudAlbedo(), ws.overcast(), ws.sunDirectAtten(), ws.rainMistDensity());
            put(uboData, 160, moonX, moonY, moonZ, Math.max(moonIrradiance, 0.0F));
            uboData.position(0);
            frameUbo.put(0L, uboData);

            ByteBuffer push = stack.malloc(MARCH_PUSH_BYTES).order(ByteOrder.nativeOrder());
            put(push, 0, (float) camera.x(), (float) camera.y(), (float) camera.z(), seconds);
            put(push, 16, camera.forwardX(), camera.forwardY(), camera.forwardZ(), tanX);
            put(push, 32, camera.rightX(), camera.rightY(), camera.rightZ(), tanY);
            put(push, 48, camera.upX(), camera.upY(), camera.upZ(), atmosphereEyeRadiusKm);
            put(push, 64, sunX, sunY, sunZ, Math.clamp(rain, 0.0F, 1.0F));
            // Pass neutral solar irradiance; cloud_march.comp applies single sunset curve + sunDirectAtten.
            float solarBase = Math.max(sunIntensity * brightness, 0.0F);
            put(push, 80, solarBase, solarBase, solarBase, ambient);
            put(push, 96, coverage, density, baseY, thickness);
            double scroll = seconds * 2.2;
            double originX = (camera.x() + scroll) * (2200.0 / Math.max(thickness, 1.0F));
            double originZ = camera.z() * (2200.0 / Math.max(thickness, 1.0F));
            put(push, 112, viewSteps, lightSteps, (float) originX, (float) originZ);

            ByteBuffer weatherMapPush = stack.malloc(WEATHER_MAP_PUSH_BYTES).order(ByteOrder.nativeOrder());
            put(weatherMapPush, 0, (float) camera.x(), (float) camera.z(), ws.windX(), ws.windZ());
            put(weatherMapPush, 16, coverage, Math.clamp(rain, 0.0F, 1.0F), Math.clamp(thunder, 0.0F, 1.0F),
                    ws.cirrusCoverage());
            put(weatherMapPush, 32, seconds, WEATHER_EXTENT, 0.0F, 0.0F);
            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, weatherMapPipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, weatherMapLayout,
                    0, stack.longs(weatherMapSet), null);
            VK12.vkCmdPushConstants(commandBuffer, weatherMapLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT,
                    0, weatherMapPush);
            VK12.vkCmdDispatch(commandBuffer, (WEATHER_MAP_SIZE + 7) / 8, (WEATHER_MAP_SIZE + 7) / 8, 1);
            computeBarrier(commandBuffer, stack);

            ByteBuffer shadowPush = stack.malloc(SHADOW_PUSH_BYTES).order(ByteOrder.nativeOrder());
            put(shadowPush, 0, sunX, sunY, sunZ, seconds);
            put(shadowPush, 16, coverage, density, baseY, thickness);
            put(shadowPush, 32, viewSteps, lightSteps, (float) camera.x(), (float) camera.z());
            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, shadowPipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, shadowLayout,
                    0, stack.longs(shadowSet), null);
            VK12.vkCmdPushConstants(commandBuffer, shadowLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, shadowPush);
            int shadowDispatchX = historyValid ? ((SHADOW_SIZE + 1) / 2 + 7) / 8 : (SHADOW_SIZE + 7) / 8;
            int shadowDispatchY = historyValid ? ((SHADOW_SIZE + 1) / 2 + 7) / 8 : (SHADOW_SIZE + 7) / 8;
            VK12.vkCmdDispatch(commandBuffer, shadowDispatchX, shadowDispatchY, 1);
            computeBarrier(commandBuffer, stack);

            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, marchPipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, marchLayout,
                    0, stack.longs(marchSet), null);
            VK12.vkCmdPushConstants(commandBuffer, marchLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            int marchDispatchX = historyValid ? ((halfWidth + 1) / 2 + 7) / 8 : (halfWidth + 7) / 8;
            int marchDispatchY = historyValid ? ((halfHeight + 1) / 2 + 7) / 8 : (halfHeight + 7) / 8;
            VK12.vkCmdDispatch(commandBuffer, marchDispatchX, marchDispatchY, 1);
            computeBarrier(commandBuffer, stack);

            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, temporalPipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, temporalLayout,
                    0, stack.longs(temporalSets[pingPong]), null);
            VK12.vkCmdDispatch(commandBuffer, (halfWidth + 7) / 8, (halfHeight + 7) / 8, 1);
            computeBarrier(commandBuffer, stack);

            ByteBuffer compositePush = stack.malloc(COMPOSITE_PUSH_BYTES).order(ByteOrder.nativeOrder());
            compositePush.putFloat(0, 1.0F).putFloat(4, 0.0F).putFloat(8, 0.0F).putFloat(12, 0.0F);
            VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, compositePipeline);
            VK12.vkCmdBindDescriptorSets(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, compositeLayout,
                    0, stack.longs(compositeSets[pingPong]), null);
            VK12.vkCmdPushConstants(commandBuffer, compositeLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    compositePush);
            VK12.vkCmdDispatch(commandBuffer, (cameraWidth() + 7) / 8, (cameraHeight() + 7) / 8, 1);
            computeBarrier(commandBuffer, stack);

            prevCamera = camera;
            pingPong = 1 - pingPong;
            frameIndex++;
        }
    }

    private int cameraWidth() {
        return sceneColor.width();
    }

    private int cameraHeight() {
        return sceneColor.height();
    }

    private static void put(ByteBuffer buffer, int offset, float x, float y, float z, float w) {
        buffer.putFloat(offset, x).putFloat(offset + 4, y).putFloat(offset + 8, z).putFloat(offset + 12, w);
    }

    private void uploadImages(VkCommandBuffer commandBuffer, MemoryStack stack) {
        transition(commandBuffer, stack, shape.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK12.VK_ACCESS_TRANSFER_WRITE_BIT);
        transition(commandBuffer, stack, detail.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK12.VK_ACCESS_TRANSFER_WRITE_BIT);
        transition(commandBuffer, stack, cells.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK12.VK_ACCESS_TRANSFER_WRITE_BIT);
        transition(commandBuffer, stack, weather.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK12.VK_ACCESS_TRANSFER_WRITE_BIT);
        transition(commandBuffer, stack, skyFallback.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_GENERAL, 0, VK12.VK_ACCESS_SHADER_READ_BIT);
        transition(commandBuffer, stack, transmittanceFallback.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_GENERAL, 0, VK12.VK_ACCESS_SHADER_READ_BIT);
        transition(commandBuffer, stack, resolvedAov[0].image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_GENERAL, 0, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
        transition(commandBuffer, stack, resolvedAov[1].image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_GENERAL, 0, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
        transition(commandBuffer, stack, cloudDepth.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_GENERAL, 0, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
        transition(commandBuffer, stack, dynamicWeather.image(), VK12.VK_IMAGE_LAYOUT_UNDEFINED,
                VK12.VK_IMAGE_LAYOUT_GENERAL, 0, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
        VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack);
        copy.bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0);
        copy.imageOffset().set(0, 0, 0);
        copy.imageSubresource(VkImageSubresourceLayers.calloc(stack)
                .aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1));
        copy.imageExtent().set(SHAPE_SIZE, SHAPE_SIZE, SHAPE_SIZE);
        VK12.vkCmdCopyBufferToImage(commandBuffer, shapeUpload.handle(), shape.image(),
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        copy.imageExtent().set(DETAIL_SIZE, DETAIL_SIZE, DETAIL_SIZE);
        VK12.vkCmdCopyBufferToImage(commandBuffer, detailUpload.handle(), detail.image(),
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        copy.imageSubresource().layerCount(1);
        // Clear the placeholder so a disabled LUT contributes no radiance.
        VkClearColorValue clear = VkClearColorValue.calloc(stack);
        clear.float32(0, 0.0F).float32(1, 0.0F).float32(2, 0.0F).float32(3, 0.0F);
        VkImageSubresourceRange clearRange = VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1)
                .baseArrayLayer(0).layerCount(1);
        VK12.vkCmdClearColorImage(commandBuffer, skyFallback.image(), VK12.VK_IMAGE_LAYOUT_GENERAL,
                clear, clearRange);
        clear.float32(0, 1.0F).float32(1, 1.0F).float32(2, 1.0F).float32(3, 1.0F);
        VK12.vkCmdClearColorImage(commandBuffer, transmittanceFallback.image(), VK12.VK_IMAGE_LAYOUT_GENERAL,
                clear, clearRange);
        copy.imageExtent().set(WEATHER_SIZE, WEATHER_SIZE, 1);
        VK12.vkCmdCopyBufferToImage(commandBuffer, cellsUpload.handle(), cells.image(),
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        VK12.vkCmdCopyBufferToImage(commandBuffer, weatherUpload.handle(), weather.image(),
                VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        int readAccess = VK12.VK_ACCESS_SHADER_READ_BIT;
        transition(commandBuffer, stack, shape.image(), VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, readAccess);
        transition(commandBuffer, stack, detail.image(), VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, readAccess);
        transition(commandBuffer, stack, cells.image(), VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, readAccess);
        transition(commandBuffer, stack, weather.image(), VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, readAccess);
        uploaded = true;
    }

    private static void transition(VkCommandBuffer commandBuffer, MemoryStack stack, long image,
                                   int oldLayout, int newLayout, int srcAccess, int dstAccess) {
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack)
                .sType$Default()
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess)
                .srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                .image(image);
        barrier.subresourceRange(VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1)
                .baseArrayLayer(0).layerCount(1));
        VK12.vkCmdPipelineBarrier(commandBuffer,
                oldLayout == VK12.VK_IMAGE_LAYOUT_UNDEFINED
                        ? VK12.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK12.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK12.VK_PIPELINE_STAGE_TRANSFER_BIT | VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, null, barrier);
    }

    private static void computeBarrier(VkCommandBuffer commandBuffer, MemoryStack stack) {
        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack)
                .sType$Default()
                .srcAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
        VK12.vkCmdPipelineBarrier(commandBuffer, VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
    }

    @Override
    public void close() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        var vk = context.vkDevice();
        if (weatherMapPipeline != 0L) VK12.vkDestroyPipeline(vk, weatherMapPipeline, null);
        if (marchPipeline != 0L) VK12.vkDestroyPipeline(vk, marchPipeline, null);
        if (shadowPipeline != 0L) VK12.vkDestroyPipeline(vk, shadowPipeline, null);
        if (temporalPipeline != 0L) VK12.vkDestroyPipeline(vk, temporalPipeline, null);
        if (compositePipeline != 0L) VK12.vkDestroyPipeline(vk, compositePipeline, null);
        if (weatherMapLayout != 0L) VK12.vkDestroyPipelineLayout(vk, weatherMapLayout, null);
        if (marchLayout != 0L) VK12.vkDestroyPipelineLayout(vk, marchLayout, null);
        if (shadowLayout != 0L) VK12.vkDestroyPipelineLayout(vk, shadowLayout, null);
        if (temporalLayout != 0L) VK12.vkDestroyPipelineLayout(vk, temporalLayout, null);
        if (compositeLayout != 0L) VK12.vkDestroyPipelineLayout(vk, compositeLayout, null);
        if (weatherMapPool != 0L) VK12.vkDestroyDescriptorPool(vk, weatherMapPool, null);
        if (marchPool != 0L) VK12.vkDestroyDescriptorPool(vk, marchPool, null);
        if (shadowPool != 0L) VK12.vkDestroyDescriptorPool(vk, shadowPool, null);
        if (temporalPool != 0L) VK12.vkDestroyDescriptorPool(vk, temporalPool, null);
        if (compositePool != 0L) VK12.vkDestroyDescriptorPool(vk, compositePool, null);
        if (weatherMapSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, weatherMapSetLayout, null);
        if (marchSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, marchSetLayout, null);
        if (shadowSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, shadowSetLayout, null);
        if (temporalSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, temporalSetLayout, null);
        if (compositeSetLayout != 0L) VK12.vkDestroyDescriptorSetLayout(vk, compositeSetLayout, null);
        if (sampler3D != 0L) VK12.vkDestroySampler(vk, sampler3D, null);
        if (sampler2D != 0L) VK12.vkDestroySampler(vk, sampler2D, null);
        frameUbo.close();
        shapeUpload.close();
        detailUpload.close();
        weatherUpload.close();
        cellsUpload.close();
        weather.close();
        cells.close();
        transmittanceFallback.close();
        skyFallback.close();
        detail.close();
        shape.close();
        dynamicWeather.close();
        resolvedAov[1].close();
        resolvedAov[0].close();
        cloudDepth.close();
        aov.close();
    }
}
