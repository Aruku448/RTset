# 局部模型发光修复（2026-10-25）

## 问题与证据

ShadowsAndPetals卧室台灯的开启模型只有灯芯`glow`设置`light_emission: 15`，但RTest仍让灯罩、底座等整体发光。当前实例的`rtest-0.1.0.jar`已通过`javap`核实，`RayTracingScene.SceneGeometry.materialProperties`逐面取`max(state.getLightEmission(), quad.materialInfo().lightEmission())`。世界光照15因此覆盖了其他面的零发光值；并非只有PNG或Blockbench预览设置的问题。

## 修复规则

- 完整模型的任何原始面具有正模型发光值时，进入显式模型发光模式。每个面使用自身发光值，包括零值；不以贴图名称、共享图集或顶点光照判定。
- 完全没有正模型发光值的原版/旧模型保留方块世界光照回退，避免火把、萤石等失去RT光源。
- CPU路径在一次`collectParts`之后、邻居面剔除之前检查所有part及方向桶，随后将模式传给材质生成。
- Sodium路径在`DefaultModelEmitter.emitModel`中拦截原有`collectPartsOf`调用，只调用一次并返回同一份列表，不额外消耗随机数。在面剔除前确定模式，写入每个缓存quad的不可变布尔快照；`BlockRenderer.renderModel HEAD`重置上下文，防止串块。
- 未能获取完整模型上下文的Sodium自定义发射路径不猜测，拒绝该缓存并回退CPU。原有1–14发光值的CPU回退保持不变，因为Sodium仅保留15的emissive标志。
- 不修改世界光照设置、PNG、GPU材质ABI或PBR companion纹理的覆盖规则。

主要文件：`RayTracingModelEmission.java`、`RayTracingScene.java`、`SodiumTerrainMeshCache.java`、`compat/sodium/SodiumTerrainCapture.java`、`mixin/sodium/SodiumBlockRendererMixin.java`、`mixin/sodium/SodiumDefaultModelEmitterMixin.java`、`rtest.sodium.mixins.json`。

## 测试与构建

使用Java25和Gradle wrapper：

1. `./gradlew modelEmissionTest --no-configuration-cache`：修复前失败，断言为`world light 15 must not make a non-emissive lampshade glow`。
2. 修复后同一命令通过，覆盖灯罩0/灯芯15、模型多part、被剔除方向的灯芯、1–14局部发光、0世界光照下的显式表面发光、原版回退、Sodium快照隔离、跨模型重置及未知上下文拒绝。
3. `./gradlew test --continue --no-configuration-cache`：新测试通过，但完整测试任务未通过，另有以下四项失败。其失败断言所引用的动态实例、玩家贴图/地图、ray-cost shader审计、RT启动控制源码均未在本次修改：
   - `lightingLogicRepairTest`：`UPDATE must replace the snapshot rather than mutate topology storage`。
   - `playerAnimationContractTest`：`Hand map custom submit did not enter camera-local RT capture`。
   - `rayTracingCostAuditTest`：`Missing ray-cost audit seam: vec3 sunDiffuseContribution = vec3(0.0);`。
   - `rtActivationContractTest`：`Missing RT activation contract: gpuTraversalEnabled &= terrainLodPending.isEmpty();`。
4. `./gradlew modelEmissionTest assemble --no-configuration-cache`成功，`git diff --check`通过。未通过跳过测试将完整build报告为成功；以上四项未在本轮顺带修复。

日志：`/tmp/rtest-model-emission-red.log`、`/tmp/rtest-model-emission-green.log`、`/tmp/rtest-local-emission-build.log`、`/tmp/rtest-local-emission-suite.log`、`/tmp/rtest-model-emission-final.log`。

## 产物与验收边界

- 产物：`build/libs/rtest-0.1.0.jar`。
- SHA-256：`1be02097ab224c550763d9a1a71e0be0e73bfb600f0d907edf5bf6f29ad7dacf`。
- 构建保留该目录原先已有的本地未提交修改，没有回滚或覆盖其他工作。
- 变更前补丁、Scene源码、构建文件、维护入口及原部署JAR备份在`/tmp/rtest-local-emission-before/`。
- 未自动替换RTest实例JAR，未启动游戏，没有执行实际Vulkan画面验收或Mixin启动验收。Sodium0.9.2调用描述符已用本地依赖字节码核对，仍需在客户端实际启动时确认注入。
- 部署时先备份实例`mods/rtest-0.1.0.jar`，替换后重启客户端、重新捕获区块，再比较灯芯、灯罩、底座及火把/萤石的表现。不能仅重用旧RT场景缓存。
