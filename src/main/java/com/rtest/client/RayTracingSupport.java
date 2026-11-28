package com.rtest.client;

import com.mojang.blaze3d.vulkan.VulkanBackend;
import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import com.mojang.blaze3d.vulkan.init.VulkanFeature;
import com.mojang.blaze3d.vulkan.init.VulkanPNextStruct;
import java.util.Collection;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;

/** Vulkan ray-tracing capability and device-creation configuration. */
public final class RayTracingSupport {
    public static final String ACCELERATION_STRUCTURE_EXTENSION = "VK_KHR_acceleration_structure";
    public static final String RAY_TRACING_PIPELINE_EXTENSION = "VK_KHR_ray_tracing_pipeline";
    public static final String DEFERRED_HOST_OPERATIONS_EXTENSION = "VK_KHR_deferred_host_operations";

    private static final VulkanPNextStruct ACCELERATION_STRUCTURE_FEATURES_STRUCT = new VulkanPNextStruct(
        org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR,
        VkPhysicalDeviceAccelerationStructureFeaturesKHR.SIZEOF
    );
    private static final VulkanPNextStruct RAY_TRACING_PIPELINE_FEATURES_STRUCT = new VulkanPNextStruct(
        org.lwjgl.vulkan.KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_FEATURES_KHR,
        VkPhysicalDeviceRayTracingPipelineFeaturesKHR.SIZEOF
    );
    private static final VulkanFeature ACCELERATION_STRUCTURE_FEATURE = new VulkanFeature(
        ACCELERATION_STRUCTURE_FEATURES_STRUCT,
        "accelerationStructure",
        VkPhysicalDeviceAccelerationStructureFeaturesKHR.ACCELERATIONSTRUCTURE
    );
    private static final VulkanFeature RAY_TRACING_PIPELINE_FEATURE = new VulkanFeature(
        RAY_TRACING_PIPELINE_FEATURES_STRUCT,
        "rayTracingPipeline",
        VkPhysicalDeviceRayTracingPipelineFeaturesKHR.RAYTRACINGPIPELINE
    );
    private static final VulkanFeature BUFFER_DEVICE_ADDRESS_FEATURE = new VulkanFeature(
        VulkanBackend.VK12_FEATURES_STRUCT,
        "bufferDeviceAddress",
        VkPhysicalDeviceVulkan12Features.BUFFERDEVICEADDRESS
    );
    private static final VulkanFeature NON_UNIFORM_SKIN_ARRAY_FEATURE = new VulkanFeature(
        VulkanBackend.VK12_FEATURES_STRUCT,
        "shaderSampledImageArrayNonUniformIndexing",
        VkPhysicalDeviceVulkan12Features.SHADERSAMPLEDIMAGEARRAYNONUNIFORMINDEXING
    );
    private static final VulkanFeature STORAGE_IMAGE_WRITE_WITHOUT_FORMAT_FEATURE = new VulkanFeature(
        VulkanBackend.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat",
        VkPhysicalDeviceFeatures.SHADERSTORAGEIMAGEWRITEWITHOUTFORMAT
    );
    private static final VulkanFeature STORAGE_IMAGE_READ_WITHOUT_FORMAT_FEATURE = new VulkanFeature(
        VulkanBackend.VK10_FEATURES_STRUCT, "shaderStorageImageReadWithoutFormat",
        VkPhysicalDeviceFeatures.SHADERSTORAGEIMAGEREADWITHOUTFORMAT
    );
    private static final VulkanFeature STORAGE_IMAGE_EXTENDED_FORMATS_FEATURE = new VulkanFeature(
        VulkanBackend.VK10_FEATURES_STRUCT, "shaderStorageImageExtendedFormats",
        VkPhysicalDeviceFeatures.SHADERSTORAGEIMAGEEXTENDEDFORMATS
    );

    private static final String FSR4_DERIVATIVES = "VK_KHR_compute_shader_derivatives";
    private static final String FSR4_PUSH = "VK_KHR_push_descriptor";
    private static boolean fsr4Enabled;

    public static boolean fsr4DeviceEnabled() {
        return fsr4Enabled;
    }

