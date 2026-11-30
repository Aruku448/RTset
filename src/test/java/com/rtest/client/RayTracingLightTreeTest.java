package com.rtest.client;

import java.lang.reflect.Constructor;
import java.util.List;

/** Regression checks for emissive-triangle importance and source-face orientation. */
public final class RayTracingLightTreeTest {
    private static final float EPSILON = 1.0E-5F;

    private RayTracingLightTreeTest() {
    }

    public static void main(String[] args) throws Exception {
        Constructor<RayTracingScene.SceneGeometry.SectionGeometry> constructor =
            RayTracingScene.SceneGeometry.SectionGeometry.class.getDeclaredConstructor(
                int.class, int.class, int.class, float[].class, float[].class);
        constructor.setAccessible(true);

        // The vertex order deliberately produces a -Y cross product while the material face is
        // +Y. LightTree must use the same face direction as the hit shader for shadow cosines.
        float[] vertices = {0.0F, 1.0F, 0.0F, 1.0F, 1.0F, 0.0F, 1.0F, 1.0F, 1.0F};
        float[] materials = material(1.0F, 1.0F, 1.0F, 2.0F);
        RayTracingScene.SceneGeometry.SectionGeometry section =
            constructor.newInstance(0, 0, 0, vertices, materials);
        RayTracingLightTree.Data data = RayTracingLightTree.build(
            List.of(section), materials, 0.0, 0.0, 0.0);
        int[] words = data.words();
        if (data.emitterCount() != 1) {
            throw new AssertionError("Expected one emissive triangle");
        }
        int emitter = firstEmitterOffset(words);
        assertClose(0.0F, Float.intBitsToFloat(words[emitter + 12]), "emitter normal X");
        assertClose(1.0F, Float.intBitsToFloat(words[emitter + 13]), "emitter normal Y");
        assertClose(0.0F, Float.intBitsToFloat(words[emitter + 14]), "emitter normal Z");
        // area=0.5, pi flux factor, emission=2, white importance=1.
        assertClose((float)Math.PI, Float.intBitsToFloat(words[emitter + 11]), "white emitter power");

        // A compact half-area emitter uses the same reference area as this triangle. The
        // packed fallback emission is therefore stable across the light-tree normalization.
        assertClose(2.0F, Float.intBitsToFloat(words[emitter + 7]), "reference emitter radiance");

        // A smaller emissive face (area=0.125) receives bounded sub-linear compensation
        // sqrt(0.5 / 0.125) = 2.0x -> radiance 4.0, power 0.125 * pi * 4.0 = 0.5 * pi.
        float[] smallVertices = {0.0F, 1.0F, 0.0F, 0.5F, 1.0F, 0.0F, 0.5F, 1.0F, 0.5F};
        float[] smallMaterials = material(1.0F, 1.0F, 1.0F, 2.0F);
        RayTracingScene.SceneGeometry.SectionGeometry smallSection =
            constructor.newInstance(0, 0, 0, smallVertices, smallMaterials);
        RayTracingLightTree.Data smallData = RayTracingLightTree.build(
            List.of(smallSection), smallMaterials, 0.0, 0.0, 0.0);
        int smallEmitter = firstEmitterOffset(smallData.words());
        assertClose(4.0F, Float.intBitsToFloat(smallData.words()[smallEmitter + 7]),
            "compact emitter radiance");
        assertClose((float)Math.PI * 0.5F, Float.intBitsToFloat(smallData.words()[smallEmitter + 11]),
            "compact emitter power");

        // A colored tint participates in the selection PDF because GPU evaluateEmitter multiplies
        // the same tint into the sampled radiance. This changes variance only, not source energy.
        float[] redTintMaterials = material(0.5F, 0.0F, 0.0F, 2.0F);
        RayTracingScene.SceneGeometry.SectionGeometry redTintSection =
            constructor.newInstance(0, 0, 0, vertices, redTintMaterials);
        RayTracingLightTree.Data redData = RayTracingLightTree.build(
            List.of(redTintSection), redTintMaterials, 0.0, 0.0, 0.0);
        int redEmitter = firstEmitterOffset(redData.words());
        assertClose((float)Math.PI * 0.5F,
            Float.intBitsToFloat(redData.words()[redEmitter + 11]), "tinted emitter power");

        float[] darkMaterial = material(1.0F, 1.0F, 1.0F, 0.0F);
        RayTracingScene.SceneGeometry.SectionGeometry darkSection =
            constructor.newInstance(0, 0, 0, vertices, darkMaterial);
        RayTracingScene.SceneGeometry.SectionGeometry offsetSection =
            constructor.newInstance(16, 0, 0, vertices, materials);
        RayTracingLightTree.Data offsetData = RayTracingLightTree.build(
            List.of(darkSection, offsetSection), new float[56], 0.0, 0.0, 0.0);
        int[] offsetWords = offsetData.words();
        int offsetEmitter = firstEmitterOffset(offsetWords);
        int sm = offsetWords[4];
        if (offsetWords[sm + 12] != 1 || offsetWords[offsetEmitter + 15] != 0) {
            throw new AssertionError("two-level emitter cache lost section materialBase or local triangle index");
        }

        // Verify emitter bounding cone packing, union, two-sided small emitter fallback,
        // forward/reverse PDF equality (zero MIS bias), and buildTopLevelOnly + BDA patching.
        verifyConesAndPdf(constructor);
        verifyTopLevelOnlyAndBda(constructor);
        System.out.println("RayTracingLightTree tests passed");
    }

