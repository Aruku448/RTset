package com.rtest.client;

import static com.rtest.client.RayTracingMaterialBuffer.canUseIncrementalMaterialWrite;
import static com.rtest.client.RayTracingMaterialBuffer.clearDynamicMaterialSlots;
import static com.rtest.client.RayTracingMaterialBuffer.dynamicMaterialBase;
import static com.rtest.client.RayTracingMaterialBuffer.hasChangedMaterialSections;
import static com.rtest.client.RayTracingMaterialBuffer.materialFloatCount;
import static com.rtest.client.RayTracingMaterialBuffer.restoreStaticMaterialData;
import static com.rtest.client.RayTracingMaterialBuffer.sameDynamicMaterialBase;
import static com.rtest.client.RayTracingMaterialBuffer.writeChangedSectionMaterials;
import static com.rtest.client.RayTracingMaterialBuffer.writeMaterialBuffer;

import com.rtest.client.RayTracingDynamicInstances.DynamicCachedBlas;
import static com.rtest.client.RayTracingDynamicInstances.DYNAMIC_SLOT_MATERIAL_TRIANGLES;


import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuSampler;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector3f;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanUtils;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.KHRRayTracingPipeline;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceLayers;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR;
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import com.rtest.client.RayTracingScene.SceneGeometry;
import com.rtest.client.fsr.RtestFsr3;
import com.rtest.client.fsr.RtestFsr3Upscaler;
import com.rtest.client.fsr.RtestFsrCamera;
import com.rtest.client.fsr.RtestFsrSettings;

    final class RayTracingVulkanPass implements AutoCloseable {
        private static final Logger LOGGER = LogUtils.getLogger();
        private enum TemporalResetReason {
            FULL_SCENE_REVISION,
            PRESERVE_INCREMENTAL_HISTORY
        }

        /**
         * Block-entity identities whose captured geometry reached the TLAS in the last dispatched
         * frame. Everything else has no RT pixels and is replayed as vanilla raster after the copy.
         */
        private static volatile Set<Long> representedBlockEntities = Set.of();
        private final VulkanDevice device;
        // Physical-device AS limits are immutable for this pass/device lifetime.
        private final RayTracingSupport.Limits accelerationLimits;
        private final VkDevice vkDevice;
        // One pass-owned encoder is reused for incremental AS builds and RT/FSR submissions.
        // Keeping its command pools alive across frames lets a fence retire work without racing
        // per-frame encoder destruction on drivers with strict command-pool lifetime rules.
        private final VulkanCommandEncoder encoder;
        private final List<CachedBlas> sectionBlas;
        private final BlasCache blasCache;
        private final RayTracingDynamicInstances dynamicInstances;
        private final int dynamicSlotCapacity;
        private NativeBuffer instanceBuffer;
        private NativeBuffer dynamicMotionMetadataBuffer;
        private NativeBuffer scratchBuffer;
        private final NativeBuffer outputBuffer;
        private final NativeBuffer primaryCacheBuffer;
        private final boolean splitPrimaryPass;
        private final NativeBuffer cameraBuffer;
        private NativeBuffer restirPreviousBuffer;
        private NativeBuffer restirCurrentBuffer;
        private NativeBuffer restirParamsBuffer;
        private final long restirStorageLimit;
        private final int restirPipelineMode;
        private final RayTracingCostAudit.Profile auditProfile;
        private int restirMode;
        private int restirSettingsToken = -1;
        private int restirFrame;
        private long restirRevision = Long.MIN_VALUE;
        private int restirHistoryReadyMask;
        private NativeBuffer materialBuffer;
        private NativeBuffer materialPaletteBuffer;
        private final List<NativeBuffer> retiredPaletteBuffers = new ArrayList<>();
        private NativeBuffer sectionMaterialAddressesBuffer;
        private final SectionMaterialCache sectionMaterialCache;
        private final SectionLightCache sectionLightCache;
        private int uploadedPaletteEntries;
        private NativeBuffer lightDataBuffer;
        private boolean pendingGpuLightTreeBuild;
        private NativeBuffer pbrBuffer;
        // Optional compute-side terrain traversal resources. They are separate from the RT
        // descriptor set so the fixed ray shader ABI remains unchanged.
        private NativeBuffer terrainNodeMetadataBuffer;
        private NativeBuffer terrainBlasAddressBuffer;
        private NativeBuffer terrainTraversalParamsBuffer;
        private final long terrainTraversalDescriptorSetLayout;
        private final long terrainTraversalDescriptorPool;
        private final long terrainTraversalDescriptorSet;
        private final long[] terrainHiZDescriptorSets;
        private final long terrainTraversalPipelineLayout;
        private final long terrainTraversalPipeline;
        private final long terrainTraversalShaderModule;
        private final long terrainHiZPipeline;
        private final long terrainHiZShaderModule;
        private int terrainTraversalNodeCount;
        private int terrainTraversalNodeCapacity;
        private final boolean terrainTraversalEnabled;
        private final RayTracingPbrMaterials pbrMaterials;
        private int pbrMapCount;
        private SceneGeometry geometry;
        private final long atlasImageView;
        private final long atlasSampler;
        private final long itemAtlasImageView;
        private final long itemAtlasSampler;
        private final long targetImage;
        private final long targetImageView;
        private final GpuFormat outputFormat;
        private final int displayWidth;
        private final int displayHeight;
        private final int outputWidth;
        private final int outputHeight;
        private final RtestFsr3 fsr;
        private final NativeBuffer shaderBindingTable;
        private RayTracingAtmosphere atmosphere;
        private final NativeBuffer atmosphereCameraBuffer;
        private final com.rtest.client.atmosphere.WeatherSolver weatherSolver =
            com.rtest.client.atmosphere.WeatherSolver.create();
        private com.rtest.client.atmosphere.WeatherState currentWeatherState =
            com.rtest.client.atmosphere.WeatherState.clearDefaults();
        private long lastWeatherStepNanos;
        private final boolean atmosphereRequested;
        private int atmosphereDensitySteps;
        private int requestedAtmosphereDensitySteps;
        private long atmosphereDensityChangedAt;
        private int lastAtmosphereAltitudeOffsetMeters = Integer.MIN_VALUE;
        private final boolean skyboxTextureEnabled;
        private float atmosphereEyeRadiusKm;
        private long pendingAtmosphereToken;
        private long pendingMoonAtmosphereToken;
        private float currentMoonDirectionY = 1.0F;
        private boolean currentMoonSkyActive;
        // Handheld Eye-of-Ender flashlight state (smooth fade + handheld aim inertia).
        private float flashlightIntensity;
        private float flashlightDirX;
        private float flashlightDirY;
        private float flashlightDirZ = 1.0F;
        private boolean flashlightDirInitialized;
        private long flashlightLastNanos;
        private float flashlightWorldX;
        private float flashlightWorldY;
        private float flashlightWorldZ;
        private float flashlightPackedCones;
        private float flashlightRange = 64.0F;
        private float flashlightColorR = 1.00F;
        private float flashlightColorG = 0.955F;
        private float flashlightColorB = 0.885F;
        private float flashlightVolumetricIntensity;
        // Set per frame from the same gate the raygen uses (physical LUT + volume enabled), so the
        // post-NRD aerial composite never reads an L image the raygen left unwritten.
        private boolean aerialPerspectiveEnabled;
        // One TLAS is shared by all rays. VkAccelerationStructureInstanceKHR.mask plus the
        // ray cull mask in RayTracingShaders provide the primary/secondary visibility split:
        // the first-person body is available to continuation/reflection rays without occluding
        // the camera ray. This avoids a second TLAS, duplicate BLAS memory, and a second build.
        private AccelerationStructure topLevel;
        private final long descriptorSetLayout;
        private final long descriptorPool;
        private final long descriptorSet;
        private final long pipelineLayout;
        private final long pipeline;
        private final long[] shaderModules;
        private final int sbtStride;
        private static final int BLAS_BUILDS_PER_FRAME = 64;
        static boolean needsTopLevelRefresh(boolean topLevelBuilt, boolean blasRebuilt,
                                            boolean instancesChanged, boolean terrainChanged) {
            return topLevelBuilt && (blasRebuilt || instancesChanged || terrainChanged);
        }

        static boolean needsIncrementalDynamicBuild(
            boolean topLevelBuilt,
            boolean blasBuilt,
            boolean pendingUpdate
        ) {
            // Before the first TLAS exists, every dynamic BLAS only needs one valid build.
            // Continuously animated block entities can mark already-built BLASes dirty every
            // frame; rebuilding those first would consume the whole batch forever and starve
            // the still-unbuilt static scene. Normal animation updates resume after the first
            // TLAS has been published.
            return !blasBuilt || (topLevelBuilt && pendingUpdate);
        }

        static boolean shouldAdoptDynamicFrame(
            boolean offlineActive,
            boolean topLevelBuilt,
            boolean missingFrame
        ) {
            // Freeze one complete dynamic snapshot while the first/replacement TLAS is being
            // assembled. Otherwise a crowded animated scene can replace unbuilt BLAS entries
            // faster than the bounded build batch can consume them.
            return missingFrame || (!offlineActive && topLevelBuilt);
        }
        static final int PLAYER_SKIN_DESCRIPTOR_COUNT = 64;
        private final long[] livingEntityTextureViews = new long[PLAYER_SKIN_DESCRIPTOR_COUNT];
        private final long[] livingEntityTextureSamplers = new long[PLAYER_SKIN_DESCRIPTOR_COUNT];
        private final long[] livingEntityTextureViewsScratch = new long[PLAYER_SKIN_DESCRIPTOR_COUNT];
        private final long[] livingEntityTextureSamplersScratch = new long[PLAYER_SKIN_DESCRIPTOR_COUNT];
        private boolean topLevelBuilt;
        private boolean topLevelUpdatePending;
        private int frameIndex;
        private int lastPbrPackedMode = Integer.MIN_VALUE;
        private float lastPbrNormalStrength = Float.NaN;
        private float lastPbrEmissionStrength = Float.NaN;
        private float lastEmissionScale = Float.NaN;
        private float lastPbrWetnessStrength = Float.NaN;
        private float lastPbrParallaxDepth = Float.NaN;
        private int lastPbrParallaxFlags = Integer.MIN_VALUE;
        private float lastSkyboxTextureOpacity = Float.NaN;
        private boolean lastSkyboxDaylightOpacityEnabled;
        private boolean lastMoonEnabled;
        private float lastSunAngularRadiusDegrees = Float.NaN;
        private float lastSunIntensity = Float.NaN;
        private boolean lastSunDaylightIntensityEnabled;
        private float lastSunDaylightPeakIntensity = Float.NaN;
        private int lastSunShadowSamples = -1;
        private int lastMoonPhaseToken = -1;
        private float lastMoonIntensity = Float.NaN;
        private boolean lastVolumetricLightingEnabled;
        private float lastVolumetricLightingStrength = Float.NaN;
        private float lastVolumetricFogDensity = Float.NaN;
        private int lastVolumetricLightingQuality = Integer.MIN_VALUE;
        private long dispatchTimingFrame;
        private final RayTracingFrameTiming dispatchTiming = new RayTracingFrameTiming();
        private RtestFsrCamera previousFsrCamera;
        private DynamicEntityGeometry.Frame dynamicFrame;
        private boolean reportedPlayerAnimationUpdate;
        // Minecraft advances its world clock at 20 TPS. Keep the RT sun phase
        // pinned to that clock instead of allowing render FPS to create a second
        // time source between ClientLevel ticks.
        private ClientLevel sunClockLevel;
        private long sunClockTicks = Long.MIN_VALUE;
        private float sunClockOffset = Float.NaN;
        private float synchronizedSunAngle;
        private float currentSunDirectionX;
        private float currentSunDirectionY = 1.0F;
        private float currentSunDirectionZ;
        private float currentSunIntensity = 1.0F;
        private boolean presentedFrame;
        private boolean terrainTraversalPrimed;
        private boolean terrainHiZInitialized;
        private int lastCenterPixel;
        // Keep one RT submission in flight. The encoder and all mapped scene buffers are
        // persistent resources, so the next frame must retire this submission before reusing
        // them. Geometry/resource publication can also use this retirement point if a submission
        // is still pending after an early-return path.
        private GpuFence pendingFrameFence;
        private final RtBlasRetirement dynamicBlasRetirement = new RtBlasRetirement();
        private int pendingFrameTimingFrame;
        private int pendingFrameGpuIndex;
        private boolean closed;
        // 0..3 retain RT/post/total; 4..5 bracket traversal/AS; 6..7 isolate dynamic sky LUT work.
        private static final int GPU_TIMESTAMP_COUNT = 39;
        private final long gpuTimestampQueryPool;
        private final double gpuTimestampPeriodNs;
        private final boolean gpuTimestampsAvailable;

        private RayTracingVulkanPass(
            VulkanDevice device,
            RayTracingSupport.Limits accelerationLimits,
            VulkanCommandEncoder encoder,
            List<CachedBlas> sectionBlas,
            BlasCache blasCache,
            RayTracingDynamicInstances dynamicInstances,
            int dynamicSlotCapacity,
            NativeBuffer instanceBuffer,
            NativeBuffer dynamicMotionMetadataBuffer,
            NativeBuffer scratchBuffer,
            NativeBuffer outputBuffer,
            NativeBuffer cameraBuffer,
            NativeBuffer materialBuffer,
            NativeBuffer materialPaletteBuffer,
            NativeBuffer sectionMaterialAddressesBuffer,
            SectionMaterialCache sectionMaterialCache,
            SectionLightCache sectionLightCache,
            int uploadedPaletteEntries,
            NativeBuffer lightDataBuffer,
            NativeBuffer pbrBuffer,
            int initialPbrMapCount,
            NativeBuffer terrainNodeMetadataBuffer,
            NativeBuffer terrainBlasAddressBuffer,
            NativeBuffer terrainTraversalParamsBuffer,
            long terrainTraversalDescriptorSetLayout,
            long terrainTraversalDescriptorPool,
            long terrainTraversalDescriptorSet,
            long[] terrainHiZDescriptorSets,
            long terrainTraversalPipelineLayout,
            long terrainTraversalPipeline,
            long terrainTraversalShaderModule,
            long terrainHiZPipeline,
            long terrainHiZShaderModule,
            int terrainTraversalNodeCount,
            boolean terrainTraversalEnabled,
            RayTracingPbrMaterials pbrMaterials,
            SceneGeometry geometry,
            long atlasImageView,
            long atlasSampler,
            long itemAtlasImageView,
            long itemAtlasSampler,
            long targetImage,
            long targetImageView,
            GpuFormat outputFormat,
            int displayWidth,
            int displayHeight,
            int outputWidth,
            int outputHeight,
            RtestFsr3 fsr,
            NativeBuffer shaderBindingTable,
            AccelerationStructure topLevel,
            long descriptorSetLayout,
            long descriptorPool,
            long descriptorSet,
            long pipelineLayout,
            long pipeline,
            long[] shaderModules,
            int sbtStride,
            DynamicEntityGeometry.Frame dynamicFrame,
            RayTracingAtmosphere atmosphere,
            NativeBuffer atmosphereCameraBuffer,
            boolean atmosphereRequested,
            NativeBuffer primaryCacheBuffer
        ) {
            this.restirPipelineMode = RayTracingRestirShader.requestedMode();
            this.auditProfile = RayTracingCostAudit.requested();
            this.splitPrimaryPass = this.auditProfile == RayTracingCostAudit.Profile.BASELINE
                && Boolean.getBoolean("rtest.splitPrimaryPass");
            this.atmosphere = atmosphere;
            this.atmosphereDensitySteps = atmosphereDensitySteps();
            this.requestedAtmosphereDensitySteps = this.atmosphereDensitySteps;
            this.atmosphereCameraBuffer = atmosphereCameraBuffer;
            this.atmosphereRequested = atmosphereRequested;
            this.primaryCacheBuffer = primaryCacheBuffer;
            this.skyboxTextureEnabled = RayTracingClientConfig.INSTANCE.skyboxTextureEnabled.get();
            this.device = device;
            this.accelerationLimits = accelerationLimits;
            this.vkDevice = device.vkDevice();
            long queryPool = 0L;
            double timestampPeriod = 0.0;
            boolean timestampAvailable = false;
            try (MemoryStack timestampStack = MemoryStack.stackPush()) {
                VkPhysicalDeviceProperties timestampProperties = VkPhysicalDeviceProperties.calloc(timestampStack);
                VK12.vkGetPhysicalDeviceProperties(this.vkDevice.getPhysicalDevice(), timestampProperties);
                this.restirStorageLimit = Integer.toUnsignedLong(timestampProperties.limits().maxStorageBufferRange());
                timestampPeriod = timestampProperties.limits().timestampPeriod();
                boolean timestampSupported = timestampProperties.limits().timestampComputeAndGraphics();
                if (timestampPeriod > 0.0 && timestampSupported) {
                    VkQueryPoolCreateInfo queryInfo = VkQueryPoolCreateInfo.calloc(timestampStack)
                        .sType$Default()
                        .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                        .queryCount(GPU_TIMESTAMP_COUNT);
                    LongBuffer queryHandle = timestampStack.mallocLong(1);
                    timestampAvailable = VK10.vkCreateQueryPool(
                        this.vkDevice, queryInfo, null, queryHandle) == VK10.VK_SUCCESS;
                    if (timestampAvailable) {
                        queryPool = queryHandle.get(0);
                    }
                }
            }
            this.gpuTimestampQueryPool = queryPool;
            this.gpuTimestampPeriodNs = timestampPeriod;
            this.gpuTimestampsAvailable = timestampAvailable;
            if (!timestampAvailable) {
                LOGGER.info("RTest GPU timestamps unavailable; using CPU timing only");
            }
            this.encoder = encoder;
            this.sectionBlas = sectionBlas;
            this.blasCache = blasCache;
            this.dynamicInstances = dynamicInstances;
            this.dynamicSlotCapacity = dynamicSlotCapacity;
            this.instanceBuffer = instanceBuffer;
            this.dynamicMotionMetadataBuffer = dynamicMotionMetadataBuffer;
            this.scratchBuffer = scratchBuffer;
            this.outputBuffer = outputBuffer;
            this.cameraBuffer = cameraBuffer;
            this.materialBuffer = materialBuffer;
            this.materialPaletteBuffer = materialPaletteBuffer;
            this.sectionMaterialAddressesBuffer = sectionMaterialAddressesBuffer;
            this.sectionMaterialCache = sectionMaterialCache;
            this.sectionLightCache = sectionLightCache;
            this.uploadedPaletteEntries = uploadedPaletteEntries;
            this.lightDataBuffer = lightDataBuffer;
            this.pbrBuffer = pbrBuffer;
            this.terrainNodeMetadataBuffer = terrainNodeMetadataBuffer;
            this.terrainBlasAddressBuffer = terrainBlasAddressBuffer;
            this.terrainTraversalParamsBuffer = terrainTraversalParamsBuffer;
            this.terrainTraversalDescriptorSetLayout = terrainTraversalDescriptorSetLayout;
            this.terrainTraversalDescriptorPool = terrainTraversalDescriptorPool;
            this.terrainTraversalDescriptorSet = terrainTraversalDescriptorSet;
            this.terrainHiZDescriptorSets = terrainHiZDescriptorSets.clone();
            this.terrainTraversalPipelineLayout = terrainTraversalPipelineLayout;
            this.terrainTraversalPipeline = terrainTraversalPipeline;
            this.terrainTraversalShaderModule = terrainTraversalShaderModule;
            this.terrainHiZPipeline = terrainHiZPipeline;
            this.terrainHiZShaderModule = terrainHiZShaderModule;
            this.terrainTraversalNodeCount = terrainTraversalNodeCount;
            this.terrainTraversalNodeCapacity = terrainNodeMetadataBuffer == null ? 0
                : (int)(terrainNodeMetadataBuffer.size / RayTracingTerrainTraversalAbi.NODE_METADATA_BYTES);
            this.terrainTraversalEnabled = terrainTraversalEnabled;
            this.pbrMaterials = pbrMaterials;
            this.pbrMapCount = initialPbrMapCount;
            this.geometry = geometry;
            this.atlasImageView = atlasImageView;
            this.atlasSampler = atlasSampler;
            this.itemAtlasImageView = itemAtlasImageView;
            this.itemAtlasSampler = itemAtlasSampler;
            this.targetImage = targetImage;
            this.targetImageView = targetImageView;
            this.outputFormat = outputFormat;
            this.displayWidth = displayWidth;
            this.displayHeight = displayHeight;
            this.outputWidth = outputWidth;
            this.outputHeight = outputHeight;
            this.fsr = fsr;
            this.shaderBindingTable = shaderBindingTable;
            this.topLevel = topLevel;
            this.descriptorSetLayout = descriptorSetLayout;
            this.descriptorPool = descriptorPool;
            this.descriptorSet = descriptorSet;
            this.pipelineLayout = pipelineLayout;
            this.pipeline = pipeline;
            this.shaderModules = shaderModules;
            this.sbtStride = sbtStride;
            this.dynamicFrame = dynamicFrame;
        }

        private GpuLightTreeBuilder gpuLightTreeBuilder;

        static final class BlasCache implements AutoCloseable {
            private final Map<SectionKey, CachedBlas> entries = new HashMap<>();
            private final List<CachedBlas> retired = new ArrayList<>();

            CachedBlas acquire(VulkanDevice device, SceneGeometry.SectionGeometry section) {
                SectionKey key = new SectionKey(section.originX, section.originY, section.originZ,
                    section.terrainNodeKey().level());
                CachedBlas current = entries.get(key);
                if (current != null && current.vertexFingerprint == section.vertexFingerprint()
                    && current.triangleCount == section.triangleCount()
                    && current.opaqueTriangleCount == section.opaqueTriangleCount()) {
                    return current;
                }
                // Keep the old value alive until the caller commits the complete geometry
                // transaction. The currently bound TLAS may still reference it if a later
                // allocation or descriptor update fails.
                int usage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
                    | KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
                NativeBuffer vertexBuffer = NativeBuffer.create(device, (long)section.vertices.length * Float.BYTES, usage, true);
                AccelerationStructure bottomLevel = null;
                try {
                    try (NativeBuffer.Mapped mapped = vertexBuffer.map()) {
                        mapped.buffer().asFloatBuffer().put(section.vertices);
                    }
                    bottomLevel = Boolean.getBoolean("rtest.opaqueBlasSplit")
                        ? AccelerationStructure.createStaticBottomLevel(
                            device, vertexBuffer, section.triangleCount, section.opaqueTriangleCount)
                        : AccelerationStructure.createStaticSingleGeometryBottomLevel(
                            device, vertexBuffer, section.triangleCount);
                    current = new CachedBlas(key, section.vertexFingerprint(), section.triangleCount,
                        section.opaqueTriangleCount, vertexBuffer, bottomLevel);
                    return current;
                } catch (Throwable throwable) {
                    if (bottomLevel != null) {
                        bottomLevel.close();
                    }
                    vertexBuffer.close();
                    throw throwable;
                }
            }

            /** Publishes candidates only after the surrounding pass transaction succeeded. */
            void commit(List<CachedBlas> candidates) {
                validateUniqueBlasKeys(candidates);
                for (CachedBlas candidate : candidates) {
                    CachedBlas previous = entries.put(candidate.key, candidate);
                    if (previous != null && previous != candidate) {
                        retired.add(previous);
                    }
                }
            }

            /** Closes only candidates that were not already owned by the shared cache. */
            void abort(List<CachedBlas> candidates) {
                for (CachedBlas candidate : candidates) {
                    if (entries.get(candidate.key) != candidate) {
                        candidate.close();
                    }
                }
            }

            void trim(Set<SectionKey> active) {
                if (entries.size() <= 4096) {
                    return;
                }
                var iterator = entries.entrySet().iterator();
                while (iterator.hasNext()) {
                    Map.Entry<SectionKey, CachedBlas> entry = iterator.next();
                    if (!active.contains(entry.getKey())) {
                        retired.add(entry.getValue());
                        iterator.remove();
                    }
                }
            }

            /** Call only after the TLAS build/update using its source instance set has fenced. */
            void retireCompleted() {
                for (CachedBlas entry : retired) entry.close();
                retired.clear();
            }

            @Override
            public void close() {
                Throwable failure = null;
                for (CachedBlas entry : entries.values()) {
                    try {
                        entry.close();
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) {
                            failure = cleanupFailure;
                        } else {
                            failure.addSuppressed(cleanupFailure);
                        }
                    }
                }
                entries.clear();
                for (CachedBlas entry : retired) {
                    try {
                        entry.close();
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) {
                            failure = cleanupFailure;
                        } else {
                            failure.addSuppressed(cleanupFailure);
                        }
                    }
                }
                retired.clear();
                rethrow(failure);
            }
        }

        private static final class SlabPage implements AutoCloseable {
            static final long DEFAULT_PAGE_BYTES = 4L * 1024L * 1024L;
            final NativeBuffer buffer;
            final long baseAddress;
            private final List<long[]> freeSpans = new ArrayList<>();

            SlabPage(VulkanDevice device, long sizeBytes) {
                int usage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
                    | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
                this.buffer = NativeBuffer.create(device, sizeBytes, usage, false);
                this.baseAddress = this.buffer.deviceAddress();
                this.freeSpans.add(new long[]{0L, this.buffer.size});
            }

            long allocate(long alignedSize) {
                for (int i = 0; i < this.freeSpans.size(); i++) {
                    long[] span = this.freeSpans.get(i);
                    if (span[1] >= alignedSize) {
                        long offset = span[0];
                        if (span[1] == alignedSize) {
                            this.freeSpans.remove(i);
                        } else {
                            span[0] += alignedSize;
                            span[1] -= alignedSize;
                        }
                        return offset;
                    }
                }
                return -1L;
            }

            void free(long offset, long alignedSize) {
                int idx = 0;
                while (idx < this.freeSpans.size() && this.freeSpans.get(idx)[0] < offset) {
                    idx++;
                }
                this.freeSpans.add(idx, new long[]{offset, alignedSize});
                if (idx > 0) {
                    long[] prev = this.freeSpans.get(idx - 1);
                    if (prev[0] + prev[1] == offset) {
                        prev[1] += alignedSize;
                        this.freeSpans.remove(idx);
                        idx--;
                    }
                }
                if (idx + 1 < this.freeSpans.size()) {
                    long[] curr = this.freeSpans.get(idx);
                    long[] next = this.freeSpans.get(idx + 1);
                    if (curr[0] + curr[1] == next[0]) {
                        curr[1] += next[1];
                        this.freeSpans.remove(idx + 1);
                    }
                }
            }

            boolean isEmpty() {
                return this.freeSpans.size() == 1
                    && this.freeSpans.get(0)[0] == 0L
                    && this.freeSpans.get(0)[1] == this.buffer.size;
            }

            @Override
            public void close() {
                this.buffer.close();
            }
        }

        private static final class CachedSectionMaterial {
            final SectionKey key;
            final int materialFingerprint;
            final int triangleCount;
            final int opaqueTriangleCount;
            final SlabPage page;
            final long offset;
            final long allocatedBytes;
            final long deviceAddress;
            final boolean coarseCompact;
            int[] pendingData;
            boolean uploadQueued;
            boolean freed;

            CachedSectionMaterial(
                SectionKey key,
                int materialFingerprint,
                int triangleCount,
                int opaqueTriangleCount,
                boolean coarseCompact,
                SlabPage page,
                long offset,
                long allocatedBytes,
                long deviceAddress,
                int[] pendingData
            ) {
                this.key = key;
                this.materialFingerprint = materialFingerprint;
                this.triangleCount = triangleCount;
                this.opaqueTriangleCount = opaqueTriangleCount;
                this.coarseCompact = coarseCompact;
                this.page = page;
                this.offset = offset;
                this.allocatedBytes = allocatedBytes;
                this.deviceAddress = deviceAddress;
                this.pendingData = pendingData;
            }

            void releaseSpan() {
                if (!this.freed) {
                    this.freed = true;
                    this.pendingData = null;
                    this.page.free(this.offset, this.allocatedBytes);
                }
            }
        }

        static final class SectionMaterialCache implements AutoCloseable {
            static final int SLAB_HEADER_INTS = 4; // 16-byte header: [opaqueTriangleCount, 0, 0, 0]
            static final long SLAB_HEADER_BYTES = SLAB_HEADER_INTS * (long)Integer.BYTES;
            static final int MAX_BUFFER_COPIES_PER_BATCH = 256;

            private final List<SlabPage> pages = new ArrayList<>();
            private final Map<SectionKey, CachedSectionMaterial> entries = new HashMap<>();
            private final List<CachedSectionMaterial> retired = new ArrayList<>();
            private final List<CachedSectionMaterial> pendingUploads = new ArrayList<>();
            private NativeBuffer stagingBuffer;
            private final List<NativeBuffer> retiredStaging = new ArrayList<>();

            private static long align16(long size) {
                return (Math.max(16L, size) + 15L) & ~15L;
            }

            static int forEachBufferCopyBatch(
                List<long[]> regions,
                int maxPerBatch,
                java.util.function.Consumer<VkBufferCopy.Buffer> consumer
            ) {
                if (maxPerBatch <= 0) {
                    throw new IllegalArgumentException("maxPerBatch must be positive");
                }
                int batches = 0;
                for (int start = 0; start < regions.size(); start += maxPerBatch) {
                    int count = Math.min(maxPerBatch, regions.size() - start);
                    try (MemoryStack copyStack = MemoryStack.stackPush()) {
                        VkBufferCopy.Buffer vkRegions = VkBufferCopy.calloc(count, copyStack);
                        for (int i = 0; i < count; i++) {
                            long[] r = regions.get(start + i);
                            vkRegions.get(i).srcOffset(r[0]).dstOffset(r[1]).size(r[2]);
                        }
                        consumer.accept(vkRegions);
                    }
                    batches++;
                }
                return batches;
            }

            CachedSectionMaterial acquire(VulkanDevice device, SceneGeometry.SectionGeometry section) {
                SectionKey key = new SectionKey(section.originX, section.originY, section.originZ,
                    section.terrainNodeKey().level());
                CachedSectionMaterial current = entries.get(key);
                if (current != null && current.materialFingerprint == section.materialFingerprint
                    && current.triangleCount == section.triangleCount()
                    && current.opaqueTriangleCount == section.opaqueTriangleCount()
                    && current.coarseCompact == section.coarseCompact) {
                    return current;
                }
                int[] compact = section.compactMaterialData();
                int[] uploadData = new int[SLAB_HEADER_INTS + compact.length];
                uploadData[0] = section.opaqueTriangleCount();
                System.arraycopy(compact, 0, uploadData, SLAB_HEADER_INTS, compact.length);
                long byteLength = Math.max(SLAB_HEADER_BYTES + 16L, (long)uploadData.length * Integer.BYTES);
                long alignedBytes = align16(byteLength);
                SlabPage targetPage = null;
                long offset = -1L;
                for (SlabPage page : this.pages) {
                    offset = page.allocate(alignedBytes);
                    if (offset >= 0L) {
                        targetPage = page;
                        break;
                    }
                }
                if (targetPage == null) {
                    long pageSize = Math.max(SlabPage.DEFAULT_PAGE_BYTES, alignedBytes);
                    SlabPage created = new SlabPage(device, pageSize);
                    this.pages.add(created);
                    offset = created.allocate(alignedBytes);
                    if (offset < 0L) {
                        throw new IllegalStateException("Failed to suballocate section material slab span");
                    }
                    targetPage = created;
                }
                long baseAddr = Math.addExact(targetPage.baseAddress, offset + SLAB_HEADER_BYTES);
                long taggedAddr = section.coarseCompact ? (baseAddr | 1L) : baseAddr;
                return new CachedSectionMaterial(key, section.materialFingerprint,
                    section.triangleCount(), section.opaqueTriangleCount(), section.coarseCompact,
                    targetPage, offset, alignedBytes, taggedAddr, uploadData);
            }

            void commit(List<CachedSectionMaterial> candidates) {
                for (CachedSectionMaterial candidate : candidates) {
                    CachedSectionMaterial previous = entries.put(candidate.key, candidate);
                    if (previous != null && previous != candidate) {
                        previous.pendingData = null;
                        retired.add(previous);
                    }
                    if (candidate.pendingData != null && candidate.pendingData.length > 0 && !candidate.uploadQueued) {
                        candidate.uploadQueued = true;
                        this.pendingUploads.add(candidate);
                    } else if (candidate.pendingData == null || candidate.pendingData.length == 0) {
                        candidate.pendingData = null;
                        candidate.uploadQueued = false;
                    }
                }
            }

            void abort(List<CachedSectionMaterial> candidates) {
                for (CachedSectionMaterial candidate : candidates) {
                    if (entries.get(candidate.key) != candidate) {
                        candidate.releaseSpan();
                    }
                }
                pruneEmptyPages();
            }

            void trim(Set<SectionKey> active) {
                if (entries.size() <= 4096) {
                    return;
                }
                var iterator = entries.entrySet().iterator();
                while (iterator.hasNext()) {
                    var entry = iterator.next();
                    if (!active.contains(entry.getKey())) {
                        entry.getValue().pendingData = null;
                        retired.add(entry.getValue());
                        iterator.remove();
                    }
                }
            }

            boolean flushUploads(VulkanDevice device, VkCommandBuffer commandBuffer, MemoryStack stack) {
                if (this.pendingUploads.isEmpty()) {
                    return false;
                }
                long totalBytes = 0L;
                List<CachedSectionMaterial> activeUploads = new ArrayList<>(this.pendingUploads.size());
                for (CachedSectionMaterial entry : this.pendingUploads) {
                    if (!entry.freed && entry.pendingData != null && entry.pendingData.length > 0) {
                        totalBytes += (long)entry.pendingData.length * Integer.BYTES;
                        activeUploads.add(entry);
                    }
                }
                if (activeUploads.isEmpty() || totalBytes <= 0L) {
                    this.pendingUploads.clear();
                    return false;
                }
                if (this.stagingBuffer == null || this.stagingBuffer.size < totalBytes) {
                    long allocBytes = MaterialPalette.allocationBytes(
                        Math.max(256L * 1024L, totalBytes),
                        this.stagingBuffer != null ? this.stagingBuffer.size : 0L);
                    NativeBuffer nextStaging = NativeBuffer.create(
                        device, allocBytes, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
                    if (this.stagingBuffer != null) {
                        this.retiredStaging.add(this.stagingBuffer);
                    }
                    this.stagingBuffer = nextStaging;
                }
                Map<SlabPage, List<long[]>> copiesByPage = new java.util.IdentityHashMap<>();
                try (NativeBuffer.Mapped mapped = this.stagingBuffer.map()) {
                    mapped.flushOnlyWrittenRanges();
                    var dstInts = mapped.buffer().duplicate().order(ByteOrder.nativeOrder()).asIntBuffer();
                    long srcByteOffset = 0L;
                    for (CachedSectionMaterial entry : activeUploads) {
                        int[] data = entry.pendingData;
                        dstInts.put(data);
                        long byteLen = (long)data.length * Integer.BYTES;
                        copiesByPage.computeIfAbsent(entry.page, ignored -> new ArrayList<>())
                            .add(new long[]{srcByteOffset, entry.offset, byteLen});
                        srcByteOffset += byteLen;
                    }
                    mapped.flushOnlyRange(0L, totalBytes);
                }
                for (Map.Entry<SlabPage, List<long[]>> pageCopies : copiesByPage.entrySet()) {
                    long dstBuffer = pageCopies.getKey().buffer.buffer;
                    forEachBufferCopyBatch(pageCopies.getValue(), MAX_BUFFER_COPIES_PER_BATCH,
                        vkRegions -> VK10.vkCmdCopyBuffer(commandBuffer, this.stagingBuffer.buffer, dstBuffer, vkRegions));
                }
                // Preserve failure atomicity: clear pending state only after all staging writes
                // and vkCmdCopyBuffer recordings have succeeded.
                for (CachedSectionMaterial entry : activeUploads) {
                    entry.pendingData = null;
                    entry.uploadQueued = false;
                }
                this.pendingUploads.clear();
                return true;
            }

            void retireCompleted() {
                for (CachedSectionMaterial entry : retired) {
                    entry.releaseSpan();
                }
                retired.clear();
                for (NativeBuffer staleStaging : retiredStaging) {
                    staleStaging.close();
                }
                retiredStaging.clear();
                pruneEmptyPages();
            }

            private void pruneEmptyPages() {
                if (this.pages.size() <= 1) return;
                for (int i = this.pages.size() - 1; i >= 0 && this.pages.size() > 1; i--) {
                    SlabPage page = this.pages.get(i);
                    if (page.isEmpty()) {
                        this.pages.remove(i);
                        page.close();
                    }
                }
            }

            long totalAllocatedBytes() {
                long total = 0L;
                for (SlabPage page : this.pages) {
                    total += page.buffer.size;
                }
                return total;
            }

            @Override
            public void close() {
                Throwable failure = null;
                this.entries.clear();
                this.retired.clear();
                this.pendingUploads.clear();
                if (this.stagingBuffer != null) {
                    try {
                        this.stagingBuffer.close();
                    } catch (Throwable cleanupFailure) {
                        failure = cleanupFailure;
                    }
                    this.stagingBuffer = null;
                }
                for (NativeBuffer stale : this.retiredStaging) {
                    try {
                        stale.close();
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
                this.retiredStaging.clear();
                for (SlabPage page : this.pages) {
                    try {
                        page.close();
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
                this.pages.clear();
                rethrow(failure);
            }
        }

        private static final class CachedSectionLight {
            final RayTracingLightTree.SectionEmitters key;
            final SlabPage page;
            final long offset;
            final long allocatedBytes;
            final long deviceAddress;
            int[] pendingData;
            boolean uploadQueued;
            boolean freed;

            CachedSectionLight(
                RayTracingLightTree.SectionEmitters key,
                SlabPage page,
                long offset,
                long allocatedBytes,
                long deviceAddress,
                int[] pendingData
            ) {
                this.key = key;
                this.page = page;
                this.offset = offset;
                this.allocatedBytes = allocatedBytes;
                this.deviceAddress = deviceAddress;
                this.pendingData = pendingData;
            }

            void releaseSpan() {
                if (!this.freed) {
                    this.freed = true;
                    this.pendingData = null;
                    this.page.free(this.offset, this.allocatedBytes);
                }
            }
        }

        /**
         * Stores per-section local light subtrees in {@code DEVICE_LOCAL} SlabPages addressed by BDA,
         * so incremental dirty-section updates only rebuild and upload the tiny top-level section tree.
         */
        private static final class SectionLightCache implements AutoCloseable {
            private final Map<RayTracingLightTree.SectionEmitters, CachedSectionLight> entries = new java.util.IdentityHashMap<>();
            private final List<SlabPage> pages = new ArrayList<>();
            private final List<CachedSectionLight> pendingUploads = new ArrayList<>();
            private final List<CachedSectionLight> retired = new ArrayList<>();
            private NativeBuffer stagingBuffer;
            private final List<NativeBuffer> retiredStaging = new ArrayList<>();

            List<CachedSectionLight> acquireForTree(VulkanDevice device, RayTracingLightTree.Data tree) {
                if (!tree.topLevelOnly()) {
                    return List.of();
                }
                RayTracingLightTree.SectionEmitters[] packed = tree.packedSections();
                if (packed.length == 0) {
                    return List.of();
                }
                List<CachedSectionLight> acquired = new ArrayList<>(packed.length);
                try {
                    for (int i = 0; i < packed.length; i++) {
                        CachedSectionLight entry = acquire(device, packed[i]);
                        acquired.add(entry);
                        tree.patchSectionBda(i, entry.deviceAddress);
                    }
                    return acquired;
                } catch (Throwable failure) {
                    abort(acquired);
                    throw failure;
                }
            }

            private CachedSectionLight acquire(VulkanDevice device, RayTracingLightTree.SectionEmitters ce) {
                CachedSectionLight current = this.entries.get(ce);
                if (current != null && !current.freed) {
                    return current;
                }
                int[] words = ce.localWords;
                long rawBytes = Math.max(16L, (long)words.length * Integer.BYTES);
                long alignedBytes = (rawBytes + 15L) & ~15L;
                SlabPage targetPage = null;
                long offset = -1L;
                for (SlabPage page : this.pages) {
                    offset = page.allocate(alignedBytes);
                    if (offset >= 0L) {
                        targetPage = page;
                        break;
                    }
                }
                if (targetPage == null) {
                    long pageSize = Math.max(SlabPage.DEFAULT_PAGE_BYTES, alignedBytes);
                    SlabPage created = new SlabPage(device, pageSize);
                    this.pages.add(created);
                    offset = created.allocate(alignedBytes);
                    if (offset < 0L) {
                        throw new IllegalStateException("Failed to suballocate section light slab span");
                    }
                    targetPage = created;
                }
                long baseAddr = Math.addExact(targetPage.baseAddress, offset);
                return new CachedSectionLight(ce, targetPage, offset, alignedBytes, baseAddr, words);
            }

            void commit(List<CachedSectionLight> candidates) {
                for (CachedSectionLight candidate : candidates) {
                    CachedSectionLight previous = this.entries.put(candidate.key, candidate);
                    if (previous != null && previous != candidate) {
                        previous.pendingData = null;
                        this.retired.add(previous);
                    }
                    if (candidate.pendingData != null && candidate.pendingData.length > 0 && !candidate.uploadQueued) {
                        candidate.uploadQueued = true;
                        this.pendingUploads.add(candidate);
                    } else if (candidate.pendingData == null || candidate.pendingData.length == 0) {
                        candidate.pendingData = null;
                        candidate.uploadQueued = false;
                    }
                }
            }

            void abort(List<CachedSectionLight> candidates) {
                for (CachedSectionLight candidate : candidates) {
                    if (this.entries.get(candidate.key) != candidate) {
                        candidate.releaseSpan();
                    }
                }
                pruneEmptyPages();
            }

            void trim(List<CachedSectionLight> activeList) {
                if (this.entries.size() <= 4096) {
                    return;
                }
                Set<RayTracingLightTree.SectionEmitters> active = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<>(activeList.size() * 2 + 1));
                for (CachedSectionLight entry : activeList) {
                    active.add(entry.key);
                }
                var iterator = this.entries.entrySet().iterator();
                while (iterator.hasNext()) {
                    var entry = iterator.next();
                    if (!active.contains(entry.getKey())) {
                        entry.getValue().pendingData = null;
                        this.retired.add(entry.getValue());
                        iterator.remove();
                    }
                }
            }

            boolean flushUploads(VulkanDevice device, VkCommandBuffer commandBuffer) {
                if (this.pendingUploads.isEmpty()) {
                    return false;
                }
                long totalBytes = 0L;
                List<CachedSectionLight> activeUploads = new ArrayList<>(this.pendingUploads.size());
                for (CachedSectionLight entry : this.pendingUploads) {
                    if (!entry.freed && entry.pendingData != null && entry.pendingData.length > 0) {
                        totalBytes += (long)entry.pendingData.length * Integer.BYTES;
                        activeUploads.add(entry);
                    }
                }
                if (activeUploads.isEmpty() || totalBytes <= 0L) {
                    this.pendingUploads.clear();
                    return false;
                }
                if (this.stagingBuffer == null || this.stagingBuffer.size < totalBytes) {
                    NativeBuffer previousStaging = this.stagingBuffer;
                    long allocBytes = MaterialPalette.allocationBytes(
                        Math.max(256L * 1024L, totalBytes),
                        previousStaging != null ? previousStaging.size : 0L);
                    this.stagingBuffer = NativeBuffer.create(
                        device, allocBytes, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
                    if (previousStaging != null) {
                        this.retiredStaging.add(previousStaging);
                    }
                }
                Map<SlabPage, List<long[]>> copiesByPage = new java.util.IdentityHashMap<>();
                try (NativeBuffer.Mapped mapped = this.stagingBuffer.map()) {
                    mapped.flushOnlyWrittenRanges();
                    var dstInts = mapped.buffer().duplicate().order(ByteOrder.nativeOrder()).asIntBuffer();
                    long srcByteOffset = 0L;
                    for (CachedSectionLight entry : activeUploads) {
                        int[] data = entry.pendingData;
                        dstInts.put(data);
                        long byteLen = (long)data.length * Integer.BYTES;
                        copiesByPage.computeIfAbsent(entry.page, ignored -> new ArrayList<>())
                            .add(new long[]{srcByteOffset, entry.offset, byteLen});
                        srcByteOffset += byteLen;
                    }
                    mapped.flushOnlyRange(0L, totalBytes);
                }
                for (Map.Entry<SlabPage, List<long[]>> pageCopies : copiesByPage.entrySet()) {
                    long dstBuffer = pageCopies.getKey().buffer.buffer;
                    SectionMaterialCache.forEachBufferCopyBatch(pageCopies.getValue(),
                        SectionMaterialCache.MAX_BUFFER_COPIES_PER_BATCH,
                        vkRegions -> VK10.vkCmdCopyBuffer(commandBuffer, this.stagingBuffer.buffer, dstBuffer, vkRegions));
                }
                for (CachedSectionLight entry : activeUploads) {
                    entry.pendingData = null;
                    entry.uploadQueued = false;
                }
                this.pendingUploads.clear();
                return true;
            }

            void retireCompleted() {
                for (CachedSectionLight entry : this.retired) {
                    entry.releaseSpan();
                }
                this.retired.clear();
                for (NativeBuffer staleStaging : this.retiredStaging) {
                    staleStaging.close();
                }
                this.retiredStaging.clear();
                pruneEmptyPages();
            }

            private void pruneEmptyPages() {
                if (this.pages.size() <= 1) return;
                for (int i = this.pages.size() - 1; i >= 0 && this.pages.size() > 1; i--) {
                    SlabPage page = this.pages.get(i);
                    if (page.isEmpty()) {
                        this.pages.remove(i);
                        page.close();
                    }
                }
            }

            @Override
            public void close() {
                Throwable failure = null;
                this.entries.clear();
                this.retired.clear();
                this.pendingUploads.clear();
                if (this.stagingBuffer != null) {
                    try {
                        this.stagingBuffer.close();
                    } catch (Throwable cleanupFailure) {
                        failure = cleanupFailure;
                    }
                    this.stagingBuffer = null;
                }
                for (NativeBuffer stale : this.retiredStaging) {
                    try {
                        stale.close();
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
                this.retiredStaging.clear();
                for (SlabPage page : this.pages) {
                    try {
                        page.close();
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
                this.pages.clear();
                rethrow(failure);
            }
        }

        private record SectionKey(int x, int y, int z, int lodLevel) {
        }

        static int tlasInstanceCapacity(int requiredInstances, long maxInstanceCount) {
            if (requiredInstances < 1 || maxInstanceCount < requiredInstances) {
                throw new IllegalArgumentException("TLAS instance count exceeds device capacity");
            }
            long maximum = Math.min(maxInstanceCount, Integer.MAX_VALUE);
            long slack = Math.min(maximum - requiredInstances,
                Math.max(64L, (long)requiredInstances / 8L));
            long desired = requiredInstances + slack;
            long rounded = (desired + 63L) & ~63L;
            return (int)Math.max(requiredInstances, Math.min(maximum, rounded));
        }

        private static final class CachedBlas implements AutoCloseable {
            private final SectionKey key;
            private final int vertexFingerprint;
            private final int triangleCount;
            private final int opaqueTriangleCount;
            private NativeBuffer vertexBuffer;
            private final AccelerationStructure bottomLevel;
            private boolean built;
            private boolean closed;

            private CachedBlas(SectionKey key, int vertexFingerprint, int triangleCount, int opaqueTriangleCount,
                               NativeBuffer vertexBuffer, AccelerationStructure bottomLevel) {
                this.key = key;
                this.vertexFingerprint = vertexFingerprint;
                this.triangleCount = triangleCount;
                this.opaqueTriangleCount = opaqueTriangleCount;
                this.vertexBuffer = vertexBuffer;
                this.bottomLevel = bottomLevel;
            }

            void releaseVertexBuffer() {
                NativeBuffer buffer = this.vertexBuffer;
                this.vertexBuffer = null;
                this.bottomLevel.clearInputBuffer();
                if (buffer != null) {
                    buffer.close();
                }
            }

            @Override
            public void close() {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    this.bottomLevel.close();
                } finally {
                    NativeBuffer buffer = this.vertexBuffer;
                    this.vertexBuffer = null;
                    if (buffer != null) {
                        buffer.close();
                    }
                }
            }
        }

        /** A duplicate section origin would make cache commit close a live candidate in-place. */
        private static void validateUniqueBlasKeys(List<CachedBlas> candidates) {
            Set<SectionKey> seen = new HashSet<>();
            for (CachedBlas candidate : candidates) {
                if (!seen.add(candidate.key)) {
                    throw new IllegalStateException("Duplicate section BLAS key: " + candidate.key);
                }
            }
        }

        static RayTracingVulkanPass create(
            VulkanDevice device,
            int outputWidth,
            int outputHeight,
            int displayWidth,
            int displayHeight,
            long targetImage,
            long targetImageView,
            GpuFormat outputFormat,
            SceneGeometry geometry,
            long atlasImageView,
            long atlasSampler,
            RayTracingSkybox skybox,
            RayTracingPbrMaterials pbrMaterials,
            BlasCache blasCache,
            RtestFsr3 fsr,
            DynamicEntityGeometry.Frame dynamicFrame,
            boolean terrainTraversalEnabled
        ) {
            if (outputWidth <= 0 || outputHeight <= 0) {
                throw new IllegalArgumentException("Ray-tracing output dimensions must be positive");
            }
            if (geometry == null || geometry.triangleCount <= 0) {
                throw new IllegalArgumentException("Ray-tracing geometry must contain triangles");
            }
            if (fsr == null || fsr.renderWidth() != outputWidth || fsr.renderHeight() != outputHeight
                || displayWidth <= 0 || displayHeight <= 0) {
                throw new IllegalArgumentException("FSR 3 resources must match the RT and display extents");
            }
            var nrd = fsr.nrd();
            VkDevice vkDevice = device.vkDevice();
            long[] itemAtlasBinding = resolveTextureHandles(TextureAtlas.LOCATION_ITEMS, atlasImageView, atlasSampler);
            long itemAtlasImageView = itemAtlasBinding[0];
            long itemAtlasSampler = itemAtlasBinding[1];
            List<CachedBlas> sectionBlas = new ArrayList<>();
            int dynamicSlotCapacity = RayTracingClientConfig.INSTANCE.dynamicEntityMvpEnabled.get() ? 64 : 0;
            RayTracingDynamicInstances dynamicInstances = new RayTracingDynamicInstances(dynamicSlotCapacity);
            NativeBuffer instanceBuffer = null;
            NativeBuffer dynamicMotionMetadataBuffer = null;
            NativeBuffer scratchBuffer = null;
            NativeBuffer outputBuffer = null;
            NativeBuffer primaryCacheBuffer = null;
            NativeBuffer cameraBuffer = null;
            NativeBuffer restirPreviousBuffer = null;
            NativeBuffer restirCurrentBuffer = null;
            NativeBuffer restirParamsBuffer = null;
            NativeBuffer materialBuffer = null;
            NativeBuffer materialPaletteBuffer = null;
            NativeBuffer sectionMaterialAddressesBuffer = null;
            SectionMaterialCache sectionMaterialCache = new SectionMaterialCache();
            List<CachedSectionMaterial> initialSectionMaterials = new ArrayList<>();
            SectionLightCache sectionLightCache = new SectionLightCache();
            List<CachedSectionLight> initialSectionLights = List.of();
            NativeBuffer lightDataBuffer = null;
            GpuLightTreeBuilder lightTreeBuilder = null;
            NativeBuffer pbrBuffer = null;
            NativeBuffer terrainNodeMetadataBuffer = null;
            NativeBuffer terrainBlasAddressBuffer = null;
            NativeBuffer terrainTraversalParamsBuffer = null;
            NativeBuffer shaderBindingTable = null;
            NativeBuffer atmosphereCameraBuffer = null;
            RayTracingAtmosphere atmosphere = null;
            boolean atmosphereRequested = RayTracingClientConfig.INSTANCE.primeAtmosphereEnabled.get();
            AccelerationStructure topLevel = null;
            VulkanCommandEncoder encoder = null;
            long descriptorSetLayout = 0L;
            long descriptorPool = 0L;
            long pipelineLayout = 0L;
            long pipeline = 0L;
            long terrainTraversalDescriptorSetLayout = 0L;
            long terrainTraversalDescriptorPool = 0L;
            long terrainTraversalDescriptorSet = 0L;
            long[] terrainHiZDescriptorSets = new long[0];
            long terrainTraversalPipelineLayout = 0L;
            long terrainTraversalPipeline = 0L;
            long terrainTraversalShaderModule = 0L;
            long terrainHiZPipeline = 0L;
            long terrainHiZShaderModule = 0L;
            int terrainTraversalNodeCount = 0;
            RayTracingCostAudit.Profile audit = RayTracingCostAudit.requested();
            boolean splitPrimaryPass = audit == RayTracingCostAudit.Profile.BASELINE
                && Boolean.getBoolean("rtest.splitPrimaryPass");
            long[] shaderModules = new long[splitPrimaryPass ? 10 : 9];
            RayTracingSupport.Limits limits = RayTracingSupport.queryLimits(device);
            if (limits == null || limits.maxRayRecursionDepth() < 1) {
                throw new IllegalStateException("Ray-tracing device must support recursion depth 1");
            }

            try {
                int geometryUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
                    | KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
                Set<SectionKey> activeKeys = new HashSet<>();
                for (SceneGeometry.SectionGeometry section : geometry.sections) {
                    CachedBlas cached = blasCache.acquire(device, section);
                    sectionBlas.add(cached);
                    activeKeys.add(cached.key);
                    initialSectionMaterials.add(sectionMaterialCache.acquire(device, section));
                }
                validateUniqueBlasKeys(sectionBlas);
                int initialInstanceCount = sectionBlas.size() + dynamicSlotCapacity;
                int initialTopLevelCapacity = tlasInstanceCapacity(
                    initialInstanceCount, limits.maxInstanceCount());
                if (RayTracingClientConfig.INSTANCE.dynamicEntityMvpEnabled.get()) {
                    DynamicPlaceholderGeometry.Mesh playerMesh = DynamicPlaceholderGeometry.box(0.25F, 0.6F, 1.0F, false);
                    DynamicPlaceholderGeometry.Mesh itemMesh = DynamicPlaceholderGeometry.box(1.0F, 0.35F, 0.05F, true);
                    dynamicInstances.addPlaceholder(device, 0x504C415945524CL, playerMesh);
                    dynamicInstances.addPlaceholder(device, 0x4C4956494E474CL, playerMesh);
                    dynamicInstances.addPlaceholder(device, 0x4954454D4CL, itemMesh);
                    com.mojang.logging.LogUtils.getLogger().info(
                        "RTest allocated {} dynamic placeholder BLAS resources", dynamicInstances.blases().size());
                }
                instanceBuffer = NativeBuffer.create(
                    device,
                    (long)initialTopLevelCapacity * VkAccelerationStructureInstanceKHR.SIZEOF,
                    geometryUsage,
                    true
                );
                dynamicMotionMetadataBuffer = NativeBuffer.create(
                    device,
                    (long)Math.max(1, dynamicSlotCapacity)
                        * DynamicTlasInstanceWriter.MOTION_METADATA_BYTES_PER_SLOT,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    true
                );
                writeInstanceBuffer(instanceBuffer, geometry, sectionBlas,
                    dynamicSlotCapacity, initialTopLevelCapacity);

                topLevel = AccelerationStructure.createTopLevel(device, instanceBuffer,
                    initialTopLevelCapacity);
                long scratchSize = topLevel.scratchSize;
                for (CachedBlas cached : sectionBlas) {
                    scratchSize = Math.max(scratchSize, cached.bottomLevel.scratchSize);
                }
                for (DynamicCachedBlas cached : dynamicInstances.blases()) {
                    scratchSize = Math.max(scratchSize, cached.bottomLevel.scratchSize);
                }
                long scratchAlignment = Math.max(1L, limits.minScratchAlignment());
                scratchSize = Math.max(scratchSize, requiredStaticBatchScratch(sectionBlas, scratchAlignment));
                scratchBuffer = NativeBuffer.create(
                    device,
                    VulkanAccelerationResources.scratchBufferSize(scratchSize, scratchAlignment),
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                    false
                );
                long outputSize = Math.max(12L, Math.multiplyExact(Math.multiplyExact((long)outputWidth, (long)outputHeight), 4L));
                outputBuffer = NativeBuffer.create(
                    device,
                    outputSize,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                        | (RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get() ? VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT : 0),
                    true
                );
                long primaryCacheSize = Math.max(96L, Math.multiplyExact(Math.multiplyExact((long)outputWidth, (long)outputHeight), 96L));
                primaryCacheBuffer = NativeBuffer.create(
                    device,
                    primaryCacheSize,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    false
                );
                cameraBuffer = NativeBuffer.create(device, 352, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
                restirPreviousBuffer = NativeBuffer.create(device, 16, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
                restirCurrentBuffer = NativeBuffer.create(device, 16, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
                restirParamsBuffer = NativeBuffer.create(device, RestirLayout.PARAMETER_BYTES,
                    VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
                long materialFloatCount = RayTracingMaterialBuffer.dynamicOnlyMaterialFloatCount(dynamicSlotCapacity);
                materialBuffer = NativeBuffer.create(
                    device,
                    RayTracingMaterialBuffer.allocationBytes(materialFloatCount * Float.BYTES, 0),
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    true
                );
                RayTracingMaterialBuffer.writeDynamicOnlyBuffer(materialBuffer, dynamicSlotCapacity);
                long addrBufBytes = Math.max(64L, (long)initialSectionMaterials.size() * Long.BYTES);
                sectionMaterialAddressesBuffer = NativeBuffer.create(
                    device,
                    RayTracingMaterialBuffer.allocationBytes(addrBufBytes, 0),
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    true
                );
                writeSectionMaterialAddresses(sectionMaterialAddressesBuffer, initialSectionMaterials);
                int initialPaletteEntries = MaterialPalette.global().entryCount();
                long initialPaletteBytes = MaterialPalette.allocationBytes(
                    Math.max(64L * 1024L, (long)initialPaletteEntries * MaterialPalette.PALETTE_FLOATS_PER_ENTRY * Float.BYTES),
                    0L);
                materialPaletteBuffer = NativeBuffer.create(
                    device,
                    initialPaletteBytes,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    true
                );
                if (initialPaletteEntries > 0) {
                    try (NativeBuffer.Mapped paletteMapped = materialPaletteBuffer.map()) {
                        paletteMapped.flushOnlyWrittenRanges();
                        var paletteDst = paletteMapped.buffer().duplicate()
                            .order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
                        MaterialPalette.global().copyRange(0, initialPaletteEntries, paletteDst);
                        paletteMapped.flushOnlyRange(0L,
                            (long)initialPaletteEntries * MaterialPalette.PALETTE_FLOATS_PER_ENTRY * Float.BYTES);
                    }
                }
                initialSectionLights = sectionLightCache.acquireForTree(device, geometry.lightTree);
                lightDataBuffer = uploadLightDataBuffer(device, geometry.lightTree, 0L);
                boolean initialPendingGpuLightTree = false;
                if (geometry.lightTree.gpuBuild()) {
                    lightTreeBuilder = new GpuLightTreeBuilder(device);
                    if (lightTreeBuilder.disabled) {
                        lightTreeBuilder.writeCpuFallback(lightDataBuffer, geometry.lightTree);
                    } else {
                        initialPendingGpuLightTree = true;
                    }
                }

                int[] initialPbrData = pbrMaterials == null ? geometry.pbrData : pbrMaterials.packedData();
                long pbrBufferSize = pbrMaterials == null
                    ? (long)initialPbrData.length * Integer.BYTES
                    : pbrMaterials.gpuBufferSizeBytes();
                pbrBuffer = NativeBuffer.create(
                    device,
                    pbrBufferSize,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    true
                );
                try (NativeBuffer.Mapped mapped = pbrBuffer.map()) {
                    mapped.flushOnlyRange(0, (long)initialPbrData.length * Integer.BYTES);
                    mapped.buffer().asIntBuffer().put(initialPbrData);
                }

                if (terrainTraversalEnabled) {
                    List<RayTracingTerrainTraversalAbi.NodeMetadata> traversalNodes =
                        buildTerrainTraversalMetadata(geometry);
                    terrainTraversalNodeCount = traversalNodes.size();
                    int terrainTraversalNodeCapacity = terrainTraversalCapacity(terrainTraversalNodeCount);
                    terrainNodeMetadataBuffer = NativeBuffer.create(device,
                        (long)terrainTraversalNodeCapacity * RayTracingTerrainTraversalAbi.NODE_METADATA_BYTES,
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                    terrainBlasAddressBuffer = NativeBuffer.create(device,
                        (long)terrainTraversalNodeCapacity * Long.BYTES,
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                    writeTerrainTraversalBuffers(geometry, sectionBlas, traversalNodes,
                        terrainNodeMetadataBuffer, terrainBlasAddressBuffer);
                    // std140: mat4 + four vec4 values (camera, viewport, config, sceneOrigin)
                    // plus one vec4 dummy BLAS address, for a stable 144-byte contract.
                    terrainTraversalParamsBuffer = NativeBuffer.create(device, 144,
                        VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
                    ShaderModule traversal = ShaderModule.create(device,
                        loadShaderResource("rtest/shaders/terrain_traversal.comp"),
                        Shaderc.shaderc_glsl_compute_shader);
                    terrainTraversalShaderModule = traversal.handle;

                    try (MemoryStack traversalStack = MemoryStack.stackPush()) {
                        VkDescriptorSetLayoutBinding.Buffer traversalBindings =
                            VkDescriptorSetLayoutBinding.calloc(6, traversalStack);
                        traversalBindings.get(0).binding(0)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                        traversalBindings.get(1).binding(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                        traversalBindings.get(2).binding(2)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                        traversalBindings.get(3).binding(3)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                        traversalBindings.get(4).binding(4)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                        traversalBindings.get(5).binding(5)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                        VkDescriptorSetLayoutCreateInfo traversalLayoutInfo =
                            VkDescriptorSetLayoutCreateInfo.calloc(traversalStack).sType$Default()
                                .pBindings(traversalBindings);
                        LongBuffer traversalHandle = traversalStack.callocLong(1);
                        VulkanUtils.crashIfFailure(device,
                            VK10.vkCreateDescriptorSetLayout(vkDevice, traversalLayoutInfo, null, traversalHandle),
                            "Failed to create terrain traversal descriptor set layout");
                        terrainTraversalDescriptorSetLayout = traversalHandle.get(0);

                        int mipLevels = fsr.terrainHiZMipLevels();
                        int descriptorSetCount = 1 + Math.max(0, mipLevels - 1);
                        VkDescriptorPoolSize.Buffer traversalPoolSizes = VkDescriptorPoolSize.calloc(4, traversalStack);
                        traversalPoolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .descriptorCount(3 * descriptorSetCount);
                        traversalPoolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                            .descriptorCount(descriptorSetCount);
                        traversalPoolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .descriptorCount(descriptorSetCount);
                        traversalPoolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .descriptorCount(descriptorSetCount);
                        VkDescriptorPoolCreateInfo traversalPoolInfo = VkDescriptorPoolCreateInfo.calloc(traversalStack)
                            .sType$Default().maxSets(descriptorSetCount).pPoolSizes(traversalPoolSizes);
                        VulkanUtils.crashIfFailure(device,
                            VK10.vkCreateDescriptorPool(vkDevice, traversalPoolInfo, null, traversalHandle),
                            "Failed to create terrain traversal descriptor pool");
                        terrainTraversalDescriptorPool = traversalHandle.get(0);
                        LongBuffer setLayouts = traversalStack.mallocLong(descriptorSetCount);
                        for (int index = 0; index < descriptorSetCount; index++) {
                            setLayouts.put(terrainTraversalDescriptorSetLayout);
                        }
                        setLayouts.flip();
                        VkDescriptorSetAllocateInfo traversalAllocate = VkDescriptorSetAllocateInfo.calloc(traversalStack)
                            .sType$Default().descriptorPool(terrainTraversalDescriptorPool)
                            .pSetLayouts(setLayouts);
                        LongBuffer setHandles = traversalStack.callocLong(descriptorSetCount);
                        VulkanUtils.crashIfFailure(device,
                            VK10.vkAllocateDescriptorSets(vkDevice, traversalAllocate, setHandles),
                            "Failed to allocate terrain traversal descriptor sets");
                        terrainTraversalDescriptorSet = setHandles.get(0);
                        terrainHiZDescriptorSets = new long[mipLevels];
                        for (int level = 1; level < mipLevels; level++) {
                            terrainHiZDescriptorSets[level] = setHandles.get(level);
                        }

                        VkDescriptorBufferInfo.Buffer nodeInfo = VkDescriptorBufferInfo.calloc(1, traversalStack)
                            .buffer(terrainNodeMetadataBuffer.buffer).offset(0)
                            .range(terrainNodeMetadataBuffer.size);
                        VkDescriptorBufferInfo.Buffer addressInfo = VkDescriptorBufferInfo.calloc(1, traversalStack)
                            .buffer(terrainBlasAddressBuffer.buffer).offset(0)
                            .range(terrainBlasAddressBuffer.size);
                        VkDescriptorBufferInfo.Buffer traversalParamsInfo = VkDescriptorBufferInfo.calloc(1, traversalStack)
                            .buffer(terrainTraversalParamsBuffer.buffer).offset(0)
                            .range(144);
                        VkDescriptorBufferInfo.Buffer instanceInfo = VkDescriptorBufferInfo.calloc(1, traversalStack)
                            .buffer(instanceBuffer.buffer).offset(0).range(instanceBuffer.size);
                        VkDescriptorImageInfo.Buffer sourceImages = VkDescriptorImageInfo.calloc(descriptorSetCount, traversalStack);
                        VkDescriptorImageInfo.Buffer targetImages = VkDescriptorImageInfo.calloc(descriptorSetCount, traversalStack);
                        VkWriteDescriptorSet.Buffer traversalWrites = VkWriteDescriptorSet.calloc(6 * descriptorSetCount, traversalStack);
                        int writeIndex = 0;
                        for (int setIndex = 0; setIndex < descriptorSetCount; setIndex++) {
                            long set = setHandles.get(setIndex);
                            int reductionLevel = setIndex;
                            long sourceView = reductionLevel == 0
                                ? fsr.terrainHiZView() : fsr.terrainHiZMipView(reductionLevel - 1);
                            int targetLevel = reductionLevel == 0 ? Math.min(1, mipLevels - 1) : reductionLevel;
                            sourceImages.get(setIndex).sampler(atlasSampler).imageView(sourceView)
                                .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                            targetImages.get(setIndex).imageView(fsr.terrainHiZMipView(targetLevel))
                                .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                            traversalWrites.get(writeIndex++).sType$Default().dstSet(set).dstBinding(0)
                                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(nodeInfo);
                            traversalWrites.get(writeIndex++).sType$Default().dstSet(set).dstBinding(1)
                                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(addressInfo);
                            traversalWrites.get(writeIndex++).sType$Default().dstSet(set).dstBinding(2)
                                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                                .pImageInfo(VkDescriptorImageInfo.create(sourceImages.get(setIndex).address(), 1));
                            traversalWrites.get(writeIndex++).sType$Default().dstSet(set).dstBinding(3)
                                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(traversalParamsInfo);
                            traversalWrites.get(writeIndex++).sType$Default().dstSet(set).dstBinding(4)
                                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(instanceInfo);
                            traversalWrites.get(writeIndex++).sType$Default().dstSet(set).dstBinding(5)
                                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                                .pImageInfo(VkDescriptorImageInfo.create(targetImages.get(setIndex).address(), 1));
                        }
                        VK10.vkUpdateDescriptorSets(vkDevice, traversalWrites, null);

                        VkPushConstantRange.Buffer traversalPushConstants = VkPushConstantRange.calloc(1, traversalStack)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
                        VkPipelineLayoutCreateInfo traversalPipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(traversalStack)
                            .sType$Default().pSetLayouts(traversalStack.longs(terrainTraversalDescriptorSetLayout))
                            .pPushConstantRanges(traversalPushConstants);
                        VulkanUtils.crashIfFailure(device,
                            VK10.vkCreatePipelineLayout(vkDevice, traversalPipelineLayoutInfo, null, traversalHandle),
                            "Failed to create terrain traversal pipeline layout");
                        terrainTraversalPipelineLayout = traversalHandle.get(0);
                        VkPipelineShaderStageCreateInfo traversalStage = VkPipelineShaderStageCreateInfo.calloc(traversalStack)
                            .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                            .module(terrainTraversalShaderModule).pName(traversalStack.UTF8("main"));
                        VkComputePipelineCreateInfo.Buffer traversalPipelineInfo = VkComputePipelineCreateInfo.calloc(1, traversalStack);
                        traversalPipelineInfo.get(0).sType$Default().stage(traversalStage).layout(terrainTraversalPipelineLayout);
                        VulkanUtils.crashIfFailure(device,
                            VK10.vkCreateComputePipelines(vkDevice, 0L, traversalPipelineInfo, null, traversalHandle),
                            "Failed to create terrain traversal compute pipeline");
                        terrainTraversalPipeline = traversalHandle.get(0);
                        ShaderModule hizShader = ShaderModule.create(device,
                            loadShaderResource("rtest/shaders/terrain_hiz.comp"),
                            Shaderc.shaderc_glsl_compute_shader);
                        terrainHiZShaderModule = hizShader.handle;
                        VkPipelineShaderStageCreateInfo hizStage = VkPipelineShaderStageCreateInfo.calloc(traversalStack)
                            .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                            .module(terrainHiZShaderModule).pName(traversalStack.UTF8("main"));
                        VkComputePipelineCreateInfo.Buffer hizPipelineInfo = VkComputePipelineCreateInfo.calloc(1, traversalStack);
                        hizPipelineInfo.get(0).sType$Default().stage(hizStage).layout(terrainTraversalPipelineLayout);
                        VulkanUtils.crashIfFailure(device,
                            VK10.vkCreateComputePipelines(vkDevice, 0L, hizPipelineInfo, null, traversalHandle),
                            "Failed to create terrain Hi-Z compute pipeline");
                        terrainHiZPipeline = traversalHandle.get(0);
                    }
                }

                if (atmosphereRequested) {
                    atmosphere = createOptionalAtmosphere(device, atmosphereDensitySteps());
                    if (atmosphere != null) {
                        atmosphereCameraBuffer = NativeBuffer.create(
                            device, 64, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
                    }
                }
                boolean physicalAtmosphere = atmosphere != null;
                long rtShaderStart = System.nanoTime();
                String raygenSource = RayTracingShaders.RAYGEN_SHADER;
                if (physicalAtmosphere) {
                    raygenSource = raygenSource.replace("#version 460", "#version 460\n#define RTEST_ATMOSPHERE_LUT 1");
                }
                if (splitPrimaryPass) {
                    raygenSource = raygenSource.replace("#version 460", "#version 460\n#define RTEST_PRIMARY_CACHED 1");
                }
                raygenSource = RayTracingRestirShader.variant(raygenSource, RayTracingRestirShader.requestedMode());
                raygenSource = RayTracingCostAudit.raygen(raygenSource, audit);
                LOGGER.info("RTest ray cost audit: profile={}, splitPrimaryPass={}, forceTlasBuild={}", audit.key(),
                    splitPrimaryPass, RayTracingClientConfig.INSTANCE.forceTlasBuild.get());
                ShaderModule raygen = ShaderModule.create(device, raygenSource, Shaderc.shaderc_glsl_raygen_shader);
                shaderModules[0] = raygen.handle;
                ShaderModule miss = ShaderModule.create(device, RayTracingShaders.MISS_SHADER, Shaderc.shaderc_glsl_miss_shader);
                shaderModules[1] = miss.handle;
                ShaderModule shadowMiss = ShaderModule.create(device, RayTracingShaders.SHADOW_MISS_SHADER, Shaderc.shaderc_glsl_miss_shader);
                shaderModules[2] = shadowMiss.handle;
                ShaderModule closestHit = ShaderModule.create(device, RayTracingCostAudit.closestHit(
                    RayTracingShaders.CLOSEST_HIT_SHADER, audit), Shaderc.shaderc_glsl_closesthit_shader);
                shaderModules[3] = closestHit.handle;
                LOGGER.info("RTest startup: core RT shader compilation wall_ms={}",
                    (System.nanoTime() - rtShaderStart) / 1_000_000L);
                ShaderModule anyHit = ShaderModule.create(device, RayTracingShaders.ANY_HIT_SHADER, Shaderc.shaderc_glsl_anyhit_shader);
                shaderModules[4] = anyHit.handle;
                ShaderModule shadowClosestHit = ShaderModule.create(device, RayTracingShaders.SHADOW_CLOSEST_HIT_SHADER, Shaderc.shaderc_glsl_closesthit_shader);
                shaderModules[5] = shadowClosestHit.handle;
                ShaderModule shadowAnyHit = ShaderModule.create(device, RayTracingShaders.SHADOW_ANY_HIT_SHADER, Shaderc.shaderc_glsl_anyhit_shader);
                shaderModules[6] = shadowAnyHit.handle;
                ShaderModule skyCdfMiss = ShaderModule.create(device, SkyImportanceShader.MISS, Shaderc.shaderc_glsl_miss_shader);
                shaderModules[7] = skyCdfMiss.handle;
                ShaderModule skyCdfHit = ShaderModule.create(device, SkyImportanceShader.HIT, Shaderc.shaderc_glsl_closesthit_shader);
                shaderModules[8] = skyCdfHit.handle;
                if (splitPrimaryPass) {
                    ShaderModule primaryRaygen = ShaderModule.create(
                        device, RayTracingShaders.PRIMARY_RAYGEN_SHADER, Shaderc.shaderc_glsl_raygen_shader);
                    shaderModules[9] = primaryRaygen.handle;
                }

                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var bindings = RayTracingPipelineContract.bindings(stack, physicalAtmosphere,
                        RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get());
                    VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                        .pBindings(bindings);
                    LongBuffer handle = stack.callocLong(1);
                    VulkanUtils.crashIfFailure(
                        device,
                        VK10.vkCreateDescriptorSetLayout(vkDevice, layoutInfo, null, handle),
                        "Failed to create ray-tracing descriptor set layout"
                    );
                    descriptorSetLayout = handle.get(0);

                    // Vulkan requires one pool-size entry per descriptor type. Keep the counts
                    // consolidated instead of repeating STORAGE_BUFFER/COMBINED_IMAGE_SAMPLER.
                    VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(5, stack);
                    poolSizes.get(0).type(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                        .descriptorCount(2);
                    poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(13);
                    poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(physicalAtmosphere ? 3 : 2);
                    poolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount((physicalAtmosphere ? 6 : 5) + PLAYER_SKIN_DESCRIPTOR_COUNT);
                    poolSizes.get(4).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(physicalAtmosphere ? 23 : 16);
                    VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                        .maxSets(1).pPoolSizes(poolSizes);
                    VulkanUtils.crashIfFailure(
                        device,
                        VK10.vkCreateDescriptorPool(vkDevice, poolInfo, null, handle),
                        "Failed to create ray-tracing descriptor pool"
                    );
                    descriptorPool = handle.get(0);

                    VkDescriptorSetAllocateInfo allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                        .descriptorPool(descriptorPool).pSetLayouts(stack.longs(descriptorSetLayout));
                    VulkanUtils.crashIfFailure(
                        device,
                        VK10.vkAllocateDescriptorSets(vkDevice, allocateInfo, handle),
                        "Failed to allocate ray-tracing descriptor set"
                    );
                    long descriptorSet = handle.get(0);

                    VkWriteDescriptorSetAccelerationStructureKHR accelerationInfo = VkWriteDescriptorSetAccelerationStructureKHR
                        .calloc(stack)
                        .sType$Default()
                        .pAccelerationStructures(stack.longs(topLevel.handle));
                    VkDescriptorBufferInfo.Buffer resultInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(outputBuffer.buffer).offset(0).range(outputSize);
                    VkDescriptorBufferInfo.Buffer cameraInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(cameraBuffer.buffer).offset(0).range(352);
                    VkDescriptorBufferInfo.Buffer materialInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(materialBuffer.buffer).offset(0).range(materialFloatCount * Float.BYTES);
                    VkDescriptorBufferInfo.Buffer pbrInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(pbrBuffer.buffer).offset(0).range(pbrBuffer.size);
                    VkDescriptorBufferInfo.Buffer dynamicMotionInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(dynamicMotionMetadataBuffer.buffer).offset(0)
                        .range(dynamicMotionMetadataBuffer.size);
                    VkDescriptorBufferInfo.Buffer lightDataInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(lightDataBuffer.buffer).offset(0).range(lightDataBuffer.size);
                    VkDescriptorImageInfo.Buffer atlasInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(atlasSampler).imageView(atlasImageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer skyboxInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(atlasSampler).imageView(skybox.imageView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer fsrImages = VkDescriptorImageInfo.calloc(10, stack);
                    fsrImages.get(0).imageView(fsr.sceneColorView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(1).imageView(fsr.motionView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(2).imageView(fsr.depthView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(3).imageView(fsr.reactiveView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(4).imageView(fsr.transparencyView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(5).imageView(nrd.noisyDiffuseView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(6).imageView(nrd.noisySpecularView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(7).imageView(nrd.normalRoughnessView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(8).imageView(nrd.viewZView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    fsrImages.get(9).imageView(nrd.motionView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer skinInfos = VkDescriptorImageInfo.calloc(PLAYER_SKIN_DESCRIPTOR_COUNT, stack);
                    for (int skin = 0; skin < PLAYER_SKIN_DESCRIPTOR_COUNT; skin++) {
                        skinInfos.get(skin).sampler(atlasSampler).imageView(atlasImageView)
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    }
                    VkDescriptorImageInfo.Buffer itemAtlasInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(itemAtlasSampler).imageView(itemAtlasImageView)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer nrdMaterialInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(nrd.materialView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer nrdDirectDiffuseInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(nrd.directDiffuseView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer nrdIndirectDiffuseInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(nrd.indirectDiffuseView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer nrdEmissionInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(nrd.emissionView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer nrdPrimaryPositionInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(nrd.primaryPositionView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorImageInfo.Buffer nrdSpecularMaterialInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(nrd.specularMaterialView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    VkDescriptorBufferInfo.Buffer skyImportanceInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(skybox.importanceBuffer()).offset(0).range(skybox.importanceSize());
                    var skyCdfAccelerationInfo = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                        .sType$Default().pAccelerationStructures(stack.longs(skybox.cdfHandle()));
                    var skyCdfMetadataInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(skybox.cdfMetadataBuffer()).offset(0).range(SkyCdfGeometry.METADATA_BYTES);
                    VkDescriptorBufferInfo.Buffer primaryCacheInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(primaryCacheBuffer.buffer).offset(0).range(primaryCacheBuffer.size);
                    VkDescriptorBufferInfo.Buffer materialPaletteInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(materialPaletteBuffer.buffer).offset(0).range(materialPaletteBuffer.size);
                    VkDescriptorBufferInfo.Buffer sectionMatAddrInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(sectionMaterialAddressesBuffer.buffer).offset(0).range(sectionMaterialAddressesBuffer.size);
                    VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(physicalAtmosphere ? 48 : 36, stack);
                    VkDescriptorBufferInfo.Buffer restirInfos = VkDescriptorBufferInfo.calloc(3, stack);
                    restirInfos.get(0).buffer(restirPreviousBuffer.buffer).offset(0).range(restirPreviousBuffer.size);
                    restirInfos.get(1).buffer(restirCurrentBuffer.buffer).offset(0).range(restirCurrentBuffer.size);
                    restirInfos.get(2).buffer(restirParamsBuffer.buffer).offset(0).range(RestirLayout.PARAMETER_BYTES);
                    for (int index = 0; index < 3; index++) {
                        writes.get((physicalAtmosphere ? 41 : 30) + index).sType$Default()
                            .dstSet(descriptorSet).dstBinding(41 + index).descriptorCount(1)
                            .descriptorType(index == 2 ? VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER : VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .pBufferInfo(VkDescriptorBufferInfo.create(restirInfos.get(index).address(), 1));
                    }
                    writes.get(physicalAtmosphere ? 44 : 33).sType$Default()
                        .dstSet(descriptorSet).dstBinding(44).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(primaryCacheInfo);
                    writes.get(physicalAtmosphere ? 46 : 34).sType$Default()
                        .dstSet(descriptorSet).dstBinding(46).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(materialPaletteInfo);
                    writes.get(physicalAtmosphere ? 47 : 35).sType$Default()
                        .dstSet(descriptorSet).dstBinding(47).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(sectionMatAddrInfo);
                    writes.get(physicalAtmosphere ? 39 : 28).sType$Default().pNext(skyCdfAccelerationInfo)
                        .dstSet(descriptorSet).dstBinding(39).descriptorCount(1)
                        .descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
                    writes.get(physicalAtmosphere ? 40 : 29).sType$Default().dstSet(descriptorSet).dstBinding(40)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(skyCdfMetadataInfo);
                    writes.get(physicalAtmosphere ? 38 : 27).sType$Default().dstSet(descriptorSet).dstBinding(38)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(skyImportanceInfo);
                    writes.get(0).sType$Default().pNext(accelerationInfo).dstSet(descriptorSet).dstBinding(0)
                        .descriptorCount(1).descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
                    writes.get(1).sType$Default().dstSet(descriptorSet).dstBinding(1).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(resultInfo);
                    writes.get(2).sType$Default().dstSet(descriptorSet).dstBinding(2).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(cameraInfo);
                    writes.get(3).sType$Default().dstSet(descriptorSet).dstBinding(3).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(materialInfo);
                    writes.get(4).sType$Default().dstSet(descriptorSet).dstBinding(4).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(atlasInfo);
                    writes.get(5).sType$Default().dstSet(descriptorSet).dstBinding(5).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(pbrInfo);
                    writes.get(6).sType$Default().dstSet(descriptorSet).dstBinding(6).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(skyboxInfo);
                    writes.get(17).sType$Default().dstSet(descriptorSet).dstBinding(17)
                        .descriptorCount(PLAYER_SKIN_DESCRIPTOR_COUNT)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(skinInfos);
                    writes.get(18).sType$Default().dstSet(descriptorSet).dstBinding(18)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(itemAtlasInfo);
                    writes.get(19).sType$Default().dstSet(descriptorSet).dstBinding(19)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(dynamicMotionInfo);
                    writes.get(20).sType$Default().dstSet(descriptorSet).dstBinding(20)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(nrdMaterialInfo);
                    writes.get(21).sType$Default().dstSet(descriptorSet).dstBinding(21)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(nrdDirectDiffuseInfo);
                    writes.get(22).sType$Default().dstSet(descriptorSet).dstBinding(22)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(nrdIndirectDiffuseInfo);
                    writes.get(23).sType$Default().dstSet(descriptorSet).dstBinding(23)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(nrdEmissionInfo);
                    writes.get(24).sType$Default().dstSet(descriptorSet).dstBinding(24)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(nrdPrimaryPositionInfo);
                    writes.get(25).sType$Default().dstSet(descriptorSet).dstBinding(25)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(nrdSpecularMaterialInfo);
                    writes.get(26).sType$Default().dstSet(descriptorSet).dstBinding(26)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(lightDataInfo);
                    for (int binding = 7; binding <= 16; binding++) {
                        writes.get(binding).sType$Default().dstSet(descriptorSet).dstBinding(binding).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(fsrImages.get(binding - 7).address(), 1));
                    }
                    if (physicalAtmosphere) {
                        VkDescriptorImageInfo.Buffer skyInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(atmosphere.skyView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorImageInfo.Buffer transmittanceInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(atmosphere.cameraTransmittanceView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorBufferInfo.Buffer atmosphereInfo = VkDescriptorBufferInfo.calloc(1, stack)
                            .buffer(atmosphereCameraBuffer.buffer).offset(0).range(64);
                        writes.get(27).sType$Default().dstSet(descriptorSet).dstBinding(27).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(skyInfo);
                        writes.get(28).sType$Default().dstSet(descriptorSet).dstBinding(28).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(transmittanceInfo);
                        writes.get(29).sType$Default().dstSet(descriptorSet).dstBinding(29).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(atmosphereInfo);
                        VkDescriptorImageInfo.Buffer aerialLInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(fsr.physicalAerialLView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorBufferInfo.Buffer mediumInfo = VkDescriptorBufferInfo.calloc(1, stack)
                            .buffer(atmosphere.mediumBuffer()).offset(0).range(atmosphere.mediumSize());
                        VkDescriptorImageInfo.Buffer opticalDepthInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .sampler(atmosphere.sampler()).imageView(atmosphere.opticalDepthView())
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorImageInfo.Buffer scatteringSourceInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .sampler(atmosphere.sampler()).imageView(atmosphere.scatteringSourceView())
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorImageInfo.Buffer meanInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(atmosphere.incidentMeanView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorImageInfo.Buffer groundInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(atmosphere.groundView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorImageInfo.Buffer highInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(atmosphere.highView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        VkDescriptorImageInfo.Buffer moonSkyInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .imageView(atmosphere.moonSkyView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        writes.get(30).sType$Default().dstSet(descriptorSet).dstBinding(30).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(aerialLInfo);
                        writes.get(31).sType$Default().dstSet(descriptorSet).dstBinding(31).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(mediumInfo);
                        writes.get(32).sType$Default().dstSet(descriptorSet).dstBinding(32).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(opticalDepthInfo);
                        writes.get(33).sType$Default().dstSet(descriptorSet).dstBinding(33).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(scatteringSourceInfo);
                        writes.get(34).sType$Default().dstSet(descriptorSet).dstBinding(34).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(meanInfo);
                        writes.get(35).sType$Default().dstSet(descriptorSet).dstBinding(35).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(groundInfo);
                        writes.get(36).sType$Default().dstSet(descriptorSet).dstBinding(36).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(highInfo);
                        writes.get(37).sType$Default().dstSet(descriptorSet).dstBinding(37).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(moonSkyInfo);
                        VkDescriptorImageInfo.Buffer cloudShadowInfo = VkDescriptorImageInfo.calloc(1, stack)
                            .sampler(fsr.cloudShadowSampler()).imageView(fsr.cloudShadowMapView())
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                        writes.get(45).sType$Default().dstSet(descriptorSet).dstBinding(45).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(cloudShadowInfo);
                    }
                    VK10.vkUpdateDescriptorSets(vkDevice, writes, null);

                    VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                        .pSetLayouts(stack.longs(descriptorSetLayout));
                    VulkanUtils.crashIfFailure(
                        device,
                        VK10.vkCreatePipelineLayout(vkDevice, pipelineLayoutInfo, null, handle),
                        "Failed to create ray-tracing pipeline layout"
                    );
                    pipelineLayout = handle.get(0);

                    var stages = splitPrimaryPass
                        ? RayTracingPipelineContract.stagesWithPrimary(stack, shaderModules)
                        : RayTracingPipelineContract.stages(stack, shaderModules);
                    var groups = splitPrimaryPass
                        ? RayTracingPipelineContract.groupsWithPrimary(stack)
                        : RayTracingPipelineContract.groups(stack);
                    VkRayTracingPipelineCreateInfoKHR.Buffer pipelineInfo = VkRayTracingPipelineCreateInfoKHR.calloc(1, stack);
                    pipelineInfo.sType$Default().pStages(stages).pGroups(groups).maxPipelineRayRecursionDepth(1).layout(pipelineLayout);
                    long rtPipelineStart = System.nanoTime();
                    VulkanUtils.crashIfFailure(
                        device,
                        KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(vkDevice, 0L, 0L, pipelineInfo, null, handle),
                        "Failed to create ray-tracing pipeline"
                    );
                    pipeline = handle.get(0);
                    LOGGER.info("RTest startup: RT driver pipeline creation wall_ms={}",
                        (System.nanoTime() - rtPipelineStart) / 1_000_000L);
                    if (RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get()) {
                        long raygenStack = KHRRayTracingPipeline.vkGetRayTracingShaderGroupStackSizeKHR(
                            vkDevice, pipeline, 0, KHRRayTracingPipeline.VK_SHADER_GROUP_SHADER_GENERAL_KHR);
                        long missStack = 0L, hitStack = 0L, anyHitStack = 0L;
                        for (int group : new int[] {1, 2, 5}) {
                            missStack = Math.max(missStack, KHRRayTracingPipeline.vkGetRayTracingShaderGroupStackSizeKHR(
                                vkDevice, pipeline, group, KHRRayTracingPipeline.VK_SHADER_GROUP_SHADER_GENERAL_KHR));
                        }
                        for (int group : new int[] {3, 4, 6}) {
                            hitStack = Math.max(hitStack, KHRRayTracingPipeline.vkGetRayTracingShaderGroupStackSizeKHR(
                                vkDevice, pipeline, group, KHRRayTracingPipeline.VK_SHADER_GROUP_SHADER_CLOSEST_HIT_KHR));
                        }
                        for (int group : new int[] {3, 4}) {
                            anyHitStack = Math.max(anyHitStack, KHRRayTracingPipeline.vkGetRayTracingShaderGroupStackSizeKHR(
                                vkDevice, pipeline, group, KHRRayTracingPipeline.VK_SHADER_GROUP_SHADER_ANY_HIT_KHR));
                        }
                        // Depth 1, triangle hit groups, no callable shaders; Vulkan supplies this
                        // default without explicit dynamic stack state. Query only present stages.
                        LOGGER.info("RTest GPU diagnostic: shader stack raygen={} missMax={} closestHitMax={} anyHitMax={} specDefaultBytes={}",
                            raygenStack, missStack, hitStack, anyHitStack,
                            raygenStack + Math.max(Math.max(missStack, hitStack), anyHitStack));
                    }

                    int handleSize = limits.shaderGroupHandleSize();
                    int handleAlignment = limits.shaderGroupHandleAlignment();
                    int baseAlignment = limits.shaderGroupBaseAlignment();
                    int stride = alignUp(handleSize, Math.max(handleAlignment, baseAlignment));
                    int groupCount = splitPrimaryPass ? 8 : 7;
                    ByteBuffer shaderHandles = MemoryUtil.memAlloc(handleSize * groupCount);
                    try {
                        VulkanUtils.crashIfFailure(
                            device,
                            KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR(vkDevice, pipeline, 0, groupCount, shaderHandles),
                            "Failed to retrieve ray-tracing shader group handles"
                        );
                        shaderBindingTable = NativeBuffer.createAligned(
                            device,
                            (long)stride * groupCount,
                            KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR
                                | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                            true, baseAlignment
                        );
                        long sbtAddress = shaderBindingTable.deviceAddress();
                        if ((sbtAddress & (baseAlignment - 1L)) != 0L) {
                            throw new IllegalStateException("Shader binding table device address is misaligned");
                        }
                        LOGGER.info("RTest SBT allocation: address=0x{}, baseAlignment={}, stride={}",
                            Long.toHexString(sbtAddress), baseAlignment, stride);
                        try (NativeBuffer.Mapped mapped = shaderBindingTable.map()) {
                            int[] sbtGroupOrder = splitPrimaryPass
                                ? new int[] {0, 1, 2, 5, 3, 4, 6, 7}
                                : new int[] {0, 1, 2, 5, 3, 4, 6};
                            for (int i = 0; i < sbtGroupOrder.length; i++) {
                                MemoryUtil.memCopy(
                                    MemoryUtil.memAddress(shaderHandles) + (long)sbtGroupOrder[i] * handleSize,
                                    MemoryUtil.memAddress(mapped.buffer()) + (long)i * stride,
                                    handleSize
                                );
                            }
                        }
                    } finally {
                        MemoryUtil.memFree(shaderHandles);
                    }

                    // VulkanDevice.createCommandEncoder() returns Minecraft's shared encoder;
                    // this pass owns its command pools/transient memory, so construct a private
                    // encoder before using the explicit destroy() lifecycle below.
                    encoder = new VulkanCommandEncoder(device);
                    if (RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get()) {
                        runRaygenControlProbe(device, encoder, outputBuffer, pipelineLayout, descriptorSet, limits);
                    }
                    RayTracingVulkanPass resources = new RayTracingVulkanPass(
                        device,
                        limits,
                        encoder,
                        sectionBlas,
                        blasCache,
                        dynamicInstances,
                        dynamicSlotCapacity,
                        instanceBuffer,
                        dynamicMotionMetadataBuffer,
                        scratchBuffer,
                        outputBuffer,
                        cameraBuffer,
                        materialBuffer,
                        materialPaletteBuffer,
                        sectionMaterialAddressesBuffer,
                        sectionMaterialCache,
                        sectionLightCache,
                        initialPaletteEntries,
                        lightDataBuffer,
                        pbrBuffer,
                        initialPbrData[0],
                        terrainNodeMetadataBuffer,
                        terrainBlasAddressBuffer,
                        terrainTraversalParamsBuffer,
                        terrainTraversalDescriptorSetLayout,
                        terrainTraversalDescriptorPool,
                        terrainTraversalDescriptorSet,
                        terrainHiZDescriptorSets,
                        terrainTraversalPipelineLayout,
                        terrainTraversalPipeline,
                        terrainTraversalShaderModule,
                        terrainHiZPipeline,
                        terrainHiZShaderModule,
                        terrainTraversalNodeCount,
                        terrainTraversalEnabled,
                        pbrMaterials,
                        geometry,
                        atlasImageView,
                        atlasSampler,
                        itemAtlasImageView,
                        itemAtlasSampler,
                        targetImage,
                        targetImageView,
                        outputFormat,
                        displayWidth,
                        displayHeight,
                        outputWidth,
                        outputHeight,
                        fsr,
                        shaderBindingTable,
                        topLevel,
                        descriptorSetLayout,
                        descriptorPool,
                        descriptorSet,
                        pipelineLayout,
                        pipeline,
                        shaderModules,
                        stride,
                        dynamicFrame,
                        atmosphere,
                        atmosphereCameraBuffer,
                        atmosphereRequested,
                        primaryCacheBuffer
                    );
                    resources.restirPreviousBuffer = restirPreviousBuffer;
                    resources.restirCurrentBuffer = restirCurrentBuffer;
                    resources.restirParamsBuffer = restirParamsBuffer;
                    resources.gpuLightTreeBuilder = lightTreeBuilder;
                    resources.pendingGpuLightTreeBuild = initialPendingGpuLightTree;
                    blasCache.commit(sectionBlas);
                    blasCache.trim(activeKeys);
                    sectionMaterialCache.commit(initialSectionMaterials);
                    sectionMaterialCache.trim(activeKeys);
                    sectionLightCache.commit(initialSectionLights);
                    sectionLightCache.trim(initialSectionLights);
                    encoder = null;
                    return resources;
                }
            } catch (Throwable throwable) {
                if (encoder != null) {
                    try {
                        encoder.destroy();
                    } catch (Throwable cleanupFailure) {
                        // A submit timeout can leave the encoder's transient-memory cursor in
                        // the pre-begin state, so its destroy() may fail before waitIdle().
                        // Explicitly wait before releasing any pass-owned VMA/AS resources.
                        throwable.addSuppressed(cleanupFailure);
                        try {
                            device.graphicsQueue().waitIdle();
                        } catch (Throwable waitFailure) {
                            throwable.addSuppressed(waitFailure);
                        }
                    }
                }
                if (terrainHiZPipeline != 0L) VK10.vkDestroyPipeline(vkDevice, terrainHiZPipeline, null);
                if (terrainTraversalPipeline != 0L) VK10.vkDestroyPipeline(vkDevice, terrainTraversalPipeline, null);
                if (terrainTraversalPipelineLayout != 0L) VK10.vkDestroyPipelineLayout(vkDevice, terrainTraversalPipelineLayout, null);
                if (terrainTraversalDescriptorPool != 0L) VK10.vkDestroyDescriptorPool(vkDevice, terrainTraversalDescriptorPool, null);
                if (terrainTraversalDescriptorSetLayout != 0L) VK10.vkDestroyDescriptorSetLayout(vkDevice, terrainTraversalDescriptorSetLayout, null);
                if (terrainHiZShaderModule != 0L) VK10.vkDestroyShaderModule(vkDevice, terrainHiZShaderModule, null);
                if (terrainTraversalShaderModule != 0L) VK10.vkDestroyShaderModule(vkDevice, terrainTraversalShaderModule, null);
                if (pipeline != 0L) VK10.vkDestroyPipeline(vkDevice, pipeline, null);
                if (pipelineLayout != 0L) VK10.vkDestroyPipelineLayout(vkDevice, pipelineLayout, null);
                if (descriptorPool != 0L) VK10.vkDestroyDescriptorPool(vkDevice, descriptorPool, null);
                if (descriptorSetLayout != 0L) VK10.vkDestroyDescriptorSetLayout(vkDevice, descriptorSetLayout, null);
                for (long shaderModule : shaderModules) if (shaderModule != 0L) VK10.vkDestroyShaderModule(vkDevice, shaderModule, null);
                closeDuringFailure(lightTreeBuilder, throwable);
                closeDuringFailure(topLevel, throwable);
                closeDuringFailure(shaderBindingTable, throwable);
                closeDuringFailure(pbrBuffer, throwable);
                closeDuringFailure(terrainTraversalParamsBuffer, throwable);
                closeDuringFailure(terrainBlasAddressBuffer, throwable);
                closeDuringFailure(terrainNodeMetadataBuffer, throwable);
                closeDuringFailure(lightDataBuffer, throwable);
                closeDuringFailure(sectionMaterialAddressesBuffer, throwable);
                closeDuringFailure(materialPaletteBuffer, throwable);
                closeDuringFailure(materialBuffer, throwable);
                closeDuringFailure(atmosphereCameraBuffer, throwable);
                closeDuringFailure(atmosphere, throwable);
                closeDuringFailure(restirPreviousBuffer, throwable);
                closeDuringFailure(restirCurrentBuffer, throwable);
                closeDuringFailure(restirParamsBuffer, throwable);
                closeDuringFailure(cameraBuffer, throwable);
                closeDuringFailure(primaryCacheBuffer, throwable);
                closeDuringFailure(outputBuffer, throwable);
                closeDuringFailure(scratchBuffer, throwable);
                closeDuringFailure(instanceBuffer, throwable);
                closeDuringFailure(dynamicMotionMetadataBuffer, throwable);
                closeDuringFailure(dynamicInstances, throwable);
                try {
                    blasCache.abort(sectionBlas);
                } catch (Throwable cleanupFailure) {
                    throwable.addSuppressed(cleanupFailure);
                }
                closeDuringFailure(sectionMaterialCache, throwable);
                closeDuringFailure(sectionLightCache, throwable);
                throw throwable;
            }
        }

        private static RayTracingAtmosphere createOptionalAtmosphere(VulkanDevice device, int aerosolDensitySteps) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
                VK12.vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(), properties);
                var limits = properties.limits();
                // Vulkan reports uint32_t limits; Windows drivers may expose UINT32_MAX
                // as -1 through LWJGL. Signed comparisons wrongly disable supported features.
                if (VulkanUnsignedLimit.below(limits.maxImageDimension2D(), 8193)
                    || VulkanUnsignedLimit.below(limits.maxPerStageDescriptorStorageImages(), 27)
                    || VulkanUnsignedLimit.below(limits.maxDescriptorSetStorageImages(), 27)
                    // Includes the pinned medium, sky-CDF metadata and two optional reservoir banks.
                    || VulkanUnsignedLimit.below(limits.maxPerStageDescriptorStorageBuffers(), 10)
                    || VulkanUnsignedLimit.below(limits.maxDescriptorSetStorageBuffers(), 10)
                    || VulkanUnsignedLimit.below(limits.maxDescriptorSetSamplers(), 5 + PLAYER_SKIN_DESCRIPTOR_COUNT)
                    || VulkanUnsignedLimit.below(limits.maxDescriptorSetSampledImages(), 5 + PLAYER_SKIN_DESCRIPTOR_COUNT)
                    || VulkanUnsignedLimit.below(limits.maxPerStageDescriptorUniformBuffers(), 3)
                    || VulkanUnsignedLimit.below(limits.maxDescriptorSetUniformBuffers(), 3)
                    || VulkanUnsignedLimit.below(limits.maxPushConstantsSize(), 128)) {
                    LOGGER.warn("RTest disabled optional Prime atmosphere: maxImageDimension2D={}, "
                            + "storageImages(stage/set)={}/{}, storageBuffers(stage/set)={}/{}, "
                            + "samplers={}, sampledImages={}, uniformBuffers(stage/set)={}/{}, pushConstants={}. "
                            + "Using the non-LUT RT path instead.",
                        limits.maxImageDimension2D(), limits.maxPerStageDescriptorStorageImages(),
                        limits.maxDescriptorSetStorageImages(), limits.maxPerStageDescriptorStorageBuffers(),
                        limits.maxDescriptorSetStorageBuffers(), limits.maxDescriptorSetSamplers(),
                        limits.maxDescriptorSetSampledImages(), limits.maxPerStageDescriptorUniformBuffers(),
                        limits.maxDescriptorSetUniformBuffers(), limits.maxPushConstantsSize());
                    return null;
                }
            }
            try {
                return RayTracingAtmosphere.create(device, aerosolDensitySteps);
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Prime atmosphere initialization failed", failure);
            }
        }

        private static int atmosphereDensitySteps() {
            return Math.round(RayTracingClientConfig.INSTANCE.volumetricFogDensity.get().floatValue()
                * com.rtest.client.atmosphere.AtmosphereSettings.STEPS_PER_UNIT);
        }

        private static com.rtest.client.atmosphere.AtmosphereSettings atmosphereSettings() {
            return new com.rtest.client.atmosphere.AtmosphereSettings(atmosphereDensitySteps(),
                RayTracingClientConfig.INSTANCE.atmosphereAltitudeOffsetMeters.get());
        }

        /** The previous frame has retired before this runs; the complete replacement is fenced. */
        private void updateAtmosphereMedium() {
            if (this.atmosphere == null) return;
            int requested = atmosphereDensitySteps();
            if (requested != this.requestedAtmosphereDensitySteps) {
                this.requestedAtmosphereDensitySteps = requested;
                this.atmosphereDensityChangedAt = System.nanoTime();
            }
            if (requested == this.atmosphereDensitySteps
                || System.nanoTime() - this.atmosphereDensityChangedAt < 500_000_000L) return;

            RayTracingAtmosphere replacement;
            try {
                replacement = RayTracingAtmosphere.create(this.device, requested);
            } catch (RuntimeException failure) {
                if (failure instanceof RayTracingAtmosphere.UnretiredWorkException
                    || failure instanceof RayTracingAtmosphere.DeviceLostException
                    || failure.getSuppressed().length != 0
                    || String.valueOf(failure.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("timed out")) {
                    throw failure;
                }
                LOGGER.error("Atmosphere density rebuild failed; retaining generation {}", this.atmosphereDensitySteps, failure);
                this.atmosphereDensityChangedAt = System.nanoTime();
                return;
            }
            if (requested != atmosphereDensitySteps()) {
                replacement.close();
                return;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var writes = VkWriteDescriptorSet.calloc(9, stack);
                int[] bindings = {27, 28, 31, 32, 33, 34, 35, 36, 37};
                long[] views = {replacement.skyView(), replacement.cameraTransmittanceView(), 0L,
                    replacement.opticalDepthView(), replacement.scatteringSourceView(),
                    replacement.incidentMeanView(), replacement.groundView(), replacement.highView(),
                    replacement.moonSkyView()};
                for (int i = 0; i < bindings.length; i++) {
                    if (bindings[i] == 31) {
                        var info = VkDescriptorBufferInfo.calloc(1, stack)
                            .buffer(replacement.mediumBuffer()).offset(0).range(replacement.mediumSize());
                        writes.get(i).sType$Default().dstSet(this.descriptorSet).dstBinding(31)
                            .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
                    } else {
                        boolean sampled = bindings[i] == 32 || bindings[i] == 33;
                        var info = VkDescriptorImageInfo.calloc(1, stack).imageView(views[i])
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                            .sampler(sampled ? replacement.sampler() : 0L);
                        writes.get(i).sType$Default().dstSet(this.descriptorSet).dstBinding(bindings[i])
                            .descriptorCount(1).descriptorType(sampled ? VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                                : VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(info);
                    }
                }
                VK10.vkUpdateDescriptorSets(this.vkDevice, writes, null);
            } catch (Throwable failure) {
                replacement.close();
                throw failure;
            }
            RayTracingAtmosphere previous = this.atmosphere;
            this.atmosphere = replacement;
            this.atmosphereDensitySteps = requested;
            this.fsr.requestReset();
            previous.close();
            LOGGER.info("Prime atmosphere medium rebuilt: aerosol_density={}", requested / 100.0F);
        }

        boolean matches(VulkanDevice candidateDevice, int renderWidth, int renderHeight,
                        int width, int height, long image, long imageView, GpuFormat format,
                        SceneGeometry geometry, long atlasImageView, long atlasSampler, RtestFsr3 fsr,
                        boolean terrainTraversalEnabled) {
            return this.device == candidateDevice
                && this.fsr.renderWidth() == renderWidth
                && this.fsr.renderHeight() == renderHeight
                && this.displayWidth == width
                && this.displayHeight == height
                && this.targetImage == image
                && this.targetImageView == imageView
                && this.outputFormat == format
                && this.atlasImageView == atlasImageView
                && this.atlasSampler == atlasSampler
                && this.fsr == fsr
                && this.restirPipelineMode == RayTracingRestirShader.requestedMode()
                && this.auditProfile == RayTracingCostAudit.requested()
                && this.atmosphereRequested == RayTracingClientConfig.INSTANCE.primeAtmosphereEnabled.get()
                && this.skyboxTextureEnabled == RayTracingClientConfig.INSTANCE.skyboxTextureEnabled.get()
                // Geometry-owned BLAS/TLAS and GPU traversal metadata are replaced together by
                // updateGeometry(). Do not tear down the RT pipeline and FSR temporal history for
                // every streamed section publication.
                && this.terrainTraversalEnabled == terrainTraversalEnabled;
        }

        boolean usesGeometry(SceneGeometry candidate) {
            return this.geometry == candidate;
        }

        private static int terrainTraversalCapacity(int nodeCount) {
            int capacity = 16;
            while (capacity < nodeCount) {
                if (capacity > Integer.MAX_VALUE / 2) return nodeCount;
                capacity <<= 1;
            }
            return capacity;
        }

        private static List<RayTracingTerrainTraversalAbi.NodeMetadata> buildTerrainTraversalMetadata(
                SceneGeometry geometry) {
            Map<RayTracingTerrainLod.NodeKey, Integer> traversalIndices = new HashMap<>();
            for (int index = 0; index < geometry.sections.size(); index++) {
                traversalIndices.put(geometry.sections.get(index).terrainNodeKey(), index);
            }
            Map<Integer, List<Integer>> traversalChildren = new HashMap<>();
            for (int index = 0; index < geometry.sections.size(); index++) {
                SceneGeometry.SectionGeometry childSection = geometry.sections.get(index);
                RayTracingTerrainLod.NodeKey childKey = childSection.terrainNodeKey();
                // Coarse meshes contain opaque terrain only. Keep transparent, fluid, emissive,
                // and other native-only leaves outside every coarse parent.
                if (childKey.level() == 0 && !childSection.isOpaqueTerrain()) continue;
                RayTracingTerrainLod.NodeKey parent = childKey.parent();
                Integer parentIndex = parent == null ? null : traversalIndices.get(parent);
                if (parentIndex != null) {
                    traversalChildren.computeIfAbsent(parentIndex, ignored -> new ArrayList<>()).add(index);
                }
            }
            List<RayTracingTerrainTraversalAbi.NodeMetadata> traversalNodes =
                new ArrayList<>(geometry.sections.size());
            for (int index = 0; index < geometry.sections.size(); index++) {
                SceneGeometry.SectionGeometry section = geometry.sections.get(index);
                RayTracingTerrainLod.NodeKey nodeKey = section.terrainNodeKey();
                RayTracingTerrainLod.Bounds nodeBounds = RayTracingTerrainLod.boundsFor(nodeKey);
                boolean hierarchyParticipant = nodeKey.level() > 0 || section.isOpaqueTerrain();
                int flags = RayTracingTerrainTraversalAbi.NODE_FLAG_READY
                    | RayTracingTerrainTraversalAbi.NODE_FLAG_RENDERABLE
                    | RayTracingTerrainTraversalAbi.NODE_FLAG_HAS_BLAS;
                Integer parentIndex = !hierarchyParticipant || nodeKey.parent() == null
                    ? null : traversalIndices.get(nodeKey.parent());
                List<Integer> children = traversalChildren.getOrDefault(index, List.of());
                if (children.size() > 1) children.sort(Integer::compare);
                // Shader child links use a contiguous firstChild + bitmask range. A sparse
                // parent remains a conservative leaf instead of claiming a partial child set.
                // A partial child list is not a complete spatial cut. It can happen when the
                // GPU candidate compaction removes distant native leaves; treating the remaining
                // children as complete would mask the parent and leave holes in the missing
                // octants. Descend only when all eight direct octants are resident.
                boolean contiguousChildren = children.size() == 8;
                for (int child = 1; contiguousChildren && child < children.size(); child++) {
                    contiguousChildren = children.get(child) == children.get(0) + child;
                }
                int firstChild = contiguousChildren
                    ? children.get(0) : RayTracingTerrainTraversalAbi.INVALID_INDEX;
                int childMask = contiguousChildren ? (1 << children.size()) - 1 : 0;
                float lodErrorPixels = nodeKey.level() == 0 ? 0.0F : nodeKey.level() * 16.0F;
                traversalNodes.add(new RayTracingTerrainTraversalAbi.NodeMetadata(
                    new RayTracingTerrainTraversalAbi.Bounds(
                        (float)nodeBounds.minX(), (float)nodeBounds.minY(), (float)nodeBounds.minZ(),
                        (float)nodeBounds.maxX(), (float)nodeBounds.maxY(), (float)nodeBounds.maxZ()),
                    parentIndex == null ? RayTracingTerrainTraversalAbi.INVALID_INDEX : parentIndex,
                    firstChild, childMask, nodeKey.level(), index,
                    geometry.materialLayout.baseTriangle(section),
                    section.triangleCount(), flags, lodErrorPixels));
            }
            return traversalNodes;
        }

        private static void writeTerrainTraversalBuffers(
                SceneGeometry geometry,
                List<CachedBlas> sectionBlas,
                List<RayTracingTerrainTraversalAbi.NodeMetadata> traversalNodes,
                NativeBuffer metadataBuffer,
                NativeBuffer addressBuffer) {
            int nodeCount = traversalNodes.size();
            if (nodeCount != geometry.sections.size() || nodeCount != sectionBlas.size()) {
                throw new IllegalStateException("Terrain traversal nodes, geometry, and BLAS arrays diverged");
            }
            ByteBuffer metadata = RayTracingTerrainTraversalAbi.nodeMetadataBuffer(traversalNodes);
            try (NativeBuffer.Mapped mapped = metadataBuffer.map()) {
                ByteBuffer destination = mapped.buffer();
                destination.clear();
                destination.put(metadata);
            }
            try (NativeBuffer.Mapped mapped = addressBuffer.map()) {
                ByteBuffer addresses = mapped.buffer().order(ByteOrder.nativeOrder());
                addresses.clear();
                for (int index = 0; index < nodeCount; index++) {
                    addresses.putLong(sectionBlas.get(index).bottomLevel.deviceAddress);
                }
            }
        }

        private void updateTerrainTraversalBufferDescriptors(
                NativeBuffer metadataBuffer, NativeBuffer addressBuffer) {
            if (!this.terrainTraversalEnabled) return;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                int setCount = 1;
                for (long descriptorSet : this.terrainHiZDescriptorSets) {
                    if (descriptorSet != 0L) setCount++;
                }
                VkDescriptorBufferInfo.Buffer metadataInfo = VkDescriptorBufferInfo.calloc(setCount, stack);
                VkDescriptorBufferInfo.Buffer addressInfo = VkDescriptorBufferInfo.calloc(setCount, stack);
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(setCount * 2, stack);
                int setIndex = 0;
                setIndex = writeTerrainTraversalBufferSet(this.terrainTraversalDescriptorSet,
                    setIndex, metadataInfo, addressInfo, writes, metadataBuffer, addressBuffer);
                for (long descriptorSet : this.terrainHiZDescriptorSets) {
                    if (descriptorSet != 0L) {
                        setIndex = writeTerrainTraversalBufferSet(descriptorSet, setIndex,
                            metadataInfo, addressInfo, writes, metadataBuffer, addressBuffer);
                    }
                }
                VK10.vkUpdateDescriptorSets(this.vkDevice, writes, null);
            }
        }

        private static int writeTerrainTraversalBufferSet(
                long descriptorSet,
                int index,
                VkDescriptorBufferInfo.Buffer metadataInfo,
                VkDescriptorBufferInfo.Buffer addressInfo,
                VkWriteDescriptorSet.Buffer writes,
                NativeBuffer metadataBuffer,
                NativeBuffer addressBuffer) {
            metadataInfo.get(index).buffer(metadataBuffer.buffer).offset(0).range(metadataBuffer.size);
            addressInfo.get(index).buffer(addressBuffer.buffer).offset(0).range(addressBuffer.size);
            writes.get(index * 2).sType$Default().dstSet(descriptorSet).dstBinding(0)
                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(metadataInfo.position(index));
            writes.get(index * 2 + 1).sType$Default().dstSet(descriptorSet).dstBinding(1)
                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(addressInfo.position(index));
            return index + 1;
        }

        /**
         * Replaces only scene-owned buffers and the TLAS. The ray-tracing pipeline, SBT, FSR
         * images and descriptor layouts remain alive, while the BLAS cache reuses unchanged
         * sections. Retire the pending submission here as well as in dispatch(), because geometry
         * publication can close or rewrite buffers before the next dispatch begins.
         */
        void updateGeometry(SceneGeometry nextGeometry, BlasCache blasCache) {
            this.dispatchTiming.reset();
            waitForPreviousFrame(this.dispatchTiming);
            long startNanos = System.nanoTime();
            if (this.usesGeometry(nextGeometry)) {
                return;
            }
            long blasAcquireNanos = 0, sceneBuffersNanos = 0, materialNanos = 0;
            long lightUploadNanos = 0, descriptorsNanos = 0, phaseStart = 0;
            int previousSectionCount = this.sectionBlas.size();
            boolean fullTemporalReset = this.geometry.revision() != nextGeometry.revision();
            List<CachedBlas> nextBlas = new ArrayList<>();
            List<CachedSectionMaterial> nextSectionMaterials = new ArrayList<>(nextGeometry.sections.size());
            List<CachedSectionLight> nextSectionLights = List.of();
            Set<SectionKey> activeKeys = new HashSet<>();
            NativeBuffer nextInstance = null;
            NativeBuffer nextMaterial = null;
            NativeBuffer nextSectionMaterialAddresses = null;
            NativeBuffer nextLightData = null;
            NativeBuffer nextPbr = null;
            NativeBuffer nextTerrainNodeMetadata = this.terrainNodeMetadataBuffer;
            NativeBuffer nextTerrainBlasAddresses = this.terrainBlasAddressBuffer;
            AccelerationStructure nextTopLevel = null;
            NativeBuffer nextScratch = null;
            boolean reuseTopLevel = false;
            boolean reuseInstance = false;
            boolean reuseScratch = false;
            boolean reuseMaterial = false;
            boolean reuseSectionMaterialAddresses = false;
            boolean reuseLightData = false;
            boolean reuseLightAllocation = false;
            boolean nextPendingGpuLightTreeBuild = false;
            boolean reusePbr = false;
            boolean incrementalMaterialWrite = false;
            boolean dynamicMaterialRangesReset = false;
            boolean materialWriteMayHaveChanged = false;
            boolean reuseTerrainTraversalBuffers = true;
            RtResourceRollback rollback = new RtResourceRollback();
            int nextTerrainTraversalNodeCount = this.terrainTraversalNodeCount;
            int nextTerrainTraversalNodeCapacity = this.terrainTraversalNodeCapacity;
            try {
                int geometryUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
                    | KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
                phaseStart = System.nanoTime();
                for (SceneGeometry.SectionGeometry section : nextGeometry.sections) {
                    CachedBlas cached = blasCache.acquire(this.device, section);
                    nextBlas.add(cached);
                    activeKeys.add(cached.key);
                }
                validateUniqueBlasKeys(nextBlas);
                blasAcquireNanos = System.nanoTime() - phaseStart;
                phaseStart = System.nanoTime();
                List<RayTracingTerrainTraversalAbi.NodeMetadata> nextTerrainTraversalMetadata = null;
                if (this.terrainTraversalEnabled) {
                    nextTerrainTraversalMetadata = buildTerrainTraversalMetadata(nextGeometry);
                    nextTerrainTraversalNodeCount = nextTerrainTraversalMetadata.size();
                    if (nextTerrainTraversalNodeCount != nextGeometry.sections.size()) {
                        throw new IllegalStateException("Terrain traversal metadata count differs from scene geometry");
                    }
                    if (nextTerrainTraversalNodeCount > nextTerrainTraversalNodeCapacity) {
                        nextTerrainTraversalNodeCapacity = terrainTraversalCapacity(nextTerrainTraversalNodeCount);
                        NativeBuffer grownMetadata = NativeBuffer.create(this.device,
                            (long)nextTerrainTraversalNodeCapacity
                                * RayTracingTerrainTraversalAbi.NODE_METADATA_BYTES,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                        try {
                            NativeBuffer grownAddresses = NativeBuffer.create(this.device,
                                (long)nextTerrainTraversalNodeCapacity * Long.BYTES,
                                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                            nextTerrainNodeMetadata = grownMetadata;
                            nextTerrainBlasAddresses = grownAddresses;
                        } catch (Throwable allocationFailure) {
                            RtResourceRollback.attempt(allocationFailure, grownMetadata::close);
                            throw allocationFailure;
                        }
                        reuseTerrainTraversalBuffers = false;
                    }
                }
                int requiredInstanceCount = nextBlas.size() + this.dynamicSlotCapacity;
                reuseTopLevel = requiredInstanceCount <= this.topLevel.primitiveCount;
                int nextTopLevelCapacity = reuseTopLevel ? this.topLevel.primitiveCount
                    : tlasInstanceCapacity(requiredInstanceCount,
                        this.accelerationLimits.maxInstanceCount());
                long requiredInstanceSize = (long)nextTopLevelCapacity
                    * VkAccelerationStructureInstanceKHR.SIZEOF;
                reuseInstance = requiredInstanceSize <= this.instanceBuffer.size;
                nextInstance = reuseInstance
                    ? this.instanceBuffer
                    : NativeBuffer.create(this.device, requiredInstanceSize, geometryUsage, true);
                if (reuseInstance) {
                    rollback.before(() -> {
                        writeInstanceBuffer(this.instanceBuffer, this.geometry, this.sectionBlas,
                            this.dynamicSlotCapacity, this.topLevel.primitiveCount);
                        // Static inputs are restored, dynamic slots were zeroed. Force re-emission
                        // and a fence-protected TLAS rebuild before any old-geometry trace.
                        this.topLevelUpdatePending = this.topLevelUpdatePending || this.topLevelBuilt;
                        this.topLevelBuilt = false;
                    });
                }
                if (reuseInstance) {
                    writeInstanceBufferIncremental(nextInstance, this.geometry, this.sectionBlas,
                        nextGeometry, nextBlas, this.dynamicSlotCapacity, nextTopLevelCapacity,
                        reuseTopLevel);
                } else {
                    writeInstanceBuffer(nextInstance, nextGeometry, nextBlas,
                        this.dynamicSlotCapacity, nextTopLevelCapacity);
                }
                nextTopLevel = reuseTopLevel
                    ? this.topLevel
                    : AccelerationStructure.createTopLevel(this.device, nextInstance, nextTopLevelCapacity);
                long scratchSize = nextTopLevel.scratchSize;
                for (CachedBlas cached : nextBlas) {
                    scratchSize = Math.max(scratchSize, cached.bottomLevel.scratchSize);
                }
                for (DynamicCachedBlas cached : dynamicInstances.blases()) {
                    scratchSize = Math.max(scratchSize, cached.bottomLevel.scratchSize);
                }
                long scratchAlignment = Math.max(1L, this.accelerationLimits.minScratchAlignment());
                scratchSize = Math.max(scratchSize, requiredStaticBatchScratch(nextBlas, scratchAlignment));
                long requiredScratchBufferSize = VulkanAccelerationResources.scratchBufferSize(scratchSize, scratchAlignment);
                reuseScratch = reuseTopLevel && requiredScratchBufferSize <= this.scratchBuffer.size;
                nextScratch = reuseScratch
                    ? this.scratchBuffer
                    : NativeBuffer.create(
                        this.device,
                        requiredScratchBufferSize,
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                        false);
                sceneBuffersNanos = System.nanoTime() - phaseStart;
                phaseStart = System.nanoTime();
                for (SceneGeometry.SectionGeometry section : nextGeometry.sections) {
                    nextSectionMaterials.add(this.sectionMaterialCache.acquire(this.device, section));
                }
                long nextMaterialFloatCount = RayTracingMaterialBuffer.dynamicOnlyMaterialFloatCount(dynamicSlotCapacity);
                reuseMaterial = nextMaterialFloatCount * Float.BYTES <= this.materialBuffer.size;
                nextMaterial = reuseMaterial
                    ? this.materialBuffer
                    : NativeBuffer.create(this.device,
                        RayTracingMaterialBuffer.allocationBytes(nextMaterialFloatCount * Float.BYTES, this.materialBuffer.size),
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                incrementalMaterialWrite = reuseMaterial;
                dynamicMaterialRangesReset = !reuseMaterial;
                if (!reuseMaterial) {
                    RayTracingMaterialBuffer.writeDynamicOnlyBuffer(nextMaterial, dynamicSlotCapacity);
                }
                long requiredAddrBytes = Math.max(64L, (long)nextSectionMaterials.size() * Long.BYTES);
                reuseSectionMaterialAddresses = requiredAddrBytes <= this.sectionMaterialAddressesBuffer.size;
                nextSectionMaterialAddresses = reuseSectionMaterialAddresses
                    ? this.sectionMaterialAddressesBuffer
                    : NativeBuffer.create(this.device,
                        RayTracingMaterialBuffer.allocationBytes(requiredAddrBytes, this.sectionMaterialAddressesBuffer.size),
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                writeSectionMaterialAddresses(nextSectionMaterialAddresses, nextSectionMaterials);
                ensureMaterialPaletteUploaded();
                materialNanos = System.nanoTime() - phaseStart;
                phaseStart = System.nanoTime();
                nextSectionLights = this.sectionLightCache.acquireForTree(this.device, nextGeometry.lightTree);
                int[] nextLightWords = nextGeometry.lightTree.words();
                reuseLightData = java.util.Arrays.equals(this.geometry.lightTree.words(), nextLightWords);
                nextPendingGpuLightTreeBuild = reuseLightData
                    ? this.pendingGpuLightTreeBuild
                    : nextGeometry.lightTree.gpuBuild();
                reuseLightAllocation = reuseLightData
                    || (long)nextLightWords.length * Integer.BYTES <= this.lightDataBuffer.size;
                if (reuseLightAllocation) {
                    nextLightData = this.lightDataBuffer;
                    if (!reuseLightData) {
                        if (!this.geometry.lightTree.gpuBuild() && !nextGeometry.lightTree.gpuBuild()) {
                            // Register rollback before any in-place write, including partially failed uploads.
                            rollback.before(() -> {
                                try (NativeBuffer.Mapped mapped = this.lightDataBuffer.map()) {
                                    RayTracingMaterialBuffer.writeChangedLightWords(mapped,
                                        nextLightWords, this.geometry.lightTree.words());
                                }
                            });
                            try (NativeBuffer.Mapped mapped = nextLightData.map()) {
                                RayTracingMaterialBuffer.writeChangedLightWords(mapped,
                                    this.geometry.lightTree.words(), nextLightWords);
                            }
                        } else {
                            boolean prevPendingGpuLightTreeBuild = this.pendingGpuLightTreeBuild;
                            rollback.before(() -> {
                                this.pendingGpuLightTreeBuild = prevPendingGpuLightTreeBuild;
                                try (NativeBuffer.Mapped mapped = this.lightDataBuffer.map()) {
                                    RayTracingMaterialBuffer.writeLightData(mapped, this.geometry.lightTree);
                                }
                            });
                            try (NativeBuffer.Mapped mapped = nextLightData.map()) {
                                RayTracingMaterialBuffer.writeLightData(mapped, nextGeometry.lightTree);
                            }
                        }
                    }
                } else {
                    nextLightData = uploadLightDataBuffer(
                        this.device, nextGeometry.lightTree, this.lightDataBuffer.size);
                }
                if (nextPendingGpuLightTreeBuild && !reuseLightData) {
                    if (this.gpuLightTreeBuilder == null) {
                        this.gpuLightTreeBuilder = new GpuLightTreeBuilder(this.device);
                    }
                    if (this.gpuLightTreeBuilder.disabled) {
                        this.gpuLightTreeBuilder.writeCpuFallback(nextLightData, nextGeometry.lightTree);
                        nextPendingGpuLightTreeBuild = false;
                    }
                }
                if (this.pbrMaterials == null) {
                    int[] nextPbrData = nextGeometry.pbrData;
                    // Capacity alone is not content equality. Keep changed immutable snapshots
                    // in a new allocation so a failed publication leaves old PBR bytes intact.
                    reusePbr = java.util.Arrays.equals(this.geometry.pbrData, nextPbrData);
                    nextPbr = reusePbr ? this.pbrBuffer : uploadIntBuffer(this.device, nextPbrData,
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
                } else {
                    // Dynamic PBR uses a fixed host-visible SSBO. Geometry replacement must not
                    // rebuild its payload or replace binding 5; newly discovered maps are applied
                    // by synchronizePbrMaterials() as append-only writes.
                    reusePbr = true;
                    nextPbr = this.pbrBuffer;
                }
                lightUploadNanos = System.nanoTime() - phaseStart;
                phaseStart = System.nanoTime();
                long pbrRange = nextPbr.size;
                rollback.before(() -> updateSceneDescriptors(this.topLevel, this.materialBuffer,
                    this.sectionMaterialAddressesBuffer,
                    this.lightDataBuffer, this.pbrBuffer,
                    RayTracingMaterialBuffer.dynamicOnlyMaterialFloatCount(this.dynamicSlotCapacity) * Float.BYTES,
                    this.pbrBuffer.size, this.pbrMaterials == null));
                updateSceneDescriptors(nextTopLevel, nextMaterial, nextSectionMaterialAddresses,
                    nextLightData, nextPbr,
                    nextMaterialFloatCount * Float.BYTES, pbrRange,
                    this.pbrMaterials == null);
                if (nextTerrainTraversalMetadata != null) {
                    if (reuseTerrainTraversalBuffers) {
                        rollback.before(() -> writeTerrainTraversalBuffers(this.geometry, this.sectionBlas,
                            buildTerrainTraversalMetadata(this.geometry),
                            this.terrainNodeMetadataBuffer, this.terrainBlasAddressBuffer));
                    }
                    writeTerrainTraversalBuffers(nextGeometry, nextBlas, nextTerrainTraversalMetadata,
                        nextTerrainNodeMetadata, nextTerrainBlasAddresses);
                    rollback.before(() -> updateTerrainTraversalBufferDescriptors(
                        this.terrainNodeMetadataBuffer, this.terrainBlasAddressBuffer));
                    updateTerrainTraversalBufferDescriptors(nextTerrainNodeMetadata, nextTerrainBlasAddresses);
                }
            } catch (Throwable throwable) {
                // Reused allocations are written in place only after the previous submission's
                // fence retired. If descriptor or another replacement step fails afterwards,
                // restore the old static snapshot before leaving the published pass untouched.
                // A base-changing full write may have disturbed old dynamic rows; mark them
                // pending so the next old-geometry dispatch repopulates active slots.
                if (dynamicMaterialRangesReset && nextMaterial == this.materialBuffer) {
                    this.dynamicInstances.markMaterialWritePending();
                }
                if (materialWriteMayHaveChanged && nextMaterial == this.materialBuffer) {
                    try {
                        if (incrementalMaterialWrite) {
                            writeChangedSectionMaterials(nextMaterial, this.geometry, nextGeometry, true);
                        } else {
                            restoreStaticMaterialData(nextMaterial, this.geometry);
                        }
                    } catch (Throwable restoreFailure) {
                        throwable.addSuppressed(restoreFailure);
                    }
                }
                // Undo bindings and partially written reused inputs before destroying candidates.
                // Every cleanup is attempted even if another restore/destroy throws.
                rollback.restore(throwable);
                if (nextTopLevel != null && !reuseTopLevel) RtResourceRollback.attempt(throwable, nextTopLevel::close);
                if (nextPbr != null && !reusePbr) RtResourceRollback.attempt(throwable, nextPbr::close);
                if (nextLightData != null && !reuseLightAllocation) RtResourceRollback.attempt(throwable, nextLightData::close);
                if (nextSectionMaterialAddresses != null && !reuseSectionMaterialAddresses) RtResourceRollback.attempt(throwable, nextSectionMaterialAddresses::close);
                if (nextMaterial != null && !reuseMaterial) RtResourceRollback.attempt(throwable, nextMaterial::close);
                if (nextScratch != null && !reuseScratch) RtResourceRollback.attempt(throwable, nextScratch::close);
                if (nextInstance != null && !reuseInstance) RtResourceRollback.attempt(throwable, nextInstance::close);
                if (!reuseTerrainTraversalBuffers) {
                    if (nextTerrainBlasAddresses != null) RtResourceRollback.attempt(throwable, nextTerrainBlasAddresses::close);
                    if (nextTerrainNodeMetadata != null) RtResourceRollback.attempt(throwable, nextTerrainNodeMetadata::close);
                }
                RtResourceRollback.attempt(throwable, () -> this.sectionMaterialCache.abort(nextSectionMaterials));
                final List<CachedSectionLight> abortSectionLights = nextSectionLights;
                RtResourceRollback.attempt(throwable, () -> this.sectionLightCache.abort(abortSectionLights));
                RtResourceRollback.attempt(throwable, () -> blasCache.abort(nextBlas));
                throw throwable;
            }

            descriptorsNanos = System.nanoTime() - phaseStart;
            // Publish BLAS candidates only after every replacement buffer and descriptor update
            // succeeded. This keeps the old TLAS inputs valid on any failure path.
            blasCache.commit(nextBlas);
            blasCache.trim(activeKeys);
            this.sectionMaterialCache.commit(nextSectionMaterials);
            this.sectionMaterialCache.trim(activeKeys);
            this.sectionLightCache.commit(nextSectionLights);
            this.sectionLightCache.trim(nextSectionLights);
            AccelerationStructure oldTopLevel = this.topLevel;
            NativeBuffer oldInstance = this.instanceBuffer;
            NativeBuffer oldScratch = this.scratchBuffer;
            NativeBuffer oldMaterial = this.materialBuffer;
            NativeBuffer oldSectionMaterialAddresses = this.sectionMaterialAddressesBuffer;
            NativeBuffer oldLightData = this.lightDataBuffer;
            NativeBuffer oldPbr = this.pbrBuffer;
            NativeBuffer oldTerrainNodeMetadata = this.terrainNodeMetadataBuffer;
            NativeBuffer oldTerrainBlasAddresses = this.terrainBlasAddressBuffer;
            this.sectionBlas.clear();
            this.sectionBlas.addAll(nextBlas);
            this.instanceBuffer = nextInstance;
            this.scratchBuffer = nextScratch;
            this.materialBuffer = nextMaterial;
            this.sectionMaterialAddressesBuffer = nextSectionMaterialAddresses;
            this.lightDataBuffer = nextLightData;
            this.pendingGpuLightTreeBuild = nextPendingGpuLightTreeBuild;
            this.pbrBuffer = nextPbr;
            this.terrainNodeMetadataBuffer = nextTerrainNodeMetadata;
            this.terrainBlasAddressBuffer = nextTerrainBlasAddresses;
            this.terrainTraversalNodeCount = nextTerrainTraversalNodeCount;
            this.terrainTraversalNodeCapacity = nextTerrainTraversalNodeCapacity;
            // Reusing dynamic PBR storage does not upload newly captured maps. Advance its
            // cursor only in synchronizePbrMaterials(), after that batch has been flushed.
            if (this.pbrMaterials == null) this.pbrMapCount = nextGeometry.pbrData[0];
            this.topLevel = nextTopLevel;
            if (reuseTopLevel) {
                this.topLevel.rebindInputBuffer(nextInstance);
                // Publication can replace the BLAS referenced by a slot, including the
                // dummy BLAS in unused slots. Reuse storage, but build fresh references.
                this.topLevelUpdatePending = false;
            } else {
                this.topLevelUpdatePending = false;
            }
            // A seed-only suffix does not reference old emitters or primitives. Preserve
            // its full seed domain across incremental publication in the same coordinates
            // and scene generation. DI additionally needs identical emitter/PDF data.
            boolean sameRestirDomain = this.geometry.revision() == nextGeometry.revision()
                && Double.doubleToRawLongBits(this.geometry.originX) == Double.doubleToRawLongBits(nextGeometry.originX)
                && Double.doubleToRawLongBits(this.geometry.originY) == Double.doubleToRawLongBits(nextGeometry.originY)
                && Double.doubleToRawLongBits(this.geometry.originZ) == Double.doubleToRawLongBits(nextGeometry.originZ);
            this.restirHistoryReadyMask &= sameRestirDomain
                ? RestirLayout.SUFFIX | (reuseLightData ? RestirLayout.DIRECT : 0) : 0;
            this.geometry = nextGeometry;
            this.topLevelBuilt = false;
            // Only a new allocation or a shifted base initialized/cleared the dynamic ranges.
            // Both incremental writes and full static fallbacks with a stable base preserve
            // their old contents, so retain the prior pending state instead of forcing a
            // redundant dynamic material upload.
            if (dynamicMaterialRangesReset) this.dynamicInstances.markMaterialWritePending();
            // Changed emitter data invalidate DI above, but not all image/suffix history.
            // Incremental streaming keeps the scene reset revision: depth/normal reprojection
            // rejects disocclusions and NRD's anti-lag handles changing illumination.
            // Keep entity-local invalidation when its material ranges had to be reinitialized.
            if (fullTemporalReset || dynamicMaterialRangesReset) {
                this.dynamicInstances.markHistoryResetPending();
            }
            if (fullTemporalReset) this.fsr.requestReset();
            if (!reuseTopLevel) {
                oldTopLevel.close();
            }
            if (!reuseInstance) {
                oldInstance.close();
            }
            if (!reuseScratch) {
                oldScratch.close();
            }
            if (!reuseMaterial) {
                oldMaterial.close();
            }
            if (!reuseSectionMaterialAddresses) {
                oldSectionMaterialAddresses.close();
            }
            if (!reuseLightAllocation) {
                oldLightData.close();
            }
            if (!reusePbr) {
                oldPbr.close();
            }
            if (!reuseTerrainTraversalBuffers) {
                oldTerrainNodeMetadata.close();
                oldTerrainBlasAddresses.close();
            }
            LOGGER.info(
                "RTest geometry publish: oldSections={}, newSections={}, reuseTopLevel={}, rebuildInstanceBuffer={}, rebuildMaterialBuffer={}, reuseLightData={}, incrementalMaterialWrite={}, temporalReset={}, resetReason={}, duration={} ms, blas_acquire_ms={}, scene_buffers_ms={}, material_write_ms={}, light_pbr_upload_ms={}, descriptors_ms={}, retire_ms={}, material_capacity_bytes={}, material_live_bytes={}, reuseLightAllocation={}, light_capacity_bytes={}",
                previousSectionCount, nextBlas.size(), reuseTopLevel, !reuseInstance, !reuseMaterial,
                reuseLightData,
                incrementalMaterialWrite, fullTemporalReset,
                fullTemporalReset ? TemporalResetReason.FULL_SCENE_REVISION
                    : TemporalResetReason.PRESERVE_INCREMENTAL_HISTORY,
                (System.nanoTime() - startNanos) / 1_000_000L,
                formatGpuMs(blasAcquireNanos / 1_000_000.0), formatGpuMs(sceneBuffersNanos / 1_000_000.0),
                formatGpuMs(materialNanos / 1_000_000.0), formatGpuMs(lightUploadNanos / 1_000_000.0),
                formatGpuMs(descriptorsNanos / 1_000_000.0), formatGpuMs((System.nanoTime() - phaseStart - descriptorsNanos) / 1_000_000.0),
                this.sectionMaterialCache.totalAllocatedBytes() + this.materialBuffer.size,
                this.sectionMaterialCache.totalAllocatedBytes(),
                reuseLightAllocation, this.lightDataBuffer.size);
        }

        private void updateLivingEntityTextureDescriptors(DynamicEntityGeometry.Frame frame) {
            long[] nextViews = this.livingEntityTextureViewsScratch;
            long[] nextSamplers = this.livingEntityTextureSamplersScratch;
            PlayerSkinBinding fallback = resolvePlayerSkinBinding(null);
            java.util.Arrays.fill(nextViews, fallback.view());
            java.util.Arrays.fill(nextSamplers, fallback.sampler());
            for (Map.Entry<Integer, Identifier> entry : frame.livingTextureSlots().entrySet()) {
                int slot = entry.getKey();
                if (slot > 0 && slot < PLAYER_SKIN_DESCRIPTOR_COUNT) {
                    LivingEntityGeometryAdapter.TextureBinding prepared = LivingEntityGeometryAdapter.textureBinding(slot);
                    PlayerSkinBinding binding = prepared == null
                        ? resolvePlayerSkinBinding(entry.getValue())
                        : new PlayerSkinBinding(prepared.view(), prepared.sampler());
                    nextViews[slot] = binding.view();
                    nextSamplers[slot] = binding.sampler();
                }
            }
            if (java.util.Arrays.equals(this.livingEntityTextureViews, nextViews)
                && java.util.Arrays.equals(this.livingEntityTextureSamplers, nextSamplers)) {
                return;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(
                    PLAYER_SKIN_DESCRIPTOR_COUNT, stack);
                for (int slot = 0; slot < PLAYER_SKIN_DESCRIPTOR_COUNT; slot++) {
                    infos.get(slot).sampler(nextSamplers[slot]).imageView(nextViews[slot])
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                }
                VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
                write.get(0).sType$Default().dstSet(this.descriptorSet).dstBinding(17)
                    .descriptorCount(PLAYER_SKIN_DESCRIPTOR_COUNT)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(infos);
                VK10.vkUpdateDescriptorSets(this.vkDevice, write, null);
            }
            System.arraycopy(nextViews, 0, this.livingEntityTextureViews, 0, PLAYER_SKIN_DESCRIPTOR_COUNT);
            System.arraycopy(nextSamplers, 0, this.livingEntityTextureSamplers, 0, PLAYER_SKIN_DESCRIPTOR_COUNT);
        }

        private static long[] resolveTextureHandles(Identifier texturePath, long fallbackView, long fallbackSampler) {
            try {
                AbstractTexture texture = Minecraft.getInstance().getTextureManager().getTexture(texturePath);
                GpuTextureView view = texture.getTextureView();
                GpuSampler sampler = texture.getSampler();
                if (view instanceof VulkanGpuTextureView vulkanView && !vulkanView.isClosed()
                    && sampler instanceof VulkanGpuSampler vulkanSampler) {
                    LOGGER.info("RTest item atlas binding resolved: view={}, sampler={}",
                        vulkanView.vkImageView(), vulkanSampler.vkSampler());
                    return new long[] {vulkanView.vkImageView(), vulkanSampler.vkSampler()};
                }
            } catch (RuntimeException ignored) {
                // Atlas loading may still be in progress during the first RT pass.
            }
            LOGGER.warn("RTest item atlas binding fell back to block atlas: view={}, sampler={}",
                fallbackView, fallbackSampler);
            return new long[] {fallbackView, fallbackSampler};
        }

        private PlayerSkinBinding resolvePlayerSkinBinding(Identifier texturePath) {
            Identifier lookupPath = texturePath != null
                ? texturePath : MissingTextureAtlasSprite.getLocation();
            try {
                AbstractTexture texture = Minecraft.getInstance().getTextureManager().getTexture(lookupPath);
                GpuTextureView view = texture.getTextureView();
                GpuSampler sampler = texture.getSampler();
                if (view instanceof VulkanGpuTextureView vulkanView && !vulkanView.isClosed()
                    && sampler instanceof VulkanGpuSampler vulkanSampler) {
                    return new PlayerSkinBinding(vulkanView.vkImageView(), vulkanSampler.vkSampler());
                }
            } catch (RuntimeException ignored) {
                // The vanilla skin may still be downloading or a resource reload may be in
                // progress. Keep the atlas fallback and retry next frame.
            }
            return new PlayerSkinBinding(this.atlasImageView, this.atlasSampler);
        }

        private record PlayerSkinBinding(long view, long sampler) {
        }

        private boolean updateDynamicInstances(DynamicEntityGeometry.Frame frame,
                                               boolean forceInstanceWrite) {
            updateLivingEntityTextureDescriptors(frame);
            boolean tlasChanged;
            try {
                tlasChanged = this.dynamicInstances.update(
                    frame,
                    forceInstanceWrite,
                    this.device,
                    this.accelerationLimits,
                    this.geometry,
                    this.sectionBlas.size(),
                    this.sectionBlas.get(0).bottomLevel.deviceAddress,
                    this.instanceBuffer,
                    this.dynamicMotionMetadataBuffer,
                    this.materialBuffer,
                    this.scratchBuffer,
                    this.dispatchTimingFrame
                );
            } finally {
                // The updater publishes a replacement before retiring the previous allocation,
                // including when a later upload in the same frame throws.
                this.scratchBuffer = this.dynamicInstances.scratchBuffer();
            }
            representedBlockEntities = this.dynamicInstances.representedBlockEntities();
            ensureMaterialPaletteUploaded();
            return tlasChanged;
        }

        private void ensureMaterialPaletteUploaded() {
            MaterialPalette palette = MaterialPalette.global();
            int targetCount = palette.entryCount();
            if (targetCount <= this.uploadedPaletteEntries) return;
            long requiredBytes = Math.max(64L * 1024L,
                (long)targetCount * MaterialPalette.PALETTE_FLOATS_PER_ENTRY * Float.BYTES);
            if (requiredBytes > this.materialPaletteBuffer.size) {
                NativeBuffer nextPalette = NativeBuffer.create(
                    this.device,
                    MaterialPalette.allocationBytes(requiredBytes, this.materialPaletteBuffer.size),
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    true
                );
                try {
                    try (NativeBuffer.Mapped mapped = nextPalette.map()) {
                        mapped.flushOnlyWrittenRanges();
                        var dst = mapped.buffer().duplicate()
                            .order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
                        palette.copyRange(0, targetCount, dst);
                        mapped.flushOnlyRange(0L,
                            (long)targetCount * MaterialPalette.PALETTE_FLOATS_PER_ENTRY * Float.BYTES);
                    }
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        VkDescriptorBufferInfo.Buffer paletteInfo = VkDescriptorBufferInfo.calloc(1, stack)
                            .buffer(nextPalette.buffer).offset(0).range(nextPalette.size);
                        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(1, stack);
                        writes.get(0).sType$Default().dstSet(this.descriptorSet).dstBinding(46)
                            .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .pBufferInfo(paletteInfo);
                        VK10.vkUpdateDescriptorSets(this.vkDevice, writes, null);
                    }
                } catch (Throwable failure) {
                    RtResourceRollback.attempt(failure, nextPalette::close);
                    throw failure;
                }
                this.retiredPaletteBuffers.add(this.materialPaletteBuffer);
                this.materialPaletteBuffer = nextPalette;
            } else {
                try (NativeBuffer.Mapped mapped = this.materialPaletteBuffer.map()) {
                    mapped.flushOnlyWrittenRanges();
                    var dst = mapped.buffer().duplicate()
                        .order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
                    palette.copyRange(this.uploadedPaletteEntries, targetCount, dst);
                    long byteOffset = (long)this.uploadedPaletteEntries * MaterialPalette.PALETTE_FLOATS_PER_ENTRY * Float.BYTES;
                    long byteLength = (long)(targetCount - this.uploadedPaletteEntries)
                        * MaterialPalette.PALETTE_FLOATS_PER_ENTRY * Float.BYTES;
                    mapped.flushOnlyRange(byteOffset, byteLength);
                }
            }
            this.uploadedPaletteEntries = targetCount;
        }

        private static void writeInstanceBufferIncremental(
            NativeBuffer buffer,
            SceneGeometry oldGeometry,
            List<CachedBlas> oldBlas,
            SceneGeometry nextGeometry,
            List<CachedBlas> nextBlas,
            int dynamicSlotCapacity,
            int instanceCapacity,
            boolean reuseTopLevel
        ) {
            boolean sameOrigin = Double.doubleToRawLongBits(oldGeometry.originX)
                    == Double.doubleToRawLongBits(nextGeometry.originX)
                && Double.doubleToRawLongBits(oldGeometry.originY)
                    == Double.doubleToRawLongBits(nextGeometry.originY)
                && Double.doubleToRawLongBits(oldGeometry.originZ)
                    == Double.doubleToRawLongBits(nextGeometry.originZ);
            if (!sameOrigin || !reuseTopLevel) {
                writeInstanceBuffer(buffer, nextGeometry, nextBlas, dynamicSlotCapacity, instanceCapacity);
                return;
            }
            int minimumCapacity = nextBlas.size() + dynamicSlotCapacity;
            if (instanceCapacity < minimumCapacity) {
                throw new IllegalArgumentException("TLAS input capacity is smaller than its live instances");
            }
            try (NativeBuffer.Mapped mapped = buffer.map()) {
                mapped.flushOnlyWrittenRanges();
                long address = MemoryUtil.memAddress(mapped.buffer());
                long stride = VkAccelerationStructureInstanceKHR.SIZEOF;
                for (int i = 0; i < nextBlas.size(); i++) {
                    SceneGeometry.SectionGeometry nextSection = nextGeometry.sections.get(i);
                    CachedBlas nextCached = nextBlas.get(i);
                    if (i < oldBlas.size()) {
                        SceneGeometry.SectionGeometry oldSection = oldGeometry.sections.get(i);
                        CachedBlas oldCached = oldBlas.get(i);
                        if (oldCached == nextCached && oldSection == nextSection
                                && oldGeometry.materialLayout.baseTriangle(oldSection)
                                    == nextGeometry.materialLayout.baseTriangle(nextSection)) {
                            continue;
                        }
                    }
                    VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                        address + (long)i * stride);
                    writeStaticSectionInstance(instance, nextGeometry, nextSection, nextCached);
                    mapped.flushOnlyRange((long)i * stride, stride);
                }
                boolean tailUnchanged = oldBlas.size() == nextBlas.size()
                    && !oldBlas.isEmpty() && !nextBlas.isEmpty()
                    && oldBlas.get(0) == nextBlas.get(0);
                if (!tailUnchanged) {
                    long dummyAddress = nextBlas.get(0).bottomLevel.deviceAddress;
                    for (int slot = 0; slot < dynamicSlotCapacity; slot++) {
                        int index = nextBlas.size() + slot;
                        VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                            address + (long)index * stride);
                        writeUntracedInstance(instance, dummyAddress);
                    }
                    for (int slot = minimumCapacity; slot < instanceCapacity; slot++) {
                        VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                            address + (long)slot * stride);
                        writeUntracedInstance(instance, dummyAddress);
                    }
                    mapped.flushOnlyRange((long)nextBlas.size() * stride,
                        (long)(instanceCapacity - nextBlas.size()) * stride);
                }
            }
        }

        private static void writeStaticSectionInstance(
            VkAccelerationStructureInstanceKHR instance,
            SceneGeometry geometry,
            SceneGeometry.SectionGeometry section,
            CachedBlas cached
        ) {
            instance.transform(transform -> {
                FloatBuffer matrix = transform.matrix();
                matrix.put(0, 1.0F).put(1, 0.0F).put(2, 0.0F)
                    .put(3, (float)(section.originX - geometry.originX));
                matrix.put(4, 0.0F).put(5, 1.0F).put(6, 0.0F)
                    .put(7, (float)(section.originY - geometry.originY));
                matrix.put(8, 0.0F).put(9, 0.0F).put(10, 1.0F)
                    .put(11, (float)(section.originZ - geometry.originZ));
            });
            instance.instanceCustomIndex(geometry.materialLayout.baseTriangle(section));
            instance.mask(DynamicTlasInstanceWriter.ALL_RAY_MASK);
            instance.instanceShaderBindingTableRecordOffset(0);
            instance.flags(KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR);
            instance.accelerationStructureReference(cached.bottomLevel.deviceAddress);
        }

        private static void writeInstanceBuffer(
            NativeBuffer buffer,
            SceneGeometry geometry,
            List<CachedBlas> sectionBlas,
            int dynamicSlotCapacity,
            int instanceCapacity
        ) {
            int minimumCapacity = sectionBlas.size() + dynamicSlotCapacity;
            if (instanceCapacity < minimumCapacity) {
                throw new IllegalArgumentException("TLAS input capacity is smaller than its live instances");
            }
            try (NativeBuffer.Mapped mapped = buffer.map()) {
                long address = MemoryUtil.memAddress(mapped.buffer());
                for (int i = 0; i < sectionBlas.size(); i++) {
                    SceneGeometry.SectionGeometry section = geometry.sections.get(i);
                    CachedBlas cached = sectionBlas.get(i);
                    VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                        address + (long)i * VkAccelerationStructureInstanceKHR.SIZEOF);
                    writeStaticSectionInstance(instance, geometry, section, cached);
                }
                long dummyAddress = sectionBlas.get(0).bottomLevel.deviceAddress;
                for (int slot = 0; slot < dynamicSlotCapacity; slot++) {
                    VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                        address + (long)(sectionBlas.size() + slot) * VkAccelerationStructureInstanceKHR.SIZEOF);
                    writeUntracedInstance(instance, dummyAddress);
                }
                for (int slot = minimumCapacity; slot < instanceCapacity; slot++) {
                    VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                        address + (long)slot * VkAccelerationStructureInstanceKHR.SIZEOF);
                    writeUntracedInstance(instance, dummyAddress);
                }
            }
        }

        private static void writeUntracedInstance(
            VkAccelerationStructureInstanceKHR instance, long dummyBlasAddress
        ) {
            instance.transform(transform -> {
                FloatBuffer matrix = transform.matrix();
                matrix.put(0, 1.0F).put(1, 0.0F).put(2, 0.0F).put(3, 0.0F);
                matrix.put(4, 0.0F).put(5, 1.0F).put(6, 0.0F).put(7, 0.0F);
                matrix.put(8, 0.0F).put(9, 0.0F).put(10, 1.0F).put(11, 0.0F);
            });
            instance.mask(DynamicTlasInstanceWriter.UNTRACED_INSTANCE_MASK)
                .instanceCustomIndex(0).instanceShaderBindingTableRecordOffset(0)
                .flags(KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR)
                .accelerationStructureReference(dummyBlasAddress);
        }

        private static NativeBuffer uploadLightDataBuffer(VulkanDevice device, RayTracingLightTree.Data data,
                                                          long previousSize) {
            NativeBuffer buffer = NativeBuffer.create(device,
                RayTracingMaterialBuffer.allocationBytes((long)data.words().length * Integer.BYTES, previousSize),
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
            try {
                try (NativeBuffer.Mapped mapped = buffer.map()) {
                    RayTracingMaterialBuffer.writeLightData(mapped, data);
                }
                return buffer;
            } catch (Throwable throwable) {
                RtResourceRollback.attempt(throwable, buffer::close);
                throw throwable;
            }
        }

        private static NativeBuffer uploadIntBuffer(VulkanDevice device, int[] values, int usage) {
            NativeBuffer buffer = NativeBuffer.create(device, (long)values.length * Integer.BYTES, usage, true);
            try {
                try (NativeBuffer.Mapped mapped = buffer.map()) {
                    mapped.buffer().asIntBuffer().put(values);
                }
                return buffer;
            } catch (Throwable throwable) {
                buffer.close();
                throw throwable;
            }
        }

        private static void writeSectionMaterialAddresses(
            NativeBuffer buffer,
            List<CachedSectionMaterial> materials
        ) {
            try (NativeBuffer.Mapped mapped = buffer.map()) {
                long byteLength = Math.max(8L, (long)materials.size() * Long.BYTES);
                mapped.flushOnlyWrittenRanges();
                mapped.flushOnlyRange(0L, Math.min(byteLength, buffer.size));
                var dst = mapped.buffer().duplicate().order(java.nio.ByteOrder.nativeOrder()).asLongBuffer();
                for (CachedSectionMaterial entry : materials) {
                    dst.put(entry.deviceAddress);
                }
            }
        }

        private void updateSceneDescriptors(
            AccelerationStructure nextTopLevel,
            NativeBuffer nextMaterial,
            NativeBuffer nextSectionMaterialAddresses,
            NativeBuffer nextLightData,
            NativeBuffer nextPbr,
            long materialRange,
            long pbrRange,
            boolean updatePbrDescriptor
        ) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkWriteDescriptorSetAccelerationStructureKHR accelerationInfo =
                    VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                        .sType$Default().pAccelerationStructures(stack.longs(nextTopLevel.handle));
                VkDescriptorBufferInfo.Buffer materialInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(nextMaterial.buffer).offset(0).range(materialRange);
                VkDescriptorBufferInfo.Buffer sectionMatAddrInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(nextSectionMaterialAddresses.buffer).offset(0).range(nextSectionMaterialAddresses.size);
                VkDescriptorBufferInfo.Buffer lightDataInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(nextLightData.buffer).offset(0).range(nextLightData.size);
                VkDescriptorBufferInfo.Buffer pbrInfo = updatePbrDescriptor
                    ? VkDescriptorBufferInfo.calloc(1, stack).buffer(nextPbr.buffer).offset(0).range(pbrRange)
                    : null;
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(updatePbrDescriptor ? 5 : 4, stack);
                writes.get(0).sType$Default().pNext(accelerationInfo).dstSet(this.descriptorSet)
                    .dstBinding(0).descriptorCount(1)
                    .descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
                writes.get(1).sType$Default().dstSet(this.descriptorSet).dstBinding(3).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(materialInfo);
                writes.get(2).sType$Default().dstSet(this.descriptorSet).dstBinding(26).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(lightDataInfo);
                writes.get(3).sType$Default().dstSet(this.descriptorSet).dstBinding(47).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(sectionMatAddrInfo);
                if (updatePbrDescriptor) {
                    writes.get(4).sType$Default().dstSet(this.descriptorSet).dstBinding(5).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(pbrInfo);
                }
                VK10.vkUpdateDescriptorSets(this.vkDevice, writes, null);
            }
        }

        private RtestFsrCamera cameraState(Camera camera) {
            var forward = camera.forwardVector();
            var left = camera.leftVector();
            var up = camera.upVector();
            float aspect = (float)this.displayWidth / (float)this.displayHeight;
            float tanHalfFov = (float)Math.tan(Math.toRadians(camera.getFov()) * 0.5);
            var position = camera.position();
            Matrix4f viewRotation = camera.getViewRotationMatrix(new Matrix4f());
            Matrix4f viewProjection = camera.getViewRotationProjectionMatrix(new Matrix4f());
            Matrix4f projection = new Matrix4f(viewProjection)
                .mul(new Matrix4f(viewRotation).invert());
            Matrix4f inverseViewProjection = new Matrix4f(viewProjection).invert();
            return new RtestFsrCamera(
                1.0F / (tanHalfFov * aspect),
                1.0F / tanHalfFov,
                position.x, position.y, position.z,
                forward.x(), forward.y(), forward.z(),
                -left.x(), -left.y(), -left.z(),
                up.x(), up.y(), up.z(),
                projection, viewRotation, inverseViewProjection);
        }

        private void updateCamera(ClientLevel level, Camera camera, RtestFsr3Upscaler.FrameToken token,
                                  RtestFsrCamera currentCamera) {
            int currentFrame = frameIndex++;
            RtestFsrCamera previous = previousFsrCamera == null ? currentCamera : previousFsrCamera;
            RtestFsrSettings.Jitter jitter = token.jitter();
            RayTracingClientConfig config = RayTracingClientConfig.INSTANCE;
            float sunIntensity = config.sunIntensity.get().floatValue();
            boolean sunDaylightIntensityEnabled = config.sunDaylightIntensityEnabled.get();
            float sunDaylightPeakIntensity = config.sunDaylightPeakIntensity.get().floatValue();
            float skyLightLevel = level.environmentAttributes().getDimensionValue(EnvironmentAttributes.SKY_LIGHT_LEVEL);
            float effectiveSunIntensity = SkyboxOpacityCurve.resolveSunIntensity(sunDaylightIntensityEnabled,
                sunIntensity, sunDaylightPeakIntensity, skyLightLevel);
            float sunAngularRadiusDegrees = config.sunAngularRadiusDegrees.get().floatValue();
            int sunShadowSamples = config.sunShadowSamples.get();
            int pbrPackedMode = config.pbrPackedMode();
            float pbrNormalStrength = config.pbrNormalStrength.get().floatValue();
            float pbrEmissionStrength = config.pbrEmissionStrength.get().floatValue();
            float emissionScale = config.emissionScale.get().floatValue();
            float pbrWetnessStrength = config.pbrWetnessStrength.get().floatValue();
            float pbrParallaxDepth = config.pbrParallaxDepth.get().floatValue();
            int pbrParallaxFlags = config.pbrParallaxFlags() | (config.skyImportanceSamplingEnabled.get() ? 8 : 0)
                | (config.skyCdfHardwareEnabled.get() ? 16 : 0)
                | (config.nrdEntityEnabled.get() ? 32 : 0);
            boolean volumetricLightingEnabled = config.volumetricLightingEnabled.get();
            float volumetricLightingStrength = config.volumetricLightingStrength.get().floatValue();
            float volumetricFogDensity = config.volumetricFogDensity.get().floatValue();
            int atmosphereAltitudeOffsetMeters = config.atmosphereAltitudeOffsetMeters.get();
            int volumetricLightingQuality = config.volumetricLightingQuality.get();
            float skyboxTextureOpacity = config.skyboxTextureOpacity.get().floatValue();
            boolean skyboxDaylightOpacityEnabled = config.skyboxDaylightOpacityEnabled.get();
            boolean moonEnabled = config.moonEnabled.get();
            this.aerialPerspectiveEnabled = this.atmosphere != null
                && level.dimensionType().hasSkyLight()
                && volumetricLightingEnabled
                && volumetricLightingStrength > 1.0e-4f;
            if (this.lastPbrPackedMode != pbrPackedMode
                || Float.compare(this.lastPbrNormalStrength, pbrNormalStrength) != 0
                || Float.compare(this.lastPbrEmissionStrength, pbrEmissionStrength) != 0
                || Float.compare(this.lastEmissionScale, emissionScale) != 0
                || Float.compare(this.lastPbrWetnessStrength, pbrWetnessStrength) != 0
                || Float.compare(this.lastPbrParallaxDepth, pbrParallaxDepth) != 0
                || this.lastPbrParallaxFlags != pbrParallaxFlags
                || this.lastVolumetricLightingEnabled != volumetricLightingEnabled
                || Float.compare(this.lastVolumetricLightingStrength, volumetricLightingStrength) != 0
                || Float.compare(this.lastVolumetricFogDensity, volumetricFogDensity) != 0
                || this.lastAtmosphereAltitudeOffsetMeters != atmosphereAltitudeOffsetMeters
                || this.lastVolumetricLightingQuality != volumetricLightingQuality
                || Float.compare(this.lastSkyboxTextureOpacity, skyboxTextureOpacity) != 0
                || this.lastSkyboxDaylightOpacityEnabled != skyboxDaylightOpacityEnabled
                || this.lastMoonEnabled != moonEnabled
                || Float.compare(this.lastSunIntensity, sunIntensity) != 0
                || this.lastSunDaylightIntensityEnabled != sunDaylightIntensityEnabled
                || Float.compare(this.lastSunDaylightPeakIntensity, sunDaylightPeakIntensity) != 0
                || Float.compare(this.lastSunAngularRadiusDegrees, sunAngularRadiusDegrees) != 0
                || this.lastSunShadowSamples != sunShadowSamples) {
                // Material interpretation changes invalidate temporal samples just like a
                // geometry replacement; otherwise the old BRDF leaks into the new PBR mode.
                this.fsr.requestReset();
                this.lastPbrPackedMode = pbrPackedMode;
                this.lastPbrNormalStrength = pbrNormalStrength;
                this.lastPbrEmissionStrength = pbrEmissionStrength;
                this.lastEmissionScale = emissionScale;
                this.lastPbrWetnessStrength = pbrWetnessStrength;
                this.lastPbrParallaxDepth = pbrParallaxDepth;
                this.lastPbrParallaxFlags = pbrParallaxFlags;
                this.lastVolumetricLightingEnabled = volumetricLightingEnabled;
                this.lastVolumetricLightingStrength = volumetricLightingStrength;
                this.lastVolumetricFogDensity = volumetricFogDensity;
                this.lastAtmosphereAltitudeOffsetMeters = atmosphereAltitudeOffsetMeters;
                this.lastVolumetricLightingQuality = volumetricLightingQuality;
                this.lastSkyboxTextureOpacity = skyboxTextureOpacity;
                this.lastSkyboxDaylightOpacityEnabled = skyboxDaylightOpacityEnabled;
                this.lastMoonEnabled = moonEnabled;
                this.lastSunIntensity = sunIntensity;
                this.lastSunDaylightIntensityEnabled = sunDaylightIntensityEnabled;
                this.lastSunDaylightPeakIntensity = sunDaylightPeakIntensity;
                this.lastSunAngularRadiusDegrees = sunAngularRadiusDegrees;
                this.lastSunShadowSamples = sunShadowSamples;
                LOGGER.info("RTest volumetric lighting config: enabled={}, strength={}, fogDensity={}, quality={}",
                    volumetricLightingEnabled, volumetricLightingStrength, volumetricFogDensity,
                    volumetricLightingQuality);
            }
            try (NativeBuffer.Mapped mapped = cameraBuffer.map()) {
                ByteBuffer buffer = mapped.buffer();
                Vector3d position = new Vector3d(currentCamera.x(), currentCamera.y(), currentCamera.z());
                Vector3f forward = new Vector3f(
                    currentCamera.forwardX(), currentCamera.forwardY(), currentCamera.forwardZ());
                Vector3f left = new Vector3f(
                    -currentCamera.rightX(), -currentCamera.rightY(), -currentCamera.rightZ());
                Vector3f up = new Vector3f(
                    currentCamera.upX(), currentCamera.upY(), currentCamera.upZ());
                float aspect = currentCamera.projectionM11() / currentCamera.projectionM00();
                float tanHalfFov = 1.0F / currentCamera.projectionM11();
                BlockPos cameraBlock = BlockPos.containing(position.x, position.y, position.z);
                var cameraFluid = level.getFluidState(cameraBlock);
                boolean cameraInWater = cameraFluid.is(net.minecraft.tags.FluidTags.WATER)
                    && position.y - cameraBlock.getY() < cameraFluid.getHeight(level, cameraBlock);
                long liveClockTicks = Math.floorMod(level.getOverworldClockTime(), 24000L);
                float liveRain = Math.max(0.0F, Math.min(1.0F, level.getRainLevel(1.0F)));
                float liveThunder = Math.max(0.0F, Math.min(1.0F, level.getThunderLevel(1.0F)));
                OfflineRenderController.Environment environment = OfflineRenderController.environment(
                    liveClockTicks, liveRain, liveThunder);
                long clockTicks = environment.clockTicks();
                float configuredSunOffset = RayTracingClientConfig.INSTANCE.sunAngleOffset.get().floatValue();
                if (sunClockLevel != level || sunClockTicks != clockTicks
                    || Float.compare(sunClockOffset, configuredSunOffset) != 0) {
                    // EnvironmentAttributeSystem is invalidated by ClientLevel.tick;
                    // this cache makes the 20 TPS contract explicit for the RT path.
                    synchronizedSunAngle = (float)Math.toRadians(
                        level.environmentAttributes().getValue(EnvironmentAttributes.SUN_ANGLE, cameraBlock)
                            + configuredSunOffset
                    );
                    sunClockLevel = level;
                    sunClockTicks = clockTicks;
                    sunClockOffset = configuredSunOffset;
                }
                float sunAngle = synchronizedSunAngle;
                float rain = environment.rain();
                float thunder = environment.thunder();
                float sunAzimuth = (float)Math.toRadians(
                    RayTracingClientConfig.INSTANCE.sunAzimuthOffset.get().floatValue());
                float sunHeight = (float)Math.cos(sunAngle);
                float daylight = Math.max(0.0F, Math.min(1.0F, (sunHeight + 0.12F) / 0.30F));
                daylight = daylight * daylight * (3.0F - 2.0F * daylight);
                if (!level.dimensionType().hasSkyLight()) {
                    daylight = 0.0F;
                }
                float night = 1.0F - daylight;
                long nowNanos = System.nanoTime();
                float weatherDt = this.lastWeatherStepNanos == 0L ? 0.016F
                    : Math.clamp((nowNanos - this.lastWeatherStepNanos) * 1.0e-9F, 0.0F, 0.25F);
                this.lastWeatherStepNanos = nowNanos;
                float lightningTrigger = 0.0F;
                if (thunder > 0.01F) {
                    for (var entity : level.entitiesForRendering()) {
                        if (entity instanceof net.minecraft.world.entity.LightningBolt) {
                            lightningTrigger = 1.0F;
                            break;
                        }
                    }
                }
                var biome = level.getBiome(cameraBlock).value();
                float biomeTemp = biome.getBaseTemperature();
                float biomeHumidity = biome.hasPrecipitation() ? 0.65F : 0.15F;
                var cfg = RayTracingClientConfig.INSTANCE;
                this.currentWeatherState = this.weatherSolver.step(
                    rain, thunder, sunHeight, daylight, biomeHumidity, biomeTemp,
                    OfflineRenderController.active() ? 0.0F : weatherDt, lightningTrigger,
                    cfg.cloudCoverage.get().floatValue(),
                    cfg.cloudDensity.get().floatValue(),
                    cfg.cloudBaseY.get().floatValue(),
                    cfg.cloudThickness.get().floatValue());
                this.fsr.setWeather(rain, thunder, this.currentWeatherState);
                float moonAngle = (float)Math.toRadians(level.environmentAttributes().getValue(
                    EnvironmentAttributes.MOON_ANGLE, cameraBlock) + configuredSunOffset);
                float moonHorizontal = (float)Math.sin(moonAngle);
                float moonDirectionX = -moonHorizontal * (float)Math.cos(sunAzimuth);
                float moonDirectionY = (float)Math.cos(moonAngle);
                float moonDirectionZ = moonHorizontal * (float)Math.sin(sunAzimuth);
                int moonPhase = level.dimensionType().hasSkyLight()
                    ? level.environmentAttributes().getValue(EnvironmentAttributes.MOON_PHASE, cameraBlock).index()
                    : 4;
                this.currentMoonSkyActive = moonEnabled && level.dimensionType().hasSkyLight()
                    && this.lastMoonIntensity > 0.0F && moonPhase != 4;
                float moonPhaseToken = this.currentMoonSkyActive
                    ? moonPhase + 1.0F + this.lastMoonIntensity * 0.25F : 0.0F;
                this.currentMoonDirectionY = moonDirectionY;
                this.fsr.setMoon(moonDirectionX, moonDirectionY, moonDirectionZ,
                    this.currentMoonSkyActive ? this.lastMoonIntensity : 0.0F);
                float timeOfDay = clockTicks / 24000.0F;
                buffer.putFloat(0, (float)(position.x - geometry.originX));
                buffer.putFloat(4, (float)(position.y - geometry.originY));
                buffer.putFloat(8, (float)(position.z - geometry.originZ));
                // Spare origin.w/environment.w/jitter.zw: moon xyz and phase+1+intensity/4.
                // Preserve the 304-byte camera layout; zero phase token disables the moon.
                buffer.putFloat(12, moonDirectionX);
                buffer.putFloat(16, forward.x()).putFloat(20, forward.y()).putFloat(24, forward.z()).putFloat(28, (float)Math.toRadians(sunAngularRadiusDegrees));
                buffer.putFloat(32, -left.x()).putFloat(36, -left.y()).putFloat(40, -left.z()).putFloat(44, sunShadowSamples);
                buffer.putFloat(48, up.x()).putFloat(52, up.y()).putFloat(56, up.z())
                    .putFloat(60, OfflineRenderController.active() ? 8 : RayTracingClientConfig.INSTANCE.giSamplingEighths.get());
                buffer.putFloat(64, tanHalfFov).putFloat(68, aspect)
                    // parameters.z carries the RT diagnostic view selector; it is never used to
                    // scale physical path throughput.
                    .putFloat(72, RayTracingClientConfig.INSTANCE.debugView.get())
                    .putFloat(76, RayTracingClientConfig.INSTANCE.giBounces.get());
                int traceRadiusChunks = geometry.renderDistanceChunks;
                if (Boolean.TRUE.equals(RayTracingClientConfig.INSTANCE.terrainLodEnabled.get())) {
                    traceRadiusChunks = Math.max(traceRadiusChunks,
                        RayTracingClientConfig.INSTANCE.terrainLodFarRadiusChunks.get());
                }
                float maxTraceDistance = (float)((traceRadiusChunks + 2) * 16.0 * Math.sqrt(2.0));
                // Minecraft's SkyRenderer rotates the sun quad to the world-space direction
                // (-sin(angle), cos(angle), 0) before the optional azimuth turn. Keep this sign
                // identical for direct-light sampling, shadow rays, the RT sun disk and NRD's
                // history key; mirroring the horizontal component makes light and shadows appear
                // on opposite sides of the scene.
                float sunHorizontal = (float)Math.sin(sunAngle);
                this.currentSunDirectionX = -sunHorizontal * (float)Math.cos(sunAzimuth);
                this.currentSunDirectionY = (float)Math.cos(sunAngle);
                this.currentSunDirectionZ = sunHorizontal * (float)Math.sin(sunAzimuth);
                buffer.putFloat(80, this.currentSunDirectionX)
                    .putFloat(84, this.currentSunDirectionY)
                    .putFloat(88, this.currentSunDirectionZ)
                    .putFloat(92, maxTraceDistance);
                this.currentSunIntensity = effectiveSunIntensity;
                buffer.putFloat(96, effectiveSunIntensity)
                    .putFloat(100, RayTracingClientConfig.INSTANCE.shadowStrength.get().floatValue())
                    // settings.z carries the optional Prime-inspired aerial volume strength;
                    // zero keeps the shader path completely dormant without changing the UBO ABI.
                    .putFloat(104, RayTracingClientConfig.INSTANCE.volumetricLightingEnabled.get()
                        ? RayTracingClientConfig.INSTANCE.volumetricLightingStrength.get().floatValue()
                        : 0.0F)
                    // settings.w carries the atmosphere quality tier: 1=performance,
                    // 2=balanced, 3=quality.
                    .putFloat(108, RayTracingClientConfig.INSTANCE.volumetricLightingQuality.get());
                // environment.x remains the legacy RGB fog input. In physical mode the same
                // user control builds a new medium generation instead of scaling final color.
                // environment.y/z carry the authored sun and ambient color temperatures (Kelvin).
                buffer.putFloat(112, RayTracingClientConfig.INSTANCE.volumetricFogDensity.get().floatValue())
                    .putFloat(116, RayTracingClientConfig.INSTANCE.sunColorTemperature.get().floatValue())
                    .putFloat(120, RayTracingClientConfig.INSTANCE.ambientColorTemperature.get().floatValue())
                    .putFloat(124, moonDirectionY);
                // random.w carries the Minecraft game tick for animated PBR companion maps;
                // render-frame jitter remains in the dedicated jitter fields below.
                buffer.putFloat(128, Float.intBitsToFloat(currentFrame))
                    .putFloat(132, Float.intBitsToFloat(0x243f6a88))
                    .putFloat(136, jitter.x())
                    .putFloat(140, Float.intBitsToFloat((int)level.getGameTime()));
                putCameraState(buffer, 144, previous, geometry);
                buffer.putFloat(224, jitter.x()).putFloat(228, jitter.y())
                    .putFloat(232, moonDirectionZ).putFloat(236, moonPhaseToken);
                // x=time of day, y=rain, z=thunder, w=night factor.
                buffer.putFloat(240, timeOfDay).putFloat(244, rain)
                    .putFloat(248, thunder).putFloat(252, night);
                int dynamicMaterialStart = Math.toIntExact(dynamicMaterialBase(geometry));
                // beginFrame resolved this mode before the camera upload, so the shader
                // never writes guides for a different consumer than this frame schedules.
                buffer.putFloat(256, dynamicMaterialStart)
                    .putFloat(260, DYNAMIC_SLOT_MATERIAL_TRIANGLES)
                    .putFloat(264, dynamicSlotCapacity)
                    .putFloat(268, this.fsr.denoiserMode().shaderSignal());
                // x packs format in the low byte and feature flags above it; y normal strength;
                // z authored emission multiplier; w rain wetness strength.
                buffer.putFloat(272, pbrPackedMode)
                    .putFloat(276, pbrNormalStrength)
                    .putFloat(280, pbrEmissionStrength);
                buffer.putFloat(284, pbrWetnessStrength);
                // y carries the area-light radiance calibration. Keeping it separate from
                // pbrSettings.z lets authored emissive pixels illuminate the room at the same
                // scale as vanilla block lights without increasing the visible lamp surface.
                buffer.putFloat(288, pbrParallaxDepth)
                    .putFloat(292, emissionScale)
                    // Legacy PNG sampling flag; atmosphere LUT is independent.
                    .putFloat(296, this.skyboxTextureEnabled ? 1.0F : 0.0F)
                    .putFloat(300, pbrParallaxFlags | (cameraInWater ? 4 : 0));
                updateFlashlightState(level, camera, forward, left, up);
                buffer.putFloat(304, (float) (this.flashlightWorldX - geometry.originX))
                    .putFloat(308, (float) (this.flashlightWorldY - geometry.originY))
                    .putFloat(312, (float) (this.flashlightWorldZ - geometry.originZ))
                    .putFloat(316, this.flashlightIntensity);
                buffer.putFloat(320, this.flashlightDirX)
                    .putFloat(324, this.flashlightDirY)
                    .putFloat(328, this.flashlightDirZ)
                    .putFloat(332, this.flashlightPackedCones);
                buffer.putFloat(336, this.flashlightColorR)
                    .putFloat(340, this.flashlightColorG)
                    .putFloat(344, this.flashlightColorB)
                    .putFloat(348, this.flashlightRange);
            }
            if (this.atmosphere != null) {
                this.atmosphereEyeRadiusKm = com.rtest.client.atmosphere.AtmosphereCoordinates.eyeRadiusKm(
                    currentCamera.y(), atmosphereSettings());
                // Read unquantized dimension sky brightness, not a block/player light sample.
                // Daily/weather changes must not repeatedly reset NRD/FSR histories.
                float effectiveSkyboxTextureOpacity = SkyboxOpacityCurve.resolveOpacity(
                    skyboxDaylightOpacityEnabled, skyboxTextureOpacity, skyLightLevel, level.getOverworldClockTime());
                boolean cloudShadowActive = Boolean.TRUE.equals(RayTracingClientConfig.INSTANCE.cloudEnabled.get());
                float cloudKh = cloudShadowActive ? 1.0F : 0.0F;
                float cloudOriginX = (float) currentCamera.x();
                float cloudOriginZ = (float) currentCamera.z();
                com.rtest.client.atmosphere.WeatherState ws = this.currentWeatherState;
                try (NativeBuffer.Mapped mapped = this.atmosphereCameraBuffer.map()) {
                    mapped.buffer().putFloat(0, this.atmosphereEyeRadiusKm)
                        .putFloat(4, effectiveSkyboxTextureOpacity)
                        .putFloat(8, RayTracingClientConfig.INSTANCE.volumetricShadowSamples.get())
                        .putFloat(12, level.dimensionType().hasSkyLight() ? 1.0F : 0.0F)
                        .putFloat(16, cloudOriginX)
                        .putFloat(20, cloudOriginZ)
                        .putFloat(24, cloudKh)
                        .putFloat(28, ws.cloudMidY())
                        .putFloat(32, ws.sunDirectAtten())
                        .putFloat(36, ws.skyDesaturation())
                        .putFloat(40, ws.overcastLift())
                        .putFloat(44, ws.lightningFlash())
                        .putFloat(48, ws.rainMistDensity())
                        .putFloat(52, ws.rainMistHeightFalloff())
                        .putFloat(56, ws.wetness())
                        .putFloat(60, ws.overcast());
                }
            }
            updateTerrainTraversalCamera(currentCamera);
            previousFsrCamera = currentCamera;
        }

        private void updateFlashlightState(
            ClientLevel level,
            Camera camera,
            Vector3f cameraForward,
            Vector3f cameraLeft,
            Vector3f cameraUp
        ) {
            long now = System.nanoTime();
            float dt = this.flashlightLastNanos == 0L
                ? (1.0F / 60.0F)
                : Math.clamp((now - this.flashlightLastNanos) * 1.0e-9F, 0.001F, 0.1F);
            this.flashlightLastNanos = now;

            RayTracingClientConfig cfg = RayTracingClientConfig.INSTANCE;
            boolean enabled = Boolean.TRUE.equals(cfg.flashlightEnabled.get());
            boolean alwaysOn = "always".equalsIgnoreCase(cfg.flashlightMode.get());
            LocalPlayer player = Minecraft.getInstance().player;
            boolean mainHand = player != null && player.getMainHandItem().is(Items.ENDER_EYE);
            boolean offHand = player != null && !mainHand && player.getOffhandItem().is(Items.ENDER_EYE);
            boolean active = enabled && player != null && (alwaysOn || mainHand || offHand);

            float peakIntensity = Math.clamp(cfg.flashlightIntensity.get().floatValue(), 1.0F, 120.0F);
            float range = Math.clamp(cfg.flashlightRange.get().floatValue(), 8.0F, 160.0F);
            float innerDeg = Math.clamp(cfg.flashlightInnerAngle.get().floatValue(), 3.0F, 40.0F);
            float outerDeg = Math.clamp(cfg.flashlightOuterAngle.get().floatValue(), innerDeg + 2.0F, 72.0F);
            float cosInner = (float) Math.cos(Math.toRadians(innerDeg));
            float cosOuter = (float) Math.cos(Math.toRadians(outerDeg));
            this.flashlightPackedCones = Float.intBitsToFloat(
                (Math.round(Math.clamp(cosInner, 0.0F, 1.0F) * 65535.0F) & 0xFFFF)
                | ((Math.round(Math.clamp(cosOuter, 0.0F, 1.0F) * 65535.0F) & 0xFFFF) << 16));
            this.flashlightRange = range;
            updateFlashlightColorFromKelvin(cfg.flashlightColorTemperature.get().floatValue());

            float targetIntensity = active ? peakIntensity : 0.0F;
            float fadeAlpha = 1.0F - (float) Math.exp(-dt * 14.0F);
            this.flashlightIntensity += (targetIntensity - this.flashlightIntensity) * fadeAlpha;
            float volScale = Math.clamp(cfg.flashlightVolumetricStrength.get().floatValue(), 0.0F, 3.0F);
            if (!active && this.flashlightIntensity < 0.02F) {
                this.flashlightIntensity = 0.0F;
                this.flashlightVolumetricIntensity = 0.0F;
                this.flashlightDirInitialized = false;
                return;
            }
            this.flashlightVolumetricIntensity = this.flashlightIntensity * volScale;
            if (player == null) {
                this.flashlightIntensity = 0.0F;
                this.flashlightVolumetricIntensity = 0.0F;
                this.flashlightDirInitialized = false;
                return;
            }

            // Determine hand side (+1 right, -1 left) respecting the player's main-arm preference.
            boolean rightMain = player.getMainArm() == HumanoidArm.RIGHT;
            float handSide = (mainHand || alwaysOn) ? (rightMain ? 1.0F : -1.0F) : (rightMain ? -1.0F : 1.0F);

            // Anchor from eye + hand offset. In third-person (F5), anchor to the player entity so
            // the character visibly casts the flashlight beam rather than the detached camera.
            double eyeX;
            double eyeY;
            double eyeZ;
            float targetDirX;
            float targetDirY;
            float targetDirZ;
            float rightX;
            float rightY;
            float rightZ;
            float upX;
            float upY;
            float upZ;
            if (camera.isDetached()) {
                float partialTick = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(true);
                Vec3 playerEye = player.getEyePosition(partialTick);
                Vec3 playerLook = player.getViewVector(partialTick).normalize();
                eyeX = playerEye.x;
                eyeY = playerEye.y;
                eyeZ = playerEye.z;
                targetDirX = (float) playerLook.x;
                targetDirY = (float) playerLook.y;
                targetDirZ = (float) playerLook.z;
                Vector3f r = new Vector3f(targetDirX, targetDirY, targetDirZ).cross(0.0F, 1.0F, 0.0F);
                if (r.lengthSquared() < 1.0e-5F) {
                    r.set(1.0F, 0.0F, 0.0F);
                } else {
                    r.normalize();
                }
                Vector3f u = new Vector3f(r).cross(targetDirX, targetDirY, targetDirZ).normalize();
                rightX = r.x;
                rightY = r.y;
                rightZ = r.z;
                upX = u.x;
                upY = u.y;
                upZ = u.z;
            } else {
                Vec3 camPos = camera.position();
                eyeX = camPos.x;
                eyeY = camPos.y;
                eyeZ = camPos.z;
                targetDirX = cameraForward.x();
                targetDirY = cameraForward.y();
                targetDirZ = cameraForward.z();
                rightX = -cameraLeft.x();
                rightY = -cameraLeft.y();
                rightZ = -cameraLeft.z();
                upX = cameraUp.x();
                upY = cameraUp.y();
                upZ = cameraUp.z();
            }

            // Smooth handheld aim inertia so fast turns feel natural and grounded.
            float inertia = Math.clamp(cfg.flashlightInertia.get().floatValue(), 0.0F, 2.0F);
            if (!this.flashlightDirInitialized || inertia <= 0.01F) {
                this.flashlightDirX = targetDirX;
                this.flashlightDirY = targetDirY;
                this.flashlightDirZ = targetDirZ;
                this.flashlightDirInitialized = true;
            } else {
                float responsiveness = 18.0F / inertia;
                float aimAlpha = 1.0F - (float) Math.exp(-dt * responsiveness);
                float dx = this.flashlightDirX + (targetDirX - this.flashlightDirX) * aimAlpha;
                float dy = this.flashlightDirY + (targetDirY - this.flashlightDirY) * aimAlpha;
                float dz = this.flashlightDirZ + (targetDirZ - this.flashlightDirZ) * aimAlpha;
                float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len > 1.0e-5F) {
                    this.flashlightDirX = dx / len;
                    this.flashlightDirY = dy / len;
                    this.flashlightDirZ = dz / len;
                }
            }

            // Hand-offset position (right/left, slightly down & forward) for grounded parallax shadows.
            float handScale = Math.clamp(cfg.flashlightHandOffset.get().floatValue(), 0.0F, 2.0F);
            float sideOffset = 0.28F * handSide * handScale;
            float downOffset = -0.22F * handScale;
            float forwardOffset = 0.24F * Math.max(handScale, 0.35F);
            Vec3 eyeVec = new Vec3(eyeX, eyeY, eyeZ);
            Vec3 desiredHand = new Vec3(
                eyeX + rightX * sideOffset + upX * downOffset + targetDirX * forwardOffset,
                eyeY + rightY * sideOffset + upY * downOffset + targetDirY * forwardOffset,
                eyeZ + rightZ * sideOffset + upZ * downOffset + targetDirZ * forwardOffset
            );
            // Pull back before solid geometry so the emitter never clips inside walls.
            HitResult clip = level.clip(new ClipContext(
                eyeVec, desiredHand, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            if (clip.getType() == HitResult.Type.BLOCK) {
                Vec3 hit = clip.getLocation();
                this.flashlightWorldX = (float) (eyeX + (hit.x - eyeX) * 0.72);
                this.flashlightWorldY = (float) (eyeY + (hit.y - eyeY) * 0.72);
                this.flashlightWorldZ = (float) (eyeZ + (hit.z - eyeZ) * 0.72);
            } else {
                this.flashlightWorldX = (float) desiredHand.x;
                this.flashlightWorldY = (float) desiredHand.y;
                this.flashlightWorldZ = (float) desiredHand.z;
            }
        }

        private void updateFlashlightColorFromKelvin(float kelvin) {
            float t = Math.clamp(kelvin, 2000.0F, 12000.0F) / 100.0F;
            double r;
            double g;
            double b;
            if (t <= 66.0) {
                r = 255.0;
                g = 99.4708025861 * Math.log(t) - 161.1195681661;
                b = t <= 19.0 ? 0.0 : 138.5177312231 * Math.log(t - 10.0) - 305.0447927307;
            } else {
                r = 329.698727446 * Math.pow(t - 60.0, -0.1332047592);
                g = 288.1221695283 * Math.pow(t - 60.0, -0.0755148492);
                b = 255.0;
            }
            float sr = Math.clamp((float) (r / 255.0), 0.0F, 1.0F);
            float sg = Math.clamp((float) (g / 255.0), 0.0F, 1.0F);
            float sb = Math.clamp((float) (b / 255.0), 0.0F, 1.0F);
            // Decode sRGB to linear BT.709, then convert to linear Rec.2020 working space.
            float lr = sr <= 0.04045F ? sr / 12.92F : (float) Math.pow((sr + 0.055F) / 1.055F, 2.4);
            float lg = sg <= 0.04045F ? sg / 12.92F : (float) Math.pow((sg + 0.055F) / 1.055F, 2.4);
            float lb = sb <= 0.04045F ? sb / 12.92F : (float) Math.pow((sb + 0.055F) / 1.055F, 2.4);
            float r2020 = Math.max(0.6274039F * lr + 0.3292830F * lg + 0.0433131F * lb, 0.0F);
            float g2020 = Math.max(0.0690973F * lr + 0.9195404F * lg + 0.0113623F * lb, 0.0F);
            float b2020 = Math.max(0.0163914F * lr + 0.0880133F * lg + 0.8955953F * lb, 0.0F);
            float peak = Math.max(r2020, Math.max(g2020, b2020));
            if (peak > 1.0e-5F) {
                this.flashlightColorR = r2020 / peak;
                this.flashlightColorG = g2020 / peak;
                this.flashlightColorB = b2020 / peak;
            }
        }

        private void prepareRestir() {
            var config = RayTracingClientConfig.INSTANCE;
            int requested = RayTracingRestirShader.requestedMode();
            int settingsToken = requested | (config.restirCandidates.get() << 2)
                | (config.restirSpatialNeighbors.get() << 7) | (config.restirGatherPrefixes.get() << 10)
                | (config.restirSingleDonorGather.get() ? 1 << 13 : 0);
            long requiredBytes = RestirLayout.bytes(this.outputWidth, this.outputHeight, requested);
            if (requiredBytes > this.restirStorageLimit) {
                if (settingsToken != this.restirSettingsToken) {
                    LOGGER.warn("ReSTIR disabled at {}x{}: per-bank storage {} exceeds device limit {}",
                        this.outputWidth, this.outputHeight, requiredBytes, this.restirStorageLimit);
                }
                requested = 0;
                requiredBytes = 16;
            }
            if (this.restirCurrentBuffer.size != requiredBytes) {
                NativeBuffer previous = NativeBuffer.create(this.device, requiredBytes,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
                NativeBuffer current;
                try {
                    current = NativeBuffer.create(this.device, requiredBytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
                } catch (Throwable failure) {
                    previous.close();
                    throw failure;
                }
                NativeBuffer oldPrevious = this.restirPreviousBuffer;
                NativeBuffer oldCurrent = this.restirCurrentBuffer;
                this.restirPreviousBuffer = previous;
                this.restirCurrentBuffer = current;
                this.restirHistoryReadyMask = 0;
                oldPrevious.close();
                oldCurrent.close();
            }
            if (settingsToken != this.restirSettingsToken) {
                this.restirHistoryReadyMask = 0;
                this.fsr.requestReset();
                this.restirSettingsToken = settingsToken;
                LOGGER.info("ReSTIR mode={}, candidates={}, neighbors={}, gather_prefixes={}, bank_bytes={}",
                    requested, config.restirCandidates.get(), config.restirSpatialNeighbors.get(),
                    config.restirGatherPrefixes.get(), requiredBytes);
            }
            this.restirMode = requested;
            if (this.restirPipelineMode == 0) return;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorBufferInfo.Buffer infos = VkDescriptorBufferInfo.calloc(2, stack);
                infos.get(0).buffer(this.restirPreviousBuffer.buffer).offset(0).range(requiredBytes);
                infos.get(1).buffer(this.restirCurrentBuffer.buffer).offset(0).range(requiredBytes);
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
                for (int index = 0; index < 2; index++) {
                    writes.get(index).sType$Default().dstSet(this.descriptorSet).dstBinding(41 + index)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(VkDescriptorBufferInfo.create(infos.get(index).address(), 1));
                }
                VK10.vkUpdateDescriptorSets(this.vkDevice, writes, null);
            }
        }

        private void uploadRestirParameters(RtestFsr3Upscaler.FrameToken token) {
            if (this.restirPipelineMode == 0) return;
            var config = RayTracingClientConfig.INSTANCE;
            boolean valid = RestirLayout.historyUsable(this.restirHistoryReadyMask != 0, token.reset(),
                this.restirRevision, this.geometry.revision(), this.restirFrame);
            try (NativeBuffer.Mapped mapped = this.restirParamsBuffer.map()) {
                mapped.buffer().putInt(0, this.restirMode).putInt(4, config.restirCandidates.get())
                    .putInt(8, config.restirSpatialNeighbors.get()).putInt(12, config.restirGatherPrefixes.get())
                    .putInt(16, valid ? this.restirHistoryReadyMask & this.restirMode : 0).putInt(20, RestirLayout.stride(this.restirMode))
                    .putInt(24, this.restirFrame).putInt(28, config.restirSingleDonorGather.get() ? 1 : 0);
            }
        }

        private void updateTerrainTraversalCamera(RtestFsrCamera currentCamera) {
            if (!this.terrainTraversalEnabled || this.terrainTraversalParamsBuffer == null) {
                return;
            }
            try (NativeBuffer.Mapped mapped = this.terrainTraversalParamsBuffer.map()) {
                ByteBuffer buffer = mapped.buffer().order(ByteOrder.nativeOrder());
                writeTerrainTraversalProjection(buffer, currentCamera);
                float cameraX = (float)currentCamera.x();
                float cameraY = (float)currentCamera.y();
                float cameraZ = (float)currentCamera.z();
                int traversalRadiusChunks = this.geometry.renderDistanceChunks;
                if (Boolean.TRUE.equals(RayTracingClientConfig.INSTANCE.terrainLodEnabled.get())) {
                    traversalRadiusChunks = Math.max(traversalRadiusChunks,
                        RayTracingClientConfig.INSTANCE.terrainLodFarRadiusChunks.get());
                }
                float renderDistance = (float)((traversalRadiusChunks + 2) * 16.0 * Math.sqrt(2.0));
                buffer.putFloat(64, cameraX).putFloat(68, cameraY).putFloat(72, cameraZ)
                    .putFloat(76, renderDistance);
                buffer.putFloat(80, this.outputWidth).putFloat(84, this.outputHeight)
                    .putFloat(88, 0.0F).putFloat(92, 0.0F);
                buffer.putInt(96, this.terrainTraversalNodeCount)
                    .putInt(100, this.sectionBlas.size() + this.dynamicSlotCapacity)
                    .putInt(104, 1) // reversed-Z
                    .putInt(108, 0);
                buffer.putFloat(112, (float)this.geometry.originX)
                    .putFloat(116, (float)this.geometry.originY)
                    .putFloat(120, (float)this.geometry.originZ)
                    .putFloat(124, 0.0F);
                long dummyAddress = this.sectionBlas.get(0).bottomLevel.deviceAddress;
                buffer.putInt(128, (int)dummyAddress)
                    .putInt(132, (int)(dummyAddress >>> 32))
                    .putInt(136, 0).putInt(140, 0);
            }
        }

        /** Writes the column-major camera projection shared by the GPU terrain traversal shader. */
        static void writeTerrainTraversalProjection(ByteBuffer buffer, RtestFsrCamera currentCamera) {
            if (buffer == null || currentCamera == null || buffer.capacity() < 64) {
                throw new IllegalArgumentException("terrain traversal projection buffer is too small");
            }
            float rightX = currentCamera.rightX();
            float rightY = currentCamera.rightY();
            float rightZ = currentCamera.rightZ();
            float upX = currentCamera.upX();
            float upY = currentCamera.upY();
            float upZ = currentCamera.upZ();
            float forwardX = currentCamera.forwardX();
            float forwardY = currentCamera.forwardY();
            float forwardZ = currentCamera.forwardZ();
            float cameraX = (float)currentCamera.x();
            float cameraY = (float)currentCamera.y();
            float cameraZ = (float)currentCamera.z();
            float tanHalfFov = 1.0F / currentCamera.projectionM11();
            float aspect = currentCamera.projectionM11() / currentCamera.projectionM00();
            float scaleX = 1.0F / Math.max(tanHalfFov * aspect, 1.0e-5F);
            float scaleY = 1.0F / Math.max(tanHalfFov, 1.0e-5F);
            // This is a conservative reversed-Z projection: clip z is the near-depth
            // constant and clip w is forward distance, matching the FSR depth 0.05/viewZ
            // convention used by the traversal shader.
            // GLSL mat4 values are column-major. The four clip rows are
            //   x = scaleX * dot(right, world-camera)
            //   y = scaleY * dot(up, world-camera)
            //   z = 0.05
            //   w = dot(forward, world-camera)
            // Each four-float group is one column in the std140 mat4.
            float rightTranslation = -scaleX * (rightX * cameraX + rightY * cameraY + rightZ * cameraZ);
            float upTranslation = -scaleY * (upX * cameraX + upY * cameraY + upZ * cameraZ);
            float forwardTranslation = -(forwardX * cameraX + forwardY * cameraY + forwardZ * cameraZ);
            buffer.putFloat(0, scaleX * rightX).putFloat(4, scaleY * upX)
                .putFloat(8, 0.0F).putFloat(12, forwardX);
            buffer.putFloat(16, scaleX * rightY).putFloat(20, scaleY * upY)
                .putFloat(24, 0.0F).putFloat(28, forwardY);
            buffer.putFloat(32, scaleX * rightZ).putFloat(36, scaleY * upZ)
                .putFloat(40, 0.0F).putFloat(44, forwardZ);
            buffer.putFloat(48, rightTranslation).putFloat(52, upTranslation)
                .putFloat(56, 0.05F).putFloat(60, forwardTranslation);
        }

        private static void putCameraState(ByteBuffer buffer, int offset, RtestFsrCamera camera,
                                           SceneGeometry geometry) {
            buffer.putFloat(offset, (float)(camera.x() - geometry.originX))
                .putFloat(offset + 4, (float)(camera.y() - geometry.originY))
                .putFloat(offset + 8, (float)(camera.z() - geometry.originZ))
                .putFloat(offset + 12, 0.0F);
            buffer.putFloat(offset + 16, camera.forwardX()).putFloat(offset + 20, camera.forwardY())
                .putFloat(offset + 24, camera.forwardZ()).putFloat(offset + 28, 0.0F);
            buffer.putFloat(offset + 32, camera.rightX()).putFloat(offset + 36, camera.rightY())
                .putFloat(offset + 40, camera.rightZ()).putFloat(offset + 44, 0.0F);
            buffer.putFloat(offset + 48, camera.upX()).putFloat(offset + 52, camera.upY())
                .putFloat(offset + 56, camera.upZ()).putFloat(offset + 60, 0.0F);
            float previousTan = 1.0F / camera.projectionM11();
            float previousAspect = camera.projectionM11() / camera.projectionM00();
            buffer.putFloat(offset + 64, previousTan).putFloat(offset + 68, previousAspect)
                .putFloat(offset + 72, 0.0F).putFloat(offset + 76, 0.0F);
        }

        private void synchronizePbrMaterials() {
            if (this.pbrMaterials == null) {
                return;
            }
            long startNanos = System.nanoTime();
            List<RayTracingPbrMaterials.GpuUpdate> updates =
                this.pbrMaterials.gpuUpdatesAfter(this.pbrMapCount);
            if (updates.isEmpty()) {
                return;
            }
            // The append list is one synchronized snapshot. A later registry append must not
            // become visible in the header until its payload is included in a subsequent batch.
            int mapCount = updates.getLast().mapIndex();
            // Keep binding 5 and its descriptor range stable. Metadata and pixels are appended to
            // the same host-visible allocation; publish the map count last so shaders cannot see a
            // newly advertised slot before its metadata/pixels are visible.
            try (NativeBuffer.Mapped mapped = this.pbrBuffer.map()) {
                RayTracingMaterialBuffer.writePbrUpdates(mapped, updates, mapCount);
            }
            this.pbrMapCount = mapCount;
            LOGGER.info("RTest appended {} dynamic PBR companion texture sets (duration={} ms)",
                updates.size(), (System.nanoTime() - startNanos) / 1_000_000L);
        }

        /**
         * Retires the previous RT submission immediately before its mapped resources are reused.
         * The old implementation created and destroyed a command encoder for every frame while
         * leaving its fence pending; on RADV that allowed command-pool teardown to race the queue
         * and caused native SIGSEGVs. A persistent encoder owns the pool for its whole pass life,
         * and this single retirement point keeps the mapped buffers, TLAS inputs, query pool and
         * FSR history synchronized. The normal dispatch path invokes it after submit so the
         * active Minecraft target is complete before later hand/UI passes run.
         */
        private void waitForPreviousFrame(RayTracingFrameTiming timing) {
            GpuFence fence = this.pendingFrameFence;
            if (fence == null) {
                // No submission is not evidence that the old TLAS stopped referencing retired BLAS.
                return;
            }
            long fenceWaitStart = System.nanoTime();
            boolean completed = false;
            try {
                if (!fence.awaitCompletion(5_000_000_000L)) {
                    throw new IllegalStateException("Timed out waiting for previous RTest RT submission");
                }
                completed = true;
                if (RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get()
                        && this.pendingFrameGpuIndex < 8) {
                    LOGGER.info("RTest GPU diagnostic: fence completed dispatch={} gpuFrame={}",
                        this.pendingFrameTimingFrame, this.pendingFrameGpuIndex);
                }
            } finally {
                timing.add(RayTracingFrameTiming.Segment.FENCE_WAIT_CPU, fenceWaitStart);
                // Keep an unresolved fence attached to the pass. close() can make one final
                // cleanup attempt without forgetting that GPU work may still own resources.
                if (completed) {
                    this.pendingFrameFence = null;
                    closeAndCapture(fence);
                }
            }
            if (this.pendingAtmosphereToken != 0L) {
                this.atmosphere.completed(this.pendingAtmosphereToken);
                this.pendingAtmosphereToken = 0L;
            }
            if (this.pendingMoonAtmosphereToken != 0L) {
                this.atmosphere.moonCompleted(this.pendingMoonAtmosphereToken);
                this.pendingMoonAtmosphereToken = 0L;
            }
            if (this.dynamicBlasRetirement.completed()) this.dynamicInstances.retireCompleted();
            this.sectionMaterialCache.retireCompleted();
            this.sectionLightCache.retireCompleted();
            for (NativeBuffer retiredPalette : this.retiredPaletteBuffers) {
                retiredPalette.close();
            }
            this.retiredPaletteBuffers.clear();

            try (MemoryStack stack = MemoryStack.stackPush()) {
                double[] gpuMilliseconds = readGpuTimestamps(stack);
                if (gpuMilliseconds != null && this.pendingFrameGpuIndex % 120 == 0) {
                    LOGGER.info(
                        "RTest gpu_timing frame={} rt_ms={} post_rt_ms={} total_ms={} terrain_traversal_ms={} period_ns={} atmosphere_lut_ms={}",
                        this.pendingFrameGpuIndex,
                        formatGpuMs(gpuMilliseconds[0]),
                        formatGpuMs(gpuMilliseconds[1]),
                        formatGpuMs(gpuMilliseconds[2]),
                        formatGpuMs(gpuMilliseconds[3]),
                        gpuTimestampPeriodNs,
                        formatGpuMs(gpuMilliseconds[4]));
                    String[] names = {"atmosphere", "terrain", "rt_inputs", "dynamic_blas", "tlas_sync",
                        "rt_bind_sync", "trace", "rt_compute_sync", "denoise", "aerial_composite",
                        "fsr_prepare", "fsr_inputs", "fsr_luma_pyramid", "fsr_shading_pyramid", "fsr_shading_change",
                        "fsr_prepare_reactivity", "fsr_luma_instability", "fsr_accumulate", "fsr_rcas",
                        "debug_offline", "post_display", "output_copy"};
                    StringBuilder detail = new StringBuilder("RTest gpu_steps frame=")
                        .append(this.pendingFrameGpuIndex).append(" extent=").append(outputWidth).append('x').append(outputHeight)
                        .append(" mode=").append(restirMode);
                    detail.append(" audit_profile=").append(this.auditProfile.key());
                    double detailedTotal = 0.0;
                    for (int i = 0; i < names.length; i++) {
                        detailedTotal += gpuMilliseconds[5 + i];
                        detail.append(' ').append(names[i]).append("_ms=").append(formatGpuMs(gpuMilliseconds[5 + i]));
                    }
                    detail.append(" command_total_ms=").append(formatGpuMs(detailedTotal));
                    LOGGER.info("{}", detail);
                    String[] postNames = {"setup", "exposure_focus", "dof_coc", "dof", "motion",
                        "bloom_pyramid_blur", "grade_tonemap", "sharpen_dither"};
                    StringBuilder postDetail = new StringBuilder("RTest gpu_post_steps frame=")
                        .append(this.pendingFrameGpuIndex);
                    for (int i = 0; i < postNames.length; i++) {
                        postDetail.append(' ').append(postNames[i]).append("_ms=")
                            .append(formatGpuMs(gpuMilliseconds[27 + i]));
                    }
                    LOGGER.info("{}", postDetail);

                }
                if (this.terrainTraversalEnabled && this.pendingFrameGpuIndex % 120 == 0) {
                    logTerrainTraversalStats(this.pendingFrameGpuIndex);
                }
                // The center-pixel readback is diagnostic only and is intentionally performed
                // after the fence, never while the current submission is still writing output.
                if (this.pendingFrameTimingFrame % 120 == 0) {
                    long readbackStart = System.nanoTime();
                    try (NativeBuffer.Mapped mapped = outputBuffer.map()) {
                        Vma.vmaInvalidateAllocation(device.vma(), outputBuffer.allocation, 0L, VK10.VK_WHOLE_SIZE);
                        int centerOffset = Math.multiplyExact(
                            Math.addExact(Math.multiplyExact(outputHeight / 2, outputWidth), outputWidth / 2),
                            4
                        );
                        this.lastCenterPixel = mapped.buffer().getInt(centerOffset);
                    } finally {
                        timing.add(RayTracingFrameTiming.Segment.READBACK, readbackStart);
                    }
                }
            }
            this.presentedFrame = true;
        }

        int dispatch(ClientLevel level, Camera camera, DynamicEntityGeometry.Frame dynamicFrame) {
            long timingFrame = ++this.dispatchTimingFrame;
            RayTracingFrameTiming timing = this.dispatchTiming;
            timing.reset();
            boolean rendered = false;
            try {
            // Prime offline sessions freeze dynamic geometry together with the camera. Normal
            // rendering also freezes one snapshot until the first/replacement TLAS is complete,
            // then resumes accepting the newest animation frame.
            if (shouldAdoptDynamicFrame(
                    OfflineRenderController.active(), this.topLevelBuilt, this.dynamicFrame == null)) {
                this.dynamicFrame = dynamicFrame;
            }
            DynamicEntityGeometry.Frame effectiveDynamicFrame = this.dynamicFrame;
            // Scene capture and resource matching happen before dispatch() on the render thread.
            // Retire the previous GPU frame only now, immediately before any mapped buffer or
            // temporal image is written again, so that work can overlap with that capture.
            waitForPreviousFrame(timing);
            updateAtmosphereMedium();
            // Cleared before any early return so a frame that did not rebuild its dynamic instances
            // never claims block entities are represented.
            representedBlockEntities = Set.of();
            if (this.dynamicSlotCapacity > 0 && effectiveDynamicFrame != null) {
                long dynamicUpdateStart = System.nanoTime();
                try {
                    boolean canUpdateTopLevel = this.topLevelBuilt || this.topLevelUpdatePending;
                    // Geometry publication recreates or rebinds the instance buffer and clears
                    // every dynamic slot. Re-emit the current frame even when transforms did not
                    // change; otherwise an unchanged entity stays masked in the replacement TLAS.
                    boolean forceDynamicInstanceWrite = !this.topLevelBuilt;
                    boolean dynamicTlasChanged = updateDynamicInstances(effectiveDynamicFrame,
                        forceDynamicInstanceWrite);
                    // A geometry replacement can leave a valid, already-built TLAS with a
                    // freshly zeroed dynamic instance range. Preserve that pending update while
                    // the replacement TLAS is rebuilt; otherwise unchanged entities remain
                    // permanently masked after the rebuild.
                    this.topLevelUpdatePending = this.topLevelUpdatePending
                        || (canUpdateTopLevel && dynamicTlasChanged);
                } finally {
                    timing.add(RayTracingFrameTiming.Segment.DYNAMIC_UPDATE, dynamicUpdateStart);
                }
            }
            if (!this.topLevelBuilt) {
                this.buildAccelerationStructuresIncrementally(timing);
                if (!this.topLevelBuilt) {
                    // Keep the last completed RT frame visible while the next batch of
                    // BLAS/TLAS work completes. Falling through to vanilla here causes a
                    // one-frame flash whenever a Section update invalidates the TLAS.
                    if (this.presentedFrame) {
                        replayLastDisplay(this.device.createCommandEncoder(), timing, false);
                        return this.lastCenterPixel;
                    }
                    return 0;
                }
            }
            long pbrSyncStart = System.nanoTime();
            try {
                synchronizePbrMaterials();
            } finally {
                timing.add(RayTracingFrameTiming.Segment.PBR_SYNC, pbrSyncStart);
            }
            RtestFsrCamera currentCamera = OfflineRenderController.camera(
                cameraState(camera), this.geometry.revision());
            // Lunar phase is now an illumination source. Resolve its discrete change before
            // beginFrame snapshots the reset token, not after camera upload.
            int nextMoonPhaseToken = RayTracingClientConfig.INSTANCE.moonEnabled.get()
                && level.dimensionType().hasSkyLight()
                ? level.environmentAttributes().getValue(EnvironmentAttributes.MOON_PHASE,
                    BlockPos.containing(currentCamera.x(), currentCamera.y(), currentCamera.z())).index() + 1 : 0;
            float nextMoonIntensity = RayTracingClientConfig.INSTANCE.moonIntensity.get().floatValue();
            if (this.lastMoonPhaseToken != nextMoonPhaseToken
                || Float.compare(this.lastMoonIntensity, nextMoonIntensity) != 0) {
                this.fsr.requestReset();
                this.lastMoonPhaseToken = nextMoonPhaseToken;
                this.lastMoonIntensity = nextMoonIntensity;
            }
            prepareRestir();
            RtestFsr3Upscaler.FrameToken fsrToken = this.fsr.beginFrame(
                currentCamera, this.geometry.revision(), this.atlasImageView, this.atlasSampler);
            updateCamera(level, camera, fsrToken, currentCamera);
            uploadRestirParameters(fsrToken);
            this.fsr.setSunDirection(
                this.currentSunDirectionX, this.currentSunDirectionY, this.currentSunDirectionZ);
            this.fsr.setSunIntensity(this.currentSunIntensity);
            this.fsr.setAtmosphereSky(
                this.atmosphere != null ? this.atmosphere.skyView() : 0L,
                this.atmosphere != null ? this.atmosphereEyeRadiusKm : 0.0F);
            this.fsr.setAtmosphereTransmittance(
                this.atmosphere != null ? this.atmosphere.cameraTransmittanceView() : 0L);
            boolean froxelActive = Boolean.TRUE.equals(RayTracingClientConfig.INSTANCE.volumetricLightingEnabled.get());
            float froxelStrength = froxelActive
                ? Math.clamp(RayTracingClientConfig.INSTANCE.volumetricLightingStrength.get().floatValue(), 0.0F, 2.0F)
                : 0.0F;
            float froxelDaylight = Math.clamp((this.currentSunDirectionY + 0.12F) / 0.30F, 0.0F, 1.0F);
            this.fsr.setFroxelContext(
                this.lightDataBuffer != null ? this.lightDataBuffer.buffer : 0L,
                this.lightDataBuffer != null ? this.lightDataBuffer.size : 0L,
                (float) this.geometry.originX, (float) this.geometry.originY, (float) this.geometry.originZ,
                froxelDaylight, froxelStrength);
            this.fsr.setFlashlight(
                this.flashlightWorldX, this.flashlightWorldY, this.flashlightWorldZ, this.flashlightVolumetricIntensity,
                this.flashlightDirX, this.flashlightDirY, this.flashlightDirZ, this.flashlightPackedCones,
                this.flashlightColorR, this.flashlightColorG, this.flashlightColorB, this.flashlightRange);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkCommandBufferHolder holder;
                // Minecraft owns one frame encoder and keeps its command buffer open across
                // renderLevel(), hand rendering, and GUI rendering. Append RT to that encoder so
                // its submission is ordered after the frame clear/world passes. A separate
                // encoder can submit successfully yet be overwritten by Minecraft's still
                // pending clear/render commands at the end of the frame.
                VulkanCommandEncoder frameEncoder = this.device.createCommandEncoder();
                long commandRecordStart = System.nanoTime();
                try {
                    holder = recordAccelerationStructuresAndDispatch(
                        frameEncoder, stack, fsrToken);
                    frameEncoder.execute(holder.commandBuffer);
                } finally {
                    timing.add(RayTracingFrameTiming.Segment.COMMAND_RECORD, commandRecordStart);
                }
                // createCommandEncoder() returns Minecraft's frame-owned encoder. Do not submit
                // here: the hand/UI passes are recorded after this seam and Minecraft must keep
                // the whole frame in one ordered queue submission. The fence captures this
                // encoder's current submit index and is retired at the start of the next RT
                // frame, after Minecraft has actually submitted the frame.
                GpuFence fence = frameEncoder.createFence();
                this.pendingFrameFence = fence;
                this.dynamicBlasRetirement.submitted(holder.tlasBuildRecorded);
                this.pendingFrameTimingFrame = (int)timingFrame;
                this.pendingFrameGpuIndex = frameIndex;
                if (RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get() && frameIndex < 8) {
                    LOGGER.info("RTest GPU diagnostic: commands appended dispatch={} gpuFrame={} extent={}x{} dynamicBuilds={} tlasRefresh={} driverValidation={}",
                        timingFrame, frameIndex, outputWidth, outputHeight,
                        holder.dynamicBuilds.size(), holder.tlasBuildRecorded,
                        NvidiaRayTracingValidation.requested());
                }
                int rebuiltDynamics = 0;
                this.dynamicInstances.recordBlasBuildCommands(holder.dynamicBuilds.size());
                this.dynamicInstances.recordBlasBuildBatches(holder.dynamicBuildBatches);
                for (DynamicCachedBlas cached : holder.dynamicBuilds) {
                    if (cached.built) rebuiltDynamics++;
                    cached.built = true;
                    cached.pendingUpdate = false;
                }
                if (rebuiltDynamics > 0 && !reportedPlayerAnimationUpdate) {
                    reportedPlayerAnimationUpdate = true;
                    com.mojang.logging.LogUtils.getLogger().info(
                        "RTest dynamic animation: {} BLAS rebuild submitted before TLAS/trace", rebuiltDynamics);
                }
                this.topLevelUpdatePending = false;
                this.dynamicInstances.historyResetSubmitted();
                this.fsr.submitted(fsrToken);
                NativeBuffer previousRestir = this.restirPreviousBuffer;
                this.restirPreviousBuffer = this.restirCurrentBuffer;
                this.restirCurrentBuffer = previousRestir;
                this.restirHistoryReadyMask = this.restirMode;
                this.restirRevision = this.geometry.revision();
                this.restirFrame++;
                if (frameIndex % 120 == 0) {
                    RayTracingDynamicInstances.Stats dynamicStats = this.dynamicInstances.stats();
                    LOGGER.info(
                        "RTest dynamic RT scheduling: frame={}, TLAS updates={}, BLAS build commands={}, deferred BLAS updates={}, material uploads={}, metadata uploads={}, BLAS build batches={}, material bytes={}, instance bytes={}, metadata bytes={}",
                        frameIndex, dynamicStats.tlasUpdates(), dynamicStats.blasBuildCommands(),
                        dynamicStats.deferredBlasUpdates(), dynamicStats.materialUploads(),
                        dynamicStats.metadataUploads(), dynamicStats.blasBuildBatches(), dynamicStats.materialBytes(),
                        dynamicStats.instanceBytes(), dynamicStats.metadataBytes());
                }
                rendered = true;
                return this.lastCenterPixel;
            }
            } finally {
                timing.log(LOGGER, "vulkan_dispatch_cpu", timingFrame, rendered);
            }
        }

        /** Replays the last completed FSR image while the replacement AS is being built. */
        boolean replayLastPresentation(RayTracingFrameTiming timing) {
            if (!this.presentedFrame || this.closed) {
                return false;
            }
            waitForPreviousFrame(timing);
            // This path is entered after dispatch failed and the pass is about to be closed, so
            // it must submit the recovery copy immediately. The normal in-frame replay above
            // stays appended to Minecraft's shared submission.
            replayLastDisplay(this.device.createCommandEncoder(), timing, true);
            return true;
        }

        /** Replays the completed RT image into Minecraft's current frame without submitting early.
         * This is used while a GUI is paused: no new ray-tracing work is recorded, but the last
         * RT world remains underneath the GUI and Minecraft owns the final submission ordering.
         */
        boolean replayLastPresentationInCurrentFrame(RayTracingFrameTiming timing) {
            if (!this.presentedFrame || this.closed) {
                return false;
            }
            waitForPreviousFrame(timing);
            replayLastDisplay(this.device.createCommandEncoder(), timing, false);
            return true;
        }

        private void replayLastDisplay(VulkanCommandEncoder frameEncoder,
                                       RayTracingFrameTiming timing,
                                       boolean submitImmediately) {
            VkCommandBuffer commandBuffer = null;
            long commandRecordStart = System.nanoTime();
            boolean commandBufferEnded = false;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                commandBuffer = frameEncoder.allocateAndBeginTransientCommandBuffer();
                imageBarrier(commandBuffer, stack,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    this.fsr.displayImage(),
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_IMAGE_LAYOUT_GENERAL);
                imageBarrier(commandBuffer, stack,
                    VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    this.targetImage,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_IMAGE_LAYOUT_GENERAL);
                VkImageCopy.Buffer imageCopy = VkImageCopy.calloc(1, stack);
                imageCopy.srcSubresource(VkImageSubresourceLayers.calloc(stack)
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                        .baseArrayLayer(0).layerCount(1));
                imageCopy.dstSubresource(VkImageSubresourceLayers.calloc(stack)
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                        .baseArrayLayer(0).layerCount(1));
                imageCopy.srcOffset().set(0, 0, 0);
                imageCopy.dstOffset().set(0, 0, 0);
                imageCopy.extent().set(displayWidth, displayHeight, 1);
                VK10.vkCmdCopyImage(commandBuffer, this.fsr.displayImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                    this.targetImage, VK10.VK_IMAGE_LAYOUT_GENERAL, imageCopy);
                imageBarrier(commandBuffer, stack,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                    // Native screen effects/GUI can load and blend this attachment before
                    // the final transfer blit. Cover both consumers, including sampled reads.
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
                        | VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                        | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR
                        | VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                        | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                        | VK10.VK_ACCESS_SHADER_READ_BIT,
                    this.targetImage,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_IMAGE_LAYOUT_GENERAL);
                int endResult = VK10.vkEndCommandBuffer(commandBuffer);
                commandBufferEnded = true;
                VulkanUtils.crashIfFailure(device, endResult,
                    "Failed to end last-frame replay command buffer");
                frameEncoder.execute(commandBuffer);
                timing.add(RayTracingFrameTiming.Segment.COMMAND_RECORD, commandRecordStart);
                GpuFence fence = frameEncoder.createFence();
                if (submitImmediately) {
                    try (fence) {
                        frameEncoder.submit();
                        long fenceWaitStart = System.nanoTime();
                        try {
                            if (!fence.awaitCompletion(5_000_000_000L)) {
                                throw new IllegalStateException("Timed out waiting for last-frame replay");
                            }
                        } finally {
                            timing.add(RayTracingFrameTiming.Segment.FENCE_WAIT_CPU, fenceWaitStart);
                        }
                    }
                } else {
                    // The frame-owned encoder is submitted by Minecraft after hand and GUI
                    // recording. Retire this fence at the start of the next RT frame just like a
                    // normal dispatch; submitting here would reorder the rest of the frame.
                    this.pendingFrameFence = fence;
                    this.dynamicBlasRetirement.submitted(false);
                    this.pendingFrameTimingFrame = (int)this.dispatchTimingFrame;
                    this.pendingFrameGpuIndex = this.frameIndex;
                }
            } catch (Throwable throwable) {
                if (commandBuffer != null && !commandBufferEnded) {
                    VK10.vkEndCommandBuffer(commandBuffer);
                }
                throw throwable;
            }
        }

        int outputWidth() {
            return this.outputWidth;
        }

        int outputHeight() {
            return this.outputHeight;
        }

        private static long requiredStaticBatchScratch(List<CachedBlas> sectionBlas, long alignment) {
            int unbuiltCount = 0;
            for (CachedBlas cached : sectionBlas) {
                if (!cached.built) {
                    unbuiltCount++;
                }
            }
            if (unbuiltCount <= 1) {
                return 0L;
            }
            long[] sizes = new long[unbuiltCount];
            int idx = 0;
            for (CachedBlas cached : sectionBlas) {
                if (!cached.built) {
                    sizes[idx++] = cached.bottomLevel.scratchSize;
                }
            }
            return BlasBuildBatch.plan(sizes, alignment).bytes();
        }

        private void recordBlas(org.lwjgl.vulkan.VkCommandBuffer commandBuffer, MemoryStack stack,
                                AccelerationStructure blas, boolean update) {
            if (blas.closed || blas.storage.closed || blas.inputBuffer == null || blas.inputBuffer.closed) {
                throw new IllegalStateException("Attempted to build a closed acceleration structure resource");
            }
            try (MemoryStack blasStack = MemoryStack.stackPush()) {
                long scratchAlignment = Math.max(1L, this.accelerationLimits.minScratchAlignment());
                long scratchBase = this.scratchBuffer.deviceAddress();
                long scratchAddress = VulkanAccelerationResources.alignDeviceAddress(scratchBase, scratchAlignment);
                long inputAddress = blas.inputBuffer.deviceAddress();
                VulkanAccelerationResources.validateBuildArguments(
                    blas.topLevel,
                    inputAddress,
                    blas.inputBuffer.size,
                    blas.primitiveCount,
                    scratchBase,
                    scratchAddress,
                    this.scratchBuffer.size,
                    blas.scratchSize,
                    scratchAlignment,
                    blas.storage.size,
                    blas.handle,
                    update
                );
                var info = blas.buildInfo(blasStack, inputAddress, scratchAddress, update);
                var ranges = blas.buildRanges(blasStack);
                KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(commandBuffer, info, blasStack.pointers(ranges.address()));
            }
            // Every build reuses the same scratch region. Serialize BOTH reads and writes.
            barrier(commandBuffer, stack,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                    | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                    | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
        }

        /** Independent static BLAS builds share a command, but never a scratch interval. */
        private int recordStaticBlasBatches(VkCommandBuffer commandBuffer, List<CachedBlas> builds) {
            if (builds.isEmpty()) {
                return 0;
            }
            long alignment = Math.max(1L, this.accelerationLimits.minScratchAlignment());
            long base = this.scratchBuffer.deviceAddress();
            long alignedBase = VulkanAccelerationResources.alignDeviceAddress(base, alignment);
            long availableScratch = this.scratchBuffer.size - (alignedBase - base);
            long[] sizes = new long[builds.size()];
            for (int i = 0; i < builds.size(); i++) {
                sizes[i] = builds.get(i).bottomLevel.scratchSize;
            }
            BlasBuildBatch.Plan plan = BlasBuildBatch.plan(sizes, alignment);
            List<BlasBuildBatch.Batch> batches = plan.bytes() <= availableScratch
                ? plan.batches()
                : planBatchesWithinBudget(sizes, alignment, availableScratch);
            for (BlasBuildBatch.Batch batch : batches) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(batch.count(), stack);
                    PointerBuffer ranges = stack.mallocPointer(batch.count());
                    for (int i = 0; i < batch.count(); i++) {
                        AccelerationStructure blas = builds.get(batch.first() + i).bottomLevel;
                        if (blas.closed || blas.storage.closed || blas.inputBuffer == null || blas.inputBuffer.closed) {
                            throw new IllegalStateException("Attempted to batch a closed static BLAS");
                        }
                        long scratchAddress = Math.addExact(alignedBase, batch.offsets()[i]);
                        long inputAddress = blas.inputBuffer.deviceAddress();
                        VulkanAccelerationResources.validateBuildArguments(false, inputAddress,
                            blas.inputBuffer.size, blas.primitiveCount, base, scratchAddress,
                            this.scratchBuffer.size, blas.scratchSize, alignment,
                            blas.storage.size, blas.handle, false);
                        infos.get(i).set(blas.buildInfo(stack, inputAddress, scratchAddress, false).get(0));
                        var range = blas.buildRanges(stack);
                        ranges.put(i, range.address());
                    }
                    KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(commandBuffer, infos, ranges);
                    barrier(commandBuffer, stack,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                            | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                            | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
                }
            }
            return batches.size();
        }

        private static List<BlasBuildBatch.Batch> planBatchesWithinBudget(long[] sizes, long alignment, long budget) {
            List<BlasBuildBatch.Batch> batches = new ArrayList<>();
            int first = 0;
            while (first < sizes.length) {
                long[] offsets = new long[Math.min(BlasBuildBatch.MAX_BUILDS, sizes.length - first)];
                long end = 0L;
                int count = 0;
                while (count < offsets.length) {
                    long size = sizes[first + count];
                    long offset = Math.addExact(end, alignment - 1L) & -alignment;
                    long next = Math.addExact(offset, size);
                    if (count > 0 && next > budget) {
                        break;
                    }
                    offsets[count++] = offset;
                    end = next;
                }
                batches.add(new BlasBuildBatch.Batch(first, java.util.Arrays.copyOf(offsets, count), end));
                first += count;
            }
            return batches;
        }

        /** Independent BLAS builds share a command, but never a scratch interval. */
        private int recordDynamicBlasBatches(VkCommandBuffer commandBuffer,
                                             List<DynamicCachedBlas> builds) {
            long alignment = Math.max(1L, this.accelerationLimits.minScratchAlignment());
            long[] sizes = builds.stream().mapToLong(cached -> cached.bottomLevel.scratchSize).toArray();
            BlasBuildBatch.Plan plan = BlasBuildBatch.plan(sizes, alignment);
            long base = this.scratchBuffer.deviceAddress();
            long alignedBase = VulkanAccelerationResources.alignDeviceAddress(base, alignment);
            for (BlasBuildBatch.Batch batch : plan.batches()) {
                // Keep native geometry/range pointers alive through the single batched call.
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(batch.count(), stack);
                    PointerBuffer ranges = stack.mallocPointer(batch.count());
                    for (int i = 0; i < batch.count(); i++) {
                        AccelerationStructure blas = builds.get(batch.first() + i).bottomLevel;
                        if (blas.closed || blas.storage.closed || blas.inputBuffer == null || blas.inputBuffer.closed)
                            throw new IllegalStateException("Attempted to batch a closed BLAS");
                        long scratchAddress = Math.addExact(alignedBase, batch.offsets()[i]);
                        long inputAddress = blas.inputBuffer.deviceAddress();
                        VulkanAccelerationResources.validateBuildArguments(false, inputAddress,
                            blas.inputBuffer.size, blas.primitiveCount, base, scratchAddress,
                            this.scratchBuffer.size, blas.scratchSize, alignment,
                            blas.storage.size, blas.handle, false);
                        infos.get(i).set(blas.buildInfo(stack, inputAddress, scratchAddress, false).get(0));
                        var range = blas.buildRanges(stack);
                        ranges.put(i, range.address());
                    }
                    KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(commandBuffer, infos, ranges);
                    // Next batch/TLAS may reuse this arena; both reads and writes must retire.
                    barrier(commandBuffer, stack,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                            | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                            | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
                }
            }
            return plan.batches().size();
        }
        private VkAccelerationStructureBuildGeometryInfoKHR.Buffer topLevelBuildInfo(
            MemoryStack stack, boolean update) {
            // Single diagnostic switch for both incremental and per-frame TLAS recorders.
            // Full BUILD keeps the same inputs/allocation but does not read the previous TLAS.
            update = update && !RayTracingClientConfig.INSTANCE.forceTlasBuild.get();
            if (this.topLevel == null || this.topLevel.closed || this.topLevel.storage.closed
                || this.topLevel.inputBuffer == null || this.topLevel.inputBuffer.closed) {
                throw new IllegalStateException("Attempted to build a closed TLAS resource");
            }
            long scratchAlignment = Math.max(1L, this.accelerationLimits.minScratchAlignment());
            long scratchBase = this.scratchBuffer.deviceAddress();
            long scratchAddress = VulkanAccelerationResources.alignDeviceAddress(scratchBase, scratchAlignment);
            long inputAddress = this.topLevel.inputBuffer.deviceAddress();
            VulkanAccelerationResources.validateBuildArguments(
                true,
                inputAddress,
                this.topLevel.inputBuffer.size,
                this.topLevel.primitiveCount,
                scratchBase,
                scratchAddress,
                this.scratchBuffer.size,
                this.topLevel.scratchSize,
                scratchAlignment,
                this.topLevel.storage.size,
                this.topLevel.handle,
                update
            );
            return this.topLevel.buildInfo(stack, inputAddress, scratchAddress, update);
        }

        private void recordIncrementalTopLevelBuild(VkCommandBuffer commandBuffer, MemoryStack stack) {
            barrier(commandBuffer, stack,
                VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_ACCESS_HOST_WRITE_BIT,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK10.VK_ACCESS_SHADER_READ_BIT);
            try (MemoryStack tlasStack = MemoryStack.stackPush()) {
                VkAccelerationStructureBuildGeometryInfoKHR.Buffer tlasInfo = topLevelBuildInfo(
                    tlasStack, topLevelUpdatePending);
                VkAccelerationStructureBuildRangeInfoKHR tlasRange = VkAccelerationStructureBuildRangeInfoKHR
                    .calloc(tlasStack).primitiveCount(topLevel.primitiveCount);
                PointerBuffer tlasRanges = tlasStack.mallocPointer(1).put(tlasRange.address());
                tlasRanges.flip();
                KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(commandBuffer, tlasInfo, tlasRanges);
            }
            barrier(commandBuffer, stack,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                    | VK12.VK_ACCESS_SHADER_READ_BIT);
        }

        private record PendingCompaction(
            int sectionIndex,
            CachedBlas section,
            long oldAddress,
            AccelerationStructure.CompactedStorage compacted
        ) {}

        private void writeCompactedBlasAddresses(List<PendingCompaction> compactions, boolean useCompacted) {
            if (compactions.isEmpty()) {
                return;
            }
            long stride = VkAccelerationStructureInstanceKHR.SIZEOF;
            long slot0Old = 0L;
            long slot0New = 0L;
            boolean slot0Changed = false;
            try (NativeBuffer.Mapped mapped = this.instanceBuffer.map()) {
                mapped.flushOnlyWrittenRanges();
                long baseAddress = MemoryUtil.memAddress(mapped.buffer());
                for (PendingCompaction item : compactions) {
                    long targetAddr = useCompacted ? item.compacted.deviceAddress : item.oldAddress;
                    long byteOffset = (long)item.sectionIndex * stride;
                    VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                        baseAddress + byteOffset);
                    instance.accelerationStructureReference(targetAddr);
                    mapped.flushOnlyRange(byteOffset, stride);
                    if (item.sectionIndex == 0) {
                        slot0Changed = true;
                        slot0Old = useCompacted ? item.oldAddress : item.compacted.deviceAddress;
                        slot0New = targetAddr;
                    }
                }
                if (slot0Changed && this.topLevel != null) {
                    int totalSlots = this.topLevel.primitiveCount;
                    for (int slot = this.sectionBlas.size(); slot < totalSlots; slot++) {
                        long byteOffset = (long)slot * stride;
                        VkAccelerationStructureInstanceKHR instance = VkAccelerationStructureInstanceKHR.create(
                            baseAddress + byteOffset);
                        if (instance.accelerationStructureReference() == slot0Old) {
                            instance.accelerationStructureReference(slot0New);
                            mapped.flushOnlyRange(byteOffset, stride);
                        }
                    }
                }
            }
            if (this.terrainBlasAddressBuffer != null) {
                try (NativeBuffer.Mapped mapped = this.terrainBlasAddressBuffer.map()) {
                    mapped.flushOnlyWrittenRanges();
                    ByteBuffer buf = mapped.buffer().order(ByteOrder.nativeOrder());
                    for (PendingCompaction item : compactions) {
                        long byteOffset = (long)item.sectionIndex * Long.BYTES;
                        if (byteOffset + Long.BYTES <= this.terrainBlasAddressBuffer.size) {
                            buf.putLong((int)byteOffset, useCompacted ? item.compacted.deviceAddress : item.oldAddress);
                            mapped.flushOnlyRange(byteOffset, Long.BYTES);
                        }
                    }
                }
            }
        }

        private void compactStaticBlasesAndFinishTlas(
            List<CachedBlas> builtStatic,
            List<Integer> builtStaticIndices,
            long queryPool,
            boolean buildTlas,
            RayTracingFrameTiming timing
        ) {
            List<PendingCompaction> compactions = new ArrayList<>();
            try {
                if (queryPool != VK10.VK_NULL_HANDLE && !builtStatic.isEmpty()) {
                    long[] compactedSizes = new long[builtStatic.size()];
                    int queryResult = VK10.vkGetQueryPoolResults(
                        device.vkDevice(),
                        queryPool,
                        0,
                        builtStatic.size(),
                        compactedSizes,
                        Long.BYTES,
                        VK10.VK_QUERY_RESULT_64_BIT | VK10.VK_QUERY_RESULT_WAIT_BIT
                    );
                    if (queryResult == VK10.VK_SUCCESS) {
                        for (int i = 0; i < builtStatic.size(); i++) {
                            CachedBlas section = builtStatic.get(i);
                            long compactedSize = compactedSizes[i];
                            if (compactedSize > 0L && compactedSize < section.bottomLevel.storage.size) {
                                try {
                                    AccelerationStructure.CompactedStorage compacted =
                                        AccelerationStructure.createCompactedStorage(device, compactedSize);
                                    compactions.add(new PendingCompaction(
                                        builtStaticIndices.get(i), section, section.bottomLevel.deviceAddress, compacted));
                                } catch (Throwable compactionAllocFailure) {
                                    LOGGER.warn("RTest BLAS compaction allocation failed for section; keeping uncompacted",
                                        compactionAllocFailure);
                                }
                            }
                        }
                    } else {
                        LOGGER.warn("RTest BLAS compaction size query returned {}; skipping compaction", queryResult);
                    }
                }
            } finally {
                if (queryPool != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyQueryPool(device.vkDevice(), queryPool, null);
                }
            }

            if (compactions.isEmpty() && !buildTlas) {
                return;
            }

            boolean addressesUpdated = false;
            VkCommandBuffer commandBuffer = null;
            boolean commandBufferEnded = false;
            long commandRecordStart = System.nanoTime();
            try {
                if (!compactions.isEmpty()) {
                    writeCompactedBlasAddresses(compactions, true);
                    addressesUpdated = true;
                }
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    commandBuffer = encoder.allocateAndBeginTransientCommandBuffer();
                    VkCopyAccelerationStructureInfoKHR copyInfo = VkCopyAccelerationStructureInfoKHR.calloc(stack)
                        .sType$Default()
                        .mode(KHRAccelerationStructure.VK_COPY_ACCELERATION_STRUCTURE_MODE_COMPACT_KHR);
                    for (PendingCompaction item : compactions) {
                        copyInfo.src(item.section.bottomLevel.handle)
                            .dst(item.compacted.handle);
                        KHRAccelerationStructure.vkCmdCopyAccelerationStructureKHR(commandBuffer, copyInfo);
                    }
                    if (!compactions.isEmpty()) {
                        barrier(commandBuffer, stack,
                            KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                            KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                            KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                            KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
                    }
                    if (buildTlas) {
                        recordIncrementalTopLevelBuild(commandBuffer, stack);
                    }
                    int endResult = VK10.vkEndCommandBuffer(commandBuffer);
                    commandBufferEnded = true;
                    VulkanUtils.crashIfFailure(device, endResult,
                        "Failed to end BLAS compaction command buffer");
                    encoder.execute(commandBuffer);
                    timing.add(RayTracingFrameTiming.Segment.COMMAND_RECORD, commandRecordStart);
                    try (GpuFence fence = encoder.createFence()) {
                        encoder.submit();
                        long fenceWaitStart = System.nanoTime();
                        try {
                            if (!fence.awaitCompletion(5_000_000_000L)) {
                                throw new IllegalStateException("Timed out waiting for BLAS compaction");
                            }
                        } finally {
                            timing.add(RayTracingFrameTiming.Segment.FENCE_WAIT_CPU, fenceWaitStart);
                        }
                    }
                }
                for (PendingCompaction item : compactions) {
                    item.section.bottomLevel.commitCompactedStorage(item.compacted);
                }
            } catch (Throwable throwable) {
                if (commandBuffer != null && !commandBufferEnded) {
                    VK10.vkEndCommandBuffer(commandBuffer);
                }
                if (addressesUpdated) {
                    try {
                        writeCompactedBlasAddresses(compactions, false);
                    } catch (Throwable restoreFailure) {
                        throwable.addSuppressed(restoreFailure);
                    }
                }
                for (PendingCompaction item : compactions) {
                    try {
                        item.compacted.close();
                    } catch (Throwable closeFailure) {
                        throwable.addSuppressed(closeFailure);
                    }
                }
                throw throwable;
            }
        }

        private void buildAccelerationStructuresIncrementally(RayTracingFrameTiming timing) {
            List<DynamicCachedBlas> builtDynamic = new ArrayList<>();
            List<CachedBlas> builtStatic = new ArrayList<>();
            List<Integer> builtStaticIndices = new ArrayList<>();
            long commandRecordStart = System.nanoTime();
            VkCommandBuffer commandBuffer = null;
            boolean commandBufferEnded = false;
            long queryPool = VK10.VK_NULL_HANDLE;
            boolean queryPoolOwnedByCompaction = false;
            try {
                boolean allBlasBuilt = true;
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    commandBuffer = encoder.allocateAndBeginTransientCommandBuffer();
                    diagnosticCheckpoint(encoder, commandBuffer, "RT incremental AS begin");
                    boolean flushedSlabs = this.sectionMaterialCache.flushUploads(this.device, commandBuffer, stack);
                    flushedSlabs |= this.sectionLightCache.flushUploads(this.device, commandBuffer);
                    if (flushedSlabs) {
                        barrier(commandBuffer, stack,
                            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                            KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR
                                | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            VK10.VK_ACCESS_SHADER_READ_BIT);
                    }
                    barrier(commandBuffer, stack,
                        VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_ACCESS_HOST_WRITE_BIT,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK10.VK_ACCESS_SHADER_READ_BIT);
                    for (DynamicCachedBlas cached : this.dynamicInstances.blases()) {
                        if (!needsIncrementalDynamicBuild(this.topLevelBuilt, cached.built, cached.pendingUpdate)
                                || builtDynamic.size() >= BLAS_BUILDS_PER_FRAME) {
                            continue;
                        }
                        // Rebuild in place instead of using VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR.
                        // Animated submit paths may preserve the primitive count while changing quad
                        // order or other geometry details that Vulkan requires to remain identical for
                        // UPDATE. RADV reports such violations asynchronously as DEVICE_LOST at present.
                        recordBlas(commandBuffer, stack, cached.bottomLevel, false);
                        builtDynamic.add(cached);
                    }
                    diagnosticCheckpoint(encoder, commandBuffer, "RT incremental dynamic BLAS recorded");
                    int remainingBudget = BLAS_BUILDS_PER_FRAME - builtDynamic.size();
                    for (int i = 0; i < sectionBlas.size() && builtStatic.size() < remainingBudget; i++) {
                        CachedBlas cached = sectionBlas.get(i);
                        if (cached.built) {
                            continue;
                        }
                        builtStatic.add(cached);
                        builtStaticIndices.add(i);
                    }
                    boolean compactionEnabled = Boolean.getBoolean("rtest.blasCompaction");
                    if (!builtStatic.isEmpty()) {
                        if (compactionEnabled) {
                            VkQueryPoolCreateInfo poolInfo = VkQueryPoolCreateInfo.calloc(stack)
                                .sType$Default()
                                .queryType(KHRAccelerationStructure.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR)
                                .queryCount(builtStatic.size());
                            LongBuffer poolHandle = stack.callocLong(1);
                            int poolRes = VK10.vkCreateQueryPool(device.vkDevice(), poolInfo, null, poolHandle);
                            if (poolRes == VK10.VK_SUCCESS) {
                                queryPool = poolHandle.get(0);
                                VK10.vkCmdResetQueryPool(commandBuffer, queryPool, 0, builtStatic.size());
                            } else {
                                LOGGER.warn("RTest BLAS compaction query pool creation failed ({}); skipping compaction", poolRes);
                            }
                        }
                        if (!Boolean.getBoolean("rtest.disableBatchStaticBlas")) {
                            recordStaticBlasBatches(commandBuffer, builtStatic);
                        } else {
                            for (CachedBlas cached : builtStatic) {
                                recordBlas(commandBuffer, stack, cached.bottomLevel, false);
                            }
                        }
                        if (queryPool != VK10.VK_NULL_HANDLE) {
                            LongBuffer handles = stack.mallocLong(builtStatic.size());
                            for (int i = 0; i < builtStatic.size(); i++) {
                                handles.put(i, builtStatic.get(i).bottomLevel.handle);
                            }
                            KHRAccelerationStructure.vkCmdWriteAccelerationStructuresPropertiesKHR(
                                commandBuffer,
                                handles,
                                KHRAccelerationStructure.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR,
                                queryPool,
                                0
                            );
                        }
                    }
                    diagnosticCheckpoint(encoder, commandBuffer, "RT incremental section BLAS recorded");
                    for (DynamicCachedBlas cached : this.dynamicInstances.blases()) {
                        if (!cached.built && !builtDynamic.contains(cached)) {
                            allBlasBuilt = false;
                            break;
                        }
                    }
                    if (allBlasBuilt) {
                        for (CachedBlas cached : sectionBlas) {
                            if (!cached.built && !builtStatic.contains(cached)) {
                                allBlasBuilt = false;
                                break;
                            }
                        }
                    }
                    boolean deferTlasToCompaction = queryPool != VK10.VK_NULL_HANDLE;
                    if (!builtDynamic.isEmpty() || !builtStatic.isEmpty()) {
                        barrier(commandBuffer, stack,
                            KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                            KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                            KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                            KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
                    }
                    if (allBlasBuilt && !deferTlasToCompaction) {
                        recordIncrementalTopLevelBuild(commandBuffer, stack);
                    }
                    diagnosticCheckpoint(encoder, commandBuffer, "RT incremental AS builds recorded");
                    int endResult = VK10.vkEndCommandBuffer(commandBuffer);
                    commandBufferEnded = true;
                    VulkanUtils.crashIfFailure(device, endResult,
                        "Failed to end incremental acceleration-structure command buffer");
                    encoder.execute(commandBuffer);
                    timing.add(RayTracingFrameTiming.Segment.COMMAND_RECORD, commandRecordStart);
                    if (RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get()
                            && (this.dispatchTimingFrame <= 8 || allBlasBuilt)) {
                        LOGGER.info("RTest GPU diagnostic: incremental AS batch dispatch={} builds={} tlasBuild={}",
                            this.dispatchTimingFrame, builtDynamic.size() + builtStatic.size(), allBlasBuilt);
                    }
                    try (GpuFence fence = encoder.createFence()) {
                        encoder.submit();
                        long fenceWaitStart = System.nanoTime();
                        try {
                            if (!fence.awaitCompletion(5_000_000_000L)) {
                                throw new IllegalStateException("Timed out waiting for incremental acceleration-structure build");
                            }
                        } finally {
                            timing.add(RayTracingFrameTiming.Segment.FENCE_WAIT_CPU, fenceWaitStart);
                        }
                    }
                    for (DynamicCachedBlas dynamic : builtDynamic) {
                        dynamic.built = true;
                        dynamic.pendingUpdate = false;
                    }
                    for (CachedBlas section : builtStatic) {
                        section.built = true;
                        section.releaseVertexBuffer();
                    }
                    if (deferTlasToCompaction) {
                        queryPoolOwnedByCompaction = true;
                        compactStaticBlasesAndFinishTlas(builtStatic, builtStaticIndices, queryPool, allBlasBuilt, timing);
                    }
                    if (allBlasBuilt) {
                        this.topLevelBuilt = true;
                        this.topLevelUpdatePending = false;
                        // UPDATE may have read the source TLAS's old BLAS references. The build
                        // fence above has retired, so replaced/removed BLAS resources are now safe.
                        this.blasCache.retireCompleted();
                        this.sectionMaterialCache.retireCompleted();
                        this.sectionLightCache.retireCompleted();
                        this.dynamicInstances.retireCompleted();
                    }
                }
            } catch (Throwable throwable) {
                if (commandBuffer != null && !commandBufferEnded) {
                    // VulkanCommandEncoder cannot end a command buffer allocated directly by
                    // allocateAndBeginTransientCommandBuffer during its destroy() path.
                    VK10.vkEndCommandBuffer(commandBuffer);
                }
                if (queryPool != VK10.VK_NULL_HANDLE && !queryPoolOwnedByCompaction) {
                    VK10.vkDestroyQueryPool(device.vkDevice(), queryPool, null);
                }
                throw throwable;
            }
        }

        private void restoreTerrainTraversalInstances() {
            if (this.instanceBuffer == null) {
                return;
            }
            try (NativeBuffer.Mapped mapped = this.instanceBuffer.map()) {
                ByteBuffer buffer = mapped.buffer().order(ByteOrder.nativeOrder());
                for (int index = 0; index < this.sectionBlas.size(); index++) {
                    int offset = index * VkAccelerationStructureInstanceKHR.SIZEOF
                        + RayTracingTerrainTraversalAbi.INSTANCE_CUSTOM_INDEX_OFFSET;
                    int customIndex = buffer.getInt(offset) & RayTracingTerrainTraversalAbi.INSTANCE_CUSTOM_INDEX_MASK;
                    buffer.putInt(offset, customIndex
                        | (RayTracingTerrainTraversalAbi.TERRAIN_INSTANCE_MASK << 24));
                }
            }
        }

        private void recordTerrainTraversal(VkCommandBuffer commandBuffer, MemoryStack stack) {
            // The previous FSR depth image is still in GENERAL here. Build mip 0 from that
            // history, reduce it conservatively, then let the node traversal sample the complete
            // pyramid. The first frame is intentionally skipped because depth is uninitialized.
            barrier(commandBuffer, stack,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_HOST_WRITE_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            recordTerrainHiZ(commandBuffer, stack);
            VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                this.terrainTraversalPipeline);
            VK10.vkCmdBindDescriptorSets(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                this.terrainTraversalPipelineLayout, 0, stack.longs(this.terrainTraversalDescriptorSet), null);
            int groups = (this.terrainTraversalNodeCount + 63) / 64;
            VK10.vkCmdDispatch(commandBuffer, Math.max(1, groups), 1, 1);
            // VkAccelerationStructureBuildGeometryInfoKHR reads the same instance buffer as
            // the compute shader writes. Keep this dependency explicit before the TLAS UPDATE.
            barrier(commandBuffer, stack,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK10.VK_ACCESS_SHADER_READ_BIT);
        }

        private void recordTerrainHiZ(VkCommandBuffer commandBuffer, MemoryStack stack) {
            int width = (int)this.fsr.terrainHiZWidth();
            int height = (int)this.fsr.terrainHiZHeight();
            imageBarrier(commandBuffer, stack,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR
                    | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                this.fsr.depthImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL);
            imageBarrier(commandBuffer, stack,
                this.terrainHiZInitialized ? VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                    : VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                this.terrainHiZInitialized ? VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT : 0L,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                this.fsr.terrainHiZImage(),
                this.terrainHiZInitialized ? VK10.VK_IMAGE_LAYOUT_GENERAL : VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 1);
            VkImageCopy.Buffer copy = VkImageCopy.calloc(1, stack);
            copy.srcSubresource(VkImageSubresourceLayers.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                    .baseArrayLayer(0).layerCount(1));
            copy.dstSubresource(VkImageSubresourceLayers.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                    .baseArrayLayer(0).layerCount(1));
            copy.srcOffset().set(0, 0, 0);
            copy.dstOffset().set(0, 0, 0);
            copy.extent().set(width, height, 1);
            VK10.vkCmdCopyImage(commandBuffer, this.fsr.depthImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                this.fsr.terrainHiZImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, copy);
            imageBarrier(commandBuffer, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT,
                this.fsr.terrainHiZImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 1);

            int mipLevels = this.fsr.terrainHiZMipLevels();
            for (int level = 1; level < mipLevels; level++) {
                int sourceWidth = Math.max(1, width >> (level - 1));
                int sourceHeight = Math.max(1, height >> (level - 1));
                int targetWidth = Math.max(1, width >> level);
                int targetHeight = Math.max(1, height >> level);
                imageBarrier(commandBuffer, stack,
                    this.terrainHiZInitialized ? VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                        : VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    this.terrainHiZInitialized ? VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT : 0L,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    this.fsr.terrainHiZImage(),
                    this.terrainHiZInitialized ? VK10.VK_IMAGE_LAYOUT_GENERAL : VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_ASPECT_COLOR_BIT, level, 1);
                VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    this.terrainHiZPipeline);
                VK10.vkCmdBindDescriptorSets(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    this.terrainTraversalPipelineLayout, 0, stack.longs(this.terrainHiZDescriptorSets[level]), null);
                ByteBuffer push = stack.malloc(16).order(ByteOrder.nativeOrder());
                push.putInt(0, sourceWidth).putInt(4, sourceHeight).putInt(8, 1).putInt(12, 0);
                VK10.vkCmdPushConstants(commandBuffer, this.terrainTraversalPipelineLayout,
                    VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
                VK10.vkCmdDispatch(commandBuffer, (targetWidth + 7) / 8, (targetHeight + 7) / 8, 1);
                imageBarrier(commandBuffer, stack,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_SHADER_READ_BIT,
                    this.fsr.terrainHiZImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT, level, 1);
            }
            imageBarrier(commandBuffer, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                this.fsr.depthImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL);
            this.terrainHiZInitialized = true;
        }

        /** One invocation, no AS, no traceRay instruction, no images or hit shaders. */
        private static void runRaygenControlProbe(VulkanDevice device, VulkanCommandEncoder encoder,
                NativeBuffer output, long layout, long set, RayTracingSupport.Limits limits) {
            LOGGER.info("RTest GPU control: BEGIN (transfer/compute/raygen, no scene traversal)");
            long shader = 0L, controlPipeline = 0L;
            long computeShader = 0L, computePipeline = 0L;
            NativeBuffer sbt = null;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                shader = ShaderModule.create(device, RayTracingShaders.CONTROL_RAYGEN_SHADER,
                    Shaderc.shaderc_glsl_raygen_shader).handle;
                var stages = VkPipelineShaderStageCreateInfo.calloc(1, stack);
                stages.get(0).sType$Default().stage(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                    .module(shader).pName(stack.UTF8("main"));
                var groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(1, stack);
                groups.get(0).sType$Default().type(KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                    .generalShader(0).closestHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                    .anyHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                    .intersectionShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR);
                var info = VkRayTracingPipelineCreateInfoKHR.calloc(1, stack);
                info.get(0).sType$Default().pStages(stages).pGroups(groups).maxPipelineRayRecursionDepth(1).layout(layout);
                var handle = stack.callocLong(1);
                VulkanUtils.crashIfFailure(device, KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(
                    device.vkDevice(), 0L, 0L, info, null, handle), "Failed to create diagnostic raygen pipeline");
                controlPipeline = handle.get(0);
                computeShader = ShaderModule.create(device, RayTracingShaders.CONTROL_COMPUTE_SHADER,
                    Shaderc.shaderc_glsl_compute_shader).handle;
                var computeStage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(computeShader).pName(stack.UTF8("main"));
                var computeInfo = VkComputePipelineCreateInfo.calloc(1, stack);
                computeInfo.get(0).sType$Default().stage(computeStage).layout(layout);
                VulkanUtils.crashIfFailure(device, VK10.vkCreateComputePipelines(
                    device.vkDevice(), 0L, computeInfo, null, handle), "Failed to create diagnostic compute pipeline");
                computePipeline = handle.get(0);
                int stride = alignUp(limits.shaderGroupHandleSize(),
                    Math.max(limits.shaderGroupHandleAlignment(), limits.shaderGroupBaseAlignment()));
                sbt = NativeBuffer.createAligned(device, stride,
                    KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR
                        | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, true, limits.shaderGroupBaseAlignment());
                var groupHandle = stack.malloc(limits.shaderGroupHandleSize());
                VulkanUtils.crashIfFailure(device, KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR(
                    device.vkDevice(), controlPipeline, 0, 1, groupHandle), "Failed to retrieve diagnostic SBT handle");
                byte[] handleBytes = new byte[groupHandle.remaining()];
                groupHandle.duplicate().get(handleBytes);
                LOGGER.info("RTest GPU control: SBT handle={}", java.util.HexFormat.of().formatHex(handleBytes));
                try (NativeBuffer.Mapped mapped = sbt.map()) {
                    MemoryUtil.memCopy(MemoryUtil.memAddress(groupHandle), MemoryUtil.memAddress(mapped.buffer()), groupHandle.remaining());
                }
                try (NativeBuffer.Mapped mapped = output.map()) {
                    mapped.buffer().order(ByteOrder.nativeOrder()).putInt(0, 0);
                    mapped.buffer().putInt(4, 0).putInt(8, 0);
                    mapped.flushOnlyRange(0, 12);
                }
                VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
                VK10.vkCmdFillBuffer(cmd, output.buffer, 0L, 12L, 0x54494e49);
                barrier(cmd, stack, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT);
                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, computePipeline);
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, stack.longs(set), null);
                VK10.vkCmdDispatch(cmd, 1, 1, 1);
                diagnosticCheckpoint(encoder, cmd, "RT control after compute");
                diagnosticCheckpoint(encoder, cmd, "RT control before raygen");
                VK10.vkCmdBindPipeline(cmd, KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR, controlPipeline);
                VK10.vkCmdBindDescriptorSets(cmd, KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR,
                    layout, 0, stack.longs(set), null);
                var raygen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                    .deviceAddress(sbt.deviceAddress()).stride(stride).size(stride);
                var empty = VkStridedDeviceAddressRegionKHR.calloc(stack);
                KHRRayTracingPipeline.vkCmdTraceRaysKHR(cmd, raygen, empty, empty, empty, 1, 1, 1);
                barrier(cmd, stack, KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR
                        | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_ACCESS_HOST_READ_BIT);
                diagnosticCheckpoint(encoder, cmd, "RT control after raygen");
                VulkanUtils.crashIfFailure(device, VK10.vkEndCommandBuffer(cmd), "Failed to end diagnostic raygen command");
                encoder.execute(cmd);
                try (GpuFence fence = encoder.createFence()) {
                    encoder.submit();
                    if (!fence.awaitCompletion(5_000_000_000L)) {
                        device.graphicsQueue().waitIdle();
                        throw new IllegalStateException("Diagnostic raygen control timed out");
                    }
                }
                try (NativeBuffer.Mapped mapped = output.map()) {
                    mapped.flushOnlyWrittenRanges(); // Readback must not flush CPU writes over GPU results.
                    Vma.vmaInvalidateAllocation(device.vma(), output.allocation, 0L, 12L);
                    int value = mapped.buffer().order(ByteOrder.nativeOrder()).getInt(0);
                    int computeValue = mapped.buffer().getInt(4), transferValue = mapped.buffer().getInt(8);
                    LOGGER.info("RTest GPU control: readback raygen=0x{} compute=0x{} transfer=0x{}",
                        Integer.toHexString(value), Integer.toHexString(computeValue), Integer.toHexString(transferValue));
                    if (value != 0x52545052 || computeValue != 0x434f4d50 || transferValue != 0x54494e49)
                        throw new IllegalStateException("Diagnostic GPU control mismatch: raygen=" + Integer.toHexString(value)
                            + " compute=" + Integer.toHexString(computeValue) + " transfer=" + Integer.toHexString(transferValue));
                    LOGGER.info("RTest GPU control: COMPLETE, all three results verified");
                }
            } finally {
                if (sbt != null) sbt.close();
                if (controlPipeline != 0L) VK10.vkDestroyPipeline(device.vkDevice(), controlPipeline, null);
                if (shader != 0L) VK10.vkDestroyShaderModule(device.vkDevice(), shader, null);
                if (computePipeline != 0L) VK10.vkDestroyPipeline(device.vkDevice(), computePipeline, null);
                if (computeShader != 0L) VK10.vkDestroyShaderModule(device.vkDevice(), computeShader, null);
            }
        }

        private static void diagnosticCheckpoint(VulkanCommandEncoder frameEncoder,
                                                 VkCommandBuffer commandBuffer, String label) {
            if (!gpuCheckpointsEnabled()) return;
            var storage = ((com.rtest.mixin.VulkanCommandEncoderCheckpointAccessor)(Object)frameEncoder)
                .rtest$checkpointStorage();
            storage.recordCheckpoint(commandBuffer,
                com.mojang.blaze3d.vulkan.checkpoints.CheckpointExtension.CheckpointType.END_RENDER_PASS,
                () -> label);
        }

        private static boolean gpuCheckpointsEnabled() {
            return NvidiaRayTracingValidation.requested()
                || RayTracingClientConfig.INSTANCE.gpuCrashDiagnostics.get();
        }

        private VkCommandBufferHolder recordAccelerationStructuresAndDispatch(
            VulkanCommandEncoder frameEncoder,
            MemoryStack stack,
            RtestFsr3Upscaler.FrameToken fsrToken) {
            VkCommandBuffer commandBuffer = frameEncoder.allocateAndBeginTransientCommandBuffer();
            boolean commandBufferEnded = false;
            try {
            diagnosticCheckpoint(frameEncoder, commandBuffer, "RT begin");
            if (gpuTimestampsAvailable) {
                VK10.vkCmdResetQueryPool(commandBuffer, gpuTimestampQueryPool, 0, GPU_TIMESTAMP_COUNT);
            }
            writeGpuTimestamp(commandBuffer, 8, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            writeGpuTimestamp(commandBuffer, 6, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            if (this.atmosphere != null) {
                this.pendingAtmosphereToken = this.atmosphere.recordSky(commandBuffer,
                    this.atmosphereEyeRadiusKm, this.currentSunDirectionY);
                if (this.currentMoonSkyActive) {
                    this.pendingMoonAtmosphereToken = this.atmosphere.recordMoonSky(commandBuffer,
                        this.atmosphereEyeRadiusKm, this.currentMoonDirectionY);
                }
            }
            writeGpuTimestamp(commandBuffer, 7, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            writeGpuTimestamp(commandBuffer, 9, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            boolean terrainHistoryUsable = this.terrainTraversalEnabled && this.terrainTraversalPrimed
                && !fsrToken.reset() && !fsrToken.cameraCut();
            boolean terrainTraversalMaskReset = this.terrainTraversalEnabled
                && this.terrainTraversalPrimed && !terrainHistoryUsable;
            writeGpuTimestamp(commandBuffer, 4, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            if (this.terrainTraversalEnabled && !terrainHistoryUsable) {
                // A reset/cut invalidates the depth history just like it invalidates FSR/NRD;
                // rebuilding Hi-Z from an old view could reject a newly visible node.
                this.terrainHiZInitialized = false;
            }
            if (terrainTraversalMaskReset) {
                restoreTerrainTraversalInstances();
            }
            if (terrainHistoryUsable) {
                recordTerrainTraversal(commandBuffer, stack);
            }
            writeGpuTimestamp(commandBuffer, 10, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            this.fsr.prepareForRayTracing(commandBuffer);
            writeGpuTimestamp(commandBuffer, 11, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            boolean flushedRenderSlabs = this.sectionMaterialCache.flushUploads(this.device, commandBuffer, stack);
            flushedRenderSlabs |= this.sectionLightCache.flushUploads(this.device, commandBuffer);
            if (flushedRenderSlabs) {
                barrier(commandBuffer, stack,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR
                        | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_SHADER_READ_BIT);
            }
            List<DynamicCachedBlas> dynamicBuilds = new ArrayList<>();
            barrier(commandBuffer, stack, VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_ACCESS_HOST_WRITE_BIT,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
                    | KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK10.VK_ACCESS_SHADER_READ_BIT);
            for (DynamicCachedBlas cached : this.dynamicInstances.blases()) {
                if (!cached.built || cached.pendingUpdate) dynamicBuilds.add(cached);
            }
            int dynamicBuildBatches = recordDynamicBlasBatches(commandBuffer, dynamicBuilds);
            diagnosticCheckpoint(frameEncoder, commandBuffer, "RT dynamic BLAS recorded");

            writeGpuTimestamp(commandBuffer, 12, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            // Animated vertices can change BLAS bounds without changing the instance transform
            // or address. Refresh the TLAS after those builds before tracing the new geometry.
            boolean tlasBuildRecorded = needsTopLevelRefresh(this.topLevelBuilt,
                !dynamicBuilds.isEmpty(), this.topLevelUpdatePending,
                terrainHistoryUsable || terrainTraversalMaskReset);
            if (tlasBuildRecorded) {
                barrier(commandBuffer, stack,
                    VK10.VK_PIPELINE_STAGE_HOST_BIT,
                    VK10.VK_ACCESS_HOST_WRITE_BIT,
                    KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK10.VK_ACCESS_SHADER_READ_BIT);
                try (MemoryStack tlasStack = MemoryStack.stackPush()) {
                    VkAccelerationStructureBuildGeometryInfoKHR.Buffer tlasInfo = topLevelBuildInfo(
                        tlasStack, true);
                    VkAccelerationStructureBuildRangeInfoKHR tlasRange = VkAccelerationStructureBuildRangeInfoKHR
                        .calloc(tlasStack).primitiveCount(topLevel.primitiveCount);
                    PointerBuffer tlasRanges = tlasStack.mallocPointer(1).put(tlasRange.address());
                    tlasRanges.flip();
                    KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(commandBuffer, tlasInfo, tlasRanges);
                }
                barrier(commandBuffer, stack,
                    KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                    KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
                        | VK12.VK_ACCESS_SHADER_READ_BIT);
            }
            writeGpuTimestamp(commandBuffer, 5,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR);
            diagnosticCheckpoint(frameEncoder, commandBuffer, "RT TLAS ready / before trace");

            writeGpuTimestamp(commandBuffer, 13, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);

            if (this.pendingGpuLightTreeBuild && this.geometry.lightTree.gpuBuild()) {
                if (this.gpuLightTreeBuilder == null) {
                    this.gpuLightTreeBuilder = new GpuLightTreeBuilder(this.device);
                }
                if (this.gpuLightTreeBuilder.disabled) {
                    this.gpuLightTreeBuilder.writeCpuFallback(this.lightDataBuffer, this.geometry.lightTree);
                    barrier(commandBuffer, stack, VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_ACCESS_HOST_WRITE_BIT,
                        KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, VK10.VK_ACCESS_SHADER_READ_BIT);
                } else {
                    this.gpuLightTreeBuilder.record(commandBuffer, stack, this.lightDataBuffer,
                        this.geometry.lightTree.words()[1]);
                }
                this.pendingGpuLightTreeBuild = false;
            }

            // Previous-frame reservoirs were written by a prior RT dispatch on this queue.
            // Distinct read/write buffers also prohibit invocation races during spatial reuse.
            if (this.restirMode != 0) {
                barrier(commandBuffer, stack,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                    VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            }
            VK10.vkCmdBindPipeline(commandBuffer, KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR, pipeline);
            VK10.vkCmdBindDescriptorSets(
                commandBuffer,
                KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR,
                pipelineLayout,
                0,
                stack.longs(descriptorSet),
                null
            );
            long sbtAddress = shaderBindingTable.deviceAddress();
            VkStridedDeviceAddressRegionKHR raygen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                .deviceAddress(sbtAddress).stride(sbtStride).size(sbtStride);
            VkStridedDeviceAddressRegionKHR miss = VkStridedDeviceAddressRegionKHR.calloc(stack)
                .deviceAddress(sbtAddress + sbtStride).stride(sbtStride).size(3L * sbtStride);
            VkStridedDeviceAddressRegionKHR hit = VkStridedDeviceAddressRegionKHR.calloc(stack)
                .deviceAddress(sbtAddress + 4L * sbtStride).stride(sbtStride).size(3L * sbtStride);
            VkStridedDeviceAddressRegionKHR callable = VkStridedDeviceAddressRegionKHR.calloc(stack);
            writeGpuTimestamp(commandBuffer, 14, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            writeGpuTimestamp(commandBuffer, 0, KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR);
            if (this.splitPrimaryPass) {
                VkStridedDeviceAddressRegionKHR raygenPrimary = VkStridedDeviceAddressRegionKHR.calloc(stack)
                    .deviceAddress(sbtAddress + 7L * sbtStride).stride(sbtStride).size(sbtStride);
                KHRRayTracingPipeline.vkCmdTraceRaysKHR(commandBuffer, raygenPrimary, miss, hit, callable, outputWidth, outputHeight, 1);
                barrier(commandBuffer, stack,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, VK10.VK_ACCESS_SHADER_READ_BIT);
            }
            KHRRayTracingPipeline.vkCmdTraceRaysKHR(commandBuffer, raygen, miss, hit, callable, outputWidth, outputHeight, 1);
            diagnosticCheckpoint(frameEncoder, commandBuffer, "RT after trace");
            writeGpuTimestamp(commandBuffer, 1, KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR);
            writeGpuTimestamp(commandBuffer, 15, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            this.fsr.recordAfterRayTracing(commandBuffer, fsrToken, this.aerialPerspectiveEnabled,
                query -> {
                    writeGpuTimestamp(commandBuffer, query, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
                    if (gpuCheckpointsEnabled()) {
                        diagnosticCheckpoint(frameEncoder, commandBuffer, "RT post stage " + query);
                    }
                });
            this.terrainTraversalPrimed = this.terrainTraversalEnabled;
            writeGpuTimestamp(commandBuffer, 2, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            imageBarrier(commandBuffer, stack,
                VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK12.VK_ACCESS_SHADER_WRITE_BIT,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                this.fsr.displayImage(),
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL);
            // The target is Minecraft's main attachment. This command buffer is appended to the
            // shared encoder after the LevelRenderer frame graph, so synchronize the preceding
            // color-attachment writes before replacing it with the FSR display image.
            imageBarrier(commandBuffer, stack,
                VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                targetImage,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkImageCopy.Buffer imageCopy = VkImageCopy.calloc(1, stack);
            imageCopy.srcSubresource(VkImageSubresourceLayers.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                    .baseArrayLayer(0).layerCount(1));
            imageCopy.dstSubresource(VkImageSubresourceLayers.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                    .baseArrayLayer(0).layerCount(1));
            imageCopy.srcOffset().set(0, 0, 0);
            imageCopy.dstOffset().set(0, 0, 0);
            imageCopy.extent().set(displayWidth, displayHeight, 1);
            VK10.vkCmdCopyImage(commandBuffer, this.fsr.displayImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                    targetImage, VK10.VK_IMAGE_LAYOUT_GENERAL, imageCopy);
            diagnosticCheckpoint(frameEncoder, commandBuffer, "RT display copied");
            writeGpuTimestamp(commandBuffer, 3, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT);
            writeGpuTimestamp(commandBuffer, 30, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
            imageBarrier(commandBuffer, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                // Screen effects/GUI use the target before the final swapchain transfer.
                // Submission order alone does not make the copy visible to attachment loads.
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
                    | VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR
                    | VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                    | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                    | VK10.VK_ACCESS_SHADER_READ_BIT,
                targetImage,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL);
            int endResult = VK10.vkEndCommandBuffer(commandBuffer);
            commandBufferEnded = true;
            VulkanUtils.crashIfFailure(device, endResult, "Failed to end ray-tracing command buffer");
            return new VkCommandBufferHolder(commandBuffer, dynamicBuilds, tlasBuildRecorded, dynamicBuildBatches);
            } catch (Throwable throwable) {
                if (!commandBufferEnded) {
                    // The pass owns this direct command buffer, not VulkanCommandEncoder's
                    // private currentCommandBuffer slot; finish it before encoder.destroy().
                    VK10.vkEndCommandBuffer(commandBuffer);
                }
                if (this.pendingAtmosphereToken != 0L) {
                    try {
                        this.atmosphere.abandon(this.pendingAtmosphereToken);
                        this.pendingAtmosphereToken = 0L;
                    } catch (Throwable rollbackFailure) {
                        throwable.addSuppressed(rollbackFailure);
                    }
                }
                if (this.pendingMoonAtmosphereToken != 0L) {
                    try {
                        this.atmosphere.moonAbandon(this.pendingMoonAtmosphereToken);
                        this.pendingMoonAtmosphereToken = 0L;
                    } catch (Throwable rollbackFailure) {
                        throwable.addSuppressed(rollbackFailure);
                    }
                }
                throw throwable;
            }
        }

        private void logTerrainTraversalStats(int frame) {
            long triangleCount = 0L;
            long vertexBytes = 0L;
            long blasStorageBytes = 0L;
            int coarseSections = 0;
            for (SceneGeometry.SectionGeometry section : this.geometry.sections) {
                triangleCount += section.triangleCount();
                if (section.terrainNodeKey().level() > 0) coarseSections++;
            }
            for (CachedBlas cached : this.sectionBlas) {
                if (cached.vertexBuffer != null) {
                    vertexBytes += cached.vertexBuffer.size;
                }
                blasStorageBytes += cached.bottomLevel.storage.size;
            }
            long tlasStorageBytes = this.topLevel == null ? 0L : this.topLevel.storage.size;
            LOGGER.info(
                "RTest terrain traversal stats: frame={} nodes={} coarse_sections={} native_sections={} triangles={} "
                    + "blas_storage_bytes={} tlas_storage_bytes={} instance_bytes={} metadata_bytes={} address_bytes={} "
                    + "hiz={}x{} mips={} dynamic_slots={}",
                frame,
                this.terrainTraversalNodeCount,
                coarseSections,
                this.geometry.sections.size() - coarseSections,
                triangleCount,
                blasStorageBytes,
                tlasStorageBytes,
                this.instanceBuffer == null ? 0L : this.instanceBuffer.size,
                this.terrainNodeMetadataBuffer == null ? 0L : this.terrainNodeMetadataBuffer.size,
                this.terrainBlasAddressBuffer == null ? 0L : this.terrainBlasAddressBuffer.size,
                this.fsr.terrainHiZWidth(), this.fsr.terrainHiZHeight(), this.fsr.terrainHiZMipLevels(),
                this.dynamicSlotCapacity);
        }

        private void writeGpuTimestamp(VkCommandBuffer commandBuffer, int queryIndex, int stageMask) {
            if (gpuTimestampsAvailable) {
                VK10.vkCmdWriteTimestamp(commandBuffer, stageMask, gpuTimestampQueryPool, queryIndex);
            }
        }

        private double[] readGpuTimestamps(MemoryStack stack) {
            if (!gpuTimestampsAvailable) {
                return null;
            }
            LongBuffer values = stack.mallocLong(GPU_TIMESTAMP_COUNT);
            int result = VK10.vkGetQueryPoolResults(
                vkDevice, gpuTimestampQueryPool, 0, GPU_TIMESTAMP_COUNT,
                values, Long.BYTES, VK10.VK_QUERY_RESULT_64_BIT);
            if (result != VK10.VK_SUCCESS) {
                LOGGER.debug("RTest GPU timestamp query unavailable: result={}", result);
                return null;
            }
            double[] milliseconds = new double[35];
            milliseconds[0] = (values.get(1) - values.get(0)) * gpuTimestampPeriodNs / 1_000_000.0;
            milliseconds[1] = (values.get(2) - values.get(1)) * gpuTimestampPeriodNs / 1_000_000.0;
            milliseconds[2] = (values.get(3) - values.get(0)) * gpuTimestampPeriodNs / 1_000_000.0;
            milliseconds[3] = this.terrainTraversalEnabled
                ? (values.get(5) - values.get(4)) * gpuTimestampPeriodNs / 1_000_000.0 : 0.0;
            milliseconds[4] = (values.get(7) - values.get(6)) * gpuTimestampPeriodNs / 1_000_000.0;
            for (int i = 0; i < 22; i++) {
                milliseconds[5 + i] = (values.get(9 + i) - values.get(8 + i))
                    * gpuTimestampPeriodNs / 1_000_000.0;
            }
            // Post milestones are nested inside the post/display interval, not additive to it.
            milliseconds[27] = (values.get(31) - values.get(28)) * gpuTimestampPeriodNs / 1_000_000.0;
            for (int i = 0; i < 7; i++) {
                milliseconds[28 + i] = (values.get(32 + i) - values.get(31 + i))
                    * gpuTimestampPeriodNs / 1_000_000.0;
            }
            return milliseconds;
        }

        private static double formatGpuMs(double value) {
            return Math.round(value * 1000.0) / 1000.0;
        }

        private static void imageBarrier(
            org.lwjgl.vulkan.VkCommandBuffer commandBuffer,
            MemoryStack stack,
            long sourceStage,
            long sourceAccess,
            long destinationStage,
            long destinationAccess,
            long image,
            int oldLayout,
            int newLayout
        ) {
            imageBarrier(commandBuffer, stack, sourceStage, sourceAccess, destinationStage, destinationAccess,
                image, oldLayout, newLayout, VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 1);
        }

        private static void imageBarrier(
            org.lwjgl.vulkan.VkCommandBuffer commandBuffer,
            MemoryStack stack,
            long sourceStage,
            long sourceAccess,
            long destinationStage,
            long destinationAccess,
            long image,
            int oldLayout,
            int newLayout,
            int aspectMask,
            int baseMipLevel,
            int levelCount
        ) {
            VkImageMemoryBarrier2.Buffer imageBarrier = VkImageMemoryBarrier2.calloc(1, stack).sType$Default()
                .srcStageMask(sourceStage).srcAccessMask(sourceAccess)
                .dstStageMask(destinationStage).dstAccessMask(destinationAccess)
                .oldLayout(oldLayout).newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image);
            imageBarrier.subresourceRange(new VkImageSubresourceRange(stack.malloc(VkImageSubresourceRange.SIZEOF))
                .aspectMask(aspectMask)
                .baseMipLevel(baseMipLevel).levelCount(levelCount)
                .baseArrayLayer(0).layerCount(1));
            VkDependencyInfo dependencyInfo = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(imageBarrier);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependencyInfo);
        }

        private static void barrier(
            org.lwjgl.vulkan.VkCommandBuffer commandBuffer,
            MemoryStack stack,
            long sourceStage,
            long sourceAccess,
            long destinationStage,
            long destinationAccess
        ) {
            VkMemoryBarrier2.Buffer memoryBarrier = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                .srcStageMask(sourceStage).srcAccessMask(sourceAccess)
                .dstStageMask(destinationStage).dstAccessMask(destinationAccess);
            VkDependencyInfo dependencyInfo = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(memoryBarrier);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependencyInfo);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            Throwable failure = null;
            GpuFence pendingFence = this.pendingFrameFence;
            this.pendingFrameFence = null;
            if (pendingFence != null) {
                try {
                    if (!pendingFence.awaitCompletion(5_000_000_000L)) {
                        throw new IllegalStateException("Timed out waiting for pending RTest RT submission during close");
                    }
                } catch (Throwable waitFailure) {
                    failure = waitFailure;
                } finally {
                    failure = closeAndCapture(pendingFence, failure);
                }
            }
            closed = true;
            // The encoder owns two command pools, transient upload allocators, a semaphore and
            // a destruction queue. Waiting for the queue is not enough; omitting destroy() leaks
            // that native state every time the RT pass is recreated. Continue wrapper teardown
            // even if one native close reports a device-loss/runtime failure.
            failure = closeAndCapture(() -> encoder.destroy(), failure);
            if (failure != null) {
                // VulkanCommandEncoder.destroy() normally waits for the graphics queue. Keep a
                // fallback for a failed submit/timeout path where its internal cleanup throws
                // before reaching that wait.
                try {
                    device.graphicsQueue().waitIdle();
                } catch (Throwable waitFailure) {
                    failure.addSuppressed(waitFailure);
                }
            }
            if (gpuTimestampQueryPool != 0L) {
                VK10.vkDestroyQueryPool(vkDevice, gpuTimestampQueryPool, null);
            }
            if (terrainHiZPipeline != 0L) VK10.vkDestroyPipeline(vkDevice, terrainHiZPipeline, null);
            if (terrainTraversalPipeline != 0L) VK10.vkDestroyPipeline(vkDevice, terrainTraversalPipeline, null);
            if (terrainTraversalPipelineLayout != 0L) VK10.vkDestroyPipelineLayout(vkDevice, terrainTraversalPipelineLayout, null);
            if (terrainTraversalDescriptorPool != 0L) VK10.vkDestroyDescriptorPool(vkDevice, terrainTraversalDescriptorPool, null);
            if (terrainTraversalDescriptorSetLayout != 0L) VK10.vkDestroyDescriptorSetLayout(vkDevice, terrainTraversalDescriptorSetLayout, null);
            if (terrainHiZShaderModule != 0L) VK10.vkDestroyShaderModule(vkDevice, terrainHiZShaderModule, null);
            if (terrainTraversalShaderModule != 0L) VK10.vkDestroyShaderModule(vkDevice, terrainTraversalShaderModule, null);
            VK10.vkDestroyPipeline(vkDevice, pipeline, null);
            VK10.vkDestroyPipelineLayout(vkDevice, pipelineLayout, null);
            VK10.vkDestroyDescriptorPool(vkDevice, descriptorPool, null);
            VK10.vkDestroyDescriptorSetLayout(vkDevice, descriptorSetLayout, null);
            for (long shaderModule : shaderModules) {
                if (shaderModule != 0L) {
                    VK10.vkDestroyShaderModule(vkDevice, shaderModule, null);
                }
            }
            failure = closeAndCapture(topLevel, failure);
            failure = closeAndCapture(shaderBindingTable, failure);
            failure = closeAndCapture(primaryCacheBuffer, failure);
            failure = closeAndCapture(outputBuffer, failure);
            failure = closeAndCapture(atmosphereCameraBuffer, failure);
            failure = closeAndCapture(weatherSolver, failure);
            failure = closeAndCapture(atmosphere, failure);
            failure = closeAndCapture(restirPreviousBuffer, failure);
            failure = closeAndCapture(restirCurrentBuffer, failure);
            failure = closeAndCapture(restirParamsBuffer, failure);
            failure = closeAndCapture(cameraBuffer, failure);
            failure = closeAndCapture(sectionMaterialCache, failure);
            failure = closeAndCapture(sectionLightCache, failure);
            failure = closeAndCapture(sectionMaterialAddressesBuffer, failure);
            for (NativeBuffer retiredPalette : this.retiredPaletteBuffers) {
                failure = closeAndCapture(retiredPalette, failure);
            }
            this.retiredPaletteBuffers.clear();
            failure = closeAndCapture(materialPaletteBuffer, failure);
            failure = closeAndCapture(materialBuffer, failure);
            failure = closeAndCapture(gpuLightTreeBuilder, failure);
            failure = closeAndCapture(lightDataBuffer, failure);
            failure = closeAndCapture(pbrBuffer, failure);
            failure = closeAndCapture(terrainTraversalParamsBuffer, failure);
            failure = closeAndCapture(terrainBlasAddressBuffer, failure);
            failure = closeAndCapture(terrainNodeMetadataBuffer, failure);
            failure = closeAndCapture(scratchBuffer, failure);
            failure = closeAndCapture(instanceBuffer, failure);
            failure = closeAndCapture(dynamicMotionMetadataBuffer, failure);
            failure = closeAndCapture(dynamicInstances, failure);
            rethrow(failure);
        }

    private record VkCommandBufferHolder(org.lwjgl.vulkan.VkCommandBuffer commandBuffer,
                                         List<DynamicCachedBlas> dynamicBuilds, boolean tlasBuildRecorded, int dynamicBuildBatches) {
    }

    private static String loadShaderResource(String path) {
        try (var stream = RayTracingVulkanPass.class.getClassLoader().getResourceAsStream(path)) {
            if (stream == null) throw new IllegalStateException("Missing shader resource: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Could not read shader resource: " + path, exception);
        }
    }

    private static final class GpuLightTreeBuilder implements AutoCloseable {
        final VulkanDevice device;
        long setLayout, pool, set, layout, pipeline, shader;
        boolean disabled;

        GpuLightTreeBuilder(VulkanDevice device) {
            this.device = device;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var vk = device.vkDevice();
                var h = stack.callocLong(1);
                var binding = VkDescriptorSetLayoutBinding.calloc(1, stack).binding(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                VulkanUtils.crashIfFailure(device, VK10.vkCreateDescriptorSetLayout(vk,
                    VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(binding), null, h), "Light tree descriptor layout");
                setLayout = h.get(0);
                var size = VkDescriptorPoolSize.calloc(1, stack).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
                VulkanUtils.crashIfFailure(device, VK10.vkCreateDescriptorPool(vk,
                    VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(1).pPoolSizes(size), null, h), "Light tree descriptor pool");
                pool = h.get(0);
                VulkanUtils.crashIfFailure(device, VK10.vkAllocateDescriptorSets(vk,
                    VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool).pSetLayouts(stack.longs(setLayout)), h), "Light tree descriptor set");
                set = h.get(0);
                var push = VkPushConstantRange.calloc(1, stack).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(12);
                VulkanUtils.crashIfFailure(device, VK10.vkCreatePipelineLayout(vk,
                    VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout)).pPushConstantRanges(push), null, h), "Light tree pipeline layout");
                layout = h.get(0);
                shader = ShaderModule.create(device, loadShaderResource("rtest/shaders/light_tree_build.comp"), Shaderc.shaderc_glsl_compute_shader).handle;
                var stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(shader).pName(stack.UTF8("main"));
                var info = VkComputePipelineCreateInfo.calloc(1, stack);
                info.get(0).sType$Default().stage(stage).layout(layout);
                VulkanUtils.crashIfFailure(device, VK10.vkCreateComputePipelines(vk, 0L, info, null, h), "Light tree compute pipeline");
                pipeline = h.get(0);
            } catch (RuntimeException failure) {
                close();
                disabled = true;
                com.mojang.logging.LogUtils.getLogger().warn("RTest GPU light tree initialization failed; CPU heap fallback", failure);
            }
        }

        void writeCpuFallback(NativeBuffer buffer, RayTracingLightTree.Data data) {
            try (var mapped = buffer.map()) {
                for (int word : data.completeOnCpu()) mapped.buffer().putInt(word);
            }
        }

        void record(VkCommandBuffer cmd, MemoryStack stack, NativeBuffer buffer, int n) {
            var info = VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer.buffer).offset(0).range(buffer.size);
            var write = VkWriteDescriptorSet.calloc(1, stack).sType$Default().dstSet(set).dstBinding(0)
                .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
            VK10.vkUpdateDescriptorSets(device.vkDevice(), write, null);
            var barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_HOST_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, stack.longs(set), null);
            dispatch(cmd, stack, n - 1, n, false);
            barrier.srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            for (int first = Integer.highestOneBit(n - 1) - 1; first >= 255; first = (first - 1) / 2) {
                VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
                dispatch(cmd, stack, first, Math.min(first + 1, n - 1 - first), false);
            }
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
            // The top 255 nodes fit in one group: 128 -> 64 -> ... -> 1.
            dispatch(cmd, stack, 127, 128, true);
            barrier.dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, 0, barrier, null, null);
        }

        void buildOrFallback(NativeBuffer buffer, RayTracingLightTree.Data data) {
            long start = System.nanoTime();
            if (!disabled) {
                try {
                    int dispatches = build(buffer, data.words()[1]);
                    long hostBytes = (8L + data.words()[7] - data.words()[4] + data.words().length - (data.words()[7] + data.words()[1])) * Integer.BYTES;
                    com.mojang.logging.LogUtils.getLogger().info("RTest GPU light tree: emitters={}, nodes={}, dispatches={}, host_upload_bytes={}, build_submit_wait_ms={}",
                        data.emitterCount(), data.words()[0], dispatches, hostBytes, (System.nanoTime()-start)/1_000_000.0);
                    return;
                } catch (RuntimeException failure) {
                    disabled = true;
                    com.mojang.logging.LogUtils.getLogger().warn("RTest GPU light tree build failed; CPU heap fallback", failure);
                }
            }
            try (var mapped = buffer.map()) {
                for (int word : data.completeOnCpu()) mapped.buffer().putInt(word);
            }
        }

        private int build(NativeBuffer buffer, int n) {
            VulkanCommandEncoder encoder = new VulkanCommandEncoder(device);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var info = VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer.buffer).offset(0).range(buffer.size);
                var write = VkWriteDescriptorSet.calloc(1, stack).sType$Default().dstSet(set).dstBinding(0)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
                VK10.vkUpdateDescriptorSets(device.vkDevice(), write, null);
                var cmd = encoder.allocateAndBeginTransientCommandBuffer();
                var barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_HOST_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
                VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, stack.longs(set), null);
                dispatch(cmd, stack, n-1, n, false);
                int dispatches = 1;
                barrier.srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
                for (int first = Integer.highestOneBit(n-1)-1; first >= 255; first = (first-1)/2) {
                    VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
                    dispatch(cmd, stack, first, Math.min(first+1, n-1-first), false);
                    dispatches++;
                }
                VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null);
                // The top 255 nodes fit in one group: 128 -> 64 -> ... -> 1.
                dispatch(cmd, stack, 127, 128, true);
                dispatches++;
                barrier.dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT);
                VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, 0, barrier, null, null);
                VulkanUtils.crashIfFailure(device, VK10.vkEndCommandBuffer(cmd), "Light tree end command");
                encoder.execute(cmd);
                try (var fence = encoder.createFence()) {
                    encoder.submit();
                    if (!fence.awaitCompletion(5_000_000_000L)) {
                        device.graphicsQueue().waitIdle();
                        throw new IllegalStateException("GPU light tree build timed out");
                    }
                }
                return dispatches;
            } finally {
                // Retire command pools before any fallback host write or publication.
                try { encoder.destroy(); }
                catch (RuntimeException failure) { device.graphicsQueue().waitIdle(); throw failure; }
            }
        }

        private void dispatch(VkCommandBuffer cmd, MemoryStack stack, int first, int count, boolean fused) {
            VK10.vkCmdPushConstants(cmd, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(first, count, fused ? 1 : 0));
            VK10.vkCmdDispatch(cmd, Math.min(65535, (count+127)/128), 1, 1);
        }

        @Override public void close() {
            var vk = device.vkDevice();
            if (pipeline != 0) VK10.vkDestroyPipeline(vk, pipeline, null);
            if (shader != 0) VK10.vkDestroyShaderModule(vk, shader, null);
            if (layout != 0) VK10.vkDestroyPipelineLayout(vk, layout, null);
            if (pool != 0) VK10.vkDestroyDescriptorPool(vk, pool, null);
            if (setLayout != 0) VK10.vkDestroyDescriptorSetLayout(vk, setLayout, null);
            pipeline = shader = layout = pool = setLayout = set = 0;
        }
    }

    private static final class ShaderModule {
        private final long handle;
        private boolean close;

        private ShaderModule(long handle) {
            this.handle = handle;
        }

        private static ShaderModule create(VulkanDevice device, String source, int kind) {
            long compiler = Shaderc.shaderc_compiler_initialize();
            long options = Shaderc.shaderc_compile_options_initialize();
            long result = 0L;
            long shaderModule = 0L;
            // Pass the source through freshly allocated native buffers instead of LWJGL's
            // CharSequence overload. That overload copies the whole source onto the thread's
            // 64 KiB MemoryStack, and the ray-generation shader is larger than that. The source
            // buffer must NOT be NUL-terminated: LWJGL passes its remaining() as the byte length,
            // and a trailing NUL is reported by glslang as an unexpected token.
            ByteBuffer sourceBytes = MemoryUtil.memUTF8(source, false);
            ByteBuffer sourceName = MemoryUtil.memASCII("rtest_rt.glsl", true);
            ByteBuffer entryPoint = MemoryUtil.memASCII("main", true);
            try {
                Shaderc.shaderc_compile_options_set_source_language(options, Shaderc.shaderc_source_language_glsl);
                Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
                Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
                result = Shaderc.shaderc_compile_into_spv(compiler, sourceBytes, kind, sourceName, entryPoint, options);
                int status = Shaderc.shaderc_result_get_compilation_status(result);
                if (status != Shaderc.shaderc_compilation_status_success) {
                    throw new IllegalStateException("Shaderc ray-tracing compilation failed: " + Shaderc.shaderc_result_get_error_message(result));
                }
                ByteBuffer spirv = Shaderc.shaderc_result_get_bytes(result);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv);
                    LongBuffer handle = stack.callocLong(1);
                    VulkanUtils.crashIfFailure(
                        device,
                        VK10.vkCreateShaderModule(device.vkDevice(), moduleInfo, null, handle),
                        "Failed to create ray-tracing shader module"
                    );
                    shaderModule = handle.get(0);
                    try {
                        return new ShaderModule(shaderModule);
                    } catch (Throwable throwable) {
                        VK10.vkDestroyShaderModule(device.vkDevice(), shaderModule, null);
                        shaderModule = 0L;
                        throw throwable;
                    }
                }
            } finally {
                MemoryUtil.memFree(sourceBytes);
                MemoryUtil.memFree(sourceName);
                MemoryUtil.memFree(entryPoint);
                if (result != 0L) Shaderc.shaderc_result_release(result);
                Shaderc.shaderc_compile_options_release(options);
                Shaderc.shaderc_compiler_release(compiler);
            }
        }
    }

    private static void closeDuringFailure(AutoCloseable resource, Throwable failure) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Throwable cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private static Throwable closeAndCapture(AutoCloseable resource) {
        return closeAndCapture(resource, null);
    }

    private static Throwable closeAndCapture(AutoCloseable resource, Throwable failure) {
        if (resource == null) {
            return failure;
        }
        try {
            resource.close();
        } catch (Throwable cleanupFailure) {
            if (failure == null) {
                return cleanupFailure;
            }
            failure.addSuppressed(cleanupFailure);
        }
        return failure;
    }

    private static void rethrow(Throwable failure) {
        if (failure == null) {
            return;
        }
        if (failure instanceof RuntimeException exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Vulkan resource teardown failed", failure);
    }

    private static int alignUp(int value, int alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }

    boolean hasPresentedFrame() {
        return this.presentedFrame && !this.closed;
    }

    static Set<Long> representedBlockEntities() {
        return representedBlockEntities;
    }

    static void clearRepresentedBlockEntities() {
        representedBlockEntities = Set.of();
    }
}
