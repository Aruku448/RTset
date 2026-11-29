package com.rtest.client.fsr;

import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.logging.LogUtils;
import com.rtest.client.HdrSupport;
import com.rtest.client.RayTracingClientConfig;
import com.rtest.client.atmosphere.WeatherState;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.slf4j.Logger;

/** Owns FSR 3 input/history images and records the complete temporal upscaler chain. */
public final class RtestFsr3 implements AutoCloseable {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int COMMON_USAGE = VK12.VK_IMAGE_USAGE_SAMPLED_BIT
            | VK12.VK_IMAGE_USAGE_STORAGE_BIT
            | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT
            | VK12.VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    private static final int DISPLAY_USAGE = VK12.VK_IMAGE_USAGE_STORAGE_BIT
            | VK12.VK_IMAGE_USAGE_TRANSFER_SRC_BIT;

    private final RtestVulkanContext context;
    private final RtestVulkanImage sceneColor;
    private final RtestVulkanImage motion;
    private final RtestVulkanImage depth;
    private final RtestVulkanImage terrainHiZ;
    private final RtestVulkanImage reactive;
    private final RtestVulkanImage transparency;
    private final RtestVulkanImage displayOutput;
    private final RtestVulkanImage physicalAerialL;
    private final RtestVulkanImage cloudShadowMap;
    private final long cloudShadowSampler;
    private final RtestFsr3Upscaler upscaler;
    private final NrdDenoiser nrd;
    private final AerialPerspectiveComposite aerialComposite;
    private CloudVolumePass clouds;
    private boolean cloudFailed;
    private FroxelVolumePass froxels;
    private boolean froxelFailed;
    private RtestFrameGeneration frameGeneration;
    private boolean frameGenerationFailed;
    private RtestFsrCamera currentCamera;
    private long currentSceneRevision;
    private long currentAtlasView;
    private long currentAtlasSampler;
    private float currentSunDirectionX;
    private float currentSunDirectionY = 1.0F;
    private float currentSunDirectionZ;
    private float currentSunIntensity = 1.0F;
    private float currentRain;
    private float currentThunder;
    private WeatherState currentWeather = WeatherState.clearDefaults();
    private float currentMoonDirectionX;
    private float currentMoonDirectionY = 1.0F;
    private float currentMoonDirectionZ;
    private float currentMoonIrradiance;
    private float cloudSeconds;
    private long atmosphereSkyView;
    private long atmosphereTransmittanceView;
    private float atmosphereEyeRadiusKm;
    private long froxelLightBuffer;
    private long froxelLightSize;
    private float froxelOriginX, froxelOriginY, froxelOriginZ;
    private float froxelDaylight = 1.0F;
    private float froxelStrength;
    private float flashlightPosX, flashlightPosY, flashlightPosZ, flashlightIntensity;
    private float flashlightDirX, flashlightDirY, flashlightDirZ = 1.0F, flashlightCosInner = 0.98F;
    private float flashlightColR = 1.0F, flashlightColG = 0.955F, flashlightColB = 0.885F, flashlightCosOuter = 0.857F;
    private NrdDenoiser.FrameToken nrdToken;
    private boolean nrdWasEnabled;
    private boolean denoiserModeLogged;
    private RtestDenoiserMode frameDenoiserMode = RtestDenoiserMode.OFF;
    private float frameNrdStrength;
    private boolean guideDescriptorsInitialized;
    private boolean inputsInitialized;
    private boolean closed;

    private RtestFsr3(RtestVulkanContext context, RtestVulkanImage sceneColor,
                     RtestVulkanImage motion, RtestVulkanImage depth,
                     RtestVulkanImage terrainHiZ, RtestVulkanImage reactive, RtestVulkanImage transparency,
                     RtestVulkanImage displayOutput, RtestVulkanImage physicalAerialL,
                     RtestVulkanImage cloudShadowMap, long cloudShadowSampler,
                     RtestFsr3Upscaler upscaler, NrdDenoiser nrd,
                     AerialPerspectiveComposite aerialComposite) {
        this.context = context;
        this.sceneColor = sceneColor;
        this.motion = motion;
        this.depth = depth;
        this.terrainHiZ = terrainHiZ;
        this.reactive = reactive;
        this.transparency = transparency;
        this.displayOutput = displayOutput;
        this.physicalAerialL = physicalAerialL;
        this.cloudShadowMap = cloudShadowMap;
        this.cloudShadowSampler = cloudShadowSampler;
        this.upscaler = upscaler;
        this.nrd = nrd;
        this.aerialComposite = aerialComposite;
    }