    private static void verifyConesAndPdf(
        Constructor<RayTracingScene.SceneGeometry.SectionGeometry> constructor
    ) throws Exception {
        // 1. Cone pack/unpack & union tests
        int cUp = RayTracingLightTree.packCone(0.0F, 1.0F, 0.0F, 0.0F);
        float[] up = RayTracingLightTree.unpackCone(cUp);
        if (Math.abs(up[0]) > 1e-3F || Math.abs(up[1] - 1.0F) > 1e-3F || Math.abs(up[2]) > 1e-3F) {
            throw new AssertionError("cone up axis mismatch: " + up[0] + ", " + up[1] + ", " + up[2]);
        }
        assertClose(0.0F, up[3], "cone up thetaO");

        int cRight = RayTracingLightTree.packCone(1.0F, 0.0F, 0.0F, 0.0F);
        int merged = RayTracingLightTree.mergeCones(cUp, cRight);
        float[] m = RayTracingLightTree.unpackCone(merged);
        float invSqrt2 = (float)(1.0 / Math.sqrt(2.0));
        if (Math.abs(m[0] - invSqrt2) > 2e-3F || Math.abs(m[1] - invSqrt2) > 2e-3F) {
            throw new AssertionError("Merged cone axis mismatch: " + m[0] + ", " + m[1] + ", " + m[2]);
        }
        if (m[3] < (float)(Math.PI / 4.0) - 1e-4F || m[3] > (float)(Math.PI / 4.0) + 0.02F) {
            throw new AssertionError("Merged cone thetaO out of range: " + m[3]);
        }
        int cDown = RayTracingLightTree.packCone(0.0F, -1.0F, 0.0F, 0.0F);
        float[] anti = RayTracingLightTree.unpackCone(RayTracingLightTree.mergeCones(cUp, cDown));
        if (anti[3] < (float)(Math.PI / 2.0) - 1e-4F || anti[3] > (float)(Math.PI / 2.0) + 0.02F) {
            throw new AssertionError("Antipodal merged cone thetaO out of range: " + anti[3]);
        }
        if (RayTracingLightTree.mergeCones(RayTracingLightTree.FULL_SPHERE_CONE, cUp)
                != RayTracingLightTree.FULL_SPHERE_CONE) {
            throw new AssertionError("Full sphere cone must absorb other cones");
        }

        // 2. Two-sided small emitter (area < 0.08) gets FULL_SPHERE_CONE; normal emitter gets directional cone
        float[] tinyVerts = {0.0F, 0.0F, 0.0F, 0.2F, 0.0F, 0.0F, 0.0F, 0.0F, 0.2F}; // area = 0.02 < 0.08
        float[] tinyMat = material(1.0F, 1.0F, 1.0F, 2.0F);
        RayTracingScene.SceneGeometry.SectionGeometry tinySec =
            constructor.newInstance(0, 0, 0, tinyVerts, tinyMat);
        if (tinySec.cachedEmitters.packedCone != RayTracingLightTree.FULL_SPHERE_CONE) {
            throw new AssertionError("Small two-sided emitter (area < 0.08) must get FULL_SPHERE_CONE");
        }

        // 3. Multi-section forward/reverse PDF equality with cone orientation weights
        float[] vUp = {0.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F, 0.0F, 1.0F};
        float[] mUp = material(1.0F, 1.0F, 1.0F, 2.0F); // normal +Y
        float[] mDown = material(1.0F, 1.0F, 1.0F, 2.0F);
        mDown[5] = -1.0F; // normal -Y
        RayTracingScene.SceneGeometry.SectionGeometry secA = constructor.newInstance(0, 0, 0, vUp, mUp);
        RayTracingScene.SceneGeometry.SectionGeometry secB = constructor.newInstance(16, 0, 0, vUp, mDown);
        RayTracingLightTree.Data data = RayTracingLightTree.build(List.of(secA, secB), 0.0, 0.0, 0.0);
        int[] w = data.words();
        // Root node (node 0 at word 8..15) word 7 should be the merged cone of +Y and -Y (~pi/2)
        float[] rootCone = RayTracingLightTree.unpackCone(w[8 + 7]);
        if (rootCone[3] < (float)(Math.PI / 2.0) - 1e-4F) {
            throw new AssertionError("Top-level root cone should merge +Y and -Y sections, got " + rootCone[3]);
        }

        // Verify forward walk and reverse walk yield identical PDF for both leaves from a point above (+Y)
        float[] point = {8.0F, 5.0F, 0.5F};
        float[] recvNormal = {0.0F, -1.0F, 0.0F};
        float sumPdf = 0.0F;
        for (int s = 0; s < 2; s++) {
            float seed = s == 0 ? 0.001F : 0.999F;
            float[] fwdPdf = {1.0F};
            int picked = walkForwardTop(w, point, recvNormal, seed, fwdPdf);
            float revPdf = walkReverseTop(w, point, recvNormal, picked);
            assertClose(fwdPdf[0], revPdf, "forward vs reverse oriented PDF for section " + picked);
            sumPdf += revPdf;
        }
        assertClose(1.0F, sumPdf, "sum of top-level section PDFs");
        // Section facing +Y (toward point y=5) must have much higher PDF than section facing -Y (away from y=5)
        float pdfUp = walkReverseTop(w, point, recvNormal, 0);
        float pdfDown = walkReverseTop(w, point, recvNormal, 1);
        // Check whichever packed index corresponds to +Y
        int c0 = w[RayTracingLightTree.sectionConesOffset(w)];
        float pFacing = (RayTracingLightTree.unpackCone(c0)[1] > 0.5F) ? pdfUp : pdfDown;
        float pAway = (RayTracingLightTree.unpackCone(c0)[1] > 0.5F) ? pdfDown : pdfUp;
        if (!(pFacing > pAway * 10.0F)) {
            throw new AssertionError("Front-facing emitter cone should dominate back-facing: "
                + pFacing + " vs " + pAway);
        }
    }

