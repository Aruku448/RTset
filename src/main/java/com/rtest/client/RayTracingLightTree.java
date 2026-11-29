package com.rtest.client;

import java.util.Arrays;
import java.util.List;

/**
 * Two-level power-weighted binary light tree for emissive-triangle sampling in the RT scene.
 *
 * <p>Each emitting section pre-builds a compact local Morton-ordered binary heap once at
 * section-mesh time. Scene merges only Morton-sort and assemble the emitting section roots
 * (reducing the top-level binary heap on GPU for {@code >= 1024} emitting sections, or on CPU
 * otherwise), eliminating the flat per-triangle lookup table and per-frame emitter rebuild.</p>
 */
final class RayTracingLightTree {
    private static final int MATERIAL_STRIDE = 28;
    private static final int MATERIAL_TINT_OFFSET = 0;
    private static final int MATERIAL_NORMAL_OFFSET = 4;
    private static final int MATERIAL_TEXTURE_KIND_OFFSET = 15;
    private static final int HEADER_WORDS = 8;
    private static final int NODE_WORDS = 8;
    private static final int EMITTER_WORDS = 16;
    private static final int SECTION_META_WORDS = 16;
    private static final int LOCAL_HEADER_WORDS = 4;
    private static final int LEAF_FLAG = Integer.MIN_VALUE;
    private static final float MIN_SOFTENING_DISTANCE_SQUARED = 0.25F;
    private static final float REFERENCE_EMITTER_AREA = 0.5F;
    private static final int SECTION_EMITTER_STRIDE = 15;
    private static final int[] LIGHT_MATERIAL_INPUTS = {0, 1, 2, 4, 5, 6, 15, 22};

    private RayTracingLightTree() {
    }

    /** Immutable per-section emitter traits and pre-built local subtree built once per section. */
    static final class SectionEmitters {
        static final SectionEmitters EMPTY = new SectionEmitters(0, new int[0], 0F, 0F, 0F, 0F, 0F, 0F, 0F);

        final int count;
        final int[] localWords;
        final float minX, minY, minZ, maxX, maxY, maxZ, totalPower;

        private SectionEmitters(
            int count,
            int[] localWords,
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ,
            float totalPower
        ) {
            this.count = count;
            this.localWords = localWords;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.totalPower = totalPower;
        }
    }

