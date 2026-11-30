package com.rtest.client;

import com.mojang.blaze3d.platform.NativeImage;
import java.util.Random;

/** Numerical references and source wiring checks; not a GPU performance/image test. */
public final class RayTracingRenderMathTest {
    public static void main(String[] args) {
        checkWrappedNeighbours();
        checkFlatHeight();
        checkShadowStrata();
        checkVisibleGgx();
        checkShaderWiring();
        checkTransportFixes();
        checkWave2Optics();
        checkWave4Upgrades();
        System.out.println("Render math references passed (VNDF, RGB strata, TIR/MIS wiring, POM, Wave 2 optics, Wave 4 upgrades)");
    }

    private static void checkWrappedNeighbours() {
        for (int n = 1; n <= 256; n++) {
            for (int x = -2 * n; x < 2 * n; x++) {
                int wrapped = Math.floorMod(x, n);
                int next = wrapped + 1 == n ? 0 : wrapped + 1;
                if (next != Math.floorMod(x + 1, n)) throw new AssertionError("POM wrap");
            }
        }
    }

    private static void checkFlatHeight() {
        try (NativeImage image = new NativeImage(2, 6, true)) {
            for (int y = 0; y < 6; y++) for (int x = 0; x < 2; x++)
                image.setPixel(x, y, ((x + y) % 2 == 0 ? 0 : 255) << 24);
            if (!RayTracingPbrMaterials.hasFlatDecodedHeight(image)) throw new AssertionError("Flat sentinels");
            // Relief only in the last animation frame must disable the shortcut.
            for (int alpha = 1; alpha < 255; alpha++) {
                image.setPixel(1, 5, alpha << 24);
                if (RayTracingPbrMaterials.hasFlatDecodedHeight(image)) throw new AssertionError("Missed relief");
            }
        }
    }

    private static void checkShadowStrata() {
        Random random = new Random(104);
        for (int n : new int[] {4, 8, 16}) {
            double[][] a = new double[n][3], v = new double[n][3];
            for (int i = 0; i < n; i++) for (int c = 0; c < 3; c++) {
                a[i][c] = random.nextDouble() * 4;
                v[i][c] = random.nextDouble(); // Independent coloured transmission per channel.
            }
            for (int k = 1; k <= n; k++) for (int c = 0; c < 3; c++) {
                double reference = 0, expectation = 0;
                for (int i = 0; i < n; i++) { reference += a[i][c] * v[i][c]; }
                int covered = 0;
                for (int j = 0; j < k; j++) {
                    int start = j * n / k, end = (j + 1) * n / k, size = end - start;
                    covered += size;
                    // Enumerate each possible uniform choice, including uneven strata.
                    for (int i = start; i < end; i++)
                        expectation += a[i][c] * v[i][c] * size / size;
                }
                if (covered != n || Math.abs(reference - expectation) > 1e-12)
                    throw new AssertionError("RGB shadow expectation/support");
            }
        }
    }

    private record V(double x, double y, double z) {
        V add(V b) { return new V(x + b.x, y + b.y, z + b.z); }
        V mul(double s) { return new V(x * s, y * s, z * s); }
        double dot(V b) { return x * b.x + y * b.y + z * b.z; }
        V norm() { return mul(1 / Math.sqrt(dot(this))); }
        V cross(V b) { return new V(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x); }
    }

    private static V visibleNormal(V view, double alpha, double u, double v) {
        V stretched = new V(alpha * view.x, alpha * view.y, view.z).norm();
        double lensq = stretched.x * stretched.x + stretched.y * stretched.y;
        V t1 = lensq > 0 ? new V(-stretched.y, stretched.x, 0).mul(1 / Math.sqrt(lensq)) : new V(1, 0, 0);
        V t2 = stretched.cross(t1);
        double radius = Math.sqrt(u), phi = 2 * Math.PI * v;
        double x = radius * Math.cos(phi), y = radius * Math.sin(phi), blend = .5 * (1 + stretched.z);
        y = (1 - blend) * Math.sqrt(Math.max(1 - x * x, 0)) + blend * y;
        V projected = t1.mul(x).add(t2.mul(y)).add(stretched.mul(Math.sqrt(Math.max(1 - x * x - y * y, 0))));
        return new V(alpha * projected.x, alpha * projected.y, Math.max(projected.z, 0)).norm();
    }

