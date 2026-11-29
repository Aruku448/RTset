package com.rtest.client;

/** GLSL reader for Prime 26.3's Sun/Moon log-radiance sky LUTs and shared directional T. */
final class RayTracingAtmosphereShader {
    private RayTracingAtmosphereShader() {
    }

    // Adapted from Prime 26.3 (3ab5f75), sky_view.slang / geometry.slang / trace.slang.
    // Sky chart/geometry adapted upstream from Sky Tracer b66b163 (GPL-3.0-only).
    // See third_party/prime-atmosphere-26.3/{LICENSE,LICENSE-EXCEPTIONS,SKY-TRACER-NOTICE.md}.
    static final String GLSL = """
            #ifdef RTEST_ATMOSPHERE_LUT
            layout(set = 0, binding = 27, rgba32f) uniform readonly image2D atmosphereSkyView;
            layout(set = 0, binding = 28, rgba16f) uniform readonly image2D atmosphereTransmittance;
            layout(set = 0, binding = 37, rgba32f) uniform readonly image2D atmosphereMoonSkyView;
            layout(set = 0, binding = 45) uniform sampler2D physicalCloudShadowMap;
            // Radius is supplied by the host: (worldY + 64) * .001 + .300 + 6360.
            layout(set = 0, binding = 29, std140) uniform AtmosphereCamera {
                vec4 parameters;
                vec4 cloudShadow;       // x = originX, y = originZ, z = kh (0 = disabled), w = cloudMidY
                vec4 weatherAtmosphere; // x = sunDirectAtten, y = skyDesaturation, z = overcastLift, w = lightningFlash
                vec4 weatherFog;        // x = rainMistDensity, y = rainMistHeightFalloff, z = wetness, w = overcast
            } atmosphereCamera;
            float weatherDirectAttenuation(float rain, float thunder) {
                if (atmosphereCamera.weatherAtmosphere.x > 0.0) {
                    return clamp(atmosphereCamera.weatherAtmosphere.x, 0.05, 1.0);
                }
                return clamp(1.0 - rain * 0.72 - thunder * 0.22, 0.06, 1.0);
            }
            vec3 applyWeatherSkyTint(vec3 sky, float rain, float thunder, float daylight) {
                float desat = atmosphereCamera.weatherAtmosphere.x > 0.0
                    ? clamp(atmosphereCamera.weatherAtmosphere.y, 0.0, 1.0)
                    : smoothstep(0.05, 0.90, rain * 0.85 + thunder * 0.35);
                float lift = atmosphereCamera.weatherAtmosphere.x > 0.0
                    ? clamp(atmosphereCamera.weatherAtmosphere.z, 0.15, 1.2)
                    : mix(1.0, 0.76 - 0.20 * thunder, rain) * mix(0.85, 1.0, daylight);
                float flash = max(atmosphereCamera.weatherAtmosphere.w, 0.0);
                float luma = dot(sky, vec3(0.2627, 0.6780, 0.0593));
                vec3 overcastColor = vec3(luma) * vec3(0.92, 0.96, 1.04);
                vec3 tinted = mix(sky, overcastColor, desat) * lift;
                tinted += vec3(0.75, 0.85, 1.0) * (flash * 0.35);
                return max(tinted, vec3(0.0));
            }
            void applyWeatherMistSegment(vec3 origin, vec3 direction, float segmentBlocks,
                    float rain, float thunder, float daylight,
                    inout vec3 transmittance, inout vec3 inscatter) {
                float mistDensity = atmosphereCamera.weatherFog.x > 0.0
                    ? atmosphereCamera.weatherFog.x
                    : (rain * 0.0032 + thunder * 0.0024);
                if (!(mistDensity > 1.0e-5) || !(segmentBlocks > 1.0e-3)) {
                    return;
                }
                float falloff = atmosphereCamera.weatherFog.y > 0.0
                    ? atmosphereCamera.weatherFog.y : (1.0 / 260.0);
                float span = min(segmentBlocks, 1024.0);
                float h0 = max(origin.y - 63.0, 0.0);
                float h1 = max(origin.y + direction.y * span - 63.0, 0.0);
                float avgHeightFactor = 0.5 * (exp(-h0 * falloff) + exp(-h1 * falloff));
                float mistTau = mistDensity * span * avgHeightFactor;
                float mistTrans = exp(-mistTau);
                float flash = max(atmosphereCamera.weatherAtmosphere.w, 0.0);
                vec3 mistColor = mix(vec3(0.015, 0.020, 0.032), vec3(0.42, 0.46, 0.52), daylight)
                    * mix(1.0, 0.62, thunder)
                    + vec3(0.35, 0.42, 0.55) * flash;
                inscatter = inscatter * mistTrans + transmittance * mistColor * (1.0 - mistTrans);
                transmittance *= mistTrans;
            }
            float physicalCloudShadow(vec3 worldPos, vec3 sunDir, vec3 cameraOrigin) {
                float kh = atmosphereCamera.cloudShadow.z;
                if (kh <= 0.0 || sunDir.y <= 0.02) {
                    return 1.0;
                }
                float dh = (atmosphereCamera.cloudShadow.w - worldPos.y) * kh;
                vec2 relQ = (worldPos.xz - cameraOrigin.xz) * kh
                    + (sunDir.xz / max(sunDir.y, 0.12)) * dh;
                vec2 uv = relQ / (2.0 * 24000.0) + 0.5;
                if (any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) {
                    return 1.0;
                }
                float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
                float fade = smoothstep(0.0, 0.08, edge);
                return mix(1.0, textureLod(physicalCloudShadowMap, uv, 0.0).r, fade);
            }
            const float PHYSICAL_ATM_BOTTOM = 6360.0;
            const float PHYSICAL_ATM_TOP = 6480.0;
            const float PHYSICAL_ATM_PI = 3.141592653589793;
            bool physicalAtmosphereEnabled() {
                float radius = atmosphereCamera.parameters.x;
                return atmosphereCamera.parameters.w > 0.5 && !isnan(radius) && !isinf(radius)
                    && radius >= PHYSICAL_ATM_BOTTOM && radius < PHYSICAL_ATM_TOP;
            }
            bool physicalAtmosphereDirectionValid(vec3 direction) {
                float squareLength = dot(direction, direction);
                return !any(isnan(direction)) && !any(isinf(direction))
                    && squareLength > 1e-20 && !isinf(squareLength);
            }
            float physicalAtmosphereHorizon(float h) {
                return -sqrt(max(h * (2.0 * PHYSICAL_ATM_BOTTOM + h), 0.0))
                    / (PHYSICAL_ATM_BOTTOM + h);
            }
            bool physicalAtmosphereGround(float h, float mu) {
                return mu < 0.0 && mu <= physicalAtmosphereHorizon(h);
            }
            struct PhysicalAtmSkyChart {
                vec2 bounds;
                vec3 centers;
                vec4 weights;
                vec3 widths;
            };
            PhysicalAtmSkyChart physicalAtmosphereChart(float h, float sunElevation, uint chart) {
                float hor = asin(physicalAtmosphereHorizon(h));
                bool space = h >= 120.0;
                float outer = space ? -acos(clamp(PHYSICAL_ATM_TOP / (PHYSICAL_ATM_BOTTOM + h), 0.0, 1.0)) : hor;
                PhysicalAtmSkyChart c;
                c.bounds = chart == 2u ? vec2(-PHYSICAL_ATM_PI * 0.5, hor)
                    : chart == 1u ? vec2(0.0, PHYSICAL_ATM_PI * 0.5)
                    : vec2(hor, space ? outer : 0.0);
                c.centers = vec3(hor, sunElevation, outer);
                if (chart == 2u) {
                    c.weights = vec4(0.20124773681163788, 0.301099956035614, 0.051217593252658844, 0.44643473625183105);
                    c.widths = vec3(0.08166702091693878, 0.015121965669095516, 0.05319792777299881);
                } else if (space) {
                    c.weights = vec4(0.10427150130271912, 0.5162510275840759, 0.302908718585968, 0.07656880468130112);
                    c.widths = vec3(0.03553646430373192, 0.0036403569392859936, 0.0031041009351611137);
                } else if (chart == 1u) {
                    c.weights = vec4(0.23954732716083527, 0.02231575734913349, 0.5578426122665405, 0.18029437959194183);
                    c.widths = vec3(0.0869770422577858, 0.0739380493760109, 0.14374907314777374);
                } else {
                    c.weights = vec4(0.28717395663261414, 0.044344790279865265, 0.2831573188304901, 0.38532397150993347);
                    c.widths = vec3(0.0033508469350636005, 0.0030857601668685675, 0.029294535517692566);
                }
                if (chart == 2u && !space) {
                    float t = 1.0 - smoothstep(1.0, 4.0, h);
                    c.weights = mix(c.weights, vec4(0.07399826496839523, 0.01126958429813385, 0.49432915449142456, 0.42040303349494934), t);
                    c.widths = mix(c.widths, vec3(0.010801837779581547, 0.11641104519367218, 0.01404983177781105), t);
                }
                return c;
            }
            float physicalAtmosphereElevationCoordinate(float e, PhysicalAtmSkyChart c) {
                float lo = c.bounds.x, hi = c.bounds.y;
                float x = clamp(e, lo, hi);
                float y = c.weights.x * (x - lo) / max(hi - lo, 1e-10);
                for (int j = 0; j < 3; j++) {
                    float center = c.centers[j], width = c.widths[j];
                    if (center < lo || center > hi) {
                        y += c.weights[j + 1] * (x - lo) / max(hi - lo, 1e-10)
                            * (abs(hi - center) + width) / (abs(x - center) + width);
                    } else {
                        float a = (lo - center) / (abs(lo - center) + width);
                        float b = (hi - center) / (abs(hi - center) + width);
                        float d = (x - center) / (abs(x - center) + width);
                        y += c.weights[j + 1] * (d - a) / max(b - a, 1e-10);
                    }
                }
                return clamp(y, 0.0, 1.0);
            }
            vec3 physicalAtmosphereFinite(vec3 value, vec3 fallback) {
                return vec3(isnan(value.x) || isinf(value.x) ? fallback.x : value.x,
                    isnan(value.y) || isinf(value.y) ? fallback.y : value.y,
                    isnan(value.z) || isinf(value.z) ? fallback.z : value.z);
            }
            vec4 physicalAtmosphereSkyLoad(ivec2 coordinate, bool moon) {
                return moon ? imageLoad(atmosphereMoonSkyView, coordinate)
                    : imageLoad(atmosphereSkyView, coordinate);
            }
            vec3 physicalAtmosphereSkyFrom(vec3 direction, vec3 sunDirection, bool moon) {
                if (!physicalAtmosphereEnabled() || !physicalAtmosphereDirectionValid(direction)
                    || !physicalAtmosphereDirectionValid(sunDirection)) return vec3(0.0);
                vec3 ray = normalize(direction), sun = normalize(sunDirection);
                float h = atmosphereCamera.parameters.x - PHYSICAL_ATM_BOTTOM;
                if (h >= 120.0) {
                    float radius = PHYSICAL_ATM_BOTTOM + h;
                    float b = radius * ray.y;
                    float c = (h - 120.0) * (radius + PHYSICAL_ATM_TOP);
                    if (b >= 0.0 || b * b <= c) return vec3(0.0);
                }
                float horizontal = length(ray.xz) * length(sun.xz);
                float cp = horizontal > 1e-10 ? clamp(dot(ray.xz, sun.xz) / horizontal, -1.0, 1.0) : 1.0;
                float x = sqrt(sqrt(max((1.0 - cp) * 0.5, 0.0))) * 255.0;
                bool hit = physicalAtmosphereGround(h, ray.y);
                int lower = h >= 120.0 ? 192 : 96;
                uvec3 chartRows = hit ? uvec3(2, 192, 64)
                    : ray.y >= 0.0 ? uvec3(1, lower, 192 - lower) : uvec3(0, 0, lower);
                PhysicalAtmSkyChart chart = physicalAtmosphereChart(h, asin(clamp(sun.y, -1.0, 1.0)), chartRows.x);
                float y = physicalAtmosphereElevationCoordinate(asin(clamp(ray.y, -1.0, 1.0)), chart);
                float row = float(chartRows.y) + y * float(chartRows.z - 1u);
                int ix = min(int(x), 254);
                // Search producer's stored row mu, confined to this chart (never filter across
                // the horizon). Interpolate in chart coordinate, NOT mu or linear radiance.
                int first = int(chartRows.y), last = int(chartRows.y + chartRows.z - 1u);
                int lo = first, hi = last;
                for (int step = 0; step < 8 && hi - lo > 1; step++) {
                    int mid = (lo + hi) / 2;
                    if (physicalAtmosphereSkyLoad(ivec2(0, mid), moon).w <= ray.y) lo = mid;
                    else hi = mid;
                }
                int iy = clamp(lo, first, last - 1);
                float mu0 = physicalAtmosphereSkyLoad(ivec2(0, iy), moon).w;
                float mu1 = physicalAtmosphereSkyLoad(ivec2(0, iy + 1), moon).w;
                float y0 = physicalAtmosphereElevationCoordinate(asin(clamp(mu0, -1.0, 1.0)), chart);
                float y1 = physicalAtmosphereElevationCoordinate(asin(clamp(mu1, -1.0, 1.0)), chart);
                float fraction = y1 > y0 ? clamp((y - y0) / (y1 - y0), 0.0, 1.0)
                    : clamp(row - float(iy), 0.0, 1.0);
                vec3 a = mix(physicalAtmosphereSkyLoad(ivec2(ix, iy), moon).rgb,
                    physicalAtmosphereSkyLoad(ivec2(ix + 1, iy), moon).rgb, x - float(ix));
                vec3 b = mix(physicalAtmosphereSkyLoad(ivec2(ix, iy + 1), moon).rgb,
                    physicalAtmosphereSkyLoad(ivec2(ix + 1, iy + 1), moon).rgb, x - float(ix));
                if (h >= 120.0 && !hit && iy == lower - 2) {
                    float previous = physicalAtmosphereSkyLoad(ivec2(0, lower - 2), moon).w;
                    float previous2 = physicalAtmosphereSkyLoad(ivec2(0, lower - 3), moon).w;
                    float radius = PHYSICAL_ATM_BOTTOM + h;
                    float c = (h - 120.0) * (radius + PHYSICAL_ATM_TOP);
                    float d = max(radius * radius * ray.y * ray.y - c, 0.0);
                    float d0 = max(radius * radius * previous * previous - c, 1e-20);
                    float d1 = max(radius * radius * previous2 * previous2 - c, d0 + 1e-10);
                    vec3 earlier = mix(physicalAtmosphereSkyLoad(ivec2(ix, iy - 1), moon).rgb,
                        physicalAtmosphereSkyLoad(ivec2(ix + 1, iy - 1), moon).rgb, x - float(ix));
                    vec3 change = exp(earlier - a) * sqrt(d0 / d1) - 1.0;
                    return physicalAtmosphereFinite(max(exp(a) * sqrt(clamp(d / d0, 0.0, 1.0))
                        * (1.0 + change * ((d - d0) / (d1 - d0))), vec3(0.0)), vec3(0.0));
                }
                return physicalAtmosphereFinite(max(exp(mix(a, b, fraction)) - vec3(1e-30), vec3(0.0)), vec3(0.0));
            }
            vec3 physicalAtmosphereSky(vec3 direction, vec3 sunDirection) {
                return physicalAtmosphereSkyFrom(direction, sunDirection, false);
            }
            vec3 physicalAtmosphereMoonSky(vec3 direction, vec3 moonDirection) {
                return physicalAtmosphereSkyFrom(direction, moonDirection, true);
            }
            vec3 physicalAtmosphereSunTransmittance(vec3 direction) {
                if (!physicalAtmosphereEnabled()) return vec3(1.0);
                if (!physicalAtmosphereDirectionValid(direction)) return vec3(0.0);
                float mu = normalize(direction).y;
                float h = max(atmosphereCamera.parameters.x - PHYSICAL_ATM_BOTTOM, 0.0);
                if (physicalAtmosphereGround(h, mu)) return vec3(0.0);
                float coordinate = (0.5 + 0.5 * sign(mu) * sqrt(abs(clamp(mu, -1.0, 1.0)))) * 8192.0;
                int first = int(coordinate), second = min(first + 1, 8192);
                return clamp(physicalAtmosphereFinite(mix(
                    imageLoad(atmosphereTransmittance, ivec2(first, 0)).rgb,
                    imageLoad(atmosphereTransmittance, ivec2(second, 0)).rgb,
                    fract(coordinate)), vec3(1.0)), vec3(0.0), vec3(1.0));
            }
            // Fast secondary-bounce / reflection cloud dome evaluation backed by cloudShadowMap.
            // Gives water, glass, and wet puddles real overhead cloud reflections at 1 texture tap.
            vec3 evaluateReflectionClouds(vec3 worldPos, vec3 rayDir, vec3 sunDir, vec3 skyBg,
                    float rain, float thunder, float daylight) {
                float kh = atmosphereCamera.cloudShadow.z;
                if (kh <= 0.0 || rayDir.y <= 0.015) {
                    return skyBg;
                }
                float dh = atmosphereCamera.cloudShadow.w - worldPos.y;
                if (dh <= 10.0) {
                    return skyBg;
                }
                float tCloud = dh / rayDir.y;
                if (tCloud > 42000.0) {
                    return skyBg;
                }
                vec2 hitXZ = worldPos.xz + rayDir.xz * tCloud;
                vec2 relQ = (hitXZ - atmosphereCamera.cloudShadow.xy) * kh;
                vec2 uv = relQ / (2.0 * 24000.0) + 0.5;
                if (any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) {
                    return skyBg;
                }
                float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
                float fade = smoothstep(0.0, 0.12, edge) * smoothstep(0.015, 0.14, rayDir.y);
                float shadowTrans = textureLod(physicalCloudShadowMap, uv, 0.0).r;
                float cloudAlpha = clamp((1.0 - shadowTrans) * 1.45, 0.0, 0.94) * fade;
                if (cloudAlpha <= 0.005) {
                    return skyBg;
                }
                float cosTheta = dot(rayDir, normalize(sunDir));
                float hg = 0.25 + 0.75 * clamp(0.5 + 0.5 * cosTheta, 0.0, 1.0);
                float directAtten = weatherDirectAttenuation(rain, thunder);
                float flash = max(atmosphereCamera.weatherAtmosphere.w, 0.0);
                vec3 sunT = physicalAtmosphereSunTransmittance(sunDir);
                vec3 cloudLit = sunT * (1.25 * hg * directAtten * daylight)
                    + mix(vec3(0.02, 0.025, 0.04), vec3(0.42, 0.47, 0.54), daylight)
                        * mix(1.0, 0.58, max(rain * 0.65, thunder))
                    + vec3(0.55, 0.68, 0.95) * flash;
                float albedo = mix(0.95, 0.72, max(rain * 0.65, thunder));
                return mix(skyBg, cloudLit * albedo, cloudAlpha);
            }
            #else
            bool physicalAtmosphereEnabled() { return false; }
            vec3 physicalAtmosphereSky(vec3 direction, vec3 sunDirection) { return vec3(0.0); }
            vec3 physicalAtmosphereMoonSky(vec3 direction, vec3 moonDirection) { return vec3(0.0); }
            vec3 physicalAtmosphereSunTransmittance(vec3 direction) { return vec3(1.0); }
            float weatherDirectAttenuation(float rain, float thunder) {
                return clamp(1.0 - rain * 0.72 - thunder * 0.22, 0.06, 1.0);
            }
            vec3 applyWeatherSkyTint(vec3 sky, float rain, float thunder, float daylight) {
                float desat = smoothstep(0.05, 0.90, rain * 0.85 + thunder * 0.35);
                float lift = mix(1.0, 0.76 - 0.20 * thunder, rain) * mix(0.85, 1.0, daylight);
                float luma = dot(sky, vec3(0.2627, 0.6780, 0.0593));
                return max(mix(sky, vec3(luma) * vec3(0.92, 0.96, 1.04), desat) * lift, vec3(0.0));
            }
            void applyWeatherMistSegment(vec3 origin, vec3 direction, float segmentBlocks,
                    float rain, float thunder, float daylight,
                    inout vec3 transmittance, inout vec3 inscatter) {
                float mistDensity = rain * 0.0032 + thunder * 0.0024;
                if (!(mistDensity > 1.0e-5) || !(segmentBlocks > 1.0e-3)) return;
                float span = min(segmentBlocks, 1024.0);
                float h0 = max(origin.y - 63.0, 0.0);
                float h1 = max(origin.y + direction.y * span - 63.0, 0.0);
                float mistTau = mistDensity * span * 0.5 * (exp(-h0 / 260.0) + exp(-h1 / 260.0));
                float mistTrans = exp(-mistTau);
                vec3 mistColor = mix(vec3(0.015, 0.020, 0.032), vec3(0.42, 0.46, 0.52), daylight)
                    * mix(1.0, 0.62, thunder);
                inscatter = inscatter * mistTrans + transmittance * mistColor * (1.0 - mistTrans);
                transmittance *= mistTrans;
            }
            vec3 evaluateReflectionClouds(vec3 worldPos, vec3 rayDir, vec3 sunDir, vec3 skyBg,
                    float rain, float thunder, float daylight) {
                return skyBg;
            }
            #endif
            """;
}
