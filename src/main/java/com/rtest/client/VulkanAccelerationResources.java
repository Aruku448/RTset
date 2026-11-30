package com.rtest.client;

import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanUtils;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryInstancesDataKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR;
import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR;

/** Owns Vulkan buffers and acceleration structures used by the ray-tracing pass. */
final class VulkanAccelerationResources {
    static long alignUp(long value, long alignment) {
        return (value + alignment - 1L) / alignment * alignment;
    }

    /** Aligns a Vulkan device address as an unsigned 64-bit value. */
    static long alignDeviceAddress(long value, long alignment) {
        if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L) {
            throw new IllegalArgumentException("Vulkan device-address alignment must be a positive power of two");
        }
        return (value + alignment - 1L) & -alignment;
    }

    /**
     * Reject malformed AS arguments before they reach a native driver. RADV has historically
     * dereferenced a bad build descriptor while recording the command, turning a recoverable
     * Java-side resource bug into a JVM SIGSEGV. Keep these checks independent of Vulkan handles
     * so the contract test can exercise the arithmetic without a device.
     */
    static void validateBuildArguments(
        boolean topLevel,
        long inputAddress,
        long inputBufferSize,
        int primitiveCount,
        long scratchBase,
        long scratchAddress,
        long scratchBufferSize,
        long requiredScratchSize,
        long scratchAlignment,
        long storageSize,
        long handle,
        boolean update
    ) {
        if (inputAddress == 0L || inputBufferSize <= 0L) {
            throw new IllegalStateException("AS input buffer has no valid device address or storage");
        }
        if (primitiveCount <= 0) {
            throw new IllegalStateException("AS build has no primitives: " + primitiveCount);
        }
        long inputAlignment = topLevel ? 16L : 4L;
        if ((inputAddress & (inputAlignment - 1L)) != 0L) {
            throw new IllegalStateException(
                "AS input address is misaligned: address=0x" + Long.toUnsignedString(inputAddress, 16)
                    + ", alignment=" + inputAlignment);
        }
        long requiredInputBytes;
        try {
            requiredInputBytes = topLevel
                ? Math.multiplyExact((long)primitiveCount, (long)VkAccelerationStructureInstanceKHR.SIZEOF)
                : Math.multiplyExact(Math.multiplyExact((long)primitiveCount, 3L), 3L * Float.BYTES);
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("AS input byte count overflow", overflow);
        }
        if (requiredInputBytes > inputBufferSize) {
            throw new IllegalStateException(
                "AS input range exceeds its buffer: required=" + requiredInputBytes
                    + ", size=" + inputBufferSize + ", primitives=" + primitiveCount);
        }
        if (scratchAlignment <= 0L || (scratchAlignment & (scratchAlignment - 1L)) != 0L) {
            throw new IllegalStateException("AS scratch alignment is not a power of two: " + scratchAlignment);
        }
        if (scratchBase == 0L || scratchAddress == 0L || scratchBufferSize <= 0L
            || requiredScratchSize <= 0L) {
            throw new IllegalStateException("AS scratch buffer is unavailable");
        }
        if ((scratchAddress & (scratchAlignment - 1L)) != 0L) {
            throw new IllegalStateException(
                "AS scratch address is misaligned: address=0x" + Long.toUnsignedString(scratchAddress, 16)
                    + ", alignment=" + scratchAlignment);
        }
        long scratchOffset = scratchAddress - scratchBase;
        if (scratchOffset < 0L || scratchOffset > scratchBufferSize
            || requiredScratchSize > scratchBufferSize - scratchOffset) {
            throw new IllegalStateException(
                "AS scratch range exceeds its buffer: base=0x" + Long.toUnsignedString(scratchBase, 16)
                    + ", address=0x" + Long.toUnsignedString(scratchAddress, 16)
                    + ", required=" + requiredScratchSize + ", size=" + scratchBufferSize);
        }
        if (storageSize <= 0L || handle == VK10.VK_NULL_HANDLE) {
            throw new IllegalStateException("AS destination has no valid storage or handle");
        }
        if (update && handle == VK10.VK_NULL_HANDLE) {
            throw new IllegalStateException("AS UPDATE requires a source acceleration structure");
        }
    }

    static long scratchBufferSize(long requiredScratchSize, long alignment) {
        if (requiredScratchSize <= 0L || alignment <= 0L) {
            throw new IllegalArgumentException("Acceleration-structure scratch size and alignment must be positive");
        }
        // The base address of a VkBuffer is not required to satisfy the AS scratch alignment.
        // Reserve enough headroom to move the address forward to the next aligned byte.
        return Math.addExact(requiredScratchSize, alignment - 1L);
    }
}