    static SectionEmitters extractSectionEmitters(float[] vertices, float[] materialData, int[] emissiveTriangles) {
        if (emissiveTriangles.length == 0) return SectionEmitters.EMPTY;
        int maxCount = Math.min(emissiveTriangles.length, 65535);
        int[] localTriangles = new int[maxCount];
        float[] floats = new float[maxCount * SECTION_EMITTER_STRIDE];
        int count = 0;
        for (int triangle : emissiveTriangles) {
            if (count >= maxCount) break;
            int materialOffset = triangle * MATERIAL_STRIDE;
            float emission = materialData[materialOffset + 22];
            if (!(emission > 0.0F) || !Float.isFinite(emission)) continue;
            int vertexOffset = triangle * 9;
            float ax = vertices[vertexOffset], ay = vertices[vertexOffset + 1], az = vertices[vertexOffset + 2];
            float bx = vertices[vertexOffset + 3], by = vertices[vertexOffset + 4], bz = vertices[vertexOffset + 5];
            float cx = vertices[vertexOffset + 6], cy = vertices[vertexOffset + 7], cz = vertices[vertexOffset + 8];
            float e1x = bx - ax, e1y = by - ay, e1z = bz - az;
            float e2x = cx - ax, e2y = cy - ay, e2z = cz - az;
            float nx = e1y * e2z - e1z * e2y;
            float ny = e1z * e2x - e1x * e2z;
            float nz = e1x * e2y - e1y * e2x;
            float twiceArea = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (!(twiceArea > 1.0E-8F) || !Float.isFinite(twiceArea)) continue;
            float area = twiceArea * 0.5F;
            float inverse = 1.0F / twiceArea;
            float emitterEmission = emission * REFERENCE_EMITTER_AREA / area;
            float power = area * (float)Math.PI * emitterEmission * emitterImportance(materialData, materialOffset);
            if (!(power > 0.0F) || !Float.isFinite(power)) continue;
            float emitterNormalX = materialData[materialOffset + MATERIAL_NORMAL_OFFSET];
            float emitterNormalY = materialData[materialOffset + MATERIAL_NORMAL_OFFSET + 1];
            float emitterNormalZ = materialData[materialOffset + MATERIAL_NORMAL_OFFSET + 2];
            float normalLength = (float)Math.sqrt(
                emitterNormalX * emitterNormalX + emitterNormalY * emitterNormalY + emitterNormalZ * emitterNormalZ);
            if (!(normalLength > 1.0E-8F) || !Float.isFinite(normalLength)) {
                emitterNormalX = nx * inverse;
                emitterNormalY = ny * inverse;
                emitterNormalZ = nz * inverse;
            } else {
                float normalInverse = 1.0F / normalLength;
                emitterNormalX *= normalInverse;
                emitterNormalY *= normalInverse;
                emitterNormalZ *= normalInverse;
            }
            int f = count * SECTION_EMITTER_STRIDE;
            localTriangles[count++] = triangle;
            floats[f] = ax; floats[f + 1] = ay; floats[f + 2] = az;
            floats[f + 3] = e1x; floats[f + 4] = e1y; floats[f + 5] = e1z;
            floats[f + 6] = e2x; floats[f + 7] = e2y; floats[f + 8] = e2z;
            floats[f + 9] = emitterNormalX; floats[f + 10] = emitterNormalY; floats[f + 11] = emitterNormalZ;
            floats[f + 12] = area; floats[f + 13] = emitterEmission; floats[f + 14] = power;
        }
        if (count == 0) return SectionEmitters.EMPTY;
        return buildLocalSubtree(count, localTriangles, floats);
    }

    /** Rebuilds one local light subtree by merging child subtrees without unpacking 28-float material arrays. */
    static SectionEmitters mergeSectionEmitters(
        List<SectionEmitters> children,
        float[] dx,
        float[] dy,
        float[] dz,
        int[] triOffsets
    ) {
        int totalCount = 0;
        for (SectionEmitters ce : children) {
            totalCount = Math.min(65535, totalCount + ce.count);
        }
        if (totalCount == 0) return SectionEmitters.EMPTY;
        int[] localTriangles = new int[totalCount];
        float[] floats = new float[totalCount * SECTION_EMITTER_STRIDE];
        int count = 0;
        for (int i = 0; i < children.size() && count < totalCount; i++) {
            SectionEmitters ce = children.get(i);
            if (ce.count == 0) continue;
            int[] w = ce.localWords;
            int localNodeCount = w[0];
            int k = w[1];
            int emittersOff = LOCAL_HEADER_WORDS + localNodeCount * NODE_WORDS + 2 * localNodeCount;
            int sortedTriOff = emittersOff + k * EMITTER_WORDS + k;
            int sortedPackedOff = sortedTriOff + k;
            float ox = dx[i], oy = dy[i], oz = dz[i];
            int triOff = triOffsets[i];
            for (int e = 0; e < k && count < totalCount; e++) {
                int packed = w[sortedPackedOff + e];
                int c = emittersOff + packed * EMITTER_WORDS;
                int f = count * SECTION_EMITTER_STRIDE;
                localTriangles[count++] = w[sortedTriOff + e] + triOff;
                floats[f]     = Float.intBitsToFloat(w[c]) + ox;
                floats[f + 1] = Float.intBitsToFloat(w[c + 1]) + oy;
                floats[f + 2] = Float.intBitsToFloat(w[c + 2]) + oz;
                floats[f + 3] = Float.intBitsToFloat(w[c + 4]);
                floats[f + 4] = Float.intBitsToFloat(w[c + 5]);
                floats[f + 5] = Float.intBitsToFloat(w[c + 6]);
                floats[f + 6] = Float.intBitsToFloat(w[c + 8]);
                floats[f + 7] = Float.intBitsToFloat(w[c + 9]);
                floats[f + 8] = Float.intBitsToFloat(w[c + 10]);
                floats[f + 9] = Float.intBitsToFloat(w[c + 12]);
                floats[f + 10] = Float.intBitsToFloat(w[c + 13]);
                floats[f + 11] = Float.intBitsToFloat(w[c + 14]);
                floats[f + 12] = Float.intBitsToFloat(w[c + 3]);
                floats[f + 13] = Float.intBitsToFloat(w[c + 7]);
                floats[f + 14] = Float.intBitsToFloat(w[c + 11]);
            }
        }
        if (count == 0) return SectionEmitters.EMPTY;
        return buildLocalSubtree(count, localTriangles, floats);
    }

