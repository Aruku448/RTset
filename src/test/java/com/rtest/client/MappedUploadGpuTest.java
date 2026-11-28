package com.rtest.client;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.*;
import org.lwjgl.vulkan.*;

/** Optional real VMA flush -> GPU buffer copy -> CPU readback check; no Minecraft window. */
final class MappedUploadGpuTest {
    private static void check(int result) {
        if (result != VK10.VK_SUCCESS) throw new AssertionError("Upload GPU result=" + result);
    }

    static void run() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var instanceInfo = VkInstanceCreateInfo.calloc(stack).sType$Default().pApplicationInfo(
                VkApplicationInfo.calloc(stack).sType$Default().apiVersion(VK11.VK_API_VERSION_1_1));
            var pointer = stack.mallocPointer(1);
            check(VK10.vkCreateInstance(instanceInfo, null, pointer));
            var instance = new VkInstance(pointer.get(0), instanceInfo);
            try {
                var count = stack.callocInt(1);
                check(VK10.vkEnumeratePhysicalDevices(instance, count, null));
                if (count.get(0) == 0) throw new AssertionError("No Vulkan physical device");
                var physicals = stack.mallocPointer(count.get(0));
                check(VK10.vkEnumeratePhysicalDevices(instance, count, physicals));
                var physical = new VkPhysicalDevice(physicals.get(0), instance);
                var properties = VkPhysicalDeviceProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceProperties(physical, properties);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null);
                var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families);
                int family = 0;
                while (family < families.capacity()
                    && (families.get(family).queueFlags() & (VK10.VK_QUEUE_GRAPHICS_BIT
                        | VK10.VK_QUEUE_COMPUTE_BIT | VK10.VK_QUEUE_TRANSFER_BIT)) == 0) family++;
                if (family == families.capacity()) throw new AssertionError("No Vulkan transfer queue");
                var queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack);
                queueInfo.get(0).sType$Default().queueFamilyIndex(family).pQueuePriorities(stack.floats(1));
                var deviceInfo = VkDeviceCreateInfo.calloc(stack).sType$Default().pQueueCreateInfos(queueInfo);
                check(VK10.vkCreateDevice(physical, deviceInfo, null, pointer));
                var device = new VkDevice(pointer.get(0), physical, deviceInfo);
                try {
                    VK10.vkGetDeviceQueue(device, family, 0, pointer);
                    var queue = new VkQueue(pointer.get(0), device);
                    var allocatorInfo = VmaAllocatorCreateInfo.calloc(stack).instance(instance)
                        .physicalDevice(physical).device(device).vulkanApiVersion(VK11.VK_API_VERSION_1_1)
                        .pVulkanFunctions(VmaVulkanFunctions.calloc(stack).set(instance, device));
                    check(Vma.vmaCreateAllocator(allocatorInfo, pointer));
                    long allocator = pointer.get(0);
                    try {
                        verifyCopy(stack, device, queue, family, allocator);
                        System.out.println("VMA sparse/batched flush and GPU readback passed: " + properties.deviceNameString());
                    } finally { Vma.vmaDestroyAllocator(allocator); }
                } finally { VK10.vkDestroyDevice(device, null); }
            } finally { VK10.vkDestroyInstance(instance, null); }
        }
    }

    private static void verifyCopy(MemoryStack stack, VkDevice device, VkQueue queue,
                                   int family, long allocator) {
        final int size = 64 * 1024;
        var bufferInfo = VkBufferCreateInfo.calloc(stack).sType$Default().size(size)
            .usage(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        var allocationInfo = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO)
            .flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT)
            .requiredFlags(VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)
            .preferredFlags(VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
        var buffers = stack.callocLong(2);
        var allocations = stack.callocPointer(2);
        var handles = stack.callocLong(1);
        var pointer = stack.callocPointer(1);
        long pool = 0;
        int created = 0;
        try {
            for (int i = 0; i < 2; i++) {
                check(Vma.vmaCreateBuffer(allocator, bufferInfo, allocationInfo, handles, pointer, null));
                buffers.put(i, handles.get(0));
                allocations.put(i, pointer.get(0));
                created++;
            }
            check(Vma.vmaMapMemory(allocator, allocations.get(0), pointer));
            ByteBuffer source = MemoryUtil.memByteBuffer(pointer.get(0), size);
            byte[] expected = new byte[size];
            try {
                source.put(0, expected);
                check(NativeBuffer.flushAllocationRanges(allocator, allocations.get(0), List.of(new long[] {0, size})));
                List<long[]> ranges = new ArrayList<>();
                // Unaligned, disjoint intervals, including more than one bounded native batch.
                for (int i = 0; i < 300; i++) {
                    int start = 3 + i * 193, length = 7 + i % 31;
                    ranges.add(new long[] {start, length});
                    for (int j = 0; j < length; j++) {
                        byte value = (byte)(i * 17 + j);
                        source.put(start + j, value);
                        expected[start + j] = value;
                    }
                }
                check(NativeBuffer.flushAllocationRanges(allocator, allocations.get(0), ranges));
                check(NativeBuffer.flushAllocationRanges(allocator, allocations.get(0), List.of()));
            } finally { Vma.vmaUnmapMemory(allocator, allocations.get(0)); }
            var memoryFlags = stack.callocInt(1);
            Vma.vmaGetAllocationMemoryProperties(allocator, allocations.get(0), memoryFlags);
            System.out.println("Upload GPU source memory flags=0x" + Integer.toHexString(memoryFlags.get(0))
                + ", sparse ranges=300, native batches=3");
            var poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType$Default().queueFamilyIndex(family);
            check(VK10.vkCreateCommandPool(device, poolInfo, null, handles));
            pool = handles.get(0);
            var commandInfo = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                .commandPool(pool).level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            check(VK10.vkAllocateCommandBuffers(device, commandInfo, pointer));
            var command = new VkCommandBuffer(pointer.get(0), device);
            check(VK10.vkBeginCommandBuffer(command, VkCommandBufferBeginInfo.calloc(stack).sType$Default()));
            var copy = VkBufferCopy.calloc(1, stack).srcOffset(0).dstOffset(0).size(size);
            VK10.vkCmdCopyBuffer(command, buffers.get(0), buffers.get(1), copy);
            var barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT);
            VK10.vkCmdPipelineBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null);
            check(VK10.vkEndCommandBuffer(command));
            var submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(command.address()));
            check(VK10.vkQueueSubmit(queue, submit, VK10.VK_NULL_HANDLE));
            check(VK10.vkQueueWaitIdle(queue));
            check(Vma.vmaMapMemory(allocator, allocations.get(1), pointer));
            try {
                Vma.vmaInvalidateAllocation(allocator, allocations.get(1), 0, size);
                ByteBuffer output = MemoryUtil.memByteBuffer(pointer.get(0), size);
                for (int i = 0; i < size; i++) {
                    if (output.get(i) != expected[i]) throw new AssertionError("GPU upload mismatch at " + i);
                }
            } finally { Vma.vmaUnmapMemory(allocator, allocations.get(1)); }
        } finally {
            if (pool != 0) VK10.vkDestroyCommandPool(device, pool, null);
            for (int i = 0; i < created; i++) Vma.vmaDestroyBuffer(allocator, buffers.get(i), allocations.get(i));
        }
    }
}