final class AccelerationStructure implements AutoCloseable {
    static final int DYNAMIC_BUILD_FLAGS =
        KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
            | KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR;
    static final int STATIC_BLAS_BUILD_FLAGS =
        KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
            | KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR;

    static final class CompactedStorage implements AutoCloseable {
        final VulkanDevice device;
        final NativeBuffer storage;
        final long handle;
        final long deviceAddress;
        private boolean consumed;
        private boolean closed;

        CompactedStorage(VulkanDevice device, NativeBuffer storage, long handle, long deviceAddress) {
            this.device = device;
            this.storage = storage;
            this.handle = handle;
            this.deviceAddress = deviceAddress;
        }

        @Override
        public void close() {
            if (closed || consumed) {
                return;
            }
            closed = true;
            try {
                KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device.vkDevice(), handle, null);
            } finally {
                storage.close();
            }
        }
    }

    final VulkanDevice device;
    NativeBuffer storage;
    long handle;
    long deviceAddress;
    final long scratchSize;
    NativeBuffer inputBuffer;
    final boolean topLevel;
    final int primitiveCount;
    final int opaquePrimitiveCount;
    final boolean staticBlas;
    final int buildFlags;
    boolean closed;

    private AccelerationStructure(
        VulkanDevice device,
        NativeBuffer storage,
        long handle,
        long deviceAddress,
        long scratchSize,
        NativeBuffer inputBuffer,
        boolean topLevel,
        int primitiveCount,
        int opaquePrimitiveCount,
        boolean staticBlas,
        int buildFlags
    ) {
        this.device = device;
        this.storage = storage;
        this.handle = handle;
        this.deviceAddress = deviceAddress;
        this.scratchSize = scratchSize;
        this.inputBuffer = inputBuffer;
        this.topLevel = topLevel;
        this.primitiveCount = primitiveCount;
        this.opaquePrimitiveCount = opaquePrimitiveCount;
        this.staticBlas = staticBlas;
        this.buildFlags = buildFlags;
    }

    static AccelerationStructure createBottomLevel(VulkanDevice device, NativeBuffer vertices, int primitiveCount) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureGeometryKHR.Buffer geometries = triangleGeometries(
                stack, vertices.deviceAddress(), primitiveCount, 0, false);
            return create(
                device,
                geometries,
                stack.ints(primitiveCount),
                primitiveCount,
                0,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
                vertices,
                false,
                false,
                DYNAMIC_BUILD_FLAGS
            );
        }
    }

    static AccelerationStructure createStaticSingleGeometryBottomLevel(
        VulkanDevice device,
        NativeBuffer vertices,
        int primitiveCount
    ) {
        if (primitiveCount <= 0) {
            throw new IllegalArgumentException(
                "Invalid static BLAS primitive count: total=" + primitiveCount);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureGeometryKHR.Buffer geometries = triangleGeometries(
                stack, vertices.deviceAddress(), primitiveCount, -1, true);
            return create(
                device,
                geometries,
                stack.ints(primitiveCount),
                primitiveCount,
                -1,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
                vertices,
                false,
                true,
                STATIC_BLAS_BUILD_FLAGS
            );
        }
    }

    static AccelerationStructure createStaticBottomLevel(
        VulkanDevice device,
        NativeBuffer vertices,
        int primitiveCount,
        int opaquePrimitiveCount
    ) {
        if (primitiveCount <= 0 || opaquePrimitiveCount < 0 || opaquePrimitiveCount > primitiveCount) {
            throw new IllegalArgumentException(
                "Invalid static BLAS primitive counts: total=" + primitiveCount + ", opaque=" + opaquePrimitiveCount);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureGeometryKHR.Buffer geometries = triangleGeometries(
                stack, vertices.deviceAddress(), primitiveCount, opaquePrimitiveCount, true);
            java.nio.IntBuffer maxCounts = geometries.remaining() == 2
                ? stack.ints(opaquePrimitiveCount, primitiveCount - opaquePrimitiveCount)
                : stack.ints(primitiveCount);
            return create(
                device,
                geometries,
                maxCounts,
                primitiveCount,
                opaquePrimitiveCount,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
                vertices,
                false,
                true,
                STATIC_BLAS_BUILD_FLAGS
            );
        }
    }

    static AccelerationStructure createTopLevel(VulkanDevice device, NativeBuffer instances, int instanceCount) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureGeometryInstancesDataKHR data = VkAccelerationStructureGeometryInstancesDataKHR
                .calloc(stack).sType$Default().arrayOfPointers(false);
            data.data(address -> address.deviceAddress(instances.deviceAddress()));
            VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            geometries.get(0)
                .sType$Default().geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
                .flags(0)
                .geometry().instances(data);
            return create(
                device,
                geometries,
                stack.ints(instanceCount),
                instanceCount,
                0,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
                instances,
                true,
                false,
                DYNAMIC_BUILD_FLAGS
            );
        }
    }

    private static VkAccelerationStructureGeometryKHR.Buffer triangleGeometries(
        MemoryStack stack,
        long inputAddress,
        int primitiveCount,
        int opaquePrimitiveCount,
        boolean staticBlas
    ) {
        if (!staticBlas || opaquePrimitiveCount < 0) {
            VkAccelerationStructureGeometryTrianglesDataKHR triangles = VkAccelerationStructureGeometryTrianglesDataKHR
                .calloc(stack)
                .sType$Default()
                .vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
                .vertexStride(3L * Float.BYTES)
                .maxVertex(primitiveCount * 3 - 1)
                .indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR);
            triangles.vertexData(address -> address.deviceAddress(inputAddress));
            VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            geometries.get(0).sType$Default()
                .geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                .flags(0)
                .geometry().triangles(triangles);
            return geometries;
        }
        int nonOpaquePrimitiveCount = primitiveCount - opaquePrimitiveCount;
        if (opaquePrimitiveCount == primitiveCount) {
            VkAccelerationStructureGeometryTrianglesDataKHR triangles = VkAccelerationStructureGeometryTrianglesDataKHR
                .calloc(stack)
                .sType$Default()
                .vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
                .vertexStride(3L * Float.BYTES)
                .maxVertex(primitiveCount * 3 - 1)
                .indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR);
            triangles.vertexData(address -> address.deviceAddress(inputAddress));
            VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            geometries.get(0).sType$Default()
                .geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                .flags(KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR)
                .geometry().triangles(triangles);
            return geometries;
        }
        if (opaquePrimitiveCount == 0) {
            VkAccelerationStructureGeometryTrianglesDataKHR triangles = VkAccelerationStructureGeometryTrianglesDataKHR
                .calloc(stack)
                .sType$Default()
                .vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
                .vertexStride(3L * Float.BYTES)
                .maxVertex(primitiveCount * 3 - 1)
                .indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR);
            triangles.vertexData(address -> address.deviceAddress(inputAddress));
            VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            geometries.get(0).sType$Default()
                .geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                .flags(KHRAccelerationStructure.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR)
                .geometry().triangles(triangles);
            return geometries;
        }
        long nonOpaqueAddress = inputAddress + (long)opaquePrimitiveCount * 3L * 3L * Float.BYTES;
        VkAccelerationStructureGeometryTrianglesDataKHR opaqueTriangles = VkAccelerationStructureGeometryTrianglesDataKHR
            .calloc(stack)
            .sType$Default()
            .vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
            .vertexStride(3L * Float.BYTES)
            .maxVertex(opaquePrimitiveCount * 3 - 1)
            .indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR);
        opaqueTriangles.vertexData(address -> address.deviceAddress(inputAddress));
        VkAccelerationStructureGeometryTrianglesDataKHR nonOpaqueTriangles = VkAccelerationStructureGeometryTrianglesDataKHR
            .calloc(stack)
            .sType$Default()
            .vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
            .vertexStride(3L * Float.BYTES)
            .maxVertex(nonOpaquePrimitiveCount * 3 - 1)
            .indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR);
        nonOpaqueTriangles.vertexData(address -> address.deviceAddress(nonOpaqueAddress));
        VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(2, stack);
        geometries.get(0).sType$Default()
            .geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
            .flags(KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR)
            .geometry().triangles(opaqueTriangles);
        geometries.get(1).sType$Default()
            .geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
            .flags(KHRAccelerationStructure.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR)
            .geometry().triangles(nonOpaqueTriangles);
        return geometries;
    }

    private static AccelerationStructure create(
        VulkanDevice device,
        VkAccelerationStructureGeometryKHR.Buffer geometries,
        java.nio.IntBuffer maxPrimitiveCounts,
        int primitiveCount,
        int opaquePrimitiveCount,
        int type,
        NativeBuffer inputBuffer,
        boolean topLevel,
        boolean staticBlas,
        int buildFlags
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureBuildGeometryInfoKHR sizeInfo = VkAccelerationStructureBuildGeometryInfoKHR
                .calloc(stack).sType$Default().type(type).flags(buildFlags)
                .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(geometries.remaining()).pGeometries(geometries);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR(
                device.vkDevice(),
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                sizeInfo,
                maxPrimitiveCounts,
                sizes
            );
            long alignment = Math.max(1L, RayTracingSupport.queryLimits(device).minScratchAlignment());
            NativeBuffer storage = NativeBuffer.create(
                device,
                VulkanAccelerationResources.alignUp(sizes.accelerationStructureSize(), alignment),
                KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR
                    | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                false
            );
            long accelerationStructure = VK10.VK_NULL_HANDLE;
            try {
                VkAccelerationStructureCreateInfoKHR createInfo = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                    .sType$Default().buffer(storage.buffer).offset(0).size(sizes.accelerationStructureSize()).type(type);
                LongBuffer handle = stack.callocLong(1);
                VulkanUtils.crashIfFailure(
                    device,
                    KHRAccelerationStructure.vkCreateAccelerationStructureKHR(device.vkDevice(), createInfo, null, handle),
                    "Failed to create acceleration structure"
                );
                accelerationStructure = handle.get(0);
                VkAccelerationStructureDeviceAddressInfoKHR addressInfo = VkAccelerationStructureDeviceAddressInfoKHR
                    .calloc(stack).sType$Default().accelerationStructure(accelerationStructure);
                long deviceAddress = KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR(device.vkDevice(), addressInfo);
                boolean allowUpdate = (buildFlags & KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR) != 0;
                long scratchSize = allowUpdate
                    ? Math.max(sizes.buildScratchSize(), sizes.updateScratchSize())
                    : sizes.buildScratchSize();
                return new AccelerationStructure(
                    device,
                    storage,
                    accelerationStructure,
                    deviceAddress,
                    scratchSize,
                    inputBuffer,
                    topLevel,
                    primitiveCount,
                    opaquePrimitiveCount,
                    staticBlas,
                    buildFlags
                );
            } catch (Throwable throwable) {
                if (accelerationStructure != VK10.VK_NULL_HANDLE) {
                    KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(
                        device.vkDevice(), accelerationStructure, null);
                }
                storage.close();
                throw throwable;
            }
        }
    }

    static CompactedStorage createCompactedStorage(VulkanDevice device, long compactedSize) {
        if (compactedSize <= 0L) {
            throw new IllegalArgumentException("Compacted acceleration structure size must be positive");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long alignment = Math.max(1L, RayTracingSupport.queryLimits(device).minScratchAlignment());
            NativeBuffer storage = NativeBuffer.create(
                device,
                VulkanAccelerationResources.alignUp(compactedSize, alignment),
                KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR
                    | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                false
            );
            long accelerationStructure = VK10.VK_NULL_HANDLE;
            try {
                VkAccelerationStructureCreateInfoKHR createInfo = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                    .sType$Default().buffer(storage.buffer).offset(0).size(compactedSize)
                    .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                LongBuffer handle = stack.callocLong(1);
                VulkanUtils.crashIfFailure(
                    device,
                    KHRAccelerationStructure.vkCreateAccelerationStructureKHR(device.vkDevice(), createInfo, null, handle),
                    "Failed to create compacted acceleration structure"
                );
                accelerationStructure = handle.get(0);
                VkAccelerationStructureDeviceAddressInfoKHR addressInfo = VkAccelerationStructureDeviceAddressInfoKHR
                    .calloc(stack).sType$Default().accelerationStructure(accelerationStructure);
                long deviceAddress = KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR(device.vkDevice(), addressInfo);
                return new CompactedStorage(device, storage, accelerationStructure, deviceAddress);
            } catch (Throwable throwable) {
                if (accelerationStructure != VK10.VK_NULL_HANDLE) {
                    KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(
                        device.vkDevice(), accelerationStructure, null);
                }
                storage.close();
                throw throwable;
            }
        }
    }

    void commitCompactedStorage(CompactedStorage compacted) {
        if (closed || compacted.closed || compacted.consumed) {
            throw new IllegalStateException("Cannot commit closed or already-consumed compacted storage");
        }
        long oldHandle = this.handle;
        NativeBuffer oldStorage = this.storage;
        compacted.consumed = true;
        this.storage = compacted.storage;
        this.handle = compacted.handle;
        this.deviceAddress = compacted.deviceAddress;
        try {
            KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device.vkDevice(), oldHandle, null);
        } finally {
            oldStorage.close();
        }
    }

    void clearInputBuffer() {
        this.inputBuffer = null;
    }

    int geometryCount() {
        return staticBlas && opaquePrimitiveCount > 0 && opaquePrimitiveCount < primitiveCount ? 2 : 1;
    }

    VkAccelerationStructureBuildRangeInfoKHR.Buffer buildRanges(MemoryStack stack) {
        return buildRanges(stack, primitiveCount, opaquePrimitiveCount, staticBlas);
    }

    static VkAccelerationStructureBuildRangeInfoKHR.Buffer buildRanges(
        MemoryStack stack, int primitiveCount, int opaquePrimitiveCount, boolean staticBlas
    ) {
        if (staticBlas && opaquePrimitiveCount > 0 && opaquePrimitiveCount < primitiveCount) {
            VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges =
                VkAccelerationStructureBuildRangeInfoKHR.calloc(2, stack);
            ranges.get(0).primitiveCount(opaquePrimitiveCount);
            ranges.get(1).primitiveCount(primitiveCount - opaquePrimitiveCount);
            return ranges;
        }
        VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges =
            VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack);
        ranges.get(0).primitiveCount(primitiveCount);
        return ranges;
    }

    VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo(MemoryStack stack, long scratchAddress, boolean update) {
        return buildInfo(stack, inputBuffer.deviceAddress(), scratchAddress, update);
    }

    VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo(
        MemoryStack stack, long inputAddress, long scratchAddress, boolean update) {
        return buildInfo(stack, handle, inputAddress, scratchAddress, primitiveCount,
            opaquePrimitiveCount, topLevel, staticBlas, update);
    }

    // Pure command encoding is also exercised without a Vulkan device by the contract tests.
    static VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo(MemoryStack stack, long handle,
            long inputAddress, long scratchAddress, int primitiveCount, boolean topLevel, boolean update) {
        return buildInfo(stack, handle, inputAddress, scratchAddress, primitiveCount, 0, topLevel, false, update);
    }

    static VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo(MemoryStack stack, long handle,
            long inputAddress, long scratchAddress, int primitiveCount, int opaquePrimitiveCount,
            boolean topLevel, boolean staticBlas, boolean update) {
        VkAccelerationStructureGeometryKHR.Buffer geometries;
        if (topLevel) {
            geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            VkAccelerationStructureGeometryInstancesDataKHR instances = VkAccelerationStructureGeometryInstancesDataKHR
                .calloc(stack).sType$Default().arrayOfPointers(false);
            instances.data(address -> address.deviceAddress(inputAddress));
            geometries.get(0).sType$Default()
                .geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
                .flags(0)
                .geometry().instances(instances);
        } else {
            geometries = triangleGeometries(stack, inputAddress, primitiveCount, opaquePrimitiveCount, staticBlas);
        }

        int flags = staticBlas ? STATIC_BLAS_BUILD_FLAGS : DYNAMIC_BUILD_FLAGS;
        if (update && (flags & KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR) == 0) {
            throw new IllegalStateException("UPDATE requested on an acceleration structure built without ALLOW_UPDATE");
        }
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
        info.get(0).sType$Default()
            .type(topLevel
                ? KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR
                : KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
            .flags(flags)
            .mode(update ? KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR : KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
            .srcAccelerationStructure(update ? handle : VK10.VK_NULL_HANDLE)
            .dstAccelerationStructure(handle)
            .geometryCount(geometries.remaining())
            .pGeometries(geometries)
            .scratchData(address -> address.deviceAddress(scratchAddress));
        return info;
    }

    void rebindInputBuffer(NativeBuffer inputBuffer) {
        if (!this.topLevel) {
            throw new IllegalStateException("Only TLAS input buffers can be rebound");
        }
        this.inputBuffer = inputBuffer;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device.vkDevice(), handle, null);
        } finally {
            storage.close();
        }
    }
}