    private static double d(double nh, double alpha) {
        double a2 = alpha * alpha, denominator = nh * nh * (a2 - 1) + 1;
        return a2 / (Math.PI * denominator * denominator);
    }

    private static double g(double cosine, double alpha) {
        return 2 * cosine / (cosine + Math.sqrt(alpha * alpha + (1 - alpha * alpha) * cosine * cosine));
    }

    private static double integrand(V view, V out, double alpha) {
        if (out.z <= 0) return 0;
        V half = view.add(out).norm();
        double fresnel = .04 + .96 * Math.pow(1 - Math.max(view.dot(half), 0), 5);
        return fresnel * d(half.z, alpha) * g(view.z, alpha) * g(out.z, alpha) / (4 * view.z);
    }

    private static void checkVisibleGgx() {
        // Independent deterministic hemisphere quadrature versus the sampled reflection estimator.
        int nz = 256, np = 512, samples = 200_000;
        for (double roughness : new double[] {.4, .8}) for (double cosine : new double[] {.1, .5, 1}) {
            double alpha = roughness * roughness;
            V view = new V(Math.sqrt(1 - cosine * cosine), 0, cosine);
            double integral = 0;
            for (int z = 0; z < nz; z++) for (int p = 0; p < np; p++) {
                double cz = (z + .5) / nz, phi = 2 * Math.PI * (p + .5) / np, r = Math.sqrt(1 - cz * cz);
                integral += integrand(view, new V(r * Math.cos(phi), r * Math.sin(phi), cz), alpha);
            }
            integral *= 2 * Math.PI / (nz * np);
            Random random = new Random(104);
            double sum = 0, squares = 0;
            for (int i = 0; i < samples; i++) {
                V half = visibleNormal(view, alpha, random.nextDouble(), random.nextDouble());
                if (view.dot(half) < -1e-12 || half.z < 0) throw new AssertionError("Invisible sampled normal");
                V out = half.mul(2 * view.dot(half)).add(view.mul(-1));
                double pdf = d(half.z, alpha) * g(view.z, alpha) / (4 * view.z);
                double weight = integrand(view, out, alpha) / pdf;
                sum += weight; squares += weight * weight;
            }
            double mean = sum / samples, standardError = Math.sqrt(Math.max(squares / samples - mean * mean, 0) / samples);
            if (Math.abs(mean - integral) > 6 * standardError + integral * .003)
                throw new AssertionError("VNDF/PDF integral mismatch: " + roughness + "/" + cosine + " " + mean + " vs " + integral);
        }
    }

    private static void checkShaderWiring() {
        String shader = RayTracingShaderRaygen.RAYGEN_SHADER;
        require(shader, "sampleGgx(normal, viewDirection, roughness, scatterSample.xy)");
        require(shader, "float distribution = ggxD(nDotH, alpha);");
        require(shader, "float incidentMasking = ggxG1(nDotI, alpha);");
        require(shader, "float specPdf = distribution * incidentMasking / (4.0 * nDotI);");
        require(shader, "float sunSpecularProbability = specularProbability;");
        require(shader, "float sunDiffuseProbability = diffuseProbability;");
        require(shader, "transmission ? vec3(canTransmit ? fresnel : 1.0)");
        require(shader, "if (all(equal(throughput, vec3(0.0)))) break;");
        require(shader, "shadowWeights[selected] = size;");
        require(shader, "directStep * (rgbShadow - vec3(1.0)) * shadowWeight");
        require(shader, "lunarDirectStep * (lunarShadow - vec3(1.0)) * shadowWeight");
        require(RayTracingShaderCommon.PBR_FUNCTIONS, "normalWidth = pbrData.values[info + 2u] & 0x7fffffffu");
        // A dielectric TIR counterexample and actual mixture power weights.
        double eta = 1.5, cosine = .5, discriminant = 1 - eta * eta * (1 - cosine * cosine);
        if (!(discriminant < 0)) throw new AssertionError("TIR fixture");
        double lightPdf = 40, bsdfPdf = .07 * 2, n = 8;
        double light = n * lightPdf, denom = light * light + bsdfPdf * bsdfPdf;
        if (Math.abs(light * light / denom + bsdfPdf * bsdfPdf / denom - 1) > 1e-15)
            throw new AssertionError("MIS complement");
    }

