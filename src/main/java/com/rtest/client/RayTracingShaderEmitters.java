package com.rtest.client;

/** Emitter sampling, visibility and surface/volume lighting source. */
final class RayTracingShaderEmitters {
    private RayTracingShaderEmitters() {
    }

    static final String GLSL = String.join("", """
            const uint LIGHT_HEADER_WORDS = 8u;
            const uint LIGHT_NODE_WORDS = 8u;
            const uint LIGHT_EMITTER_WORDS = 16u;
            const uint LIGHT_LEAF_FLAG = 0x80000000u;
            const uint LIGHT_NO_EMITTER = 0xffffffffu;
            const float LIGHT_MIN_SOFTENING_SQ = 0.25;
            const float LIGHT_PI = 3.14159265359;
            struct AreaLightSample {
                vec3 position;
                vec3 direction;
                float distance;
                float pdf;
                // Actual tree-selection probability at the point that generated this sample.
                float selectionPdf;
                uint emitterIndex;
                vec2 barycentric;
            };
            vec4 lightUnpackCone(uint packed) {
                uint qt = (packed >> 24u) & 0xffu;
                if (qt >= 255u) return vec4(0.0, 1.0, 0.0, LIGHT_PI);
                float thetaO = float(qt) * (LIGHT_PI / 255.0);
                float qx = float(packed & 0xfffu);
                float qy = float((packed >> 12u) & 0xfffu);
                vec2 p = vec2((qx / 4095.0) * 2.0 - 1.0, (qy / 4095.0) * 2.0 - 1.0);
                float pz = 1.0 - abs(p.x) - abs(p.y);
                if (pz < 0.0) {
                    p = vec2(
                        (1.0 - abs(p.y)) * (p.x >= 0.0 ? 1.0 : -1.0),
                        (1.0 - abs(p.x)) * (p.y >= 0.0 ? 1.0 : -1.0));
                }
                vec3 v = vec3(p, pz);
                float len = length(v);
                return len > 1.0e-8 ? vec4(v / len, thetaO) : vec4(0.0, 1.0, 0.0, LIGHT_PI);
            }
            float lightAabbDistanceSquared(vec3 minimum, vec3 maximum, vec3 point) {
                vec3 closest = clamp(point, minimum, maximum);
                vec3 delta = point - closest;
                return dot(delta, delta) + LIGHT_MIN_SOFTENING_SQ;
            }
            float lightAabbReceiverWeight(vec3 minimum, vec3 maximum, vec3 point, vec3 receiverNormal) {
                vec3 support = mix(minimum, maximum, greaterThan(receiverNormal, vec3(0.0)));
                vec3 toSupport = support - point;
                float signedHeight = dot(toSupport, receiverNormal);
                if (signedHeight <= 0.0) {
                    return 0.02;
                }
                vec3 best = clamp(point + receiverNormal * signedHeight, minimum, maximum);
                vec3 toBest = best - point;
                float bestDist = length(toBest);
                float supportDist = length(toSupport);
                float bestCos = bestDist > 1.0e-6 ? dot(toBest, receiverNormal) / bestDist : 1.0;
                float supportCos = supportDist > 1.0e-6 ? signedHeight / supportDist : 1.0;
                float maxCos = max(bestCos, supportCos);
                return mix(0.15, 1.0, clamp(maxCos, 0.0, 1.0));
            }
            float lightConeEmitterWeight(vec3 minimum, vec3 maximum, uint packedCone, vec3 point) {
                uint qt = (packedCone >> 24u) & 0xffu;
                if (qt >= 255u) return 1.0;
                vec3 center = 0.5 * (minimum + maximum);
                vec3 halfExtent = 0.5 * (maximum - minimum);
                vec3 toPoint = point - center;
                float dist = length(toPoint);
                float radius = length(halfExtent);
                if (dist <= radius || !(dist > 1.0e-6)) return 1.0;
                vec4 cone = lightUnpackCone(packedCone);
                vec3 dirToPoint = toPoint / dist;
                float cosTheta = clamp(dot(cone.xyz, dirToPoint), -1.0, 1.0);
                float sinThetaU = clamp(radius / dist, 0.0, 1.0);
                float cosThetaU = sqrt(max(1.0 - sinThetaU * sinThetaU, 0.0));
                if (cosTheta >= cosThetaU) return 1.0;
                float sinTheta = sqrt(max(1.0 - cosTheta * cosTheta, 0.0));
                float cosA = cosTheta * cosThetaU + sinTheta * sinThetaU;
                float sinA = max(sinTheta * cosThetaU - cosTheta * sinThetaU, 0.0);
                float cosO = cos(cone.w);
                if (cosA >= cosO) return 1.0;
                float sinO = sin(cone.w);
                float cosPrime = cosA * cosO + sinA * sinO;
                if (cosPrime <= 0.0) return 0.15;
                return mix(0.15, 1.0, cosPrime);
            }
            float lightNodeFloatOffset(uint nodesBase, uint node, uint word) {
                uint base = nodesBase + node * LIGHT_NODE_WORDS + word;
                return uintBitsToFloat(lightData.values[base]);
            }
            float lightNodeDistanceSquaredOffset(uint nodesBase, uint node, vec3 point) {
                vec3 minimum = vec3(
                    lightNodeFloatOffset(nodesBase, node, 0u),
                    lightNodeFloatOffset(nodesBase, node, 1u),
                    lightNodeFloatOffset(nodesBase, node, 2u));
                vec3 maximum = vec3(
                    lightNodeFloatOffset(nodesBase, node, 4u),
                    lightNodeFloatOffset(nodesBase, node, 5u),
                    lightNodeFloatOffset(nodesBase, node, 6u));
                return lightAabbDistanceSquared(minimum, maximum, point);
            }
            float lightNodeEmitterConeWeightOffset(uint nodesBase, uint node, vec3 point) {
                vec3 minimum = vec3(
                    lightNodeFloatOffset(nodesBase, node, 0u),
                    lightNodeFloatOffset(nodesBase, node, 1u),
                    lightNodeFloatOffset(nodesBase, node, 2u));
                vec3 maximum = vec3(
                    lightNodeFloatOffset(nodesBase, node, 4u),
                    lightNodeFloatOffset(nodesBase, node, 5u),
                    lightNodeFloatOffset(nodesBase, node, 6u));
                uint packedCone = lightData.values[nodesBase + node * LIGHT_NODE_WORDS + 7u];
                return lightConeEmitterWeight(minimum, maximum, packedCone, point);
            }
            float lightBranchProbabilityOffset(uint nodesBase, uint left, uint right, vec3 point) {
                float leftCone = lightNodeEmitterConeWeightOffset(nodesBase, left, point);
                float rightCone = lightNodeEmitterConeWeightOffset(nodesBase, right, point);
                float leftScore = max(lightNodeFloatOffset(nodesBase, left, 3u), 0.0)
                    * leftCone * lightNodeDistanceSquaredOffset(nodesBase, right, point);
                float rightScore = max(lightNodeFloatOffset(nodesBase, right, 3u), 0.0)
                    * rightCone * lightNodeDistanceSquaredOffset(nodesBase, left, point);
                float sum = leftScore + rightScore;
                // Both children retain support; use this exact left probability in both directions.
                return sum > 0.0 ? clamp(leftScore / sum, 0.000001, 0.999999) : -1.0;
            }
            float lightNodeOrientationWeightOffset(uint nodesBase, uint node, vec3 point, vec3 receiverNormal) {
                vec3 minimum = vec3(
                    lightNodeFloatOffset(nodesBase, node, 0u),
                    lightNodeFloatOffset(nodesBase, node, 1u),
                    lightNodeFloatOffset(nodesBase, node, 2u));
                vec3 maximum = vec3(
                    lightNodeFloatOffset(nodesBase, node, 4u),
                    lightNodeFloatOffset(nodesBase, node, 5u),
                    lightNodeFloatOffset(nodesBase, node, 6u));
                return lightAabbReceiverWeight(minimum, maximum, point, receiverNormal);
            }
            float lightBranchProbabilityOriented(uint nodesBase, uint left, uint right,
                    vec3 point, vec3 receiverNormal) {
                float leftOrient = lightNodeOrientationWeightOffset(nodesBase, left, point, receiverNormal)
                    * lightNodeEmitterConeWeightOffset(nodesBase, left, point);
                float rightOrient = lightNodeOrientationWeightOffset(nodesBase, right, point, receiverNormal)
                    * lightNodeEmitterConeWeightOffset(nodesBase, right, point);
                float leftScore = max(lightNodeFloatOffset(nodesBase, left, 3u), 0.0)
                    * leftOrient * lightNodeDistanceSquaredOffset(nodesBase, right, point);
                float rightScore = max(lightNodeFloatOffset(nodesBase, right, 3u), 0.0)
                    * rightOrient * lightNodeDistanceSquaredOffset(nodesBase, left, point);
                float sum = leftScore + rightScore;
                // Both children retain support; use this exact left probability in both directions.
                return sum > 0.0 ? clamp(leftScore / sum, 0.000001, 0.999999) : -1.0;
            }
            uint emitterPbrReadPixel(uint offset, uint width, uint height, float u, float v) {
                if (offset == 0xffffffffu || width == 0u || height == 0u) return 0u;
                float sampleU = clamp(u, 0.0, 0.99999994);
                float sampleV = clamp(v, 0.0, 0.99999994);
                if (height > width && width > 0u) {
                    uint frameHeight = width;
                    uint frameCount = max(height / frameHeight, 1u);
                    uint frame = (floatBitsToUint(camera.random.w) / 2u) % frameCount;
                    sampleV = (float(frame) + sampleV) * float(frameHeight) / float(height);
                }
                uint x = min(uint(sampleU * float(width)), width - 1u);
                uint y = min(uint(sampleV * float(height)), height - 1u);
                return pbrData.values[offset + y * width + x];
            }
            float evaluateEmitterEmission(float fallbackEmission, uint mapIndex, vec2 atlasUv) {
                uint packedMode = uint(max(camera.pbrSettings.x, 0.0) + 0.5);
                uint features = packedMode >> 8u;
                if ((features & 8u) == 0u) return fallbackEmission;
                if (mapIndex == 0u || mapIndex > pbrData.values[0]) return fallbackEmission;
                uint info = 1u + (mapIndex - 1u) * 10u;
                uint specularOffset = pbrData.values[info + 1u];
                uint specularWidth = pbrData.values[info + 4u];
                uint specularHeight = pbrData.values[info + 5u];
                if (specularOffset == 0xffffffffu || specularWidth == 0u || specularHeight == 0u) {
                    return fallbackEmission;
                }
                float u0 = uintBitsToFloat(pbrData.values[info + 6u]);
                float u1 = uintBitsToFloat(pbrData.values[info + 7u]);
                float v0 = uintBitsToFloat(pbrData.values[info + 8u]);
                float v1 = uintBitsToFloat(pbrData.values[info + 9u]);
                vec2 span = vec2(max(u1 - u0, 0.000001), max(v1 - v0, 0.000001));
                vec2 localUv = clamp((atlasUv - vec2(u0, v0)) / span, 0.0, 0.99999994);
                uint pixel = emitterPbrReadPixel(
                    specularOffset, specularWidth, specularHeight, localUv.x, localUv.y);
                uint format = packedMode & 0xffu;
                uint redByte = (pixel >> 16u) & 0xffu;
                uint greenByte = (pixel >> 8u) & 0xffu;
                uint blueByte = pixel & 0xffu;
                uint alphaByte = (pixel >> 24u) & 0xffu;
                float authoredEmission;
                if (format == 2u) {
                    authoredEmission = float(greenByte) / 255.0;
                } else if (format == 0u) {
                    authoredEmission = alphaByte < 255u ? float(alphaByte) / 254.0 : 0.0;
                } else {
                    authoredEmission = float(blueByte) / 255.0;
                }
                // Reaching this point means an emission-capable PBR map is bound. Its channel is a
                // full mask, so a zero texel must suppress the material fallback rather than making
                // the entire textured quad an emitter.
                // The visible surface multiplier is deliberately independent from the light-tree
                // radiance scale. Otherwise a correctly masked PBR lamp looks right but contributes
                // only the small display-glow value to direct lighting.
                // surface.z carries the calibrated block-light radiance for terrain emitters. The
                // authored channel only masks the emitting pixels; replacing that radiance with the
                // user-facing PBR glow strength made torch and lantern irradiance far too weak and
                // also made the CPU light-tree PDF disagree with this GPU evaluation. Materials that
                // have no Minecraft block-light level retain the authored-emission calibration.
                float emitterStrength = fallbackEmission > 0.0
                    ? fallbackEmission
                    : max(camera.pbrSettings.z, camera.pbrParallaxSettings.y);
                return authoredEmission * max(emitterStrength, 0.0);
            }
            uint walkLightSubtree(uint nodesBase, uint forwardBase, vec3 point, inout float value, inout float pdf) {
                uint node = 0u;
                for (uint depth = 0u; depth < 64u; depth++) {
                    uint childOrLeaf = lightData.values[forwardBase + node];
                    if ((childOrLeaf & LIGHT_LEAF_FLAG) != 0u) return childOrLeaf & 0x7fffffffu;
                    uint left = childOrLeaf;
                    uint right = left + 1u;
                    float leftProbability = lightBranchProbabilityOffset(nodesBase, left, right, point);
                    if (!(leftProbability >= 0.0)) return LIGHT_NO_EMITTER;
                    float rightProbability = 1.0 - leftProbability;
                    if (value < leftProbability) {
                        if (!(leftProbability > 0.0)) return LIGHT_NO_EMITTER;
                        pdf *= leftProbability;
                        value /= leftProbability;
                        node = left;
                    } else {
                        if (!(rightProbability > 0.0)) return LIGHT_NO_EMITTER;
                        pdf *= rightProbability;
                        value = (value - leftProbability) / rightProbability;
                        node = right;
                    }
                }
                return LIGHT_NO_EMITTER;
            }
            uint pickLightLeaf(vec3 point, float seed, out float pdf) {
                pdf = 1.0;
                if (lightData.values[0] == 0u || lightData.values[1] == 0u) return LIGHT_NO_EMITTER;
                float value = seed;
                uint sectionIdx = walkLightSubtree(LIGHT_HEADER_WORDS, lightData.values[2], point, value, pdf);
                if (sectionIdx == LIGHT_NO_EMITTER || sectionIdx >= lightData.values[1]) return LIGHT_NO_EMITTER;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                vec3 sOffset = vec3(
                    uintBitsToFloat(lightData.values[sm + 8u]),
                    uintBitsToFloat(lightData.values[sm + 9u]),
                    uintBitsToFloat(lightData.values[sm + 10u]));
                uint localBase = lightData.values[sm + 7u];
                uint localNodeCount = lightData.values[localBase];
                uint localEmitter = walkLightSubtree(
                    localBase + 4u, localBase + 4u + localNodeCount * 8u, point - sOffset, value, pdf);
                if (localEmitter == LIGHT_NO_EMITTER) return LIGHT_NO_EMITTER;
                return (sectionIdx << 16u) | localEmitter;
            }
            uint walkLightSubtreeOriented(uint nodesBase, uint forwardBase, vec3 point,
                    vec3 receiverNormal, inout float value, inout float pdf) {
                uint node = 0u;
                for (uint depth = 0u; depth < 64u; depth++) {
                    uint childOrLeaf = lightData.values[forwardBase + node];
                    if ((childOrLeaf & LIGHT_LEAF_FLAG) != 0u) return childOrLeaf & 0x7fffffffu;
                    uint left = childOrLeaf;
                    uint right = left + 1u;
                    float leftProbability = lightBranchProbabilityOriented(
                        nodesBase, left, right, point, receiverNormal);
                    if (!(leftProbability >= 0.0)) return LIGHT_NO_EMITTER;
                    float rightProbability = 1.0 - leftProbability;
                    if (value < leftProbability) {
                        if (!(leftProbability > 0.0)) return LIGHT_NO_EMITTER;
                        pdf *= leftProbability;
                        value /= leftProbability;
                        node = left;
                    } else {
                        if (!(rightProbability > 0.0)) return LIGHT_NO_EMITTER;
                        pdf *= rightProbability;
                        value = (value - leftProbability) / rightProbability;
                        node = right;
                    }
                }
                return LIGHT_NO_EMITTER;
            }
            uint pickLightLeafOriented(vec3 point, vec3 receiverNormal, float seed, out float pdf) {
                pdf = 1.0;
                if (lightData.values[0] == 0u || lightData.values[1] == 0u) return LIGHT_NO_EMITTER;
                float value = seed;
                uint sectionIdx = walkLightSubtreeOriented(
                    LIGHT_HEADER_WORDS, lightData.values[2], point, receiverNormal, value, pdf);
                if (sectionIdx == LIGHT_NO_EMITTER || sectionIdx >= lightData.values[1]) return LIGHT_NO_EMITTER;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                vec3 sOffset = vec3(
                    uintBitsToFloat(lightData.values[sm + 8u]),
                    uintBitsToFloat(lightData.values[sm + 9u]),
                    uintBitsToFloat(lightData.values[sm + 10u]));
                uint localBase = lightData.values[sm + 7u];
                uint localNodeCount = lightData.values[localBase];
                uint localEmitter = walkLightSubtreeOriented(
                    localBase + 4u, localBase + 4u + localNodeCount * 8u,
                    point - sOffset, receiverNormal, value, pdf);
                if (localEmitter == LIGHT_NO_EMITTER) return LIGHT_NO_EMITTER;
                return (sectionIdx << 16u) | localEmitter;
            }
            bool isValidEmitterIndex(uint emitterIndex) {
                if (emitterIndex == LIGHT_NO_EMITTER || lightData.values[1] == 0u) return false;
                uint sectionIdx = emitterIndex >> 16u;
                uint localEmitter = emitterIndex & 0xffffu;
                if (sectionIdx >= lightData.values[1]) return false;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                return localEmitter < lightData.values[sm + 11u];
            }
            uint emitterWordBase(uint emitterIndex) {
                uint sectionIdx = emitterIndex >> 16u;
                uint localEmitter = emitterIndex & 0xffffu;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                uint localBase = lightData.values[sm + 7u];
                uint localNodeCount = lightData.values[localBase];
                return localBase + 4u + localNodeCount * 10u + localEmitter * LIGHT_EMITTER_WORDS;
            }
            vec3 evaluateEmitter(uint emitterIndex, vec2 barycentric) {
                if (!isValidEmitterIndex(emitterIndex)) return vec3(0.0);
                uint sectionIdx = emitterIndex >> 16u;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                uint base = emitterWordBase(emitterIndex);
                uint localTri = lightData.values[base + 15u];
                uint materialSectionIdx = lightData.values[sm + 15u];
                uint64_t emRawAddr = sectionMaterialAddresses.addrs[materialSectionIdx];
                MaterialRef matRef = MaterialRef(emRawAddr & ~1ul);
                uvec4 mat0;
                uvec4 mat1;
                if ((emRawAddr & 1ul) != 0ul) {
                    uvec4 cmat = matRef.entries[localTri];
                    vec2 c0 = unpackUnorm2x16(cmat.x);
                    vec2 c1 = unpackUnorm2x16(cmat.y);
                    vec2 c2 = unpackUnorm2x16(cmat.z);
                    mat0 = uvec4(floatBitsToUint(c0.x), floatBitsToUint(c0.y),
                                 floatBitsToUint(c1.x), floatBitsToUint(c1.y));
                    mat1 = uvec4(floatBitsToUint(c2.x), floatBitsToUint(c2.y),
                                 materialPalette.entries[cmat.w * 5u + 4u].z, cmat.w);
                } else {
                    uint materialBase = localTri * 2u;
                    mat0 = matRef.entries[materialBase];
                    mat1 = matRef.entries[materialBase + 1u];
                }
                uint palBase = mat1.w * 5u;
                vec4 pal1 = uintBitsToFloat(materialPalette.entries[palBase + 1u]);
                vec4 pal2 = uintBitsToFloat(materialPalette.entries[palBase + 2u]);
                vec4 pal3 = uintBitsToFloat(materialPalette.entries[palBase + 3u]);
                vec4 tint = unpackUnorm4x8(mat1.z);
                vec4 uv01 = uintBitsToFloat(mat0);
                vec4 uv2 = vec4(uintBitsToFloat(mat1.xy), pal1.xy);
                vec4 lighting = vec4(pal1.zw, pal2.xy);
                vec4 surface = vec4(pal2.zw, pal3.xy);
                float emitterFallbackEmission =
                    max(uintBitsToFloat(lightData.values[base + 7u]), 0.0);
                vec2 uv = uv01.xy * (1.0 - barycentric.x - barycentric.y)
                    + uv01.zw * barycentric.x + uv2.xy * barycentric.y;
                vec4 texel = uv2.z > 0.5
                    ? texelFetch(blockAtlas, materialCutoutTexel(uv, textureSize(blockAtlas, 0)), 0)
                    : textureLod(blockAtlas, uv, 0.0);
                vec3 color = uv2.w > 0.5
                    ? materialLinearSrgbToWorking(materialDecodeSrgb(texel.rgb) * materialDecodeSrgb(tint.rgb))
                    : tint.rgb;
                if (uv2.z > 0.5 && texel.a < 0.5) return vec3(0.0);
                float emitterEmission = evaluateEmitterEmission(
                    emitterFallbackEmission, uint(max(lighting.w, 0.0) + 0.5), uv);
                return max(color, vec3(0.0)) * emitterEmission;
            }
            float walkLightReverse(uint nodesBase, uint reverseBase, uint node, vec3 point) {
                float pdf = 1.0;
                for (uint depth = 0u; depth < 64u; depth++) {
                    if (node == 0u) return pdf;
                    uint parent = lightData.values[reverseBase + node];
                    if (parent == 0xffffffffu) return 0.0;
                    uint sibling = (node & 1u) != 0u ? node + 1u : node - 1u;
                    uint left = min(node, sibling);
                    uint right = max(node, sibling);
                    float leftProbability = lightBranchProbabilityOffset(nodesBase, left, right, point);
                    if (!(leftProbability >= 0.0)) return 0.0;
                    float branch = node == left ? leftProbability : 1.0 - leftProbability;
                    pdf *= branch;
                    node = parent;
                }
                return 0.0;
            }
            float emitterSelectionPdf(vec3 point, uint emitterIndex) {
                if (emitterIndex == LIGHT_NO_EMITTER || lightData.values[1] == 0u) return 0.0;
                uint sectionIdx = emitterIndex >> 16u;
                uint localEmitter = emitterIndex & 0xffffu;
                if (sectionIdx >= lightData.values[1]) return 0.0;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                uint localEmitterCount = lightData.values[sm + 11u];
                if (localEmitter >= localEmitterCount) return 0.0;
                vec3 sOffset = vec3(
                    uintBitsToFloat(lightData.values[sm + 8u]),
                    uintBitsToFloat(lightData.values[sm + 9u]),
                    uintBitsToFloat(lightData.values[sm + 10u]));
                uint localBase = lightData.values[sm + 7u];
                uint localNodeCount = lightData.values[localBase];
                uint localLeafNode = lightData.values[
                    localBase + 4u + localNodeCount * 10u + localEmitterCount * LIGHT_EMITTER_WORDS + localEmitter];
                float localPdf = walkLightReverse(
                    localBase + 4u, localBase + 4u + localNodeCount * 9u, localLeafNode, point - sOffset);
                if (!(localPdf > 0.0)) return 0.0;
                uint topLeafNode = lightData.values[lightData.values[7] + sectionIdx];
                float topPdf = walkLightReverse(LIGHT_HEADER_WORDS, lightData.values[3], topLeafNode, point);
                return localPdf * topPdf;
            }
            float walkLightReverseOriented(uint nodesBase, uint reverseBase, uint node,
                    vec3 point, vec3 receiverNormal) {
                float pdf = 1.0;
                for (uint depth = 0u; depth < 64u; depth++) {
                    if (node == 0u) return pdf;
                    uint parent = lightData.values[reverseBase + node];
                    if (parent == 0xffffffffu) return 0.0;
                    uint sibling = (node & 1u) != 0u ? node + 1u : node - 1u;
                    uint left = min(node, sibling);
                    uint right = max(node, sibling);
                    float leftProbability = lightBranchProbabilityOriented(
                        nodesBase, left, right, point, receiverNormal);
                    if (!(leftProbability >= 0.0)) return 0.0;
                    float branch = node == left ? leftProbability : 1.0 - leftProbability;
                    pdf *= branch;
                    node = parent;
                }
                return 0.0;
            }
            float emitterSelectionPdfOriented(vec3 point, vec3 receiverNormal, uint emitterIndex) {
                if (emitterIndex == LIGHT_NO_EMITTER || lightData.values[1] == 0u) return 0.0;
                uint sectionIdx = emitterIndex >> 16u;
                uint localEmitter = emitterIndex & 0xffffu;
                if (sectionIdx >= lightData.values[1]) return 0.0;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                uint localEmitterCount = lightData.values[sm + 11u];
                if (localEmitter >= localEmitterCount) return 0.0;
                vec3 sOffset = vec3(
                    uintBitsToFloat(lightData.values[sm + 8u]),
                    uintBitsToFloat(lightData.values[sm + 9u]),
                    uintBitsToFloat(lightData.values[sm + 10u]));
                uint localBase = lightData.values[sm + 7u];
                uint localNodeCount = lightData.values[localBase];
                uint localLeafNode = lightData.values[
                    localBase + 4u + localNodeCount * 10u + localEmitterCount * LIGHT_EMITTER_WORDS + localEmitter];
                float localPdf = walkLightReverseOriented(
                    localBase + 4u, localBase + 4u + localNodeCount * 9u,
                    localLeafNode, point - sOffset, receiverNormal);
                if (!(localPdf > 0.0)) return 0.0;
                uint topLeafNode = lightData.values[lightData.values[7] + sectionIdx];
                float topPdf = walkLightReverseOriented(
                    LIGHT_HEADER_WORDS, lightData.values[3], topLeafNode, point, receiverNormal);
                return localPdf * topPdf;
            }
            """, """
            AreaLightSample sampleAreaLightAtIndex(vec3 surfacePosition, uint emitterIndex,
                    float selectionPdf, vec2 areaSample) {
                AreaLightSample result;
                result.position = vec3(0.0);
                result.direction = vec3(0.0, 1.0, 0.0);
                result.distance = 0.0;
                result.pdf = 0.0;
                result.selectionPdf = 0.0;
                result.emitterIndex = LIGHT_NO_EMITTER;
                result.barycentric = vec2(0.0);
                if (emitterIndex == LIGHT_NO_EMITTER || !(selectionPdf > 0.0)) return result;
                uint sectionIdx = emitterIndex >> 16u;
                uint localEmitter = emitterIndex & 0xffffu;
                uint sm = lightData.values[4] + sectionIdx * 16u;
                vec3 sOffset = vec3(
                    uintBitsToFloat(lightData.values[sm + 8u]),
                    uintBitsToFloat(lightData.values[sm + 9u]),
                    uintBitsToFloat(lightData.values[sm + 10u]));
                uint base = emitterWordBase(emitterIndex);
                float squareRoot = sqrt(areaSample.x);
                vec2 barycentric = vec2(squareRoot * (1.0 - areaSample.y), squareRoot * areaSample.y);
                vec3 corner = sOffset + vec3(
                    uintBitsToFloat(lightData.values[base]),
                    uintBitsToFloat(lightData.values[base + 1u]),
                    uintBitsToFloat(lightData.values[base + 2u]));
                vec3 edgeOne = vec3(
                    uintBitsToFloat(lightData.values[base + 4u]),
                    uintBitsToFloat(lightData.values[base + 5u]),
                    uintBitsToFloat(lightData.values[base + 6u]));
                vec3 edgeTwo = vec3(
                    uintBitsToFloat(lightData.values[base + 8u]),
                    uintBitsToFloat(lightData.values[base + 9u]),
                    uintBitsToFloat(lightData.values[base + 10u]));
                float area = uintBitsToFloat(lightData.values[base + 3u]);
                vec3 lightPosition = corner + edgeOne * barycentric.x + edgeTwo * barycentric.y;
                vec3 delta = lightPosition - surfacePosition;
                float distanceSquared = dot(delta, delta);
                float distance = sqrt(max(distanceSquared, 0.0));
                if (!(distance > 0.0) || !(area > 0.0)) return result;
                vec3 direction = delta / distance;
                vec3 normal = vec3(
                    uintBitsToFloat(lightData.values[base + 12u]),
                    uintBitsToFloat(lightData.values[base + 13u]),
                    uintBitsToFloat(lightData.values[base + 14u]));
                float rawCos = dot(normal, -direction);
                // Small emissive models (torches, candles, lantern flames, cross-quads; area < 0.08)
                // emit from thin two-sided/multi-faceted geometry; allowing attenuated back-side
                // projection prevents wall torches from losing all downward floor illumination.
                float lightCosine = area < 0.08
                    ? (rawCos > 0.0 ? max(rawCos, 0.15) : max(-rawCos, 0.15) * 0.5)
                    : max(rawCos, 0.0);
                if (!(lightCosine > 0.0) || !(selectionPdf > 0.0)) return result;
                result.position = lightPosition;
                result.direction = direction;
                result.distance = max(distance - 0.002, 0.0);
                result.pdf = selectionPdf * distanceSquared / (area * lightCosine);
                result.selectionPdf = selectionPdf;
                result.emitterIndex = emitterIndex;
                result.barycentric = barycentric;
                return result;
            }
            AreaLightSample sampleAreaLight(vec3 surfacePosition, vec3 sampleValue) {
                float treePdf;
                uint emitterIndex = pickLightLeaf(surfacePosition, sampleValue.x, treePdf);
                return sampleAreaLightAtIndex(surfacePosition, emitterIndex, treePdf, sampleValue.yz);
            }
            AreaLightSample sampleAreaLight(vec3 surfacePosition, vec3 receiverNormal, vec3 sampleValue) {
                float treePdf;
                uint emitterIndex = pickLightLeafOriented(surfacePosition, receiverNormal, sampleValue.x, treePdf);
                return sampleAreaLightAtIndex(surfacePosition, emitterIndex, treePdf, sampleValue.yz);
            }
            AreaLightSample sampleVolumeAreaLight(vec3 volumePosition, vec3 sampleValue) {
                uint emitterCount = lightData.values[6];
                uint sectionCount = lightData.values[1];
                if (emitterCount == 0u || sectionCount == 0u) {
                    return sampleAreaLightAtIndex(volumePosition, LIGHT_NO_EMITTER, 0.0, sampleValue.yz);
                }
                uint emitterIndex = LIGHT_NO_EMITTER;
                float treePdf;
                if (sampleValue.x < 0.5) {
                    emitterIndex = pickLightLeaf(volumePosition, sampleValue.x * 2.0, treePdf);
                } else {
                    uint target = min(uint((sampleValue.x - 0.5) * 2.0 * float(emitterCount)),
                        emitterCount - 1u);
                    uint lo = 0u;
                    uint hi = sectionCount;
                    while (lo + 1u < hi) {
                        uint mid = (lo + hi) >> 1u;
                        uint startIdx = lightData.values[lightData.values[4] + mid * 16u + 14u];
                        if (startIdx <= target) {
                            lo = mid;
                        } else {
                            hi = mid;
                        }
                    }
                    uint sm = lightData.values[4] + lo * 16u;
                    uint localEmitter = target - lightData.values[sm + 14u];
                    emitterIndex = (lo << 16u) | localEmitter;
                    treePdf = emitterSelectionPdf(volumePosition, emitterIndex);
                }
                float selectionPdf = 0.5 * (treePdf + 1.0 / float(emitterCount));
                return sampleAreaLightAtIndex(volumePosition, emitterIndex, selectionPdf, sampleValue.yz);
            }
            struct EmitterVisibilityRay { vec3 direction; float tMax; };
            EmitterVisibilityRay prepareEmitterVisibilityRay(vec3 shadowOrigin, vec3 target) {
                vec3 delta = target - shadowOrigin;
                float distance = length(delta);
                float coordinateScale = max(max(max(abs(shadowOrigin.x), abs(shadowOrigin.y)), abs(shadowOrigin.z)),
                    max(max(abs(target.x), abs(target.y)), abs(target.z)));
                float endpointMargin = max(0.0001, 4.0 * 1.1920929e-7 * max(coordinateScale, distance));
                float tMax = distance - endpointMargin;
                return EmitterVisibilityRay(delta / max(distance, 1.0e-8), tMax);
            }
            void traceEmitterVisibility(vec3 shadowOrigin, EmitterVisibilityRay ray) {
                shadowTransmittance = vec3(1.0);
                shadowDynamicOccluder = 0u;
                if (!(ray.tMax > 0.001) || camera.settings.y == 0.0) return;
                traceRayEXT(topLevelAS, gl_RayFlagsTerminateOnFirstHitEXT, SECONDARY_RAY_MASK,
                    1, 1, 1, shadowOrigin, 0.001, ray.direction, ray.tMax, 1);
            }
            void traceEmitterVisibility(vec3 shadowOrigin, vec3 target) {
                traceEmitterVisibility(shadowOrigin, prepareEmitterVisibilityRay(shadowOrigin, target));
            }
            vec3 staticShadowVisibility(vec3 origin, vec3 direction, float tMax, bool dynamicHit, vec3 actual) {
                if (!dynamicHit || camera.dynamicParameters.w < 0.0 || camera.settings.y == 0.0) return actual;
                shadowExcludeDynamic = 1u;
                shadowTransmittance = vec3(1.0);
                shadowDynamicOccluder = 0u;
                if (tMax > 0.001) traceRayEXT(topLevelAS, gl_RayFlagsTerminateOnFirstHitEXT,
                    SECONDARY_RAY_MASK, 1, 1, 1, origin, 0.001, direction, tMax, 1);
                shadowExcludeDynamic = 0u;
                return mix(vec3(1.0), shadowTransmittance, camera.settings.y);
            }
            vec3 staticEmitterVisibility(vec3 origin, EmitterVisibilityRay ray, bool dynamicHit, vec3 actual) {
                return staticShadowVisibility(origin, ray.direction, ray.tMax, dynamicHit, actual);
            }
            vec3 staticEmitterVisibility(vec3 origin, vec3 target, bool dynamicHit, vec3 actual) {
                if (!dynamicHit) return actual;
                return staticEmitterVisibility(origin, prepareEmitterVisibilityRay(origin, target), dynamicHit, actual);
            }
            bool emitterTransportRequired(vec3 actual, vec3 staticVisibility) {
                // Keep colored transmission and the unoccluded dynamic-shadow baseline.
                return any(notEqual(actual, vec3(0.0))) || any(notEqual(staticVisibility, vec3(0.0)));
            }
            vec3 sampleLegacyVolumeEmitter(vec3 volumePosition, vec3 viewRay,
                    AreaLightSample light) {
                if (!(light.pdf > 0.0)) return vec3(0.0);
                vec3 volumeDelta = light.position - volumePosition;
                float volumeDistanceSquared = dot(volumeDelta, volumeDelta);
                if (!(volumeDistanceSquared > 1.0e-8)) return vec3(0.0);
                vec3 volumeDirection = volumeDelta * inversesqrt(volumeDistanceSquared);
                if (!isValidEmitterIndex(light.emitterIndex)) return vec3(0.0);
                uint base = emitterWordBase(light.emitterIndex);
                float emitterArea = uintBitsToFloat(lightData.values[base + 3u]);
                vec3 emitterNormal = vec3(
                    uintBitsToFloat(lightData.values[base + 12u]),
                    uintBitsToFloat(lightData.values[base + 13u]),
                    uintBitsToFloat(lightData.values[base + 14u]));
                float emitterCosine = max(dot(emitterNormal, -volumeDirection), 0.0);
                if (!(emitterArea > 0.0) || !(emitterCosine > 0.0)) return vec3(0.0);
                float volumePdf = light.selectionPdf
                    * volumeDistanceSquared / max(emitterArea * emitterCosine, 1.0e-6);
                if (!(volumePdf > 0.0)) return vec3(0.0);
                vec3 sourceRadiance = evaluateEmitter(light.emitterIndex, light.barycentric);
                float phase = atmosphereAerosolPhase(dot(viewRay, volumeDirection));
                return sourceRadiance * phase / volumePdf;
            }
            #ifdef RTEST_ATMOSPHERE_LUT
            // Both local paths use the active four-wave medium generation. The RGB conversion is
            // solar-spectrum weighted, matching the existing physical finite-segment T convention.
            vec4 physicalAtmLocalSpectralTransmittance(float startHeightKm, vec3 direction,
                    float distanceKm) {
                if (!(distanceKm > 0.0)) return vec4(1.0);
                vec4 tau = vec4(0.0);
                float stepKm = distanceKm * 0.25;
                for (int i = 0; i < 4; i++) {
                    float sampleDistance = (float(i) + 0.5) * stepKm;
                    float h = physicalAtmHeightAt(startHeightKm, direction.y, sampleDistance);
                    tau += physicalAtmMedium(h).extinction * stepKm;
                }
                return exp(-tau);
            }
            vec4 physicalAtmLocalSpectralPhaseScattering(PhysicalAtmMedium medium, float cosine) {
                float mu = clamp(cosine, -1.0, 1.0);
                vec4 spectral = medium.scattering[0]
                    * (3.0 * (1.0 + mu * mu) / (16.0 * PATM_PI));
                PhysicalAtmPhaseStencil stencil = physicalAtmPhaseStencil(mu);
                for (uint species = 0u; species < 4u; species++) {
                    spectral += medium.scattering[species + 1u]
                        * physicalAtmTabulatedPhase(stencil, species);
                }
                return spectral;
            }
            vec3 samplePhysicalVolumeEmitter(vec3 origin, vec3 viewRay, float segmentBlocks,
                    float eyeRadiusKm, PrimeSampleBase sampleBase, out bool dynamicOccluder, out vec3 dynamicDelta) {
                dynamicOccluder = false;
                dynamicDelta = vec3(0.0);
                if (!(segmentBlocks > 1.0e-3)) return vec3(0.0);
                int quality = int(clamp(camera.settings.w, 1.0, 3.0) + 0.5);
                int count = quality == 1 ? 1 : (quality == 3 ? 4 : 2);
                float segmentKm = segmentBlocks * 0.001;
                float eyeHeightKm = eyeRadiusKm - PATM_BOTTOM_KM;
                sampleBase.vertexIndex = 0u;
                sampleBase.pathIndex = 0u;
                vec3 sum = vec3(0.0);
                for (int i = 0; i < 4; i++) {
                    if (i >= count) break;
                    float sampleU = primeSobolSample1D(sampleBase,
                        PRIME_SAMPLE_EFFECT_VOLUME_DISTANCE, uint(i));
                    float distanceKm = segmentKm * (float(i) + sampleU) / float(count);
                    vec3 volumePosition = origin + viewRay * (distanceKm / 0.001);
                    AreaLightSample light = sampleVolumeAreaLight(volumePosition,
                        primeSobolSample3D(sampleBase, PRIME_SAMPLE_EFFECT_VOLUME_EMITTER, uint(i)));
                    if (light.pdf > 0.0) {
                        vec3 sourceRadiance = evaluateEmitter(light.emitterIndex, light.barycentric);
                        if (any(greaterThan(sourceRadiance, vec3(0.0)))) {
                            vec3 emitterShadowOrigin = volumePosition + light.direction * 0.002;
                            EmitterVisibilityRay emitterRay = prepareEmitterVisibilityRay(emitterShadowOrigin, light.position);
                            traceEmitterVisibility(emitterShadowOrigin, emitterRay);
                            bool sampleDynamic = shadowDynamicOccluder != 0u;
                            dynamicOccluder = dynamicOccluder || sampleDynamic;
                            vec3 visibility = mix(vec3(1.0), shadowTransmittance, camera.settings.y);
                            vec3 staticVisibility = staticEmitterVisibility(emitterShadowOrigin,
                                emitterRay, sampleDynamic, visibility);
                            if (!emitterTransportRequired(visibility, staticVisibility)) continue;
                            // Neither rejected proposals nor doubly occluded samples need medium tables.
                            float volumeHeightKm = physicalAtmHeightAt(eyeHeightKm, viewRay.y, distanceKm);
                            PhysicalAtmMedium medium = physicalAtmMedium(volumeHeightKm);
                            vec4 viewT = physicalAtmLocalSpectralTransmittance(eyeHeightKm, viewRay, distanceKm);
                            vec4 phaseScattering = physicalAtmLocalSpectralPhaseScattering(
                                medium, dot(viewRay, light.direction));
                            float sourceKm = length(light.position - volumePosition) * 0.001;
                            vec4 sourceT = physicalAtmLocalSpectralTransmittance(
                                volumeHeightKm, light.direction, sourceKm);
                            // Compose medium factors spectrally, then project once. Lamp RGB still
                            // uses the documented solar-spectrum proxy; this is not full spectral BSDF.
                            vec3 transport = max(physicalAtmLinearRec2020FromSpectral(
                                viewT * phaseScattering * sourceT * PATM_SOLAR)
                                / physicalAtmLinearRec2020FromSpectral(PATM_SOLAR), vec3(0.0));
                            sum += transport * sourceRadiance * visibility / light.pdf;
                            dynamicDelta += transport * sourceRadiance * (visibility - staticVisibility) / light.pdf;
                        }
                    }

                    // Sky incident scattering is already represented by the shared multiple LUT.
                    // Do not add a second full hemisphere source here. A future local-occlusion
                    // correction must be relative to that same angular/spectral baseline.
                }
                dynamicDelta *= segmentKm / float(count);
                return sum * (segmentKm / float(count));
            }
            #endif
            float powerHeuristic(float firstPdf, float secondPdf) {
                float first = firstPdf * firstPdf;
                float second = secondPdf * secondPdf;
                return first / max(first + second, 1.0e-30);
            }
            struct AreaDirectSplit {
                vec3 diffuse;
                vec3 specular;
                vec3 dynamicDiffuseDelta;
                vec3 dynamicSpecularDelta;
                AreaLightSample light;
                vec3 visibility;
                vec3 staticVisibility;
                bool dynamicOccluder;
                bool valid;
            };
            // RESTIR_FUNCTIONS
            AreaDirectSplit estimateAreaDirect(vec3 surfacePosition, vec3 normal, vec3 viewDirection,
                    vec3 baseColor, float roughness, float metallic, float reflectivity,
                    vec3 sampleValue, vec2 receiverEnergy, bool separateDynamic) {
                AreaDirectSplit result;
                result.diffuse = vec3(0.0);
                result.specular = vec3(0.0);
                result.dynamicDiffuseDelta = vec3(0.0);
                result.dynamicSpecularDelta = vec3(0.0);
                result.light.position = vec3(0.0);
                result.light.direction = vec3(0.0, 1.0, 0.0);
                result.light.distance = 0.0;
                result.light.pdf = 0.0;
                result.light.selectionPdf = 0.0;
                result.light.emitterIndex = LIGHT_NO_EMITTER;
                result.light.barycentric = vec2(0.0);
                result.visibility = vec3(1.0);
                result.staticVisibility = vec3(1.0);
                result.dynamicOccluder = false;
                result.valid = false;
                AreaLightSample light;
                if ((restir.controls.x & 1u) != 0u && restirDirectEligible) {
                    vec4 selected = restirDirectSample(surfacePosition, normal, viewDirection, baseColor,
                        roughness, metallic, reflectivity, receiverEnergy, restirDirectBase);
                    light = restirLight(surfacePosition, selected);
                } else {
                    light = sampleAreaLight(surfacePosition, normal, sampleValue);
                }
                if (!(light.pdf > 0.0)) return result;
                result.light = light;
                float cosine = max(dot(normal, light.direction), 0.0);
                if (!(cosine > 0.0)) return result;
                vec3 sourceRadiance = evaluateEmitter(light.emitterIndex, light.barycentric);
                if (all(equal(sourceRadiance, vec3(0.0)))
                        && !((restir.controls.x & 1u) != 0u && restirDirectEligible)) {
                    // Cutout / LabPBR-masked small emitters (e.g. torches, lanterns) have mostly
                    // transparent or non-emissive texels. Stratified retries on the same triangle
                    // recover the emitting flame texels with unbiased 1/4 averaging and zero extra rays.
                    vec3 sumRadiance = vec3(0.0);
                    vec2 hitBary = light.barycentric;
                    for (int retry = 1; retry < 4; retry++) {
                        vec2 rUv = fract(sampleValue.yz + vec2(float(retry) * 0.75487766, float(retry) * 0.56984029));
                        float rSqrt = sqrt(rUv.x);
                        vec2 rBary = vec2(rSqrt * (1.0 - rUv.y), rSqrt * rUv.y);
                        vec3 rVal = evaluateEmitter(light.emitterIndex, rBary);
                        if (any(greaterThan(rVal, vec3(0.0)))) {
                            if (all(equal(sumRadiance, vec3(0.0)))) {
                                hitBary = rBary;
                            }
                            sumRadiance += rVal;
                        }
                    }
                    if (any(greaterThan(sumRadiance, vec3(0.0)))) {
                        sourceRadiance = sumRadiance * 0.25;
                        uint rSecIdx = light.emitterIndex >> 16u;
                        uint rSm = lightData.values[4] + rSecIdx * 16u;
                        vec3 rOff = vec3(
                            uintBitsToFloat(lightData.values[rSm + 8u]),
                            uintBitsToFloat(lightData.values[rSm + 9u]),
                            uintBitsToFloat(lightData.values[rSm + 10u]));
                        uint rBase = emitterWordBase(light.emitterIndex);
                        vec3 rCorner = rOff + vec3(
                            uintBitsToFloat(lightData.values[rBase]),
                            uintBitsToFloat(lightData.values[rBase + 1u]),
                            uintBitsToFloat(lightData.values[rBase + 2u]));
                        vec3 rE1 = vec3(
                            uintBitsToFloat(lightData.values[rBase + 4u]),
                            uintBitsToFloat(lightData.values[rBase + 5u]),
                            uintBitsToFloat(lightData.values[rBase + 6u]));
                        vec3 rE2 = vec3(
                            uintBitsToFloat(lightData.values[rBase + 8u]),
                            uintBitsToFloat(lightData.values[rBase + 9u]),
                            uintBitsToFloat(lightData.values[rBase + 10u]));
                        light.position = rCorner + rE1 * hitBary.x + rE2 * hitBary.y;
                        light.barycentric = hitBary;
                        result.light = light;
                    }
                }
                if (all(equal(sourceRadiance, vec3(0.0)))) return result;
                vec3 emitterShadowOrigin = surfacePosition + normal * 0.002;
                EmitterVisibilityRay emitterRay = prepareEmitterVisibilityRay(emitterShadowOrigin, light.position);
                traceEmitterVisibility(emitterShadowOrigin, emitterRay);
                result.visibility = mix(vec3(1.0), shadowTransmittance, camera.settings.y);
                result.dynamicOccluder = shadowDynamicOccluder != 0u;
                result.valid = true;
                vec3 staticVisibility = staticEmitterVisibility(emitterShadowOrigin,
                    emitterRay, result.dynamicOccluder && separateDynamic, result.visibility);
                result.staticVisibility = staticVisibility;
                if (!emitterTransportRequired(result.visibility, staticVisibility)) return result;
                vec3 radiance = sourceRadiance * result.visibility;
                float specularProbability = preparedSpecularSampleProbability(receiverEnergy, roughness, metallic);
                float diffuseProbability = 1.0 - specularProbability;
                float diffuseMaterialWeight = 1.0 - metallic;
                BsdfValue bsdf = evaluateBsdf(normal, viewDirection, light.direction, baseColor,
                    roughness, metallic, reflectivity, diffuseMaterialWeight,
                    diffuseProbability, specularProbability, receiverEnergy);
                // Emitter illumination is estimated exclusively by the light tree at every path
                // vertex. The BSDF-sampling strategy cannot hit Minecraft's small emissive blocks
                // often enough to earn its share of the power-heuristic weight, so applying that
                // weight here drained most of the direct emitter energy (measured misWeight ~0.26).
                float misWeight = 1.0;
                float neePdfFloor = (restir.controls.x & 1u) != 0u && restirDirectEligible ? 1e-20 : 1e-6;
                vec3 scale = radiance * cosine * misWeight / max(light.pdf, neePdfFloor);
                // evaluateBsdf already resolved both material lobes with the same energy curve.
                result.diffuse = scale * bsdf.diffuse;
                result.specular = max(scale * (bsdf.f - bsdf.diffuse), vec3(0.0));
                vec3 deltaScale = sourceRadiance * (result.visibility - staticVisibility)
                    * cosine * misWeight / max(light.pdf, neePdfFloor);
                result.dynamicDiffuseDelta = deltaScale * bsdf.diffuse;
                result.dynamicSpecularDelta = deltaScale * max(bsdf.f - bsdf.diffuse, vec3(0.0));
                return result;
            }
            """);
}