    public static RtestFsr3 create(VulkanDevice device, int renderWidth, int renderHeight,
                                   int displayWidth, int displayHeight,
                                   RtestFsrQualityMode qualityMode) {
        RtestVulkanContext context = new RtestVulkanContext(device);
        List<RtestVulkanImage> created = new ArrayList<>();
        NrdDenoiser nrd = null;
        RtestFsr3Upscaler upscaler = null;
        AerialPerspectiveComposite aerialComposite = null;
        try {
            RtestVulkanImage scene = own(created, context.createImage2D(renderWidth, renderHeight,
                    VK12.VK_FORMAT_R16G16B16A16_SFLOAT, COMMON_USAGE, "RTest FSR scene color"));
            RtestVulkanImage motion = own(created, context.createImage2D(renderWidth, renderHeight,
                    VK12.VK_FORMAT_R16G16_SFLOAT, COMMON_USAGE, "RTest FSR motion"));
            RtestVulkanImage depth = own(created, context.createImage2D(renderWidth, renderHeight,
                    VK12.VK_FORMAT_R32_SFLOAT, COMMON_USAGE, "RTest FSR depth"));
            int terrainHiZLevels = 1 + (31 - Integer.numberOfLeadingZeros(Math.max(renderWidth, renderHeight)));
            RtestVulkanImage terrainHiZ = own(created, context.createMipmappedImage2D(
                    renderWidth, renderHeight, terrainHiZLevels, VK12.VK_FORMAT_R32_SFLOAT,
                    VK12.VK_IMAGE_USAGE_SAMPLED_BIT | VK12.VK_IMAGE_USAGE_STORAGE_BIT
                        | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    "RTest terrain Hi-Z"));
            RtestVulkanImage reactive = own(created, context.createImage2D(renderWidth, renderHeight,
                    VK12.VK_FORMAT_R8G8B8A8_UNORM, COMMON_USAGE, "RTest FSR reactive mask"));
            RtestVulkanImage transparency = own(created, context.createImage2D(renderWidth, renderHeight,
                    VK12.VK_FORMAT_R8G8B8A8_UNORM, COMMON_USAGE, "RTest FSR transparency mask"));
            int displayFormat = HdrSupport.isActive()
                    ? VK12.VK_FORMAT_R16G16B16A16_SFLOAT
                    : VK12.VK_FORMAT_R8G8B8A8_UNORM;
            RtestVulkanImage display = own(created, context.createImage2D(displayWidth, displayHeight,
                    displayFormat, DISPLAY_USAGE, "RTest FSR display output"));
            nrd = NrdDenoiser.create(context, renderWidth, renderHeight, scene, motion);
            RtestVulkanImage physicalAerialL = own(created, context.createImage2D(
                    renderWidth, renderHeight, VK12.VK_FORMAT_R16G16B16A16_SFLOAT, COMMON_USAGE,
                    "RTest physical aerial L"));
            RtestVulkanImage cloudShadowMap = own(created, context.createImage2D(
                    CloudVolumePass.SHADOW_SIZE, CloudVolumePass.SHADOW_SIZE, VK12.VK_FORMAT_R16_SFLOAT,
                    VK12.VK_IMAGE_USAGE_STORAGE_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    "RTest cloud shadow map"));
            long cloudShadowSampler = context.createSampler(false, 0);
            aerialComposite = AerialPerspectiveComposite.create(
                    context, scene, depth, physicalAerialL);
            upscaler = RtestFsr3Upscaler.create(
                    context, renderWidth, renderHeight, displayWidth, displayHeight,
                    qualityMode, scene, motion, depth, reactive, transparency, display);
            RtestUpscalerMode mode = DlssRuntime.effective(device);
            if (mode != RtestUpscalerMode.FSR) upscaler.enableDlss(mode, scene, motion, depth, nrd);
            else upscaler.enableFsr4(scene, motion, depth);
            return new RtestFsr3(context, scene, motion, depth, terrainHiZ, reactive, transparency,
                    display, physicalAerialL, cloudShadowMap, cloudShadowSampler,
                    upscaler, nrd, aerialComposite);
        } catch (RuntimeException | Error exception) {
            if (upscaler != null) {
                try { upscaler.destroy(); } catch (Throwable cleanup) { exception.addSuppressed(cleanup); }
            }
            if (aerialComposite != null) {
                try {
                    aerialComposite.destroy();
                } catch (Throwable cleanupFailure) {
                    exception.addSuppressed(cleanupFailure);
                }
            }
            if (nrd != null) {
                try {
                    nrd.destroy();
                } catch (Throwable cleanupFailure) {
                    exception.addSuppressed(cleanupFailure);
                }
            }
            for (int index = created.size() - 1; index >= 0; index--) {
                try {
                    created.get(index).destroy();
                } catch (Throwable cleanupFailure) {
                    exception.addSuppressed(cleanupFailure);
                }
            }
            throw exception;
        }
    }

