package com.rtest.client.atmosphere;

/**
 * Physically coherent per-frame weather/atmosphere parameters produced by the Rust
 * {@code rtest_weather_step} solver (with an identical Java fallback).
 */
public record WeatherState(
        float sunDirectAtten,
        float skyDesaturation,
        float overcastLift,
        float lightningFlash,
        float rainMistDensity,
        float rainMistHeightFalloff,
        float wetness,
        float overcast,
        float cloudCoverage,
        float cloudDensity,
        float cloudBaseY,
        float cloudThickness,
        float cloudAlbedo,
        float cirrusCoverage,
        float windX,
        float windZ) {

    public static WeatherState clearDefaults() {
        return new WeatherState(
                1.0F, 0.0F, 1.0F, 0.0F,
                0.0F, 1.0F / 380.0F, 0.0F, 0.175F,
                0.5F, 1.0F, 863.0F, 3200.0F,
                0.96F, 0.45F, 5.766F, 1.658F);
    }

    public float cloudMidY() {
        return cloudBaseY + 0.5F * cloudThickness;
    }
}