    private static SectionEmitters buildLocalSubtree(int k, int[] localTriangles, float[] floats) {
        float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (int i = 0; i < k; i++) {
            int f = i * SECTION_EMITTER_STRIDE;
            float cx = floats[f] + 0.5F * (floats[f + 3] + floats[f + 6]);
            float cy = floats[f + 1] + 0.5F * (floats[f + 4] + floats[f + 7]);
            float cz = floats[f + 2] + 0.5F * (floats[f + 5] + floats[f + 8]);
            min[0] = Math.min(min[0], cx); max[0] = Math.max(max[0], cx);
            min[1] = Math.min(min[1], cy); max[1] = Math.max(max[1], cy);
            min[2] = Math.min(min[2], cz); max[2] = Math.max(max[2], cz);
        }
        int[] keys = new int[k];
        int[] order = new int[k];
        for (int i = 0; i < k; i++) {
            int f = i * SECTION_EMITTER_STRIDE;
            keys[i] = morton(
                floats[f] + 0.5F * (floats[f + 3] + floats[f + 6]),
                floats[f + 1] + 0.5F * (floats[f + 4] + floats[f + 7]),
                floats[f + 2] + 0.5F * (floats[f + 5] + floats[f + 8]),
                min, max);
            order[i] = i;
        }
        if (k > 1) {
            radixSortByKeys(keys, order, k);
        }

        int localNodeCount = 2 * k - 1;
        int localNodesOff = LOCAL_HEADER_WORDS;
        int localForwardOff = localNodesOff + localNodeCount * NODE_WORDS;
        int localReverseOff = localForwardOff + localNodeCount;
        int localEmittersOff = localReverseOff + localNodeCount;
        int localLeafOff = localEmittersOff + k * EMITTER_WORDS;
        int sortedTriOff = localLeafOff + k;
        int sortedPackedOff = sortedTriOff + k;
        int[] words = new int[sortedPackedOff + k];

        words[0] = localNodeCount;
        words[1] = k;
        words[2] = localForwardOff;
        words[3] = localReverseOff;

        int[] packedBySource = new int[k];
        packLocalLeaves(floats, localTriangles, order, k, 0, 0, words, localEmittersOff, packedBySource);
        reduceHeapRange(words, localNodesOff, localForwardOff, localReverseOff, localEmittersOff, localLeafOff, k, false);

        // localTriangles is extracted in ascending triangle order (emissiveTriangles is ascending).
        for (int i = 0; i < k; i++) {
            words[sortedTriOff + i] = localTriangles[i];
            words[sortedPackedOff + i] = packedBySource[i];
        }
        return new SectionEmitters(
            k,
            words,
            Float.intBitsToFloat(words[localNodesOff]),
            Float.intBitsToFloat(words[localNodesOff + 1]),
            Float.intBitsToFloat(words[localNodesOff + 2]),
            Float.intBitsToFloat(words[localNodesOff + 4]),
            Float.intBitsToFloat(words[localNodesOff + 5]),
            Float.intBitsToFloat(words[localNodesOff + 6]),
            Float.intBitsToFloat(words[localNodesOff + 3])
        );
    }

