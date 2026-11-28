package com.rtest.client;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;

/** Exercise packing and incremental publication against independent full-write references. */
public final class DynamicUploadBatchTest {
    public static void main(String[] args) {
        Random random = new Random(20261007);
        for (int trial = 0; trial < 200; trial++) {
            long[] sizes = new long[random.nextInt(100)];
            for (int i = 0; i < sizes.length; i++) sizes[i] = 1 + random.nextInt(3 * 1024 * 1024);
            checkPlan(sizes, 1L << random.nextInt(13));
        }
        checkPlan(new long[] {BlasBuildBatch.SCRATCH_BUDGET + 1, 17, 19}, 256);
        checkPlan(new long[0], 256);
        rejects(() -> BlasBuildBatch.plan(new long[] {1}, 3));
        rejects(() -> BlasBuildBatch.plan(new long[] {0}, 256));
        rejects(() -> BlasBuildBatch.plan(new long[] {Long.MAX_VALUE, 1}, 256));
        for (int trial = 0; trial < 250; trial++) {
            int stride = RayTracingDynamicInstances.MATERIAL_FLOATS_PER_TRIANGLE;
            int length = (1 + random.nextInt(40)) * stride;
            float[] old = new float[length];
            for (int i = 0; i < length; i++) old[i] = random.nextFloat();
            float[] next = old.clone();
            for (int i = 0; i < 20; i++) next[random.nextInt(length)] = random.nextFloat();
            checkDelta(old, next, false);
            checkDelta(old, old, false);
            checkDelta(old, next, true);
            checkDelta(null, next, false);
            checkDelta(new float[28], next, false);
        }
        float[] zero = new float[28], negativeZero = zero.clone();
        negativeZero[4] = -0.0f;
        checkDelta(zero, negativeZero, false);
        checkSnapshotReuse();
        checkPackedDeltas();
        System.out.println("Dynamic BLAS packing and material delta reference tests passed");
    }