final class NativeBuffer implements AutoCloseable {
    final VulkanDevice device;
    final long buffer;
    final long allocation;
    final long size;
    boolean closed;

    private NativeBuffer(VulkanDevice device, long buffer, long allocation, long size) {
        this.device = device;
        this.buffer = buffer;
        this.allocation = allocation;
        this.size = size;
    }

    static NativeBuffer create(VulkanDevice device, long size, int usage, boolean hostVisible) {
        long alignment = (usage & KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR) != 0
            ? 16L : 1L;
        return createAligned(device, size, usage, hostVisible, alignment);
    }

    static NativeBuffer createAligned(VulkanDevice device, long size, int usage, boolean hostVisible, long alignment) {
        if (alignment <= 0 || (alignment & (alignment - 1)) != 0) {
            throw new IllegalArgumentException("Buffer alignment must be a positive power of two");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkBufferCreateInfo bufferInfo = org.lwjgl.vulkan.VkBufferCreateInfo.calloc(stack)
                .sType$Default().size(size).usage(usage).sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocationInfo = VmaAllocationCreateInfo.calloc(stack)
                .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            if (hostVisible) {
                allocationInfo.requiredFlags(VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
            }
            LongBuffer bufferHandle = stack.callocLong(1);
            PointerBuffer allocationHandle = stack.callocPointer(1);
            VulkanUtils.crashIfFailure(
                device,
                // Buffer memory requirements alone may not guarantee the device-address
                // alignment required by TLAS input or shader binding tables.
                Vma.vmaCreateBufferWithAlignment(device.vma(), bufferInfo, allocationInfo,
                    alignment, bufferHandle, allocationHandle, null),
                "Failed to create ray-tracing buffer"
            );
            long buffer = bufferHandle.get(0);
            long allocation = allocationHandle.get(0);
            try {
                return new NativeBuffer(device, buffer, allocation, size);
            } catch (Throwable throwable) {
                Vma.vmaDestroyBuffer(device.vma(), buffer, allocation);
                throw throwable;
            }
        }
    }

    Mapped map() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer mapped = stack.callocPointer(1);
            VulkanUtils.crashIfFailure(device, Vma.vmaMapMemory(device.vma(), allocation, mapped), "Failed to map ray-tracing buffer");
            try {
                return new Mapped(MemoryUtil.memByteBuffer(mapped.get(0), Math.toIntExact(size)));
            } catch (Throwable throwable) {
                Vma.vmaUnmapMemory(device.vma(), allocation);
                throw throwable;
            }
        }
    }

    final class Mapped implements AutoCloseable {
        private final ByteBuffer buffer;
        private final List<long[]> flushRanges = new ArrayList<>();
        private boolean flushWhole = true;
        boolean closed;

        private Mapped(ByteBuffer buffer) {
            this.buffer = buffer;
        }

        ByteBuffer buffer() {
            return this.buffer;
        }

        /** Opt into explicit coverage, including a legitimate no-write/no-flush mapping. */
        void flushOnlyWrittenRanges() {
            if (closed) throw new IllegalStateException("Mapped buffer is closed");
            this.flushWhole = false;
        }

        /** Limit an incremental write's visibility flush to the touched byte ranges. */
        void flushOnlyRange(long offset, long length) {
            if (closed) throw new IllegalStateException("Mapped buffer is closed");
            if (offset < 0L || length <= 0L || length > size || offset > size - length) {
                throw new IllegalArgumentException("Mapped buffer flush range is out of bounds");
            }
            this.flushWhole = false;
            if (!this.flushRanges.isEmpty()) {
                long[] last = this.flushRanges.getLast();
                long end = last[0] + last[1];
                if (offset >= last[0] && offset <= end) {
                    last[1] = Math.max(end, offset + length) - last[0];
                    return;
                }
            }
            this.flushRanges.add(new long[] {offset, length});
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (this.flushWhole) {
                    Vma.vmaFlushAllocation(device.vma(), allocation, 0L, VK10.VK_WHOLE_SIZE);
                } else {
                    coalesceFlushRanges(this.flushRanges);
                    VulkanUtils.crashIfFailure(device,
                        flushAllocationRanges(device.vma(), allocation, this.flushRanges),
                        "Failed to flush ray-tracing buffer ranges");
                }
            } finally {
                Vma.vmaUnmapMemory(device.vma(), allocation);
            }
        }
    }

    /** Flush validated, disjoint intervals in bounded native batches; VMA handles atom alignment. */
    static int flushAllocationRanges(long allocator, long allocation, List<long[]> ranges) {
        final int batchCapacity = 128;
        for (int first = 0; first < ranges.size(); first += batchCapacity) {
            int count = Math.min(batchCapacity, ranges.size() - first);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                PointerBuffer allocations = stack.mallocPointer(count);
                LongBuffer offsets = stack.mallocLong(count);
                LongBuffer lengths = stack.mallocLong(count);
                for (int i = 0; i < count; i++) {
                    long[] range = ranges.get(first + i);
                    allocations.put(i, allocation);
                    offsets.put(i, range[0]);
                    lengths.put(i, range[1]);
                }
                int result = Vma.vmaFlushAllocations(allocator, allocations, offsets, lengths);
                if (result != VK10.VK_SUCCESS) return result;
            }
        }
        return VK10.VK_SUCCESS;
    }

    /** Union of validated byte intervals; preserve gaps and let VMA handle atom alignment. */
    static void coalesceFlushRanges(java.util.List<long[]> ranges) {
        // Most writers emit ascending rows. Preserve the O(k) sweep in that common case.
        for (int i = 1; i < ranges.size(); i++) {
            if (ranges.get(i - 1)[0] > ranges.get(i)[0]) {
                ranges.sort(java.util.Comparator.comparingLong(range -> range[0]));
                break;
            }
        }
        int count = 0;
        for (int index = 0; index < ranges.size(); index++) {
            long[] next = ranges.get(index);
            if (count > 0) {
                long[] previous = ranges.get(count - 1);
                long end = Math.addExact(previous[0], previous[1]);
                if (next[0] <= end) {
                    previous[1] = Math.max(end, Math.addExact(next[0], next[1])) - previous[0];
                    continue;
                }
            }
            ranges.set(count++, next);
        }
        ranges.subList(count, ranges.size()).clear();
    }

    long deviceAddress() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var addressInfo = org.lwjgl.vulkan.VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buffer);
            return VK12.vkGetBufferDeviceAddress(device.vkDevice(), addressInfo);
        }
    }

    long alignedDeviceAddress(long alignment) {
        long baseAddress = deviceAddress();
        long alignedAddress = VulkanAccelerationResources.alignDeviceAddress(baseAddress, alignment);
        long offset = alignedAddress - baseAddress;
        if (offset < 0L || offset >= size) {
            throw new IllegalStateException(
                "AS scratch alignment does not fit in the allocated buffer: alignment=" + alignment
                    + ", offset=" + offset + ", size=" + size);
        }
        return alignedAddress;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        Vma.vmaDestroyBuffer(device.vma(), buffer, allocation);
    }
}