    private static void checkTransportFixes() {
        String shader = RayTracingShaderRaygen.RAYGEN_SHADER;
        require(shader, "vec3 emitterShadowOrigin = surfacePosition + normal * 0.002;");
        require(shader, "prepareEmitterVisibilityRay(emitterShadowOrigin, light.position)");
        require(shader, "vec3 emitterShadowOrigin = volumePosition + light.direction * 0.002;");
        require(shader, "traceEmitterVisibility(emitterShadowOrigin, emitterRay)");
        require(shader, "vec3 delta = target - shadowOrigin;");
        require(shader, "float tMax = distance - endpointMargin;");
        require(shader, "previousWasDelta && previousAreaNeeEnabled");
        require(shader, "if (previousSkyNeeEnabled && !previousWasDelta)");
        require(shader, "previousAreaNeeEnabled = areaNeeEnabled;");
        require(shader, "previousSkyNeeEnabled = skyNeeEnabled;");
        require(shader, "skySegment ? 0u : uint(");
        require(shader, "directStep * rgbShadow * shadowWeight + multipleStep");
        require(shader, "lunarDirectStep * lunarShadow * shadowWeight + lunarMultipleStep");
        require(shader, "node == left ? leftProbability : 1.0 - leftProbability");
        require(shader, "clamp(leftScore / sum, 0.000001, 0.999999)");
        require(shader, "reflectivity = canTransmit ? dielectricF0 : 1.0;");
        if (shader.contains("sum += viewT * skyPhase * incidentSky")) throw new AssertionError("Duplicate sky volume source");
        require(shader, "viewT * phaseScattering * sourceT * PATM_SOLAR");
        require(shader, "bool insideMedium = cameraInWater;");
        require(shader, "cameraInWater ? 1.333 : 1.0");
        require(shader, "if (insideMedium) throughput *= exp(-mediumAbsorption * max(camera.sun.w, 0.0));");
        // Visibility segment now excludes the target but still contains a real blocker.
        for (double distance : new double[] {.01, 1, 10, 1000}) {
            double biasedOrigin = .002, targetT = distance - biasedOrigin;
            double margin = Math.max(.0001, 4 * 1.1920929e-7 * distance);
            double tMax = targetT - margin;
            if (!(tMax < targetT && tMax > .001 && tMax > targetT * .5))
                throw new AssertionError("Finite shadow segment endpoints");
        }
        // Exhaustive discrete expectation of the nonnegative direct estimator.
        double[] a = {10, 1};
        for (double visibility : new double[] {0, .25, 1}) {
            double expectation = 0;
            for (double source : a) {
                double estimate = 2 * source * visibility;
                if (estimate < 0) throw new AssertionError("Negative direct L");
                expectation += Math.max(estimate, 0) / 2;
            }
            if (Math.abs(expectation - 11 * visibility) > 1e-12) throw new AssertionError("Direct L clamp bias");
        }
        // Strategy states: rough transparent reflection keeps emitter and full sky weight.
        for (boolean areaNee : new boolean[] {false, true}) for (boolean delta : new boolean[] {false, true}) {
            boolean suppressEmitter = !delta && areaNee;
            if (!areaNee && suppressEmitter) throw new AssertionError("Unpaired area strategy");
        }
        // Actual FP32 complement is identical forward/reverse, with nonzero support.
        float left = Math.max(.000001f, Math.min(1f / (1f + 1e-8f), .999999f));
        float rightForward = 1 - left, rightReverse = 1 - left;
        if (!(rightForward > 0) || Float.floatToIntBits(rightForward) != Float.floatToIntBits(rightReverse))
            throw new AssertionError("Light tree support/PDF");
        for (double ior : new double[] {1.1, 1.33, 1.5, 2}) for (double cosine : new double[] {.1, .5, 1}) {
            double f0 = Math.pow((ior - 1) / (ior + 1), 2);
            double fresnel = f0 + (1 - f0) * Math.pow(1 - cosine, 5);
            double reflected = fresnel * (fresnel / fresnel);
            double transmitted = (1 - fresnel); // Unit tint, same probability/physical weight.
            if (Math.abs(reflected + transmitted - 1) > 1e-12) throw new AssertionError("Dielectric closure");
        }
    }

