package com.rtest.client.atmosphere;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import org.slf4j.Logger;

/**
 * Java 25 FFM bridge to the Rust {@code WeatherSolver} inside {@code rtest_scene}.
 *
 * <p>Falls back to an identical pure-Java solver if the native library cannot be loaded
 * (e.g., on an unsupported OS or minimal unit-test environment).
 */
public final class WeatherSolver implements AutoCloseable {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long INPUT_BYTES = 12L * Float.BYTES;
    private static final long OUTPUT_BYTES = 16L * Float.BYTES;

    private final Arena arena;
    private final MethodHandle fnDestroy;
    private final MethodHandle fnReset;
    private final MethodHandle fnStep;
    private MemorySegment nativeHandle;
    private final MemorySegment inputSegment;
    private final MemorySegment outputSegment;
    private final boolean nativeActive;

    // Pure-Java fallback state (mirrors native/scene/src/weather.rs).
    private boolean initialized;
    private float smoothRain;
    private float smoothThunder;
    private float wetness;
    private float lightningFlash;
    private float windPhase;

    private WeatherSolver(Arena arena, MethodHandle fnDestroy, MethodHandle fnReset,
                          MethodHandle fnStep, MemorySegment nativeHandle) {
        this.arena = arena;
        this.fnDestroy = fnDestroy;
        this.fnReset = fnReset;
        this.fnStep = fnStep;
        this.nativeHandle = nativeHandle;
        this.inputSegment = arena != null ? arena.allocate(INPUT_BYTES, 4L) : null;
        this.outputSegment = arena != null ? arena.allocate(OUTPUT_BYTES, 4L) : null;
        this.nativeActive = nativeHandle != null && !MemorySegment.NULL.equals(nativeHandle);
    }

