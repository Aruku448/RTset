package com.rtest.client;

import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Loader-agnostic client lifecycle SPI for ray-tracing orchestration.
 *
 * <p>NeoForge and future Fabric adapters forward render-stage, tick, and level-unload events
 * into this boundary so {@link RayTracingProbe} remains free of loader-specific annotations.</p>
 */
public interface RtPlatformHooks {
    static void onRenderLevelAfterOpaqueFeatures() {
        try {
            RayTracingProbe.prepareLevelRender();
        } catch (Throwable throwable) {
            // The event seam is inside LevelRenderer.render; an exception here must not
            // escape before the mixin gets a chance to preserve vanilla rendering.
            RayTracingProbe.abortLevelRenderPreparation(throwable);
        }
    }

    static void onClientTick() {
        RayTracingProbe.handleClientTick();
    }

    static void onLevelUnload(ClientLevel level) {
        RayTracingProbe.handleLevelUnload(level);
    }
}