    private static int packLocalLeaves(
        float[] floats, int[] localTriangles, int[] order, int k,
        int node, int rank, int[] words, int emittersOff, int[] packedBySource
    ) {
        if (node < k - 1) {
            rank = packLocalLeaves(floats, localTriangles, order, k, 2 * node + 1, rank, words, emittersOff, packedBySource);
            return packLocalLeaves(floats, localTriangles, order, k, 2 * node + 2, rank, words, emittersOff, packedBySource);
        }
        int packed = node - (k - 1);
        int src = order[rank];
        packedBySource[src] = packed;
        int f = src * SECTION_EMITTER_STRIDE;
        int c = emittersOff + packed * EMITTER_WORDS;
        words[c] = Float.floatToRawIntBits(floats[f]);
        words[c + 1] = Float.floatToRawIntBits(floats[f + 1]);
        words[c + 2] = Float.floatToRawIntBits(floats[f + 2]);
        words[c + 3] = Float.floatToRawIntBits(floats[f + 12]);
        words[c + 4] = Float.floatToRawIntBits(floats[f + 3]);
        words[c + 5] = Float.floatToRawIntBits(floats[f + 4]);
        words[c + 6] = Float.floatToRawIntBits(floats[f + 5]);
        words[c + 7] = Float.floatToRawIntBits(floats[f + 13]);
        words[c + 8] = Float.floatToRawIntBits(floats[f + 6]);
        words[c + 9] = Float.floatToRawIntBits(floats[f + 7]);
        words[c + 10] = Float.floatToRawIntBits(floats[f + 8]);
        words[c + 11] = Float.floatToRawIntBits(floats[f + 14]);
        words[c + 12] = Float.floatToRawIntBits(floats[f + 9]);
        words[c + 13] = Float.floatToRawIntBits(floats[f + 10]);
        words[c + 14] = Float.floatToRawIntBits(floats[f + 11]);
        words[c + 15] = localTriangles[src];
        return rank + 1;
    }

    /** Reuse an identical emitter hierarchy; non-emissive growth leaves the two-level tree unchanged. */
    static Data buildOrReuse(
        RayTracingScene.SceneGeometry previous,
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections,
        double originX, double originY, double originZ,
        RayTracingMaterialBuffer.Layout materialLayout
    ) {
        boolean gpuRequested = RayTracingClientConfig.SPEC.isLoaded()
            && RayTracingClientConfig.INSTANCE.gpuLightTreeEnabled.get();
        if (previous != null
                && previous.lightTree.gpuBuild() == (gpuRequested && previous.lightTree.words()[1] >= 1024)
                && sameLightInputs(previous, sections, originX, originY, originZ, materialLayout)) {
            return previous.lightTree;
        }
        return build(sections, originX, originY, originZ, materialLayout, gpuRequested);
    }

    static boolean sameLightInputs(
        RayTracingScene.SceneGeometry previous,
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections,
        double originX, double originY, double originZ,
        RayTracingMaterialBuffer.Layout layout
    ) {
        if (Double.doubleToRawLongBits(previous.originX) != Double.doubleToRawLongBits(originX)
                || Double.doubleToRawLongBits(previous.originY) != Double.doubleToRawLongBits(originY)
                || Double.doubleToRawLongBits(previous.originZ) != Double.doubleToRawLongBits(originZ)) {
            return false;
        }
        int oldIndex = 0;
        int emittingCount = 0;
        for (RayTracingScene.SceneGeometry.SectionGeometry next : sections) {
            if (next.emissiveTriangles.length == 0) continue;
            emittingCount++;
            while (oldIndex < previous.sections.size()
                    && previous.sections.get(oldIndex).emissiveTriangles.length == 0) oldIndex++;
            if (oldIndex == previous.sections.size()) return false;
            RayTracingScene.SceneGeometry.SectionGeometry old = previous.sections.get(oldIndex++);
            if (previous.materialLayout.baseTriangle(old) != layout.baseTriangle(next)
                    || old.triangleCount() != next.triangleCount()) return false;
            if (old == next) continue;
            if (old.originX != next.originX || old.originY != next.originY || old.originZ != next.originZ
                    || !Arrays.equals(old.emissiveTriangles, next.emissiveTriangles)) return false;
            if (old.materialData.length == 0 || next.materialData.length == 0) {
                if (!Arrays.equals(old.cachedEmitters.localWords, next.cachedEmitters.localWords)
                        || !Arrays.equals(old.compactMaterialData(), next.compactMaterialData())) {
                    return false;
                }
                continue;
            }
            for (int triangle : next.emissiveTriangles) {
                for (int v = triangle * 9; v < triangle * 9 + 9; v++) {
                    if (Float.floatToRawIntBits(old.vertices[v]) != Float.floatToRawIntBits(next.vertices[v])) return false;
                }
                for (int field : LIGHT_MATERIAL_INPUTS) {
                    int m = triangle * MATERIAL_STRIDE + field;
                    if (Float.floatToRawIntBits(old.materialData[m]) != Float.floatToRawIntBits(next.materialData[m])) return false;
                }
            }
        }
        while (oldIndex < previous.sections.size()
                && previous.sections.get(oldIndex).emissiveTriangles.length == 0) oldIndex++;
        return oldIndex == previous.sections.size() && emittingCount == previous.lightTree.words()[1];
    }

