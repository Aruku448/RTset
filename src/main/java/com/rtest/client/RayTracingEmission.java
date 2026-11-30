package com.rtest.client;

/** Prime-calibrated emission mapping for Minecraft block light levels. */
final class RayTracingEmission {
    // Unified scale matching block-light calibration (no 25x fluid/item mismatch).
    static final float LEGACY_REFERENCE_SCALE = 1.0F;
    private RayTracingEmission() {
    }

    static float fromMinecraftLevel(int level) {
        int clamped = Math.max(0, Math.min(15, level));
        return 1.5F * clamped * clamped / 225.0F;
    }
}