    private static RtestVulkanImage own(List<RtestVulkanImage> images, RtestVulkanImage image) {
        images.add(image);
        return image;
    }

    public int renderWidth() {
        return this.sceneColor.width();
    }

    public RtestUpscalerMode mode() { return this.upscaler.mode(); }

    public int renderHeight() {
        return this.sceneColor.height();
    }

    public long sceneColorImage() {
        return this.sceneColor.image();
    }

    public long sceneColorView() {
        return this.sceneColor.view();
    }

    public long motionView() {
        return this.motion.view();
    }

    public long depthView() {
        return this.depth.view();
    }

    /** RayGen writes the physical solar in-scatter here; the aerial composite adds it post-NRD. */
    public long physicalAerialLView() {
        return this.physicalAerialL.view();
    }

    public RtestVulkanImage physicalAerialL() {
        return this.physicalAerialL;
    }

    public long cloudShadowMapView() {
        return this.cloudShadowMap.view();
    }

    public long cloudShadowSampler() {
        return this.cloudShadowSampler;
    }

    public float cloudSeconds() {
        return this.cloudSeconds;
    }

    private void clearCloudShadowMap(VkCommandBuffer commandBuffer, MemoryStack stack) {
        VkClearColorValue clear = VkClearColorValue.calloc(stack);
        clear.float32(0, 1.0F).float32(1, 0.0F).float32(2, 0.0F).float32(3, 1.0F);
        VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        VK12.vkCmdClearColorImage(commandBuffer, this.cloudShadowMap.image(),
                VK12.VK_IMAGE_LAYOUT_GENERAL, clear, range);
    }

    /** Image handle used by optional compute passes that read the previous depth history. */
    public long depthImage() {
        return this.depth.image();
    }

    public long terrainHiZImage() {
        return this.terrainHiZ.image();
    }

    public long terrainHiZView() {
        return this.terrainHiZ.view();
    }

    public long terrainHiZMipView(int level) {
        return this.terrainHiZ.mipView(level);
    }

    public int terrainHiZMipLevels() {
        return this.terrainHiZ.mipLevels();
    }

    public long terrainHiZWidth() {
        return this.terrainHiZ.width();
    }

    public long terrainHiZHeight() {
        return this.terrainHiZ.height();
    }

    public long reactiveView() {
        return this.reactive.view();
    }

    public long transparencyView() {
        return this.transparency.view();
    }

    public long displayImage() {
        return this.displayOutput.image();
    }

    public RtestFsr3Upscaler.FrameToken beginFrame(RtestFsrCamera camera, long sceneRevision,
                                                    long atlasView, long atlasSampler) {
        // Resolve once before camera upload. RayGen and post-processing must agree
        // on whether this frame produces guides, including zero-strength toggles.
        this.frameNrdStrength = RayTracingClientConfig.INSTANCE.nrdStrength.get().floatValue();
        RtestDenoiserMode nextDenoiserMode = RtestDenoiserMode.select(
            RayTracingClientConfig.INSTANCE.nrdEnabled.get(), this.frameNrdStrength);
        if (this.upscaler.mode() == RtestUpscalerMode.DLSS_RR) nextDenoiserMode = RtestDenoiserMode.DLSS_RR;
        if (nextDenoiserMode != this.frameDenoiserMode) {
            // FSR must not blend previous raw/other-denoiser output into this mode's history.
            // Request before beginFrame snapshots the reset bit; stable modes do not reset.
            this.upscaler.requestReset();
        }
        this.frameDenoiserMode = nextDenoiserMode;
        this.currentCamera = camera;
        this.currentSceneRevision = sceneRevision;
        this.currentAtlasView = atlasView;
        this.currentAtlasSampler = atlasSampler;
        return this.upscaler.beginFrame(camera, sceneRevision, atlasView, atlasSampler);
    }