    static Data build(
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections,
        float[] ignoredMaterialData,
        double originX, double originY, double originZ
    ) {
        return build(sections, originX, originY, originZ);
    }

    static Data build(
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections,
        double originX, double originY, double originZ
    ) {
        return build(sections, originX, originY, originZ, RayTracingMaterialBuffer.Layout.compact(sections), false);
    }

    static Data build(
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections,
        double originX, double originY, double originZ,
        RayTracingMaterialBuffer.Layout materialLayout
    ) {
        boolean gpu = RayTracingClientConfig.SPEC.isLoaded() && RayTracingClientConfig.INSTANCE.gpuLightTreeEnabled.get();
        return build(sections, originX, originY, originZ, materialLayout, gpu);
    }

    static Data build(
        List<RayTracingScene.SceneGeometry.SectionGeometry> sections,
        double originX, double originY, double originZ,
        RayTracingMaterialBuffer.Layout materialLayout,
        boolean gpu
    ) {
        int maxSections = sections.size();
        if (maxSections == 0) return Data.empty();
        RayTracingScene.SceneGeometry.SectionGeometry[] emitting = new RayTracingScene.SceneGeometry.SectionGeometry[maxSections];
        float[] sxArr = new float[maxSections];
        float[] syArr = new float[maxSections];
        float[] szArr = new float[maxSections];
        int[] matBaseArr = new int[maxSections];
        int sectionCount = 0;
        int totalEmitters = 0;
        int totalLocalWords = 0;
        for (RayTracingScene.SceneGeometry.SectionGeometry section : sections) {
            SectionEmitters ce = section.cachedEmitters;
            if (ce.count == 0) continue;
            emitting[sectionCount] = section;
            sxArr[sectionCount] = (float)(section.originX - originX);
            syArr[sectionCount] = (float)(section.originY - originY);
            szArr[sectionCount] = (float)(section.originZ - originZ);
            matBaseArr[sectionCount] = materialLayout.baseTriangle(section);
            totalEmitters += ce.count;
            totalLocalWords += ce.localWords.length;
            sectionCount++;
        }
        if (sectionCount == 0) return Data.empty();

        float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (int i = 0; i < sectionCount; i++) {
            SectionEmitters ce = emitting[i].cachedEmitters;
            float cx = sxArr[i] + 0.5F * (ce.minX + ce.maxX);
            float cy = syArr[i] + 0.5F * (ce.minY + ce.maxY);
            float cz = szArr[i] + 0.5F * (ce.minZ + ce.maxZ);
            min[0] = Math.min(min[0], cx); max[0] = Math.max(max[0], cx);
            min[1] = Math.min(min[1], cy); max[1] = Math.max(max[1], cy);
            min[2] = Math.min(min[2], cz); max[2] = Math.max(max[2], cz);
        }
        int[] keys = new int[sectionCount];
        int[] order = new int[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            SectionEmitters ce = emitting[i].cachedEmitters;
            keys[i] = morton(
                sxArr[i] + 0.5F * (ce.minX + ce.maxX),
                syArr[i] + 0.5F * (ce.minY + ce.maxY),
                szArr[i] + 0.5F * (ce.minZ + ce.maxZ),
                min, max);
            order[i] = i;
        }
        if (sectionCount > 1) {
            radixSortByKeys(keys, order, sectionCount);
        }

        int topNodes = 2 * sectionCount - 1;
        int topForwardOff = HEADER_WORDS + topNodes * NODE_WORDS;
        int topReverseOff = topForwardOff + topNodes;
        int sectionMetaOff = topReverseOff + topNodes;
        int sectionLookupOff = sectionMetaOff + sectionCount * SECTION_META_WORDS;
        int topLeafOff = sectionLookupOff + sectionCount * 2;
        int localStart = topLeafOff + sectionCount;
        int[] words = new int[localStart + totalLocalWords];

        words[0] = topNodes;
        words[1] = sectionCount;
        words[2] = topForwardOff;
        words[3] = topReverseOff;
        words[4] = sectionMetaOff;
        words[5] = sectionLookupOff;
        words[6] = totalEmitters;
        words[7] = topLeafOff;

        int[] packedSectionBySource = new int[sectionCount];
        int[] cumulativeRef = {0};
        int[] localCursorRef = {localStart};
        packTopSections(
            emitting, sxArr, syArr, szArr, matBaseArr, order, sectionCount,
            0, 0, words, sectionMetaOff, packedSectionBySource, cumulativeRef, localCursorRef
        );

        // Sort sectionLookup pairs [materialBase, packedSectionIdx] by materialBase for binary search in CLOSEST_HIT.
        long[] lookupPairs = new long[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            int packed = packedSectionBySource[i];
            lookupPairs[i] = ((long)matBaseArr[i] << 32) | (packed & 0xffffffffL);
        }
        Arrays.sort(lookupPairs);
        for (int i = 0; i < sectionCount; i++) {
            words[sectionLookupOff + i * 2] = (int)(lookupPairs[i] >>> 32);
            words[sectionLookupOff + i * 2 + 1] = (int)lookupPairs[i];
        }

        boolean gpuBuild = gpu && sectionCount >= 1024;
        if (!gpuBuild) {
            reduceHeapRange(words, HEADER_WORDS, topForwardOff, topReverseOff, sectionMetaOff, topLeafOff, sectionCount, true);
        }
        return new Data(words, totalEmitters, gpuBuild);
    }