    private static void addFsr4Features(Collection<String> extensions, Set<VulkanFeature> features,
                                        VulkanPhysicalDevice physical) {
        fsr4Enabled = false;
        if (!com.rtest.client.fsr.LinuxFsr4.configured()
                || !physical.hasDeviceExtension(FSR4_DERIVATIVES)
                || !physical.hasDeviceExtension(FSR4_PUSH)) return;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            var derivatives = org.lwjgl.vulkan.VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR
                    .calloc(stack).sType$Default();
            var v13 = org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features.calloc(stack).sType$Default();
            var v12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();
            var supported = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            var properties = org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack).sType$Default();
            var floatControls = org.lwjgl.vulkan.VkPhysicalDeviceFloatControlsProperties.calloc(stack).sType$Default();
            properties.pNext(floatControls.address());
            VK12.vkGetPhysicalDeviceProperties2(physical.vkPhysicalDevice(), properties);
            if (properties.properties().apiVersion() < org.lwjgl.vulkan.VK13.VK_API_VERSION_1_3
                    || !floatControls.shaderDenormPreserveFloat16()) return;
            supported.pNext(v12.address());
            v12.pNext(v13.address());
            v13.pNext(derivatives.address());
            VK12.vkGetPhysicalDeviceFeatures2(physical.vkPhysicalDevice(), supported);
            if (!supported.features().shaderInt16() || !v12.shaderFloat16() || !v12.shaderInt8()
                    || !v13.shaderIntegerDotProduct() || !derivatives.computeDerivativeGroupLinear()) return;
            extensions.add(FSR4_DERIVATIVES);
            extensions.add(FSR4_PUSH);
            features.add(new VulkanFeature(VulkanBackend.VK10_FEATURES_STRUCT,
                    "shaderInt16", VkPhysicalDeviceFeatures.SHADERINT16));
            features.add(new VulkanFeature(VulkanBackend.VK12_FEATURES_STRUCT,
                    "shaderFloat16", VkPhysicalDeviceVulkan12Features.SHADERFLOAT16));
            features.add(new VulkanFeature(VulkanBackend.VK12_FEATURES_STRUCT,
                    "shaderInt8", VkPhysicalDeviceVulkan12Features.SHADERINT8));
            features.add(new VulkanFeature(new VulkanPNextStruct(v13.sType(), v13.sizeof()),
                    "shaderIntegerDotProduct", org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features.SHADERINTEGERDOTPRODUCT));
            features.add(new VulkanFeature(new VulkanPNextStruct(derivatives.sType(), derivatives.sizeof()),
                    "computeDerivativeGroupLinear",
                    org.lwjgl.vulkan.VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR.COMPUTEDERIVATIVEGROUPLINEAR));
            fsr4Enabled = true;
        }
    }

    private RayTracingSupport() {
    }

    public static boolean isSupported(VulkanPhysicalDevice physicalDevice) {
        if (!hasRequiredExtensions(physicalDevice)) {
            return false;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceFeatures2 features = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            VkPhysicalDeviceAccelerationStructureFeaturesKHR acceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR
                .calloc(stack)
                .sType$Default();
            VkPhysicalDeviceRayTracingPipelineFeaturesKHR rayTracing = VkPhysicalDeviceRayTracingPipelineFeaturesKHR
                .calloc(stack)
                .sType$Default();
            VkPhysicalDeviceVulkan12Features vulkan12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();

            features.pNext(acceleration.address());
            acceleration.pNext(rayTracing.address());
            rayTracing.pNext(vulkan12.address());
            VK12.vkGetPhysicalDeviceFeatures2(physicalDevice.vkPhysicalDevice(), features);

            return acceleration.accelerationStructure()
                && rayTracing.rayTracingPipeline()
                && vulkan12.bufferDeviceAddress()
                && vulkan12.shaderSampledImageArrayNonUniformIndexing()
                && features.features().shaderStorageImageWriteWithoutFormat()
                && features.features().shaderStorageImageReadWithoutFormat()
                && features.features().shaderStorageImageExtendedFormats();
        }
    }

    public static void addDeviceRequirements(Collection<String> extensions, Set<VulkanFeature> features, VulkanPhysicalDevice physicalDevice) {
        if (!isSupported(physicalDevice)) {
            return;
        }

        extensions.add(ACCELERATION_STRUCTURE_EXTENSION);
        extensions.add(RAY_TRACING_PIPELINE_EXTENSION);
        extensions.add(DEFERRED_HOST_OPERATIONS_EXTENSION);
        features.add(ACCELERATION_STRUCTURE_FEATURE);
        features.add(RAY_TRACING_PIPELINE_FEATURE);
        features.add(BUFFER_DEVICE_ADDRESS_FEATURE);
        features.add(NON_UNIFORM_SKIN_ARRAY_FEATURE);
        // Bundled NRD compute modules declare formatless storage image reads and writes.
        features.add(STORAGE_IMAGE_WRITE_WITHOUT_FORMAT_FEATURE);
        features.add(STORAGE_IMAGE_READ_WITHOUT_FORMAT_FEATURE);
        // The raygen motion output uses rg16f and declares StorageImageExtendedFormats.
        features.add(STORAGE_IMAGE_EXTENDED_FORMATS_FEATURE);
        addFsr4Features(extensions, features, physicalDevice);
        NvidiaRayTracingValidation.addDeviceRequirements(extensions, features, physicalDevice);
    }

    public static Set<String> requiredExtensions() {
        return Set.of(
            ACCELERATION_STRUCTURE_EXTENSION,
            RAY_TRACING_PIPELINE_EXTENSION,
            DEFERRED_HOST_OPERATIONS_EXTENSION
        );
    }

    /** Inspect the actual final creation chain, rather than supported features or requested sets. */
    public static void logDeviceCreationFeatures(org.lwjgl.vulkan.VkDeviceCreateInfo info) {
        if (!NvidiaRayTracingValidation.requested()) return;
        com.mojang.logging.LogUtils.getLogger().info(
            "RTest actual device creation features: rayTracingPipeline={} accelerationStructure={} bufferDeviceAddress={} nonUniformSkinArray={} storageImageWriteWithoutFormat={} storageImageReadWithoutFormat={} storageImageExtendedFormats={}",
            RAY_TRACING_PIPELINE_FEATURE.get(info.address()), ACCELERATION_STRUCTURE_FEATURE.get(info.address()),
            BUFFER_DEVICE_ADDRESS_FEATURE.get(info.address()), NON_UNIFORM_SKIN_ARRAY_FEATURE.get(info.address()),
            info.pEnabledFeatures() != null && info.pEnabledFeatures().shaderStorageImageWriteWithoutFormat(),
            info.pEnabledFeatures() != null && info.pEnabledFeatures().shaderStorageImageReadWithoutFormat(),
            info.pEnabledFeatures() != null && info.pEnabledFeatures().shaderStorageImageExtendedFormats());
    }

    public static Limits queryLimits(com.mojang.blaze3d.vulkan.VulkanDevice device) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var properties = org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack).sType$Default();
            var pipelineProperties = org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelinePropertiesKHR
                .calloc(stack)
                .sType$Default();
            var accelerationProperties = org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR
                .calloc(stack)
                .sType$Default();
            properties.pNext(pipelineProperties);
            pipelineProperties.pNext(accelerationProperties.address());
            VK12.vkGetPhysicalDeviceProperties2(device.vkDevice().getPhysicalDevice(), properties);
            return new Limits(
                pipelineProperties.shaderGroupHandleSize(),
                pipelineProperties.shaderGroupHandleAlignment(),
                pipelineProperties.shaderGroupBaseAlignment(),
                pipelineProperties.maxRayRecursionDepth(),
                accelerationProperties.maxInstanceCount(),
                accelerationProperties.minAccelerationStructureScratchOffsetAlignment()
            );
        } catch (RuntimeException exception) {
            return null;
        }
    }

    public record Limits(
        int shaderGroupHandleSize,
        int shaderGroupHandleAlignment,
        int shaderGroupBaseAlignment,
        int maxRayRecursionDepth,
        long maxInstanceCount,
        int minScratchAlignment
    ) {
    }

    private static boolean hasRequiredExtensions(VulkanPhysicalDevice physicalDevice) {
        return requiredExtensions().stream().allMatch(physicalDevice::hasDeviceExtension);
    }
}