    /** Invalidates FSR and the coupled NRD temporal histories before the next RT submission. */
    public void requestReset() {
        this.upscaler.requestReset();
    }

    /** Supplies the same world-space sun direction used by RayGen to NRD history validation. */
    public void setSunDirection(float x, float y, float z) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            throw new IllegalArgumentException("Sun direction must be finite");
        }
        this.currentSunDirectionX = x;
        this.currentSunDirectionY = y;
        this.currentSunDirectionZ = z;
    }

    /**
     * SkyView LUT and eye radius for cloud ambient/distance colour. Passing a
     * zero view disables the lookup and keeps the placeholder bound.
     */
    public void setAtmosphereSky(long view, float eyeRadiusKm) {
        if (view < 0L || !Float.isFinite(eyeRadiusKm) || eyeRadiusKm < 0.0F) {
            throw new IllegalArgumentException("Invalid atmosphere sky state");
        }
        this.atmosphereSkyView = view;
        this.atmosphereEyeRadiusKm = eyeRadiusKm;
        if (this.clouds != null) {
            this.clouds.setSkyLut(view);
        }
    }

    /** Points volumetric clouds at Prime's 1D solar transmittance LUT (0 restores fallback). */
    public void setAtmosphereTransmittance(long view) {
        this.atmosphereTransmittanceView = view;
        if (this.clouds != null) {
            this.clouds.setTransmittanceLut(view);
        }
    }

    /** Supplies handheld Eye-of-Ender flashlight parameters for 3D volumetric beam scattering. */
    public void setFlashlight(float posX, float posY, float posZ, float intensity,
                              float dirX, float dirY, float dirZ, float cosInner,
                              float colR, float colG, float colB, float cosOuter) {
        this.flashlightPosX = posX;
        this.flashlightPosY = posY;
        this.flashlightPosZ = posZ;
        this.flashlightIntensity = Float.isFinite(intensity) ? Math.max(intensity, 0.0F) : 0.0F;
        this.flashlightDirX = dirX;
        this.flashlightDirY = dirY;
        this.flashlightDirZ = dirZ;
        this.flashlightCosInner = cosInner;
        this.flashlightColR = colR;
        this.flashlightColG = colG;
        this.flashlightColB = colB;
        this.flashlightCosOuter = cosOuter;
    }

    /** Supplies scene light buffer and world state for 3D temporal froxel volumetric fog. */
    public void setFroxelContext(long lightBuffer, long lightSize,
                                 float originX, float originY, float originZ,
                                 float daylight, float strength) {
        this.froxelLightBuffer = lightBuffer;
        this.froxelLightSize = lightSize;
        this.froxelOriginX = originX;
        this.froxelOriginY = originY;
        this.froxelOriginZ = originZ;
        this.froxelDaylight = Float.isFinite(daylight) ? Math.clamp(daylight, 0.0F, 1.0F) : 1.0F;
        this.froxelStrength = Float.isFinite(strength) ? Math.clamp(strength, 0.0F, 2.0F) : 0.0F;
    }

    /** Solar irradiance already resolved for this frame; clouds must match scene units. */
    public void setSunIntensity(float intensity) {
        if (!Float.isFinite(intensity) || intensity < 0.0F) {
            throw new IllegalArgumentException("Sun intensity must be finite and non-negative");
        }
        this.currentSunIntensity = intensity;
    }

    /** Current world weather intensities (0..1) for volumetric cloud coverage and storm darkening. */
    public void setWeather(float rain, float thunder) {
        setWeather(rain, thunder, WeatherState.clearDefaults());
    }

    /** Current world weather intensities and solved physical weather state. */
    public void setWeather(float rain, float thunder, WeatherState weatherState) {
        this.currentRain = Float.isFinite(rain) ? Math.clamp(rain, 0.0F, 1.0F) : 0.0F;
        this.currentThunder = Float.isFinite(thunder) ? Math.clamp(thunder, 0.0F, 1.0F) : 0.0F;
        this.currentWeather = weatherState != null ? weatherState : WeatherState.clearDefaults();
    }

    /** Current lunar direction and phase irradiance for nocturnal volumetric cloud lighting. */
    public void setMoon(float dirX, float dirY, float dirZ, float irradiance) {
        this.currentMoonDirectionX = Float.isFinite(dirX) ? dirX : 0.0F;
        this.currentMoonDirectionY = Float.isFinite(dirY) ? dirY : 1.0F;
        this.currentMoonDirectionZ = Float.isFinite(dirZ) ? dirZ : 0.0F;
        this.currentMoonIrradiance = Float.isFinite(irradiance) ? Math.max(irradiance, 0.0F) : 0.0F;
    }

    public RtestDenoiserMode denoiserMode() {
        return this.frameDenoiserMode;
    }

    public NrdDenoiser nrd() {
        return this.nrd;
    }

    /** Must be recorded before the ray-tracing dispatch that writes the current inputs. */
    public void prepareForRayTracing(VkCommandBuffer commandBuffer) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!this.inputsInitialized) {
                VkImageMemoryBarrier2.Buffer barriers = VkImageMemoryBarrier2.calloc(8, stack);
                RtestVulkanImage[] images = {this.sceneColor, this.motion, this.depth,
                        this.reactive, this.transparency, this.displayOutput, this.physicalAerialL,
                        this.cloudShadowMap};
                for (int index = 0; index < images.length; index++) {
                    barriers.get(index).sType$Default()
                            .srcStageMask(VK12.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT)
                            .srcAccessMask(0L)
                            .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR
                                    | VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                                    | VK12.VK_PIPELINE_STAGE_TRANSFER_BIT)
                            .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR
                                    | VK12.VK_ACCESS_SHADER_READ_BIT
                                    | VK12.VK_ACCESS_SHADER_WRITE_BIT
                                    | VK12.VK_ACCESS_TRANSFER_WRITE_BIT)
                            .oldLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED)
                            .newLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                            .image(images[index].image());
                    barriers.get(index).subresourceRange(new VkImageSubresourceRange(stack.malloc(
                            VkImageSubresourceRange.SIZEOF))
                            .aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
                }
                KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(barriers));
                clearCloudShadowMap(commandBuffer, stack);
                VkMemoryBarrier2.Buffer clearBarrier = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                        .srcStageMask(VK12.VK_PIPELINE_STAGE_TRANSFER_BIT)
                        .srcAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT)
                        .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR
                                | VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
                        .dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT);
                KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(clearBarrier));
                this.inputsInitialized = true;
            } else {
                VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                        .srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
                        .srcAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT)
                        .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR)
                        .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
                KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier));
            }
        }
        // Keep allocated guides/descriptors alive across mode switches, but do not
        // synchronize images that neither RayGen nor a denoiser uses in this frame.
        if (this.frameDenoiserMode.needsGuides() || !this.guideDescriptorsInitialized) {
            // The uniform branch does not change static descriptor usage. Put even
            // disabled guide bindings into their declared GENERAL layout once.
            this.nrd.prepareForRayTrace(commandBuffer);
            this.guideDescriptorsInitialized = true;
        }
    }

    public void recordAfterRayTracing(VkCommandBuffer commandBuffer, RtestFsr3Upscaler.FrameToken token,
                                      boolean aerialPerspectiveEnabled) {
        recordAfterRayTracing(commandBuffer, token, aerialPerspectiveEnabled, ignored -> {});
    }

    /** Marks completed GPU stages without introducing extra synchronization. */
    public void recordAfterRayTracing(VkCommandBuffer commandBuffer, RtestFsr3Upscaler.FrameToken token,
                                      boolean aerialPerspectiveEnabled, java.util.function.IntConsumer milestone) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                    .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR)
                    .srcAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR)
                    .dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
                    .dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer,
                    VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier));
        }
        milestone.accept(16);
        float nrdStrength = this.frameNrdStrength;
        boolean nrdEnabled = this.frameDenoiserMode == RtestDenoiserMode.NRD;
        if (!this.denoiserModeLogged || nrdEnabled != this.nrdWasEnabled) {
            LOGGER.info("RTest denoiser scheduling: NRD={}, strength={}, guides={}",
                    nrdEnabled, nrdStrength,
                    this.frameDenoiserMode.needsGuides());
            this.denoiserModeLogged = true;
        }
        if (this.nrdToken != null) {
            this.nrd.cancel(this.nrdToken);
        }
        this.nrdToken = null;
        try {
            // FSR reset/camera-cut covers scene revision and atlas identity. NRD owns its
            // angular sun threshold; bit-exact sun resets would prevent temporal convergence.
            boolean forceRestart = token.reset() || token.cameraCut();
            if (nrdEnabled) {
                this.nrd.prepareForDenoise(commandBuffer);
                this.nrdToken = this.nrd.record(commandBuffer, this.currentCamera,
                        this.currentSceneRevision, this.currentAtlasView, this.currentAtlasSampler,
                        this.currentSunDirectionX, this.currentSunDirectionY, this.currentSunDirectionZ,
                        token.jitter().x(), token.jitter().y(),
                        forceRestart || !this.nrdWasEnabled, nrdStrength);
            }
            milestone.accept(17);
            this.nrdWasEnabled = nrdEnabled;
            // Both NRD and raw RT share this path. Preserve compute RAW/WAR/WAW edges
            // from NRD's composite to aerial and from aerial to FSR; binding is not a barrier.
            if (aerialPerspectiveEnabled) {
                computeReadWriteBarrier(commandBuffer);
                this.aerialComposite.record(commandBuffer, this.renderWidth(), this.renderHeight(), true);
                computeReadWriteBarrier(commandBuffer);
            }
            if (this.froxelStrength > 1.0e-4F && !this.froxelFailed) {
                try {
                    if (this.froxels == null) {
                        this.froxels = FroxelVolumePass.create(this.context, this.sceneColor, this.depth,
                                this.cloudShadowMap, this.cloudShadowSampler);
                    }
                    this.froxels.setLightDataBuffer(this.froxelLightBuffer, this.froxelLightSize);
                    this.froxels.setFlashlight(
                            this.flashlightPosX, this.flashlightPosY, this.flashlightPosZ, this.flashlightIntensity,
                            this.flashlightDirX, this.flashlightDirY, this.flashlightDirZ, this.flashlightCosInner,
                            this.flashlightColR, this.flashlightColG, this.flashlightColB, this.flashlightCosOuter);
                    computeReadWriteBarrier(commandBuffer);
                    this.froxels.record(commandBuffer, this.currentCamera,
                            this.currentSunDirectionX, this.currentSunDirectionY, this.currentSunDirectionZ,
                            this.froxelDaylight, this.cloudSeconds, this.currentWeather,
                            this.froxelOriginX, this.froxelOriginY, this.froxelOriginZ, this.froxelStrength);
                } catch (RuntimeException failure) {
                    this.froxelFailed = true;
                    if (this.froxels != null) {
                        try {
                            this.froxels.close();
                        } catch (Throwable closeFailure) {
                            failure.addSuppressed(closeFailure);
                        }
                        this.froxels = null;
                    }
                    LOGGER.error("RTest 3D froxel volumetric fog disabled after failure", failure);
                }
            }
            milestone.accept(18);
            boolean cloudsEnabled = RayTracingClientConfig.INSTANCE.cloudEnabled.get();
            if (!cloudsEnabled) {
                // Release the cloud textures/AOV when the feature is off instead of
                // keeping ~11 MiB of device memory resident for the whole session.
                if (this.clouds != null) {
                    this.clouds.close();
                    this.clouds = null;
                    try (MemoryStack clearStack = MemoryStack.stackPush()) {
                        clearCloudShadowMap(commandBuffer, clearStack);
                    }
                }
                this.cloudFailed = false;
            } else if (!this.cloudFailed) {
                try {
                    if (this.clouds == null) {
                        this.clouds = CloudVolumePass.create(this.context, this.sceneColor, this.depth,
                                this.cloudShadowMap, this.cloudShadowSampler);
                        this.clouds.setSkyLut(this.atmosphereSkyView);
                        this.clouds.setTransmittanceLut(this.atmosphereTransmittanceView);
                    }
                    this.cloudSeconds += Math.clamp(token.deltaSeconds(), 0.0F, 0.1F);
                    computeReadWriteBarrier(commandBuffer);
                    this.clouds.record(commandBuffer, this.currentCamera,
                            this.currentSunDirectionX, this.currentSunDirectionY, this.currentSunDirectionZ,
                            this.currentSunIntensity, this.cloudSeconds, this.atmosphereEyeRadiusKm,
                            this.currentRain, this.currentThunder, this.currentWeather,
                            this.currentMoonDirectionX, this.currentMoonDirectionY, this.currentMoonDirectionZ,
                            this.currentMoonIrradiance);
                } catch (RuntimeException failure) {
                    // Clouds are optional; a failed pipeline must not take down RT
                    // or leave a half-initialized descriptor bound on later frames.
                    this.cloudFailed = true;
                    if (this.clouds != null) {
                        try {
                            this.clouds.close();
                        } catch (Throwable closeFailure) {
                            failure.addSuppressed(closeFailure);
                        }
                        this.clouds = null;
                    }
                    LOGGER.error("RTest volumetric clouds disabled after initialization failure", failure);
                }
            }
            // No dedicated GPU timestamp slot is free here; cloud cost is folded
            // into the upscaler milestone instead of rewriting an existing query.
            this.upscaler.record(commandBuffer, token, milestone);
            boolean fgEnabled = RtestFrameGeneration.isEnabled();
            if (!fgEnabled) {
                if (this.frameGeneration != null) {
                    this.frameGeneration.close();
                    this.frameGeneration = null;
                }
                this.frameGenerationFailed = false;
            } else if (!this.frameGenerationFailed) {
                try {
                    if (this.frameGeneration == null) {
                        this.frameGeneration = RtestFrameGeneration.create(
                            this.context, this.context.device(),
                            this.displayOutput, this.motion, this.depth);
                    }
                    this.frameGeneration.recordInterpolate(
                        commandBuffer, this.displayOutput,
                        token.reset() || token.cameraCut(), token.deltaSeconds());
                } catch (RuntimeException failure) {
                    this.frameGenerationFailed = true;
                    if (this.frameGeneration != null) {
                        try {
                            this.frameGeneration.close();
                        } catch (Throwable closeFailure) {
                            failure.addSuppressed(closeFailure);
                        }
                        this.frameGeneration = null;
                    }
                    LOGGER.error("RTest FSR3 frame generation disabled after failure", failure);
                }
            }
        } catch (Throwable failure) {
            if (this.nrdToken != null) {
                try {
                    this.nrd.cancel(this.nrdToken);
                } catch (Throwable cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                this.nrdToken = null;
            }
            throw failure;
        }
    }

    private static void computeReadWriteBarrier(VkCommandBuffer commandBuffer) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                .srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
                .srcAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT)
                .dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
                .dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer,
                VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier));
        }
    }

    public void submitted(RtestFsr3Upscaler.FrameToken token) {
        this.upscaler.submitted(token);
        if (this.nrdToken != null) {
            this.nrd.submitted(this.nrdToken);
            this.nrdToken = null;
        }
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.frameGeneration != null) {
            this.frameGeneration.close();
            this.frameGeneration = null;
        }
        if (this.froxels != null) {
            this.froxels.close();
            this.froxels = null;
        }
        if (this.clouds != null) {
            this.clouds.close();
            this.clouds = null;
        }
        this.aerialComposite.destroy();
        this.upscaler.destroy();
        this.nrd.destroy();
        this.displayOutput.destroy();
        this.transparency.destroy();
        this.reactive.destroy();
        if (this.cloudShadowSampler != 0L) {
            VK12.vkDestroySampler(this.context.vkDevice(), this.cloudShadowSampler, null);
        }
        this.cloudShadowMap.destroy();
        this.physicalAerialL.destroy();
        this.depth.destroy();
        this.terrainHiZ.destroy();
        this.motion.destroy();
        this.sceneColor.destroy();
    }
}
