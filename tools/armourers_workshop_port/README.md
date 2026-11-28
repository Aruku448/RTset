# Armourer's Workshop Vulkan adaptation

Based on official commit `f79d70dd928e0294b8925d0f3ff9142471c38b67`, adapted directly for Minecraft 26.2 / NeoForge. Local packaging overlays the compiled classes onto the existing AW JAR.

## Rendering

- Submit skin geometry and GUI content through Minecraft's native rendering backend instead of direct GL draws.
- Preserve deferred clipping, vertex attributes, text, texture bindings and independent PiP layer targets.
- Retain native reversed-Z depth and premultiplied-alpha composition; avoid duplicate Z flips.
- Execute each GUI element's submit storage before the next element: `endBatch()` and `collector.order()` alone cannot preserve order across solid/translucent phases.
- Keep GUI skin lighting bound through execution, then restore prior lighting and pose. Never dispatch recursively from a geometry callback.
- Own deferred vertex bytes and retain submitted dynamic textures until manager shutdown.

The package also preserves recipe conversions and model/atlas fixes, including distinct GUI `slot/*` sprite IDs.

## Build and test

From the RT workspace:

```bash
./gradlew armourersGuiClipTest armourersGuiSubmissionTest armourersGuiDepthTest \
  armourersDynamicTextureTest armourersGuiLayerTest armourersGuiOrderTest
python3 tools/armourers_workshop_port/check_removal_contract.py build/classes/java/armourersPort
python3 tools/armourers_workshop_port/package_port.py \
  "$BASE_JAR" build/classes/java/armourersPort \
  build/libs/armourersworkshop-neoforge-26.2-2.0.0-vulkan-port.jar
```

Set `BASE_JAR` to the existing adapted AW JAR; it controls packaging, not the Gradle compile classpath. Back up the installed JAR and restart Minecraft after replacement. Load only one AW JAR.

All six focused tests and the removal contract passed. The user confirmed in-game acceptance. The order test records native scheduling rather than GPU pixels; its standalone reflection/Unsafe setup is test-only. Clean-checkout CI and large-library performance have not been separately measured.