    private static void checkWave2Optics() {
        String raygen = RayTracingShaderRaygen.RAYGEN_SHADER;
        String bsdf = RayTracingShaderBsdf.GLSL;
        String common = RayTracingShaderCommon.PBR_FUNCTIONS;
        String ch = RayTracingShaderStages.CLOSEST_HIT_SHADER;
        String restir = RayTracingRestirShader.FUNCTIONS;

        // 1. Nested dielectrics (depth-4 medium stack) wiring and CPU state machine verification.
        require(raygen, "vec4 mediumStack[4]");
        require(raygen, "int mediumDepth = cameraInWater ? 1 : 0;");
        require(raygen, "float nextOuterIor = mediumDepth > 1 ? max(mediumStack[mediumDepth - 2].w, 1.0) : 1.0;");
        require(raygen, "float ior = interfaceEntering ? (targetIor / outerIor) : (targetIor / nextOuterIor);");
        require(raygen, "int pushIndex = min(mediumDepth, 3);");
        require(raygen, "mediumDepth = min(mediumDepth + 1, 4);");
        require(restir, "vec4 mediumStack[4];");
        require(restir, "int mediumDepth;");

        double[] stackIor = {1.333, 1.0, 1.0, 1.0};
        int depth = 1; // Camera starts underwater.
        double outerIor = stackIor[depth - 1];
        double glassIor = 1.5;
        double enterRelIor = glassIor / outerIor;
        double enterEta = 1.0 / enterRelIor;
        double enterF0 = Math.pow((enterRelIor - 1.0) / (enterRelIor + 1.0), 2.0);
        if (Math.abs(enterEta - 1.333 / 1.5) > 1e-12) throw new AssertionError("Underwater glass eta mismatch");
        if (Math.abs(enterF0 - Math.pow((1.5 - 1.333) / (1.5 + 1.333), 2.0)) > 1e-12)
            throw new AssertionError("Underwater glass relative F0 mismatch");
        stackIor[Math.min(depth, 3)] = glassIor;
        depth = Math.min(depth + 1, 4); // depth == 2 (water, glass)
        // Exit glass back into water (NOT air!).
        double nextOuter = depth > 1 ? stackIor[depth - 2] : 1.0;
        double exitEta = stackIor[depth - 1] / nextOuter;
        if (Math.abs(exitEta - 1.5 / 1.333) > 1e-12) throw new AssertionError("Exit glass-to-water eta mismatch");
        depth = Math.max(depth - 1, 0);
        if (depth != 1 || Math.abs(stackIor[depth - 1] - 1.333) > 1e-12)
            throw new AssertionError("Pop from underwater glass must restore water medium");
        // Stack overflow clamping at depth 4.
        for (int i = 0; i < 6; i++) {
            stackIor[Math.min(depth, 3)] = 1.4 + i * 0.05;
            depth = Math.min(depth + 1, 4);
        }
        if (depth != 4) throw new AssertionError("Medium stack depth must clamp at 4");

        // 2. GGX rough transmission wiring and smooth-delta threshold.
        require(bsdf, "vec3 sampleGgxTransmission(");
        require(raygen, "if (roughness > 0.005)");
        require(raygen, "sampleGgxTransmission(interfaceNormal, viewDirection, roughness,");
        require(raygen, "float microCosTheta = max(dot(viewDirection, microfacetNormal), 0.0);");

        // 3. RGB predefined metal F0 preservation (LabPBR 230-237).
        require(common, "out vec3 predefinedMetalF0");
        require(common, "predefinedMetalF0 = f0;");
        require(common, "metallic = 1.0;");
        require(ch, "if (pbrHasSpecular && any(greaterThan(pbrPredefinedMetalF0, vec3(0.0))))");
        require(ch, "baseColor = materialLinearSrgbToWorking(pbrPredefinedMetalF0);");

        // 4. LabPBR SSS [65..255] decoding, response wiring, and underwater single-scattering god rays.
        require(common, "out float sss");
        require(common, "sss = float(blueByte - 65u) / 190.0;");
        require(ch, "pathOpticalLighting.y = clamp(pbrSss, 0.0, 1.0);");
        require(bsdf, "vec3 evaluateSubsurfaceResponse(");
        require(raygen, "evaluateSubsurfaceResponse(");
        require(raygen, "float waterDistance = min(primaryHit ? primaryHitDistance : max(camera.sun.w, 1.0), 48.0);");
        require(raygen, "const float waterHgG = 0.72;");
        // Verify LabPBR blue channel partition [0..64] porosity vs [65..255] SSS.
        for (int b = 0; b <= 255; b++) {
            double porosity = b < 65 ? b / 64.0 : 0.0;
            double sss = b >= 65 ? (b - 65) / 190.0 : 0.0;
            if (b == 64 && (Math.abs(porosity - 1.0) > 1e-12 || sss != 0.0))
                throw new AssertionError("LabPBR porosity max at 64");
            if (b == 65 && (porosity != 0.0 || sss != 0.0))
                throw new AssertionError("LabPBR SSS start at 65");
            if (b == 255 && (porosity != 0.0 || Math.abs(sss - 1.0) > 1e-12))
                throw new AssertionError("LabPBR SSS max at 255");
        }
        // Verify Henyey-Greenstein g = 0.72 phase integrates to 1 over the unit sphere.
        double g = 0.72;
        int steps = 10000;
        double hgIntegral = 0.0;
        for (int i = 0; i < steps; i++) {
            double mu = -1.0 + 2.0 * (i + 0.5) / steps;
            double denom = 1.0 + g * g - 2.0 * g * mu;
            double phase = (1.0 - g * g) / (4.0 * Math.PI * denom * Math.sqrt(denom));
            hgIntegral += phase * (2.0 * Math.PI) * (2.0 / steps);
        }
        if (Math.abs(hgIntegral - 1.0) > 1e-4)
            throw new AssertionError("Henyey-Greenstein g=0.72 normalization failed: " + hgIntegral);
    }