    private static int packTopSections(
        RayTracingScene.SceneGeometry.SectionGeometry[] emitting,
        float[] sxArr, float[] syArr, float[] szArr, int[] matBaseArr,
        int[] order, int sectionCount, int node, int rank,
        int[] words, int sectionMetaOff, int[] packedBySource,
        int[] cumulativeRef, int[] localCursorRef
    ) {
        if (node < sectionCount - 1) {
            rank = packTopSections(emitting, sxArr, syArr, szArr, matBaseArr, order, sectionCount,
                2 * node + 1, rank, words, sectionMetaOff, packedBySource, cumulativeRef, localCursorRef);
            return packTopSections(emitting, sxArr, syArr, szArr, matBaseArr, order, sectionCount,
                2 * node + 2, rank, words, sectionMetaOff, packedBySource, cumulativeRef, localCursorRef);
        }
        int packed = node - (sectionCount - 1);
        int src = order[rank];
        packedBySource[src] = packed;
        RayTracingScene.SceneGeometry.SectionGeometry section = emitting[src];
        SectionEmitters ce = section.cachedEmitters;
        float sx = sxArr[src], sy = syArr[src], sz = szArr[src];
        int localBase = localCursorRef[0];
        System.arraycopy(ce.localWords, 0, words, localBase, ce.localWords.length);
        localCursorRef[0] = localBase + ce.localWords.length;

        int sm = sectionMetaOff + packed * SECTION_META_WORDS;
        words[sm] = Float.floatToRawIntBits(sx + ce.minX);
        words[sm + 1] = Float.floatToRawIntBits(sy + ce.minY);
        words[sm + 2] = Float.floatToRawIntBits(sz + ce.minZ);
        words[sm + 3] = Float.floatToRawIntBits(ce.totalPower);
        words[sm + 4] = Float.floatToRawIntBits(sx + ce.maxX);
        words[sm + 5] = Float.floatToRawIntBits(sy + ce.maxY);
        words[sm + 6] = Float.floatToRawIntBits(sz + ce.maxZ);
        words[sm + 7] = localBase;
        words[sm + 8] = Float.floatToRawIntBits(sx);
        words[sm + 9] = Float.floatToRawIntBits(sy);
        words[sm + 10] = Float.floatToRawIntBits(sz);
        words[sm + 11] = ce.count;
        words[sm + 12] = matBaseArr[src];
        words[sm + 13] = section.triangleCount();
        words[sm + 14] = cumulativeRef[0];
        words[sm + 15] = 0;
        cumulativeRef[0] += ce.count;
        return rank + 1;
    }