    private static void checkPlan(long[] sizes, long alignment) {
        var plan = BlasBuildBatch.plan(sizes, alignment);
        int covered = 0;
        long maximum = 0;
        for (var batch : plan.batches()) {
            require(batch.first() == covered && batch.count() > 0 && batch.count() <= 32, "coverage");
            long previousEnd = 0;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(batch.count(), stack);
                for (int i = 0; i < batch.count(); i++) {
                    long offset = batch.offsets()[i];
                    require(offset % alignment == 0 && offset >= previousEnd, "overlap/alignment");
                    previousEnd = offset + sizes[covered + i];
                    // Same struct-copy operation used by the command recorder.
                    long address = 0x100000L + offset;
                    infos.get(i).set(AccelerationStructure.buildInfo(stack, 100 + covered + i,
                        0x200000L, address, 12, false, false).get(0));
                    require(infos.get(i).scratchData().deviceAddress() == address, "native scratch address");
                    require(infos.get(i).pGeometries().get(0).geometry().triangles()
                        .vertexData().deviceAddress() == 0x200000L, "geometry pointer lifetime");
                }
            }
            require(previousEnd == batch.bytes(), "arena bounds");
            require(batch.count() == 1 || batch.bytes() <= BlasBuildBatch.SCRATCH_BUDGET, "memory bound");
            maximum = Math.max(maximum, batch.bytes());
            covered += batch.count();
        }
        require(covered == sizes.length && maximum == plan.bytes(), "all builds retained");
    }

    private static void checkDelta(float[] previous, float[] current, boolean force) {
        int base = 2, gpuStride = MaterialPalette.GPU_INTS_PER_TRIANGLE, prefix = base * gpuStride;
        int triCount = current.length / 28;
        int gpuLen = triCount * gpuStride;
        int[] actual = new int[prefix + gpuLen + gpuStride];
        Arrays.fill(actual, 0x12345678);
        if (previous != null && previous.length == current.length) {
            int[] prevCompact = MaterialPalette.global().packSection(previous);
            System.arraycopy(prevCompact, 0, actual, prefix, prevCompact.length);
        }
        int[] reference = actual.clone();
        int[] currCompact = MaterialPalette.global().packSection(current);
        System.arraycopy(currCompact, 0, reference, prefix, currCompact.length);
        List<long[]> ranges = new ArrayList<>();
        long bytes = DynamicMaterialDelta.write(IntBuffer.wrap(actual), base, previous, current,
            force, (offset, size) -> ranges.add(new long[] {offset, size}));
        require(Arrays.equals(actual, reference), "diff must equal full upload including guards");
        long sum = 0, end = (long)prefix * 4;
        for (long[] range : ranges) {
            require(range[0] >= end && range[1] > 0 && range[0] + range[1] <= (long)(prefix + gpuLen) * 4,
                "dirty range bounds");
            end = range[0] + range[1];
            sum += range[1];
        }
        require(sum == bytes, "byte accounting");
        if (!force && previous != null && Arrays.equals(previous, current)) require(bytes == 0, "unchanged skip");
        if (force || previous == null || previous.length != current.length)
            require(bytes == (long)gpuLen * 4, "forced/full publication");
    }
    private static void checkSnapshotReuse() {
        float[] snapshot = null;
        float[] current = new float[28 * 100];
        IntBuffer target = IntBuffer.allocate(100 * MaterialPalette.GPU_INTS_PER_TRIANGLE);
        for (int frame = 0; frame < 200; frame++) {
            current = current.clone();
            current[(frame % 100) * 28] = (frame + 1) / 200.0F;
            float[] oldSnapshot = snapshot;
            List<long[]> ranges = new ArrayList<>();
            var upload = DynamicMaterialDelta.writeAndRemember(target, 0, snapshot, current,
                false, (offset, bytes) -> ranges.add(new long[] {offset, bytes}));
            snapshot = upload.snapshot();
            require(snapshot != current, "snapshot must own storage independent from mutable capture");
            require(Arrays.equals(snapshot, current) && Arrays.equals(target.array(), MaterialPalette.global().packSection(current)),
                "snapshot/target publication");
            if (frame > 0) {
                require(snapshot == oldSnapshot, "stable mesh must reuse snapshot allocation");
                require(upload.bytes() == MaterialPalette.GPU_INTS_PER_TRIANGLE * 4L, "single changed row must not copy whole mesh");
                require(ranges.size() == 1, "one row flush interval");
            }
            float saved = snapshot[1];
            current[1] = 999;
            require(snapshot[1] == saved, "capture mutation must not invalidate snapshot");
            current[1] = saved;
        }
        float[] resized = new float[56];
        var replacement = DynamicMaterialDelta.writeAndRemember(
            IntBuffer.allocate(2 * MaterialPalette.GPU_INTS_PER_TRIANGLE), 0,
            snapshot, resized, false, (offset, bytes) -> { });
        require(replacement.snapshot() != snapshot && replacement.snapshot() != resized
            && replacement.bytes() == 2L * MaterialPalette.GPU_INTS_PER_TRIANGLE * 4L,
            "topology change owns a complete replacement snapshot");
    }

    private static void checkPackedDeltas() {
        Random random = new Random(20261014);
        for (int stride : new int[] {64, 112}) {
            for (int trial = 0; trial < 300; trial++) {
                int length = 64 * stride;
                byte[] previous = new byte[length + stride];
                random.nextBytes(previous);
                byte[] current = previous.clone();
                int changedSlots = trial % 65;
                for (int i = 0; i < changedSlots; i++) current[random.nextInt(length)] ^= 0x5a;
                for (boolean force : new boolean[] {false, true}) {
                    var ranges = PackedBufferDelta.ranges(previous, current, length, stride, force);
                    int base = 37;
                    byte[] target = new byte[base + previous.length + 19];
                    Arrays.fill(target, (byte)0x6f);
                    System.arraycopy(previous, 0, target, base, length);
                    byte[] reference = target.clone();
                    System.arraycopy(current, 0, reference, base, length);
                    List<long[]> flushes = new ArrayList<>();
                    PackedBufferDelta.write(java.nio.ByteBuffer.wrap(target), base, current, ranges,
                        (offset, bytes) -> flushes.add(new long[] {offset, bytes}));
                    require(Arrays.equals(target, reference), "packed delta differs from complete publication");
                    boolean[] covered = new boolean[64];
                    int lastEnd = -1;
                    for (var range : ranges) {
                        require(range.offset() > lastEnd && range.offset() % stride == 0
                            && range.length() % stride == 0, "packed runs must be maximal/aligned");
                        lastEnd = range.offset() + range.length();
                        Arrays.fill(covered, range.offset() / stride, lastEnd / stride, true);
                    }
                    for (int slot = 0; slot < 64; slot++) {
                        boolean dirty = force || !Arrays.equals(previous, slot * stride, (slot + 1) * stride,
                            current, slot * stride, (slot + 1) * stride);
                        require(covered[slot] == dirty, "clean slot uploaded or changed slot missed");
                    }
                    require(flushes.size() == ranges.size(), "packed write/flush coverage");
                    for (int i = 0; i < ranges.size(); i++) {
                        require(flushes.get(i)[0] == base + ranges.get(i).offset()
                            && flushes.get(i)[1] == ranges.get(i).length(), "packed flush offset/length");
                    }
                }
            }
            byte[] zero = new byte[64 * stride];
            require(PackedBufferDelta.ranges(null, zero, zero.length, stride, false).size() == 1,
                "initial zero payload still requires initialization");
            zero[3 * stride + 7] = 1;
            var one = PackedBufferDelta.ranges(new byte[zero.length], zero, zero.length, stride, false);
            require(one.size() == 1 && one.getFirst().length() == stride,
                "one changed slot must upload exactly one record");
        }
        rejects(() -> PackedBufferDelta.ranges(new byte[64], new byte[64], 63, 64, false));
        rejects(() -> PackedBufferDelta.ranges(new byte[63], new byte[64], 64, 64, false));
        rejects(() -> PackedBufferDelta.ranges(null, new byte[64], 64, 0, false));
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void rejects(Runnable operation) {
        try { operation.run(); } catch (IllegalArgumentException | ArithmeticException expected) { return; }
        throw new AssertionError("Invalid packing input accepted");
    }
}