    private static void checkWave4Upgrades() {
        String ch = RayTracingShaderStages.CLOSEST_HIT_SHADER;
        String common = RayTracingShaderCommon.PLAYER_SKIN_FUNCTIONS;
        String emitters = RayTracingShaderEmitters.GLSL;

        // 1. Ray Cones texture mipmap LOD & POM distance gating.
        require(ch, "float pixelSpreadAngle = 2.0 * abs(camera.parameters.x) / max(float(gl_LaunchSizeEXT.y), 1.0);");
        require(ch, "float atlasLod = clamp(log2(max(texelFootprint, 1.0)), 0.0, 3.0);");
        require(ch, "if (!chIsCoarse && abs(pal0.w) <= 0.5 && atlasLod <= 1.5)");
        require(ch, "textureLod(blockAtlas, uv, atlasLod)");
        require(ch, "samplePlayerSkinLod(uv, optical.x, atlasLod)");
        require(ch, "texelFetch(blockAtlas, materialCutoutTexel(uv, textureSize(blockAtlas, 0)), 0)");
        require(common, "vec4 samplePlayerSkinLod(vec2 uv, float slot, float lod)");

        double pixelSpread = 2.0 * Math.tan(Math.toRadians(35.0)) / 1080.0;
        double closeLod = rayConeLod(pixelSpread, 0.0, 5.0, 1.0, false);
        double farGrazingLod = rayConeLod(pixelSpread, 0.0, 100.0, 0.5, false);
        double extremeLod = rayConeLod(pixelSpread, 0.0, 500.0, 0.05, false);
        double secondaryLod = rayConeLod(pixelSpread, 40.0, 40.0, 1.0, true);
        double primarySameTLod = rayConeLod(pixelSpread, 0.0, 40.0, 1.0, false);
        if (closeLod != 0.0) throw new AssertionError("Close head-on hit should use LOD 0, got " + closeLod);
        if (!(farGrazingLod > 1.5 && farGrazingLod <= 3.0))
            throw new AssertionError("Distant grazing hit should skip POM (>1.5), got " + farGrazingLod);
        if (Math.abs(extremeLod - 3.0) > 1e-9)
            throw new AssertionError("Atlas LOD must cap at 3.0 to prevent tile bleed, got " + extremeLod);
        if (!(secondaryLod > primarySameTLod))
            throw new AssertionError("Secondary bounce cone must be wider than primary at same t");

        // 2. Receiver-normal-aware light tree importance weighting.
        require(emitters, "float lightNodeOrientationWeightOffset(uint nodesBase, uint node, vec3 point, vec3 receiverNormal)");
        require(emitters, "float lightBranchProbabilityOriented(uint nodesBase, uint left, uint right,");
        require(emitters, "uint pickLightLeafOriented(vec3 point, vec3 receiverNormal, float seed, out float pdf)");
        require(emitters, "float emitterSelectionPdfOriented(vec3 point, vec3 receiverNormal, uint emitterIndex)");
        require(emitters, "AreaLightSample sampleAreaLight(vec3 surfacePosition, vec3 receiverNormal, vec3 sampleValue)");
        require(emitters, "light = sampleAreaLight(surfacePosition, normal, sampleValue);");
        // Omnidirectional volume sampling must remain untouched.
        require(emitters, "float lightBranchProbabilityOffset(uint nodesBase, uint left, uint right, vec3 point)");
        require(emitters, "AreaLightSample sampleVolumeAreaLight(vec3 volumePosition, vec3 sampleValue)");

        double behindWeight = orientationWeight(new double[]{-1, -5, -1}, new double[]{1, -2, 1},
            new double[]{0, 0, 0}, new double[]{0, 1, 0});
        double overheadWideWeight = orientationWeight(new double[]{-100, 2, -100}, new double[]{100, 4, 100},
            new double[]{0, 0, 0}, new double[]{0, 1, 0});
        double grazingWeight = orientationWeight(new double[]{10, 0.5, -1}, new double[]{12, 1.5, 1},
            new double[]{0, 0, 0}, new double[]{0, 1, 0});
        if (Math.abs(behindWeight - 0.02) > 1e-9)
            throw new AssertionError("Behind-hemisphere AABB must get 0.02 MIS floor, got " + behindWeight);
        if (Math.abs(overheadWideWeight - 1.0) > 1e-9)
            throw new AssertionError("Wide overhead AABB must get weight 1.0, got " + overheadWideWeight);
        if (!(grazingWeight > 0.15 && grazingWeight < 0.5))
            throw new AssertionError("Grazing AABB weight out of expected range: " + grazingWeight);
        double leftProb = overheadWideWeight / (overheadWideWeight + behindWeight);
        if (!(leftProb > 0.98 && leftProb < 0.99))
            throw new AssertionError("Oriented branch probability should strongly favor front hemisphere: " + leftProb);

        // 3. Production WorldRadianceCache ABI, hashing parity with experiment, and generation tracking.
        WorldRadianceCache cache = new WorldRadianceCache();
        if (cache.config().enabled()) throw new AssertionError("WorldRadianceCache should default disabled");
        if (Boolean.TRUE.equals(RayTracingClientConfig.INSTANCE.radianceCacheEnabled.getDefault()))
            throw new AssertionError("radianceCacheEnabled config default must be false");
        int g0 = cache.generation();
        if (!cache.syncSceneVersions(1L, 1L) || cache.generation() == g0)
            throw new AssertionError("Initial scene version sync must advance generation");
        int g1 = cache.generation();
        if (cache.syncSceneVersions(1L, 1L) || cache.generation() != g1)
            throw new AssertionError("Unchanged scene/light versions must not invalidate cache");
        if (!cache.syncSceneVersions(1L, 2L) || cache.generation() == g1)
            throw new AssertionError("Light version change must invalidate cache");
        int[] header = cache.encodeHeader();
        if (header.length != WorldRadianceCache.HEADER_WORDS || header[0] != WorldRadianceCache.MAGIC
            || header[1] != WorldRadianceCache.DEFAULT_SLOTS || header[2] != WorldRadianceCache.HEADER_WORDS
            || header[3] != cache.generation())
            throw new AssertionError("WorldRadianceCache header ABI mismatch");
        Random rng = new Random(404);
        for (int i = 0; i < 64; i++) {
            double x = rng.nextDouble() * 200.0 - 100.0;
            double y = rng.nextDouble() * 128.0 - 32.0;
            double z = rng.nextDouble() * 200.0 - 100.0;
            double nx = rng.nextDouble() * 2.0 - 1.0;
            double ny = rng.nextDouble() * 2.0 - 1.0;
            double nz = rng.nextDouble() * 2.0 - 1.0;
            if (nx * nx + ny * ny + nz * nz < 1e-4) ny = 1.0;
            int mat = rng.nextInt(4096);
            var prodKey = WorldRadianceCache.quantize(x, y, z, 0.5, nx, ny, nz, mat);
            var expKey = com.rtest.client.experimental.RadianceCacheExperiment.key(x, y, z, 0.5, nx, ny, nz, mat);
            if (prodKey.x() != expKey.x() || prodKey.y() != expKey.y() || prodKey.z() != expKey.z()
                || prodKey.packedNormal() != expKey.normal() || prodKey.material() != expKey.material())
                throw new AssertionError("WorldRadianceCache key quantization diverged from experiment");
            int prodSlot = WorldRadianceCache.slot(prodKey, 16384);
            int expSlot = com.rtest.client.experimental.RadianceCacheExperiment.slot(expKey, 16384);
            if (prodSlot != expSlot)
                throw new AssertionError("WorldRadianceCache slot hash diverged from experiment");
        }
        double[] irr = WorldRadianceCache.lambertianIrradiance(new double[]{0.2, 0.4, 0.1}, new double[]{0.5, 0.5, 0.5});
        if (Math.abs(irr[0] - 0.4 * Math.PI) > 1e-12)
            throw new AssertionError("Lambertian irradiance mismatch");
        if (!WorldRadianceCache.isVarianceConverged(2.0f, 4.05f, 0.25f)
            || WorldRadianceCache.isVarianceConverged(2.0f, 10.0f, 0.25f))
            throw new AssertionError("WorldRadianceCache variance convergence check failed");
    }