    private static void reduceHeapRange(
        int[] words, int nodesOff, int forwardOff, int reverseOff,
        int leafDataOff, int leafNodesOff, int n, boolean topLevel
    ) {
        int nodeCount = 2 * n - 1;
        for (int node = nodeCount - 1; node >= 0; node--) {
            int b = nodesOff + node * NODE_WORDS;
            if (node >= n - 1) {
                int packed = node - n + 1;
                int e = leafDataOff + packed * EMITTER_WORDS;
                if (topLevel) {
                    words[b] = words[e];
                    words[b + 1] = words[e + 1];
                    words[b + 2] = words[e + 2];
                    words[b + 3] = words[e + 3];
                    words[b + 4] = words[e + 4];
                    words[b + 5] = words[e + 5];
                    words[b + 6] = words[e + 6];
                } else {
                    for (int a = 0; a < 3; a++) {
                        float p = Float.intBitsToFloat(words[e + a]);
                        float q = p + Float.intBitsToFloat(words[e + 4 + a]);
                        float r = p + Float.intBitsToFloat(words[e + 8 + a]);
                        words[b + a] = Float.floatToRawIntBits(Math.min(p, Math.min(q, r)));
                        words[b + 4 + a] = Float.floatToRawIntBits(Math.max(p, Math.max(q, r)));
                    }
                    words[b + 3] = words[e + 11];
                }
                words[forwardOff + node] = packed | LEAF_FLAG;
                words[leafNodesOff + packed] = node;
            } else {
                int left = 2 * node + 1, right = left + 1;
                int l = nodesOff + left * NODE_WORDS, r = nodesOff + right * NODE_WORDS;
                for (int a = 0; a < 3; a++) {
                    words[b + a] = Float.floatToRawIntBits(
                        Math.min(Float.intBitsToFloat(words[l + a]), Float.intBitsToFloat(words[r + a])));
                    words[b + 4 + a] = Float.floatToRawIntBits(
                        Math.max(Float.intBitsToFloat(words[l + 4 + a]), Float.intBitsToFloat(words[r + 4 + a])));
                }
                words[b + 3] = Float.floatToRawIntBits(
                    Float.intBitsToFloat(words[l + 3]) + Float.intBitsToFloat(words[r + 3]));
                words[forwardOff + node] = left;
            }
            words[b + 7] = Float.floatToRawIntBits(MIN_SOFTENING_DISTANCE_SQUARED);
            words[reverseOff + node] = node == 0 ? -1 : (node - 1) / 2;
        }
    }