    private static void verifyTopLevelOnlyAndBda(
        Constructor<RayTracingScene.SceneGeometry.SectionGeometry> constructor
    ) throws Exception {
        float[] v = {0.0F, 1.0F, 0.0F, 1.0F, 1.0F, 0.0F, 1.0F, 1.0F, 1.0F};
        float[] m = material(1.0F, 1.0F, 1.0F, 2.0F);
        RayTracingScene.SceneGeometry.SectionGeometry s0 = constructor.newInstance(0, 0, 0, v, m);
        RayTracingScene.SceneGeometry.SectionGeometry s1 = constructor.newInstance(16, 0, 0, v, m);
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections = List.of(s0, s1);
        RayTracingMaterialBuffer.Layout layout = RayTracingMaterialBuffer.Layout.compact(sections);
        RayTracingLightTree.Data full = RayTracingLightTree.build(sections, 0.0, 0.0, 0.0, layout, false);
        RayTracingLightTree.Data topOnly = RayTracingLightTree.buildTopLevelOnly(sections, 0.0, 0.0, 0.0, layout, false);
        if (!topOnly.topLevelOnly() || topOnly.packedSections().length != 2) {
            throw new AssertionError("buildTopLevelOnly metadata invalid");
        }
        int expectedTopLen = RayTracingLightTree.sectionBdaOffset(topOnly.words()) + 2 * 2;
        if (topOnly.words().length != expectedTopLen) {
            throw new AssertionError("topLevelOnly words length mismatch: "
                + topOnly.words().length + " vs " + expectedTopLen);
        }
        if (!(topOnly.words().length < full.words().length)) {
            throw new AssertionError("topLevelOnly must be strictly smaller than inline full tree");
        }
        long testBda = 0x1234_5678_9ABC_DEF0L;
        topOnly.patchSectionBda(1, testBda);
        int bdaOff = RayTracingLightTree.sectionBdaOffset(topOnly.words()) + 2;
        long readBack = (topOnly.words()[bdaOff] & 0xFFFFFFFFL)
            | ((long)topOnly.words()[bdaOff + 1] << 32);
        if (readBack != testBda) {
            throw new AssertionError("BDA patch roundtrip failed: " + Long.toHexString(readBack));
        }
    }

