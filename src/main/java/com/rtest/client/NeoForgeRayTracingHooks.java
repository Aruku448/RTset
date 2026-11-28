package com.rtest.client;

import com.rtest.RTest;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.event.level.LevelEvent;

/** NeoForge client event adapter forwarding lifecycle callbacks to {@link RtPlatformHooks}. */
@EventBusSubscriber(modid = RTest.MOD_ID, value = Dist.CLIENT)
public final class NeoForgeRayTracingHooks {
    private NeoForgeRayTracingHooks() {
    }

    @SubscribeEvent
    public static void onRenderLevelAfterOpaqueFeatures(RenderLevelStageEvent.AfterOpaqueFeatures event) {
        RtPlatformHooks.onRenderLevelAfterOpaqueFeatures();
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel level) {
            RtPlatformHooks.onLevelUnload(level);
        }
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        RtPlatformHooks.onClientTick();
    }
}