    private static void radixSortByKeys(int[] keys, int[] order, int n) {
        int[] scratch = new int[n];
        int[] from = order, to = scratch;
        int[] counts = new int[256];
        for (int shift = 0; shift < 32; shift += 8) {
            Arrays.fill(counts, 0);
            for (int i = 0; i < n; i++) counts[(keys[from[i]] >>> shift) & 255]++;
            int cursor = 0;
            for (int bucket = 0; bucket < 256; bucket++) {
                int count = counts[bucket]; counts[bucket] = cursor; cursor += count;
            }
            for (int i = 0; i < n; i++) to[counts[(keys[from[i]] >>> shift) & 255]++] = from[i];
            int[] swap = from; from = to; to = swap;
        }
    }

    private static int morton(float x, float y, float z, float[] min, float[] max) {
        return spread(quantize(x, min[0], max[0]))
            | (spread(quantize(y, min[1], max[1])) << 1)
            | (spread(quantize(z, min[2], max[2])) << 2);
    }

    private static int quantize(float v, float min, float max) {
        return max > min ? Math.max(0, Math.min(1023, (int)((v - min) / (max - min) * 1023))) : 0;
    }

    private static int spread(int v) {
        v = (v | v << 16) & 0x030000FF; v = (v | v << 8) & 0x0300F00F;
        v = (v | v << 4) & 0x030C30C3; v = (v | v << 2) & 0x09249249; return v;
    }

    /** Stable IEEE-float order, identical to comparingDouble(float), including -0 and NaN. */
    private static int floatSortKey(float value) {
        int bits = Float.floatToIntBits(value);
        return bits < 0 ? ~bits : bits ^ Integer.MIN_VALUE;
    }

    private static float emitterImportance(float[] materialData, int materialOffset) {
        float red = finiteNonNegative(materialData[materialOffset + MATERIAL_TINT_OFFSET]);
        float green = finiteNonNegative(materialData[materialOffset + MATERIAL_TINT_OFFSET + 1]);
        float blue = finiteNonNegative(materialData[materialOffset + MATERIAL_TINT_OFFSET + 2]);
        if (materialData[materialOffset + MATERIAL_TEXTURE_KIND_OFFSET] > 0.5F) {
            red = decodeSrgb(red);
            green = decodeSrgb(green);
            blue = decodeSrgb(blue);
            float workingRed = 0.6274039F * red + 0.3292830F * green + 0.0433131F * blue;
            float workingGreen = 0.0690973F * red + 0.9195404F * green + 0.0113623F * blue;
            float workingBlue = 0.0163914F * red + 0.0880133F * green + 0.8955953F * blue;
            red = workingRed;
            green = workingGreen;
            blue = workingBlue;
        }
        return Math.max(Math.max(red, Math.max(green, blue)), 1.0E-5F);
    }

    private static float finiteNonNegative(float value) {
        return Float.isFinite(value) ? Math.max(value, 0.0F) : 0.0F;
    }

    private static float decodeSrgb(float encoded) {
        encoded = Math.min(encoded, 1.0F);
        return encoded <= 0.04045F
            ? encoded / 12.92F
            : (float)Math.pow((encoded + 0.055F) / 1.055F, 2.4F);
    }

    static final class Data {
        private final int[] words;
        private final int emitterCount;
        private final boolean gpuBuild;

        private Data(int[] words, int emitterCount, boolean gpuBuild) {
            this.words = words;
            this.emitterCount = emitterCount;
            this.gpuBuild = gpuBuild;
        }

        static Data empty() {
            int[] words = new int[HEADER_WORDS];
            words[5] = HEADER_WORDS;
            words[7] = HEADER_WORDS;
            return new Data(words, 0, false);
        }

        Data withMaterialMapLength(int length) {
            if (length < 0) throw new IllegalArgumentException("negative material map length");
            return this;
        }

        int[] words() { return this.words; }
        int emitterCount() { return this.emitterCount; }
        boolean gpuBuild() { return this.gpuBuild; }

        /** Same top-level heap reduction as compute, used after GPU build failure and in tests. */
        int[] completeOnCpu() {
            if (!gpuBuild) return words;
            int[] result = words.clone();
            reduceHeapRange(result, HEADER_WORDS, result[2], result[3], result[4], result[7], result[1], true);
            return result;
        }
    }
}
