package com.rtest.client;

final class RayTracingShaderStages {
    static final String MISS_SHADER = """
            #version 460
            #extension GL_EXT_ray_tracing : require
            struct PathPayload {
                vec4 position;
                vec4 normal;
                vec4 baseColorRoughness;
                vec4 material;
                vec4 opticalLighting;
                vec4 localPosition;
                uint dynamicSlot;
                uint emitterIndex;
            };
            layout(location = 0) rayPayloadInEXT PathPayload pathPayload;
            #define pathPosition pathPayload.position
            #define pathLocalPosition pathPayload.localPosition
                #define pathDynamicSlot pathPayload.dynamicSlot
            #define pathEmitterIndex pathPayload.emitterIndex
            void main() {
                pathPosition = vec4(0.0);
                pathLocalPosition = vec4(0.0);
                pathDynamicSlot = 0xffffffffu;
                pathEmitterIndex = 0xffffffffu;
            }
            """;
    static final String CLOSEST_HIT_SHADER = """
            #version 460
            #extension GL_EXT_ray_tracing : require
            #extension GL_EXT_buffer_reference : require
            #extension GL_EXT_buffer_reference2 : require
            #extension GL_ARB_gpu_shader_int64 : require
            const uint RTEST_DYN_PLACEHOLDER_OFFSET = """ + (RayTracingDynamicInstances.DYNAMIC_PLACEHOLDER_TRIANGLES + RayTracingDynamicInstances.DYNAMIC_ITEM_MATERIAL_TRIANGLES) + "u;\n" + """
    """ + RayTracingShaderCommon.PLAYER_SKIN_FUNCTIONS + """
            layout(buffer_reference, std430) readonly buffer MaterialRef { uvec4 entries[]; };
            layout(set = 0, binding = 3, std430) readonly buffer Materials { vec4 entries[]; } materials;
            layout(set = 0, binding = 46, std430) readonly buffer MaterialPalette { uvec4 entries[]; } materialPalette;
            layout(set = 0, binding = 47, std430) readonly buffer SectionMaterialAddresses { uint64_t addrs[]; } sectionMaterialAddresses;
            layout(set = 0, binding = 2, std140) uniform Camera {
                vec4 origin;
                vec4 forward;
                vec4 right;
                vec4 up;
                vec4 parameters;
                vec4 sun;
                vec4 settings;
                vec4 environment;
                vec4 random;
                vec4 previousOrigin;
                vec4 previousForward;
                vec4 previousRight;
                vec4 previousUp;
                vec4 previousParameters;
                vec4 jitter;
                vec4 environmentState;
                vec4 dynamicParameters;
                vec4 pbrSettings;
                vec4 pbrParallaxSettings;
                vec4 flashlightOrigin;
                vec4 flashlightDirection;
                vec4 flashlightColor;
            } camera;
            layout(set = 0, binding = 4) uniform sampler2D blockAtlas;
            layout(set = 0, binding = 5, std430) readonly buffer PbrData { uint values[]; } pbrData;
            layout(set = 0, binding = 19, std430) readonly buffer DynamicMotionMetadata { vec4 values[]; } dynamicMotion;
            layout(set = 0, binding = 26, std430) readonly buffer LightData { uint values[]; } lightData;
    """ + RayTracingShaderCommon.PBR_FUNCTIONS + """
            float materialDecodeSrgbChannel(float encoded) {
                return encoded <= 0.04045
                    ? encoded / 12.92
                    : pow((encoded + 0.055) / 1.055, 2.4);
            }
            vec3 materialDecodeSrgb(vec3 encoded) {
                return vec3(
                    materialDecodeSrgbChannel(encoded.r),
                    materialDecodeSrgbChannel(encoded.g),
                    materialDecodeSrgbChannel(encoded.b));
            }
            vec3 materialLinearSrgbToWorking(vec3 color) {
                return vec3(
                    dot(vec3(0.6274039, 0.3292830, 0.0433131), color),
                    dot(vec3(0.0690973, 0.9195404, 0.0113623), color),
                    dot(vec3(0.0163914, 0.0880133, 0.8955953), color));
            }
            hitAttributeEXT vec2 barycentrics;
            struct PathPayload {
                vec4 position;
                vec4 normal;
                vec4 baseColorRoughness;
                vec4 material;
                vec4 opticalLighting;
                vec4 localPosition;
                uint dynamicSlot;
                uint emitterIndex;
            };
            layout(location = 0) rayPayloadInEXT PathPayload pathPayload;
            #define pathPosition pathPayload.position
            #define pathNormal pathPayload.normal
            #define pathBaseColorRoughness pathPayload.baseColorRoughness
            #define pathMaterial pathPayload.material
            #define pathOpticalLighting pathPayload.opticalLighting
            #define pathLocalPosition pathPayload.localPosition
            #define pathDynamicSlot pathPayload.dynamicSlot
            #define pathEmitterIndex pathPayload.emitterIndex
            void main() {
                uint chDynamicStart = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                uint chStaticEnd = chDynamicStart > RTEST_DYN_PLACEHOLDER_OFFSET
                    ? chDynamicStart - RTEST_DYN_PLACEHOLDER_OFFSET : 0u;
                uint chLocalTri = uint(gl_PrimitiveID);
                bool chIsCoarse = false;
                vec4 tint;
                vec4 pal0;
                vec4 uv01;
                vec4 uv2;
                vec4 lighting;
                vec4 surface;
                vec4 optical;
                if (uint(gl_InstanceCustomIndexEXT) < chStaticEnd) {
                    uint64_t chRawAddr = sectionMaterialAddresses.addrs[uint(gl_InstanceID)];
                    uint64_t chBaseAddr = chRawAddr & ~1ul;
                    if (gl_GeometryIndexEXT != 0) {
                        chLocalTri += MaterialRef(chBaseAddr - 16ul).entries[0].x;
                    }
                    MaterialRef matRef = MaterialRef(chBaseAddr);
                    uvec4 mat0;
                    uvec4 mat1;
                    if ((chRawAddr & 1ul) != 0ul) {
                        chIsCoarse = true;
                        uvec4 cmat = matRef.entries[chLocalTri];
                        vec2 c0 = unpackUnorm2x16(cmat.x);
                        vec2 c1 = unpackUnorm2x16(cmat.y);
                        vec2 c2 = unpackUnorm2x16(cmat.z);
                        mat0 = uvec4(floatBitsToUint(c0.x), floatBitsToUint(c0.y),
                                     floatBitsToUint(c1.x), floatBitsToUint(c1.y));
                        mat1 = uvec4(floatBitsToUint(c2.x), floatBitsToUint(c2.y),
                                     materialPalette.entries[cmat.w * 5u + 4u].z, cmat.w);
                    } else {
                        uint localBase = chLocalTri * 2u;
                        mat0 = matRef.entries[localBase];
                        mat1 = matRef.entries[localBase + 1u];
                    }
                    uint palBase = mat1.w * 5u;
                    pal0 = uintBitsToFloat(materialPalette.entries[palBase]);
                    vec4 pal1 = uintBitsToFloat(materialPalette.entries[palBase + 1u]);
                    vec4 pal2 = uintBitsToFloat(materialPalette.entries[palBase + 2u]);
                    vec4 pal3 = uintBitsToFloat(materialPalette.entries[palBase + 3u]);
                    vec4 pal4 = uintBitsToFloat(materialPalette.entries[palBase + 4u]);
                    tint = unpackUnorm4x8(mat1.z);
                    uv01 = uintBitsToFloat(mat0);
                    uv2 = vec4(uintBitsToFloat(mat1.xy), pal1.xy);
                    lighting = vec4(pal1.zw, pal2.xy);
                    surface = vec4(pal2.zw, pal3.xy);
                    optical = vec4(pal3.zw, pal4.xy);
                } else {
                    uint dynBase = (uint(gl_InstanceCustomIndexEXT) - chStaticEnd + uint(gl_PrimitiveID)) * 7u;
                    tint = materials.entries[dynBase];
                    pal0 = materials.entries[dynBase + 1u];
                    uv01 = materials.entries[dynBase + 2u];
                    uv2 = materials.entries[dynBase + 3u];
                    lighting = materials.entries[dynBase + 4u];
                    surface = materials.entries[dynBase + 5u];
                    optical = materials.entries[dynBase + 6u];
                }
                uint triangleIndex = uint(gl_InstanceCustomIndexEXT) + chLocalTri;
                vec3 rawGeometricNormal = pal0.xyz;
                float geometricNormalLength2 = dot(rawGeometricNormal, rawGeometricNormal);
                vec3 geometricNormal = geometricNormalLength2 > 1.0e-12
                    && !any(isnan(rawGeometricNormal)) && !any(isinf(rawGeometricNormal))
                    ? rawGeometricNormal * inversesqrt(geometricNormalLength2)
                    : -normalize(gl_WorldRayDirectionEXT);
                vec3 normal = geometricNormal;
                // Lightweight Ray Cones LOD without changing PathPayload ABI.
                vec3 rayOriginDelta = gl_WorldRayOriginEXT - camera.origin.xyz;
                float originDistSq = dot(rayOriginDelta, rayOriginDelta);
                bool secondaryBounce = originDistSq > 1.0e-4;
                float pixelSpreadAngle = 2.0 * abs(camera.parameters.x) / max(float(gl_LaunchSizeEXT.y), 1.0);
                float baseConeWidth = secondaryBounce ? sqrt(originDistSq) * pixelSpreadAngle : 0.0;
                float coneWidth = baseConeWidth + max(gl_HitTEXT, 0.0) * pixelSpreadAngle * (secondaryBounce ? 1.5 : 1.0);
                float grazingDenom = max(abs(dot(geometricNormal, gl_WorldRayDirectionEXT)), 0.12);
                float texelFootprint = coneWidth * 16.0 / grazingDenom;
                float atlasLod = clamp(log2(max(texelFootprint, 1.0)), 0.0, 3.0);
                vec2 uv = uv01.xy * (1.0 - barycentrics.x - barycentrics.y)
                    + uv01.zw * barycentrics.x
                    + uv2.xy * barycentrics.y;
                if (uv2.z > 1.5 && uv2.z < 2.5) uv = fract(uv);
                vec2 chUndisplacedUv = uv;
                uint pbrMapIndex = uint(max(lighting.w, 0.0) + 0.5);
                if (!chIsCoarse && abs(pal0.w) <= 0.5 && atlasLod <= 1.5) {
                    uv = pbrParallaxUv(pbrMapIndex, uv, normal, lighting.x, lighting.z,
                        gl_WorldRayDirectionEXT, uv2.w > 1.5);
                }
                vec3 tangentNormal = vec3(0.0, 0.0, 1.0);
                float pbrRoughness = surface.x;
                float pbrMetallic = surface.y;
                float pbrReflectivity = surface.w > 1.0 ? surface.w - 1.0 : surface.w;
                float pbrEmission = surface.z;
                bool pipelineEmissive = optical.z > 0.5;
                float pbrPorosity;
                float pbrTextureAo;
                bool pbrHasAuthoredEmission;
                bool pbrHasNormal;
                bool pbrHasSpecular;
                vec3 pbrPredefinedMetalF0;
                float pbrSss;
                samplePbr(pbrMapIndex, uv, tangentNormal, pbrRoughness, pbrMetallic,
                    pbrReflectivity, pbrEmission, pbrPorosity, pbrTextureAo, pbrHasAuthoredEmission,
                    pbrHasNormal, pbrHasSpecular, pbrPredefinedMetalF0, pbrSss);
                if (pbrHasNormal) {
                    normal = pbrWorldNormal(normal, tangentNormal, lighting.x, lighting.z);
                }
                if (pbrHasSpecular) {
                    if (surface.w <= 1.0) surface.x = pbrRoughness;
                    surface.y = pbrMetallic;
                    surface.w = (surface.w > 1.0 ? 1.0 : 0.0) + pbrReflectivity;
                    surface.z = pbrHasAuthoredEmission ? pbrEmission * camera.pbrSettings.z : surface.z;
                    // Vanilla EYES / ENTITY_TRANSLUCENT_EMISSIVE is ITRP's dedicated emissive
                    // pass. Preserve that contract even when an entity also has a PBR companion
                    // map whose emission channel is absent or zero.
                    if (pipelineEmissive) {
                        surface.z = max(surface.z, max(camera.pbrSettings.z, camera.pbrParallaxSettings.y));
                    }
                    uint pbrMode = uint(max(camera.pbrSettings.x, 0.0) + 0.5);
                    if ((pbrMode & 0x200u) != 0u) {
                        surface.x *= 1.0 - clamp(camera.environmentState.y * pbrPorosity
                            * camera.pbrSettings.w, 0.0, 1.0);
                    }
                }
                if (uv2.w > 0.5 && uv2.w <= 1.5 && uv2.z <= 1.5 && all(equal(uv, chUndisplacedUv))) {
                    vec2 triMinUv = min(min(uv01.xy, uv01.zw), uv2.xy);
                    vec2 triMaxUv = max(max(uv01.xy, uv01.zw), uv2.xy);
                    vec2 atlasDims = vec2(textureSize(blockAtlas, 0));
                    if (uv2.z > 0.5) {
                        vec2 texelEps = vec2(0.0625) / atlasDims;
                        if (triMaxUv.x > triMinUv.x + texelEps.x) uv.x = clamp(uv.x, triMinUv.x, triMaxUv.x - texelEps.x);
                        if (triMaxUv.y > triMinUv.y + texelEps.y) uv.y = clamp(uv.y, triMinUv.y, triMaxUv.y - texelEps.y);
                    } else {
                        vec2 halfTexel = vec2(0.5) / atlasDims;
                        if (triMaxUv.x > triMinUv.x + halfTexel.x * 2.0) uv.x = clamp(uv.x, triMinUv.x + halfTexel.x, triMaxUv.x - halfTexel.x);
                        if (triMaxUv.y > triMinUv.y + halfTexel.y * 2.0) uv.y = clamp(uv.y, triMinUv.y + halfTexel.y, triMaxUv.y - halfTexel.y);
                    }
                }
                vec4 textureSample = uv2.w > 1.5
                    ? (uv2.z > 0.5 ? samplePlayerSkinCutout(uv, optical.x)
                        : samplePlayerSkinLod(uv, optical.x, atlasLod))
                    : (uv2.z > 0.5
                        ? texelFetch(blockAtlas, materialCutoutTexel(uv, textureSize(blockAtlas, 0)), 0)
                        : textureLod(blockAtlas, uv, atlasLod));
                if (uv2.w > 0.5 && uv2.w <= 1.5 && uv2.z > 0.5 && uv2.z <= 1.5 && textureSample.a < 0.5) {
                    vec2 safeUv = chUndisplacedUv;
                    vec2 triMinUv = min(min(uv01.xy, uv01.zw), uv2.xy);
                    vec2 triMaxUv = max(max(uv01.xy, uv01.zw), uv2.xy);
                    vec2 texelEps = vec2(0.0625) / vec2(textureSize(blockAtlas, 0));
                    if (triMaxUv.x > triMinUv.x + texelEps.x) safeUv.x = clamp(safeUv.x, triMinUv.x, triMaxUv.x - texelEps.x);
                    if (triMaxUv.y > triMinUv.y + texelEps.y) safeUv.y = clamp(safeUv.y, triMinUv.y, triMaxUv.y - texelEps.y);
                    textureSample = texelFetch(blockAtlas, materialCutoutTexel(safeUv, textureSize(blockAtlas, 0)), 0);
                }
                if (uv2.z > 2.5) textureSample = vec4(vec3(1.0), textureSample.r);
                vec3 baseColor = uv2.w > 0.5
                    ? materialLinearSrgbToWorking(materialDecodeSrgb(textureSample.rgb)
                        * materialDecodeSrgb(tint.rgb))
                    : tint.rgb;
                if (pbrHasSpecular && any(greaterThan(pbrPredefinedMetalF0, vec3(0.0)))) {
                    baseColor = materialLinearSrgbToWorking(pbrPredefinedMetalF0);
                }
                if (pbrHasNormal && pbrTextureAo < 0.9999) {
                    baseColor *= pow(max(pbrTextureAo, 0.0), 1.0 / 2.2);
                }
                // Keep albedo unmodified; RayGen owns direct NEE, continuation, and emission.
                pathPosition = vec4(gl_WorldRayOriginEXT + gl_HitTEXT * gl_WorldRayDirectionEXT, 1.0);
                // Open-sky wetness, procedural puddles, and animated raindrop ripples.
                float envWetness = clamp(camera.environmentState.y, 0.0, 1.0);
                // Unified world-space procedural waves for both native chunk water and LOD water
                // so reflections, ripples, and Fresnel transitions are C-infinity continuous across seams.
                if (optical.w > 1.30 && optical.w < 1.36 && surface.w > 1.0
                        && geometricNormal.y > 0.5 && !pbrHasNormal) {
                    float waterDist = max(gl_HitTEXT, 0.0);
                    float waveAtten = 1.0 / (1.0 + waterDist * 0.0085);
                    float wTime = float(floatBitsToUint(camera.random.w) & 0xFFFFu) * 0.028;
                    vec2 wp = pathPosition.xz;
                    // 4-octave directional Gerstner-like wave gradient (world-space, seam-free).
                    float p1 = dot(wp, vec2(1.45, 0.72)) + wTime * 1.35;
                    float p2 = dot(wp, vec2(-0.88, 1.62)) - wTime * 1.12;
                    float p3 = dot(wp, vec2(2.65, -2.15)) + wTime * 1.95;
                    float p4 = dot(wp, vec2(-3.40, -1.55)) - wTime * 2.30;
                    vec2 grad = vec2(1.45, 0.72) * (cos(p1) * 0.016)
                        + vec2(-0.88, 1.62) * (cos(p2) * 0.013)
                        + vec2(2.65, -2.15) * (cos(p3) * 0.0065)
                        + vec2(-3.40, -1.55) * (cos(p4) * 0.0045);
                    float windBoost = 1.0 + envWetness * 0.65;
                    grad *= waveAtten * windBoost;
                    normal = normalize(normal + vec3(-grad.x, 0.0, -grad.y));
                    // Smooth out far LOD water specular slightly to avoid horizon fireflies.
                    surface.x = mix(surface.x, max(surface.x, 0.06), clamp(waterDist / 512.0, 0.0, 1.0));
                }
                if (envWetness > 0.01 && surface.w <= 1.0 && surface.z <= 0.01 && !chIsCoarse) {
                    float skyExposure = smoothstep(0.68, 0.98, clamp(lighting.y, 0.0, 1.0));
                    float upFactor = smoothstep(0.15, 0.75, geometricNormal.y);
                    float wetMask = envWetness * skyExposure * upFactor;
                    if (wetMask > 0.005) {
                        // Porous darkening & broad wet sheen on exposed surfaces.
                        baseColor *= mix(1.0, 0.68, wetMask * 0.72);
                        surface.x = mix(surface.x, min(surface.x, 0.22), wetMask * 0.65);
                        if (geometricNormal.y > 0.85) {
                            vec2 wp = pathPosition.xz;
                            vec2 pi0 = floor(wp * 0.22);
                            vec2 pf0 = fract(wp * 0.22);
                            vec2 pu0 = pf0 * pf0 * (3.0 - 2.0 * pf0);
                            float n00 = fract(sin(dot(pi0 + vec2(0.0, 0.0), vec2(127.1, 311.7))) * 43758.5453);
                            float n10 = fract(sin(dot(pi0 + vec2(1.0, 0.0), vec2(127.1, 311.7))) * 43758.5453);
                            float n01 = fract(sin(dot(pi0 + vec2(0.0, 1.0), vec2(127.1, 311.7))) * 43758.5453);
                            float n11 = fract(sin(dot(pi0 + vec2(1.0, 1.0), vec2(127.1, 311.7))) * 43758.5453);
                            float pNoise = mix(mix(n00, n10, pu0.x), mix(n01, n11, pu0.x), pu0.y);
                            float puddle = smoothstep(0.56 - wetMask * 0.28, 0.72 - wetMask * 0.20, pNoise)
                                * smoothstep(0.18, 0.75, wetMask);
                            if (puddle > 0.01) {
                                surface.x = mix(surface.x, 0.035, puddle);
                                baseColor *= mix(1.0, 0.78, puddle);
                                normal = normalize(mix(normal, vec3(0.0, 1.0, 0.0), puddle * 0.88));
                                // Animated concentric raindrop ripples on active rain puddles.
                                float rainTime = float(floatBitsToUint(camera.random.w) & 0xFFFFu) * 0.035;
                                vec2 cell = floor(wp * 1.35);
                                vec2 local = fract(wp * 1.35) - 0.5;
                                float rnd = fract(sin(dot(cell, vec2(41.1, 289.7))) * 43758.5453);
                                float phase = fract(rainTime * (0.75 + 0.5 * rnd) + rnd);
                                float dist = length(local);
                                float ring = sin((dist - phase * 0.48) * 34.0)
                                    * exp(-abs(dist - phase * 0.48) * 16.0) * (1.0 - phase);
                                vec2 rippleDir = dist > 1.0e-4 ? (local / dist) : vec2(0.0);
                                float rippleAmp = puddle * smoothstep(0.25, 0.85, envWetness) * 0.14;
                                normal = normalize(normal + vec3(rippleDir.x * ring * rippleAmp, 0.0,
                                    rippleDir.y * ring * rippleAmp));
                            }
                        }
                    }
                }
                // localPosition.w carries atlas coverage/opacity as transmission opacity; xyz remains
                // object-space position.
                // Match the shadow any-hit expression exactly. The previous form multiplied tint.a
                // twice for non-textured materials (uv2.w <= 0.5), so a transmissive surface and its
                // own shadow disagreed about the same opacity.
                float surfaceOpacity = clamp(
                    (uv2.w > 0.5 ? textureSample.a : 1.0) * tint.a, 0.0, 1.0);
                pathLocalPosition = vec4(gl_ObjectRayOriginEXT + gl_HitTEXT * gl_ObjectRayDirectionEXT,
                    surfaceOpacity);
                uint dynamicStart = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                uint dynamicStride = uint(max(camera.dynamicParameters.y, 0.0) + 0.5);
                uint dynamicCapacity = uint(max(camera.dynamicParameters.z, 0.0) + 0.5);
                pathDynamicSlot = 0xffffffffu;
                if (dynamicStride > 0u && gl_InstanceCustomIndexEXT >= dynamicStart) {
                    uint relative = gl_InstanceCustomIndexEXT - dynamicStart;
                    uint slot = relative / dynamicStride;
                    if (slot < dynamicCapacity && relative < dynamicCapacity * dynamicStride) {
                        pathDynamicSlot = slot;
                    }
                }
                // The normal payload's otherwise-unused w component carries the material's optical
                // dispersion scale without changing the established seven-vec4 material ABI.
                pathNormal = vec4(pbrOrientSurfaceNormal(geometricNormal, normal, gl_WorldRayDirectionEXT),
                    clamp(lighting.y, 0.0, 1.0));
                pathBaseColorRoughness = vec4(baseColor, clamp(surface.x, 0.0, 1.0));
                bool transmissiveMaterial = surface.w > 1.0 || optical.w > 1.001;
                float materialF0 = surface.w > 1.0 ? surface.w - 1.0 : max(surface.w, 0.04);
                float transmissionSide = dot(gl_WorldRayDirectionEXT, geometricNormal) < 0.0 ? 1.0 : 2.0;
                pathMaterial = vec4(surface.y, surface.z, materialF0,
                    // Negative opaque values carry vegetation; positive values remain dielectric sides.
                    transmissiveMaterial ? transmissionSide : -pal0.w);
                // x = IOR; yzw = per-channel Beer-Lambert absorption coefficients.
                pathOpticalLighting = vec4(optical.w, uv2.w > 1.5 ? vec3(0.0) : optical.xyz);
                if (!transmissiveMaterial) {
                    pathOpticalLighting.y = clamp(pbrSss, 0.0, 1.0);
                }
                pathEmitterIndex = 0xffffffffu;
                uint sectionCount = lightData.values[1];
                if (surface.z > 0.0 && sectionCount > 0u) {
                    uint lookupBase = lightData.values[5];
                    uint sLo = 0u;
                    uint sHi = sectionCount;
                    while (sLo + 1u < sHi) {
                        uint sMid = (sLo + sHi) >> 1u;
                        if (lightData.values[lookupBase + sMid * 2u] <= triangleIndex) {
                            sLo = sMid;
                        } else {
                            sHi = sMid;
                        }
                    }
                    uint matBase = lightData.values[lookupBase + sLo * 2u];
                    uint sectionIdx = lightData.values[lookupBase + sLo * 2u + 1u];
                    uint sm = lightData.values[4] + sectionIdx * 16u;
                    uint triCount = lightData.values[sm + 13u];
                    if (triangleIndex >= matBase && triangleIndex < matBase + triCount) {
                        uint localTri = triangleIndex - matBase;
                        uint localBase = lightData.values[sm + 7u];
                        uint localNodeCount = lightData.values[localBase];
                        uint localEmitterCount = lightData.values[sm + 11u];
                        uint sortedTriOff = localBase + 4u + localNodeCount * 10u + localEmitterCount * 17u;
                        uint tLo = 0u;
                        uint tHi = localEmitterCount;
                        while (tLo < tHi) {
                            uint tMid = (tLo + tHi) >> 1u;
                            uint candidate = lightData.values[sortedTriOff + tMid];
                            if (candidate == localTri) {
                                uint packedLocal = lightData.values[sortedTriOff + localEmitterCount + tMid];
                                pathEmitterIndex = (sectionIdx << 16u) | packedLocal;
                                break;
                            } else if (candidate < localTri) {
                                tLo = tMid + 1u;
                            } else {
                                tHi = tMid;
                            }
                        }
                    }
                }
            }
            """;
    static final String SHADOW_MISS_SHADER = """
            #version 460
            #extension GL_EXT_ray_tracing : require
            struct ShadowPayload {
                vec3 transmittance;
                uint dynamicOccluder;
                uint excludeDynamic;
            };
            layout(location = 1) rayPayloadInEXT ShadowPayload shadowPayload;
            #define shadowTransmittance shadowPayload.transmittance
            #define shadowDynamicOccluder shadowPayload.dynamicOccluder
            #define shadowExcludeDynamic shadowPayload.excludeDynamic
            void main() {
                // The raygen stage initializes this payload before every shadow query. Do not reset
                // it here: ignored transparent any-hit intersections have already accumulated their
                // RGB filters, and the miss shader must preserve that result.
            }
            """;
    static final String SHADOW_CLOSEST_HIT_SHADER = """
            #version 460
            #extension GL_EXT_ray_tracing : require
            struct ShadowPayload {
                vec3 transmittance;
                uint dynamicOccluder;
                uint excludeDynamic;
            };
            layout(location = 1) rayPayloadInEXT ShadowPayload shadowPayload;
            #define shadowTransmittance shadowPayload.transmittance
            #define shadowDynamicOccluder shadowPayload.dynamicOccluder
            #define shadowExcludeDynamic shadowPayload.excludeDynamic
            void main() { shadowTransmittance = vec3(0.0); }
            """;
    static final String ANY_HIT_SHADER = """
            #version 460
            #extension GL_EXT_ray_tracing : require
            #extension GL_EXT_buffer_reference : require
            #extension GL_EXT_buffer_reference2 : require
            #extension GL_ARB_gpu_shader_int64 : require
            const uint RTEST_DYN_PLACEHOLDER_OFFSET = """ + (RayTracingDynamicInstances.DYNAMIC_PLACEHOLDER_TRIANGLES + RayTracingDynamicInstances.DYNAMIC_ITEM_MATERIAL_TRIANGLES) + "u;\n" + """
    """ + RayTracingShaderCommon.PLAYER_SKIN_FUNCTIONS + """
            layout(buffer_reference, std430) readonly buffer MaterialRef { uvec4 entries[]; };
            layout(set = 0, binding = 3, std430) readonly buffer Materials { vec4 entries[]; } materials;
            layout(set = 0, binding = 46, std430) readonly buffer MaterialPalette { uvec4 entries[]; } materialPalette;
            layout(set = 0, binding = 47, std430) readonly buffer SectionMaterialAddresses { uint64_t addrs[]; } sectionMaterialAddresses;
            layout(set = 0, binding = 2, std140) uniform Camera {
                vec4 origin;
                vec4 forward;
                vec4 right;
                vec4 up;
                vec4 parameters;
                vec4 sun;
                vec4 settings;
                vec4 environment;
                vec4 random;
                vec4 previousOrigin;
                vec4 previousForward;
                vec4 previousRight;
                vec4 previousUp;
                vec4 previousParameters;
                vec4 jitter;
                vec4 environmentState;
                vec4 dynamicParameters;
                vec4 pbrSettings;
                vec4 pbrParallaxSettings;
                vec4 flashlightOrigin;
                vec4 flashlightDirection;
                vec4 flashlightColor;
            } camera;
            layout(set = 0, binding = 4) uniform sampler2D blockAtlas;
            // Primary rays only need the alpha test; their Closest Hit shader handles
            // transmission and refraction normally.
            struct PathPayload {
                vec4 position;
                vec4 normal;
                vec4 baseColorRoughness;
                vec4 material;
                vec4 opticalLighting;
                vec4 localPosition;
                uint dynamicSlot;
                uint emitterIndex;
            };
            layout(location = 0) rayPayloadInEXT PathPayload pathPayload;
            hitAttributeEXT vec2 barycentrics;
            const float ALPHA_CUTOFF = 0.5;
            void main() {
                uint ahDynamicStart = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                uint ahStaticEnd = ahDynamicStart > RTEST_DYN_PLACEHOLDER_OFFSET
                    ? ahDynamicStart - RTEST_DYN_PLACEHOLDER_OFFSET : 0u;
                bool ahIsStatic = uint(gl_InstanceCustomIndexEXT) < ahStaticEnd;
                vec4 tint;
                vec4 uv01;
                vec4 uv2;
                vec4 surface;
                vec4 optical;
                if (ahIsStatic) {
                    uint64_t ahRawAddr = sectionMaterialAddresses.addrs[uint(gl_InstanceID)];
                    uint64_t ahBaseAddr = ahRawAddr & ~1ul;
                    uint ahLocalTri = uint(gl_PrimitiveID);
                    if (gl_GeometryIndexEXT != 0) {
                        ahLocalTri += MaterialRef(ahBaseAddr - 16ul).entries[0].x;
                    }
                    MaterialRef ahMatRef = MaterialRef(ahBaseAddr);
                    uvec4 mat0;
                    uvec4 mat1;
                    if ((ahRawAddr & 1ul) != 0ul) {
                        uvec4 cmat = ahMatRef.entries[ahLocalTri];
                        vec2 c0 = unpackUnorm2x16(cmat.x);
                        vec2 c1 = unpackUnorm2x16(cmat.y);
                        vec2 c2 = unpackUnorm2x16(cmat.z);
                        mat0 = uvec4(floatBitsToUint(c0.x), floatBitsToUint(c0.y),
                                     floatBitsToUint(c1.x), floatBitsToUint(c1.y));
                        mat1 = uvec4(floatBitsToUint(c2.x), floatBitsToUint(c2.y),
                                     materialPalette.entries[cmat.w * 5u + 4u].z, cmat.w);
                    } else {
                        uint ahLocalBase = ahLocalTri * 2u;
                        mat0 = ahMatRef.entries[ahLocalBase];
                        mat1 = ahMatRef.entries[ahLocalBase + 1u];
                    }
                    uint palBase = mat1.w * 5u;
                    vec4 pal1 = uintBitsToFloat(materialPalette.entries[palBase + 1u]);
                    vec4 pal3 = uintBitsToFloat(materialPalette.entries[palBase + 3u]);
                    vec4 pal4 = uintBitsToFloat(materialPalette.entries[palBase + 4u]);
                    tint = unpackUnorm4x8(mat1.z);
                    uv01 = uintBitsToFloat(mat0);
                    uv2 = vec4(uintBitsToFloat(mat1.xy), pal1.xy);
                    surface = vec4(uintBitsToFloat(materialPalette.entries[palBase + 2u].zw), pal3.xy);
                    optical = vec4(pal3.zw, pal4.xy);
                } else {
                    uint ahDynBase = (uint(gl_InstanceCustomIndexEXT) - ahStaticEnd + uint(gl_PrimitiveID)) * 7u;
                    tint = materials.entries[ahDynBase];
                    uv01 = materials.entries[ahDynBase + 2u];
                    uv2 = materials.entries[ahDynBase + 3u];
                    surface = materials.entries[ahDynBase + 5u];
                    optical = materials.entries[ahDynBase + 6u];
                }
                // Ordinary opaque/transmissive hits have no alpha coverage work here.
                // Closest-hit owns their shading; preserve cutout point sampling below.
                if (uv2.z <= 0.5) {
                    if (uv2.w > 0.5 && surface.w > 1.0) {
                        vec2 transUv = uv01.xy * (1.0 - barycentrics.x - barycentrics.y)
                            + uv01.zw * barycentrics.x + uv2.xy * barycentrics.y;
                        float alpha;
                        if (uv2.w > 1.5) {
                            alpha = samplePlayerSkin(transUv, optical.x).a * tint.a;
                        } else {
                            vec2 triMinUv = min(min(uv01.xy, uv01.zw), uv2.xy);
                            vec2 triMaxUv = max(max(uv01.xy, uv01.zw), uv2.xy);
                            ivec2 atlasDims = textureSize(blockAtlas, 0);
                            vec2 texelEps = vec2(0.0625) / vec2(atlasDims);
                            if (triMaxUv.x > triMinUv.x + texelEps.x) transUv.x = clamp(transUv.x, triMinUv.x, triMaxUv.x - texelEps.x);
                            if (triMaxUv.y > triMinUv.y + texelEps.y) transUv.y = clamp(transUv.y, triMinUv.y, triMaxUv.y - texelEps.y);
                            alpha = texelFetch(blockAtlas, materialCutoutTexel(transUv, atlasDims), 0).a * tint.a;
                        }
                        if (alpha <= 0.001) ignoreIntersectionEXT;
                    }
                    return;
                }
                if (uv2.w <= 0.5) {
                    return;
                }
                vec2 uv = uv01.xy * (1.0 - barycentrics.x - barycentrics.y)
                    + uv01.zw * barycentrics.x
                    + uv2.xy * barycentrics.y;
                if (uv2.z > 1.5 && uv2.z < 2.5) uv = fract(uv);
                if (uv2.w <= 1.5 && uv2.z <= 1.5) {
                    vec2 triMinUv = min(min(uv01.xy, uv01.zw), uv2.xy);
                    vec2 triMaxUv = max(max(uv01.xy, uv01.zw), uv2.xy);
                    vec2 texelEps = vec2(0.0625) / vec2(textureSize(blockAtlas, 0));
                    if (triMaxUv.x > triMinUv.x + texelEps.x) uv.x = clamp(uv.x, triMinUv.x, triMaxUv.x - texelEps.x);
                    if (triMaxUv.y > triMinUv.y + texelEps.y) uv.y = clamp(uv.y, triMinUv.y, triMaxUv.y - texelEps.y);
                }
                vec4 textureSample = uv2.w > 1.5
                    ? (uv2.z > 0.5 ? samplePlayerSkinCutout(uv, optical.x)
                        : samplePlayerSkin(uv, optical.x))
                    : (uv2.z > 0.5
                        ? texelFetch(blockAtlas, materialCutoutTexel(uv, textureSize(blockAtlas, 0)), 0)
                        : textureLod(blockAtlas, uv, 0.0));
                if (uv2.z > 2.5) textureSample = vec4(vec3(1.0), textureSample.r);
                if (uv2.z > 0.5 && textureSample.a < ALPHA_CUTOFF) {
                    ignoreIntersectionEXT;
                }
            }
            """;
    static final String SHADOW_ANY_HIT_SHADER = """
            #version 460
            #extension GL_EXT_ray_tracing : require
            #extension GL_EXT_buffer_reference : require
            #extension GL_EXT_buffer_reference2 : require
            #extension GL_ARB_gpu_shader_int64 : require
            const uint RTEST_DYN_PLACEHOLDER_OFFSET = """ + (RayTracingDynamicInstances.DYNAMIC_PLACEHOLDER_TRIANGLES + RayTracingDynamicInstances.DYNAMIC_ITEM_MATERIAL_TRIANGLES) + "u;\n" + """
    """ + RayTracingShaderCommon.PLAYER_SKIN_FUNCTIONS + """
            layout(set = 0, binding = 2, std140) uniform Camera {
                vec4 origin;
                vec4 forward;
                vec4 right;
                vec4 up;
                vec4 parameters;
                vec4 sun;
                vec4 settings;
                vec4 environment;
                vec4 random;
                vec4 previousOrigin;
                vec4 previousForward;
                vec4 previousRight;
                vec4 previousUp;
                vec4 previousParameters;
                vec4 jitter;
                vec4 environmentState;
                vec4 dynamicParameters;
                vec4 pbrSettings;
                vec4 pbrParallaxSettings;
                vec4 flashlightOrigin;
                vec4 flashlightDirection;
                vec4 flashlightColor;
            } camera;
            layout(buffer_reference, std430) readonly buffer MaterialRef { uvec4 entries[]; };
            layout(set = 0, binding = 3, std430) readonly buffer Materials { vec4 entries[]; } materials;
            layout(set = 0, binding = 46, std430) readonly buffer MaterialPalette { uvec4 entries[]; } materialPalette;
            layout(set = 0, binding = 47, std430) readonly buffer SectionMaterialAddresses { uint64_t addrs[]; } sectionMaterialAddresses;
            layout(set = 0, binding = 4) uniform sampler2D blockAtlas;
            hitAttributeEXT vec2 barycentrics;
            struct ShadowPayload {
                vec3 transmittance;
                uint dynamicOccluder;
                uint excludeDynamic;
            };
            layout(location = 1) rayPayloadInEXT ShadowPayload shadowPayload;
            #define shadowTransmittance shadowPayload.transmittance
            #define shadowDynamicOccluder shadowPayload.dynamicOccluder
            #define shadowExcludeDynamic shadowPayload.excludeDynamic
            const float ALPHA_CUTOFF = 0.5;
            float materialDecodeSrgbChannel(float encoded) {
                return encoded <= 0.04045
                    ? encoded / 12.92
                    : pow((encoded + 0.055) / 1.055, 2.4);
            }
            vec3 materialDecodeSrgb(vec3 encoded) {
                return vec3(
                    materialDecodeSrgbChannel(encoded.r),
                    materialDecodeSrgbChannel(encoded.g),
                    materialDecodeSrgbChannel(encoded.b));
            }
            vec3 materialLinearSrgbToWorking(vec3 color) {
                return vec3(
                    dot(vec3(0.6274039, 0.3292830, 0.0433131), color),
                    dot(vec3(0.0690973, 0.9195404, 0.0113623), color),
                    dot(vec3(0.0163914, 0.0880133, 0.8955953), color));
            }
            vec3 materialTransmissionColor(vec3 baseColor, float opacity, float ior) {
                if (ior < 1.4) return mix(vec3(1.0), baseColor, opacity);
                float peak = max(baseColor.r, max(baseColor.g, baseColor.b));
                vec3 filterColor = peak > 1.0e-6 ? baseColor / peak : vec3(1.0);
                return mix(vec3(1.0), filterColor, mix(0.75, 1.0, opacity));
            }
            void main() {
                uint dynamicBoundary = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                if (shadowExcludeDynamic != 0u && uint(gl_InstanceCustomIndexEXT) >= dynamicBoundary) {
                    ignoreIntersectionEXT;
                    return;
                }
                uint shStaticEnd = dynamicBoundary > RTEST_DYN_PLACEHOLDER_OFFSET
                    ? dynamicBoundary - RTEST_DYN_PLACEHOLDER_OFFSET : 0u;
                bool shIsStatic = uint(gl_InstanceCustomIndexEXT) < shStaticEnd;
                vec4 tint;
                vec4 uv01;
                vec4 uv2;
                vec4 surface;
                vec4 optical;
                if (shIsStatic) {
                    uint64_t shRawAddr = sectionMaterialAddresses.addrs[uint(gl_InstanceID)];
                    uint64_t shBaseAddr = shRawAddr & ~1ul;
                    uint shLocalTri = uint(gl_PrimitiveID);
                    if (gl_GeometryIndexEXT != 0) {
                        shLocalTri += MaterialRef(shBaseAddr - 16ul).entries[0].x;
                    }
                    MaterialRef shMatRef = MaterialRef(shBaseAddr);
                    uvec4 mat0;
                    uvec4 mat1;
                    if ((shRawAddr & 1ul) != 0ul) {
                        uvec4 cmat = shMatRef.entries[shLocalTri];
                        vec2 c0 = unpackUnorm2x16(cmat.x);
                        vec2 c1 = unpackUnorm2x16(cmat.y);
                        vec2 c2 = unpackUnorm2x16(cmat.z);
                        mat0 = uvec4(floatBitsToUint(c0.x), floatBitsToUint(c0.y),
                                     floatBitsToUint(c1.x), floatBitsToUint(c1.y));
                        mat1 = uvec4(floatBitsToUint(c2.x), floatBitsToUint(c2.y),
                                     materialPalette.entries[cmat.w * 5u + 4u].z, cmat.w);
                    } else {
                        uint shLocalBase = shLocalTri * 2u;
                        mat0 = shMatRef.entries[shLocalBase];
                        mat1 = shMatRef.entries[shLocalBase + 1u];
                    }
                    uint palBase = mat1.w * 5u;
                    vec4 pal1 = uintBitsToFloat(materialPalette.entries[palBase + 1u]);
                    vec4 pal3 = uintBitsToFloat(materialPalette.entries[palBase + 3u]);
                    vec4 pal4 = uintBitsToFloat(materialPalette.entries[palBase + 4u]);
                    tint = unpackUnorm4x8(mat1.z);
                    uv01 = uintBitsToFloat(mat0);
                    uv2 = vec4(uintBitsToFloat(mat1.xy), pal1.xy);
                    surface = vec4(uintBitsToFloat(materialPalette.entries[palBase + 2u].zw), pal3.xy);
                    optical = vec4(pal3.zw, pal4.xy);
                } else {
                    uint shDynBase = (uint(gl_InstanceCustomIndexEXT) - shStaticEnd + uint(gl_PrimitiveID)) * 7u;
                    tint = materials.entries[shDynBase];
                    uv01 = materials.entries[shDynBase + 2u];
                    uv2 = materials.entries[shDynBase + 3u];
                    surface = materials.entries[shDynBase + 5u];
                    optical = materials.entries[shDynBase + 6u];
                }
                bool transmissive = surface.w > 1.0 || optical.w > 1.001;
                if (uv2.z <= 0.5 && !transmissive) {
                    // Accept without UV reconstruction/texture reads. Shadow closest-hit zeros T.
                    uint dynamicStart = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                    if (uint(gl_InstanceCustomIndexEXT) >= dynamicStart) shadowDynamicOccluder = 1u;
                    return;
                }
                if (uv2.w <= 0.5 && !transmissive) {
                    uint dynamicStart = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                    if (uint(gl_InstanceCustomIndexEXT) >= dynamicStart) shadowDynamicOccluder = 1u;
                    return;
                }
                vec4 textureSample = vec4(1.0);
                if (uv2.w > 0.5) {
                    vec2 uv = uv01.xy * (1.0 - barycentrics.x - barycentrics.y)
                        + uv01.zw * barycentrics.x
                        + uv2.xy * barycentrics.y;
                    if (uv2.z > 1.5 && uv2.z < 2.5) uv = fract(uv);
                    if (uv2.w <= 1.5 && uv2.z <= 1.5) {
                        vec2 triMinUv = min(min(uv01.xy, uv01.zw), uv2.xy);
                        vec2 triMaxUv = max(max(uv01.xy, uv01.zw), uv2.xy);
                        vec2 texelEps = vec2(0.0625) / vec2(textureSize(blockAtlas, 0));
                        if (triMaxUv.x > triMinUv.x + texelEps.x) uv.x = clamp(uv.x, triMinUv.x, triMaxUv.x - texelEps.x);
                        if (triMaxUv.y > triMinUv.y + texelEps.y) uv.y = clamp(uv.y, triMinUv.y, triMaxUv.y - texelEps.y);
                    }
                    textureSample = uv2.w > 1.5
                        ? (uv2.z > 0.5 ? samplePlayerSkinCutout(uv, optical.x)
                            : samplePlayerSkin(uv, optical.x))
                        : (uv2.z > 0.5 || transmissive
                            ? texelFetch(blockAtlas, materialCutoutTexel(uv, textureSize(blockAtlas, 0)), 0)
                            : textureLod(blockAtlas, uv, 0.0));
                    if (uv2.z > 2.5) textureSample = vec4(vec3(1.0), textureSample.r);
                    if (uv2.z > 0.5 && textureSample.a < ALPHA_CUTOFF) {
                        ignoreIntersectionEXT;
                        return;
                    }
                    if (transmissive && uv2.z <= 0.5 && textureSample.a * tint.a <= 0.001) {
                        ignoreIntersectionEXT;
                        return;
                    }
                }

                uint dynamicStart = uint(max(camera.dynamicParameters.x, 0.0) + 0.5);
                if (uint(gl_InstanceCustomIndexEXT) >= dynamicStart) {
                    shadowDynamicOccluder = 1u;
                }

                // Continue through transmissive surfaces while carrying their RGB filter. An
                // opaque hit is accepted by Shadow Closest Hit, which writes vec3(0). Applying
                // half the absorption per interface approximates the two faces of a thin pane.
                if (transmissive) {
                vec3 baseColor = uv2.w > 0.5
                        ? materialLinearSrgbToWorking(materialDecodeSrgb(textureSample.rgb)
                            * materialDecodeSrgb(tint.rgb))
                        : tint.rgb;
                    float transmissionOpacity = clamp(
                        (uv2.w > 0.5 ? textureSample.a : 1.0) * tint.a, 0.0, 1.0);
                    vec3 transmissionFilter = materialTransmissionColor(
                        baseColor, transmissionOpacity, optical.w);
                    transmissionFilter = clamp(transmissionFilter, vec3(0.01), vec3(1.0));
                    transmissionFilter *= exp(-max(uv2.w > 1.5 ? vec3(0.0) : optical.xyz, vec3(0.0)) * 0.5);
                    shadowTransmittance *= transmissionFilter;
                    ignoreIntersectionEXT;
                }
            }
            """;
}
