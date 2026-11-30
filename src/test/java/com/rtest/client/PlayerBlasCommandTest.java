package com.rtest.client;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;

/** Verifies the exact Vulkan structs passed by the real BLAS/TLAS command recorder. */
public final class PlayerBlasCommandTest {
    public static void main(String[] args) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            for (boolean topLevel : new boolean[] {false, true}) {
                var build = AccelerationStructure.buildInfo(stack, 123L, 456L, 768L, 144, topLevel, false).get(0);
                var update = AccelerationStructure.buildInfo(stack, 123L, 456L, 768L, 144, topLevel, true).get(0);
                if (build.srcAccelerationStructure() != 0 || update.srcAccelerationStructure() != 123L
                    || update.dstAccelerationStructure() != 123L) {
                    throw new AssertionError("In-place UPDATE must name the existing source AS");
                }
                if (update.mode() != KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR
                    || (build.flags() & KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR) == 0
                    || build.flags() != update.flags()) {
                    throw new AssertionError("BUILD/UPDATE flags must agree");
                }
                if (!topLevel) {
                    var triangles = update.pGeometries().get(0).geometry().triangles();
                    if (triangles.vertexData().deviceAddress() != 456L || triangles.vertexStride() != 12
                        || triangles.maxVertex() != 431) throw new AssertionError("Animation vertex input mismatch");
                    if (update.pGeometries().get(0).flags() != 0) throw new AssertionError("AnyHit must remain enabled for cutout");
                }
            }

            // Static BLAS: 100% opaque
            var allOpaque = AccelerationStructure.buildInfo(stack, 200L, 0x1000L, 0x2000L, 100, 100, false, true, false).get(0);
            if ((allOpaque.flags() & KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR) != 0) {
                throw new AssertionError("Static BLAS must not set ALLOW_UPDATE");
            }
            if ((allOpaque.flags() & KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR) == 0) {
                throw new AssertionError("Static BLAS must set ALLOW_COMPACTION");
            }
            if (allOpaque.geometryCount() != 1
                || allOpaque.pGeometries().get(0).flags() != KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR) {
                throw new AssertionError("100% opaque static BLAS must emit 1 OPAQUE geometry");
            }
            var allOpaqueRanges = AccelerationStructure.buildRanges(stack, 100, 100, true);
            if (allOpaqueRanges.remaining() != 1 || allOpaqueRanges.get(0).primitiveCount() != 100) {
                throw new AssertionError("100% opaque static BLAS range mismatch");
            }

            // Static BLAS: 100% non-opaque
            var allNonOpaque = AccelerationStructure.buildInfo(stack, 201L, 0x1000L, 0x2000L, 50, 0, false, true, false).get(0);
            if (allNonOpaque.geometryCount() != 1
                || allNonOpaque.pGeometries().get(0).flags()
                    != KHRAccelerationStructure.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR) {
                throw new AssertionError("100% non-opaque static BLAS must emit 1 NO_DUPLICATE_ANY_HIT geometry");
            }

            // Static BLAS: mixed opaque + non-opaque
            var mixed = AccelerationStructure.buildInfo(stack, 202L, 0x1000L, 0x2000L, 100, 40, false, true, false).get(0);
            if (mixed.geometryCount() != 2) {
                throw new AssertionError("Mixed static BLAS must emit 2 geometries");
            }
            var g0 = mixed.pGeometries().get(0);
            var g1 = mixed.pGeometries().get(1);
            if (g0.flags() != KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR
                || g0.geometry().triangles().vertexData().deviceAddress() != 0x1000L
                || g0.geometry().triangles().maxVertex() != 40 * 3 - 1) {
                throw new AssertionError("Mixed static BLAS geometry 0 (opaque) mismatch");
            }
            if (g1.flags() != KHRAccelerationStructure.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR
                || g1.geometry().triangles().vertexData().deviceAddress() != 0x1000L + 40L * 36L
                || g1.geometry().triangles().maxVertex() != 60 * 3 - 1) {
                throw new AssertionError("Mixed static BLAS geometry 1 (non-opaque) mismatch");
            }
            var mixedRanges = AccelerationStructure.buildRanges(stack, 100, 40, true);
            if (mixedRanges.remaining() != 2 || mixedRanges.get(0).primitiveCount() != 40
                || mixedRanges.get(1).primitiveCount() != 60) {
                throw new AssertionError("Mixed static BLAS ranges mismatch");
            }

            boolean rejectedStaticUpdate = false;
            try {
                AccelerationStructure.buildInfo(stack, 202L, 0x1000L, 0x2000L, 100, 40, false, true, true);
            } catch (IllegalStateException expected) {
                rejectedStaticUpdate = true;
            }
            if (!rejectedStaticUpdate) {
                throw new AssertionError("Static BLAS must reject UPDATE mode");
            }
        }
        System.out.println("Player BLAS/TLAS command contract passed");
    }
}