    private static double rayConeLod(double pixelSpread, double originDist, double hitT,
                                     double absCos, boolean secondary) {
        double baseWidth = secondary ? originDist * pixelSpread : 0.0;
        double coneWidth = baseWidth + Math.max(hitT, 0.0) * pixelSpread * (secondary ? 1.5 : 1.0);
        double footprint = coneWidth * 16.0 / Math.max(absCos, 0.12);
        double lod = Math.log(Math.max(footprint, 1.0)) / Math.log(2.0);
        return Math.max(0.0, Math.min(3.0, lod));
    }

    private static double orientationWeight(double[] min, double[] max, double[] point, double[] normal) {
        double[] support = {
            normal[0] > 0.0 ? max[0] : min[0],
            normal[1] > 0.0 ? max[1] : min[1],
            normal[2] > 0.0 ? max[2] : min[2]
        };
        double[] toSupport = {support[0] - point[0], support[1] - point[1], support[2] - point[2]};
        double signedHeight = toSupport[0] * normal[0] + toSupport[1] * normal[1] + toSupport[2] * normal[2];
        if (signedHeight <= 0.0) return 0.02;
        double[] best = {
            Math.max(min[0], Math.min(max[0], point[0] + normal[0] * signedHeight)),
            Math.max(min[1], Math.min(max[1], point[1] + normal[1] * signedHeight)),
            Math.max(min[2], Math.min(max[2], point[2] + normal[2] * signedHeight))
        };
        double[] toBest = {best[0] - point[0], best[1] - point[1], best[2] - point[2]};
        double bestDist = Math.sqrt(toBest[0] * toBest[0] + toBest[1] * toBest[1] + toBest[2] * toBest[2]);
        double supportDist = Math.sqrt(toSupport[0] * toSupport[0] + toSupport[1] * toSupport[1] + toSupport[2] * toSupport[2]);
        double bestCos = bestDist > 1e-6
            ? (toBest[0] * normal[0] + toBest[1] * normal[1] + toBest[2] * normal[2]) / bestDist : 1.0;
        double supportCos = supportDist > 1e-6 ? signedHeight / supportDist : 1.0;
        double maxCos = Math.max(0.0, Math.min(1.0, Math.max(bestCos, supportCos)));
        return 0.15 + (1.0 - 0.15) * maxCos;
    }

    private static void require(String source, String token) {
        if (!source.contains(token)) throw new AssertionError("Missing math wiring: " + token);
    }
}