    public static WeatherSolver create() {
        Path libPath = resolveLibraryPath();
        if (libPath != null) {
            Arena arena = Arena.ofShared();
            try {
                SymbolLookup lookup = SymbolLookup.libraryLookup(libPath, arena);
                Linker linker = Linker.nativeLinker();
                var createSym = lookup.find("rtest_weather_create");
                var destroySym = lookup.find("rtest_weather_destroy");
                var resetSym = lookup.find("rtest_weather_reset");
                var stepSym = lookup.find("rtest_weather_step");
                if (createSym.isPresent() && destroySym.isPresent()
                        && resetSym.isPresent() && stepSym.isPresent()) {
                    MethodHandle fnCreate = linker.downcallHandle(
                            createSym.get(), FunctionDescriptor.of(ValueLayout.ADDRESS));
                    MethodHandle fnDestroy = linker.downcallHandle(
                            destroySym.get(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
                    MethodHandle fnReset = linker.downcallHandle(
                            resetSym.get(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
                    MethodHandle fnStep = linker.downcallHandle(
                            stepSym.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                    MemorySegment handle = (MemorySegment) fnCreate.invokeExact();
                    if (!MemorySegment.NULL.equals(handle)) {
                        LOGGER.info("RTest weather solver active via Rust native library ({})", libPath);
                        return new WeatherSolver(arena, fnDestroy, fnReset, fnStep, handle);
                    }
                }
                arena.close();
            } catch (Throwable failure) {
                LOGGER.warn("RTest Rust weather solver unavailable, using Java fallback: {}", failure.toString());
                try {
                    arena.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return new WeatherSolver(null, null, null, null, null);
    }

    public boolean isNativeActive() {
        return nativeActive;
    }

    public synchronized void reset() {
        if (nativeActive && nativeHandle != null && !MemorySegment.NULL.equals(nativeHandle)) {
            try {
                fnReset.invokeExact(nativeHandle);
                return;
            } catch (Throwable failure) {
                LOGGER.warn("rtest_weather_reset failed", failure);
            }
        }
        initialized = false;
        smoothRain = 0.0F;
        smoothThunder = 0.0F;
        wetness = 0.0F;
        lightningFlash = 0.0F;
        windPhase = 0.0F;
    }

    public synchronized WeatherState step(
            float rain, float thunder, float sunElevation, float daylight,
            float humidity, float temperature, float dtSeconds, float lightningTrigger,
            float configCoverage, float configDensity, float configBaseY, float configThickness) {
        if (nativeActive && nativeHandle != null && !MemorySegment.NULL.equals(nativeHandle)) {
            try {
                inputSegment.set(ValueLayout.JAVA_FLOAT, 0L, rain);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 4L, thunder);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 8L, sunElevation);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 12L, daylight);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 16L, humidity);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 20L, temperature);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 24L, dtSeconds);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 28L, lightningTrigger);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 32L, configCoverage);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 36L, configDensity);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 40L, configBaseY);
                inputSegment.set(ValueLayout.JAVA_FLOAT, 44L, configThickness);
                int status = (int) fnStep.invokeExact(nativeHandle, inputSegment, outputSegment);
                if (status == 0) {
                    return new WeatherState(
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 0L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 4L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 8L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 12L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 16L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 20L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 24L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 28L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 32L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 36L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 40L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 44L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 48L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 52L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 56L),
                            outputSegment.get(ValueLayout.JAVA_FLOAT, 60L));
                }
            } catch (Throwable failure) {
                LOGGER.warn("rtest_weather_step FFM call failed, falling back to Java", failure);
            }
        }
        return stepJava(rain, thunder, daylight, humidity, temperature, dtSeconds,
                lightningTrigger, configCoverage, configDensity, configBaseY, configThickness);
    }

    private WeatherState stepJava(
            float rain, float thunder, float daylightIn,
            float humidityIn, float temperatureIn, float dtIn, float lightningInRaw,
            float configCoverage, float configDensity, float configBaseY, float configThickness) {
        float rainTarget = sanitize01(rain);
        float thunderTarget = sanitize01(thunder);
        float daylight = sanitize01(daylightIn);
        float humidity = sanitizeRange(humidityIn, 0.0F, 1.0F, 0.5F);
        float temperature = sanitizeRange(temperatureIn, 0.0F, 2.0F, 0.8F);
        float dt = sanitizeRange(dtIn, 0.0F, 0.25F, 0.016F);
        float lightningIn = sanitize01(lightningInRaw);

        float cfgCov = sanitizeRange(configCoverage, 0.0F, 1.0F, 0.5F);
        float cfgDens = sanitizeRange(configDensity, 0.1F, 4.0F, 1.0F);
        float cfgBase = sanitizeRange(configBaseY, 120.0F, 4000.0F, 863.0F);
        float cfgThick = sanitizeRange(configThickness, 200.0F, 6000.0F, 3200.0F);

        if (!initialized) {
            smoothRain = rainTarget;
            smoothThunder = thunderTarget;
            wetness = rainTarget;
            lightningFlash = lightningIn;
            initialized = true;
        } else if (dt > 0.0F) {
            float alpha = 1.0F - (float) Math.exp(-dt * 1.4F);
            smoothRain = lerp(smoothRain, rainTarget, alpha);
            smoothThunder = lerp(smoothThunder, thunderTarget, alpha);
            if (smoothRain > 0.02F) {
                float wetRate = 0.22F + 0.48F * smoothRain;
                wetness = Math.min(1.0F, wetness + wetRate * dt);
            } else {
                float dryRate = (0.035F + 0.055F * Math.clamp(temperature * 0.5F, 0.0F, 1.0F))
                        * (1.15F - 0.55F * humidity);
                wetness = Math.max(0.0F, wetness - dryRate * dt);
            }
            float decayed = lightningFlash * (float) Math.exp(-dt * 11.0F);
            lightningFlash = Math.max(decayed, lightningIn);
            if (lightningFlash < 1.0e-4F) {
                lightningFlash = 0.0F;
            }
            windPhase = (windPhase + dt * 0.015F) % (float) (Math.PI * 2.0);
        } else {
            lightningFlash = Math.max(lightningFlash, lightningIn);
        }

        float r = smoothRain;
        float th = smoothThunder;
        float storm = Math.max(r * 0.65F, th);

        float overcast = Math.clamp(cfgCov * 0.35F + r * 0.65F + th * 0.30F, 0.0F, 1.0F);
        float sunDirectAtten = Math.clamp(1.0F - r * 0.72F - th * 0.22F, 0.06F, 1.0F);
        float skyDesaturation = smoothstep(0.05F, 0.90F, r * 0.85F + th * 0.35F);
        float overcastLift = lerp(1.0F, 0.76F - 0.20F * th, r) * lerp(0.85F, 1.0F, daylight);

        float humidityHaze = smoothstep(0.55F, 1.0F, humidity) * 0.00035F;
        float rainMistDensity = humidityHaze + r * 0.0032F + th * 0.0024F;
        float rainMistHeightFalloff = 1.0F / lerp(380.0F, 190.0F, storm);

        float cloudCoverage = lerp(cfgCov, Math.max(cfgCov, 0.86F), Math.clamp(r * 0.78F + th * 0.28F, 0.0F, 1.0F));
        float cloudDensity = cfgDens * (1.0F + r * 0.42F + th * 0.55F);
        float cloudBaseY = Math.max(160.0F, cfgBase * lerp(1.0F, 0.74F, storm));
        float cloudThickness = cfgThick * lerp(1.0F, 1.28F, storm);
        float cloudAlbedo = lerp(0.96F, 0.72F, storm);
        float cirrusCoverage = lerp(0.45F, 0.08F, smoothstep(0.25F, 0.85F, overcast));

        float windSpeed = lerp(6.0F, 18.0F, storm);
        float windAngle = 0.28F + 0.18F * (float) Math.sin(windPhase);
        float windX = windSpeed * (float) Math.cos(windAngle);
        float windZ = windSpeed * (float) Math.sin(windAngle);

        return new WeatherState(
                sunDirectAtten, skyDesaturation, overcastLift, lightningFlash,
                rainMistDensity, rainMistHeightFalloff, wetness, overcast,
                cloudCoverage, cloudDensity, cloudBaseY, cloudThickness,
                cloudAlbedo, cirrusCoverage, windX, windZ);
    }

    private static float sanitize01(float v) {
        return Float.isFinite(v) ? Math.clamp(v, 0.0F, 1.0F) : 0.0F;
    }

    private static float sanitizeRange(float v, float lo, float hi, float fallback) {
        return Float.isFinite(v) ? Math.clamp(v, lo, hi) : fallback;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.clamp((x - edge0) / Math.max(edge1 - edge0, 1.0e-5F), 0.0F, 1.0F);
        return t * t * (3.0F - 2.0F * t);
    }

    private static Path resolveLibraryPath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean windows = os.contains("win");
        String fileName = windows ? "rtest_scene.dll" : "librtest_scene.so";
        String platform = windows ? "windows-x86_64" : "linux-x86_64";
        Path devPath = Path.of("native", "scene", "target", "release", fileName);
        if (Files.isRegularFile(devPath)) {
            return devPath.toAbsolutePath();
        }
        String resourcePath = "/rtest/natives/" + platform + "/" + fileName;
        try (InputStream stream = WeatherSolver.class.getResourceAsStream(resourcePath)) {
            if (stream == null) {
                return null;
            }
            Path temp = Files.createTempFile("rtest_weather-", windows ? ".dll" : ".so");
            temp.toFile().deleteOnExit();
            Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING);
            return temp.toAbsolutePath();
        } catch (IOException ignored) {
            return null;
        }
    }

    @Override
    public synchronized void close() {
        if (nativeHandle != null && !MemorySegment.NULL.equals(nativeHandle)) {
            try {
                fnDestroy.invokeExact(nativeHandle);
            } catch (Throwable ignored) {
            }
            nativeHandle = MemorySegment.NULL;
        }
        if (arena != null && arena.scope().isAlive()) {
            arena.close();
        }
    }
}