    private static float coneEmitterWeight(int[] w, int nodeOff, float[] point) {
        int packedCone = w[nodeOff + 7];
        int qt = (packedCone >>> 24) & 0xFF;
        if (qt >= 255) return 1.0F;
        float minX = Float.intBitsToFloat(w[nodeOff]);
        float minY = Float.intBitsToFloat(w[nodeOff + 1]);
        float minZ = Float.intBitsToFloat(w[nodeOff + 2]);
        float maxX = Float.intBitsToFloat(w[nodeOff + 4]);
        float maxY = Float.intBitsToFloat(w[nodeOff + 5]);
        float maxZ = Float.intBitsToFloat(w[nodeOff + 6]);
        float cx = 0.5F * (minX + maxX), cy = 0.5F * (minY + maxY), cz = 0.5F * (minZ + maxZ);
        float hx = 0.5F * (maxX - minX), hy = 0.5F * (maxY - minY), hz = 0.5F * (maxZ - minZ);
        float dx = point[0] - cx, dy = point[1] - cy, dz = point[2] - cz;
        float dist = (float)Math.sqrt(dx * dx + dy * dy + dz * dz);
        float radius = (float)Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (dist <= radius || !(dist > 1.0E-6F)) return 1.0F;
        float[] cone = RayTracingLightTree.unpackCone(packedCone);
        float dot = Math.clamp((cone[0] * dx + cone[1] * dy + cone[2] * dz) / dist, -1.0F, 1.0F);
        float theta = (float)Math.acos(dot);
        float thetaU = (float)Math.asin(Math.clamp(radius / dist, 0.0F, 1.0F));
        float thetaPrime = Math.max(theta - cone[3] - thetaU, 0.0F);
        if (thetaPrime >= 1.5707963F) return 0.02F;
        return 0.02F + (1.0F - 0.02F) * (float)Math.cos(thetaPrime);
    }

    private static float distSq(int[] w, int nodeOff, float[] point) {
        float cx = Math.clamp(point[0], Float.intBitsToFloat(w[nodeOff]), Float.intBitsToFloat(w[nodeOff + 4]));
        float cy = Math.clamp(point[1], Float.intBitsToFloat(w[nodeOff + 1]), Float.intBitsToFloat(w[nodeOff + 5]));
        float cz = Math.clamp(point[2], Float.intBitsToFloat(w[nodeOff + 2]), Float.intBitsToFloat(w[nodeOff + 6]));
        float dx = point[0] - cx, dy = point[1] - cy, dz = point[2] - cz;
        return dx * dx + dy * dy + dz * dz + 0.25F;
    }

    private static float branchProb(int[] w, int left, int right, float[] point, float[] recvNormal) {
        int lOff = 8 + left * 8;
        int rOff = 8 + right * 8;
        float lScore = Math.max(Float.intBitsToFloat(w[lOff + 3]), 0.0F)
            * coneEmitterWeight(w, lOff, point) * distSq(w, rOff, point);
        float rScore = Math.max(Float.intBitsToFloat(w[rOff + 3]), 0.0F)
            * coneEmitterWeight(w, rOff, point) * distSq(w, lOff, point);
        float sum = lScore + rScore;
        return sum > 0.0F ? Math.clamp(lScore / sum, 1e-6F, 1.0F - 1e-6F) : -1.0F;
    }

    private static int walkForwardTop(int[] w, float[] point, float[] recvNormal, float seed, float[] pdfOut) {
        int forwardBase = w[2];
        int node = 0;
        float v = seed;
        float pdf = 1.0F;
        for (int d = 0; d < 64; d++) {
            int child = w[forwardBase + node];
            if ((child & Integer.MIN_VALUE) != 0) {
                pdfOut[0] = pdf;
                return child & 0x7fffffff;
            }
            float lp = branchProb(w, child, child + 1, point, recvNormal);
            if (v < lp) {
                pdf *= lp;
                v /= lp;
                node = child;
            } else {
                pdf *= (1.0F - lp);
                v = (v - lp) / (1.0F - lp);
                node = child + 1;
            }
        }
        throw new AssertionError("Forward walk exceeded depth");
    }

    private static float walkReverseTop(int[] w, float[] point, float[] recvNormal, int sectionIdx) {
        int reverseBase = w[3];
        int node = w[w[7] + sectionIdx];
        float pdf = 1.0F;
        for (int d = 0; d < 64; d++) {
            if (node == 0) return pdf;
            int parent = w[reverseBase + node];
            int sibling = (node & 1) != 0 ? node + 1 : node - 1;
            int left = Math.min(node, sibling);
            int right = Math.max(node, sibling);
            float lp = branchProb(w, left, right, point, recvNormal);
            pdf *= (node == left ? lp : 1.0F - lp);
            node = parent;
        }
        throw new AssertionError("Reverse walk exceeded depth");
    }

    private static int firstEmitterOffset(int[] words) {
        int sm = words[4];
        int localBase = words[sm + 7];
        int localNodeCount = words[localBase];
        return localBase + 4 + localNodeCount * 10;
    }

    private static float[] material(float red, float green, float blue, float emission) {
        float[] result = new float[28];
        result[0] = red;
        result[1] = green;
        result[2] = blue;
        result[3] = 1.0F;
        result[4] = 0.0F;
        result[5] = 1.0F;
        result[6] = 0.0F;
        result[15] = 0.0F; // untextured path; tint is already in the packed working representation
        result[22] = emission;
        return result;
    }

    private static void assertClose(float expected, float actual, String label) {
        if (Math.abs(expected - actual) > EPSILON) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }
}
