# 开发说明

> **文档状态：维护入口** · 整理核对：2026-10-11。当前事实以源码为准；旧验证不自动延续。[文档索引](README.md)

本文只提供源码导航和稳定的数据流概览。类职责、绑定布局、配置范围等易变细节以代码为准，避免在文档维护第二份实现。

## 环境

Minecraft 26.2，NeoForge 26.2.0.84，Java 25。使用仓库 Gradle wrapper。Vulkan RT 需要受支持的 Vulkan 后端/设备；编译通过不等于运行或画面通过。

## 主要入口

| 区域 | 入口 | 责任 |
|---|---|---|
| Mod/config | `RTest.java`, `RayTracingClientConfig.java` | 注册与客户端参数；默认值在配置源码 |
| 生命周期/捕获 | `RayTracingProbe.java`, `RayTracingScene.java`, `RtPlatformHooks.java`, `NeoForgeRayTracingHooks.java` | 启停、Loader 无关 SPI、可见 Section、多线程捕获与发布协调 |
| 地形 LOD / Rust | `RayTracingTerrainLod.java`, `RayTracingTerrainLodScheduler.java`, `RayTracingTerrainProxyStore.java`, `NativeSceneBridge.java`, `NativeVoxelLodBuilder.java`, `SaveRegionLodLoader.java`, `MultiplayerLodCache.java`, `LoadedWorldMeshService.java`, `native/scene/` | 构建/调度代理几何、Rust 并行 `.mca` 读取与 Binary Greedy Meshing 体素 LOD、4x4x4 Region 增量合并 FFI、Rust `.lod` 区域缓存编解码、材质调色板打包、局部光树建树与词差分扫描 |
| 动态几何 | `DynamicEntityGeometry.java`, `DynamicInstanceRegistry.java`, `DynamicTlasInstanceWriter.java` | 快照、admission、实例身份与 TLAS 数据 |
| RT/Vulkan | `RayTracingVulkanPass.java`, `VulkanAccelerationResources.java` | Vulkan 资源、pipeline、dispatch、同步和清理；静态地形材质通过 `SectionMaterialCache` 的 4 MiB `DEVICE_LOCAL` Slab + staging copy + 地址位标签 BDA 上传 |
| 增量上传 | `RayTracingMaterialBuffer.java`, `MaterialPalette.java`, `PackedBufferDelta.java`, `DynamicMaterialDelta.java` | 静态地形经 `uvec4` 去重材质调色板与 SlabPool 上传（32 B/tri 精模与 16 B/tri 粗 LOD，支持 Rust 加速打包与词差分）；动态实例直接差分写入原始 `vec4`（112 B/tri）以避免调色板膨胀 |
| Shader | `RayTracingShaders.java`, `RayTracingShaderRaygen.java`, `WorldRadianceCache.java` | RT shader 组装与路径主循环（含 4 层 Nested Dielectrics 介质栈、GGX 粗糙透射、LabPBR RGB 金属 F0 / SSS、水下体积单次散射、Ray Cones Mipmap LOD、接收面法线朝向光树采样与 `WorldRadianceCache` 模块）；BSDF、相机段大气输运、发光体逻辑分别在 `RayTracingShaderBsdf`、`RayTracingShaderAtmosphereTransport`、`RayTracingShaderEmitters`；compute shader 在 `src/main/resources` |
| Denoise/upscale | `fsr/NrdDenoiser.java`, `fsr/RtestFsr3.java`, `fsr/RtestFsr3Upscaler.java`, `fsr/DlssReconstruction.java` | NRD、FSR3 与 DLSS/RR；模式见 `RtestDenoiserMode` / `RtestUpscalerMode` |
| 后处理 | `fsr/RtestPostProcessing.java` | 参考 Sundial 的独立后处理；不是已删除的 Sundial 降噪器 |
| 体积云 | `fsr/CloudVolumePass.java`, `resources/rtest/shaders/cloud_*.comp` | 半分辨率积云 march，在 NRD 之后、上采样之前合成；噪声资产由 `tools/gen_cloud_noise.py` 生成 |
| ReSTIR | `RayTracingRestirShader.java`, `RestirLayout.java`, `RayTracingShaderRaygen.java` | DI reservoir、随机 tape 后缀 replay 与 gather |
| Sodium bridge | `SodiumTerrainMeshCache.java`, `mixin/sodium/`, `compat/sodium/` | 可选 Sodium 地形捕获（零对象原生 Quad 快照 + 0..15 自发光透传）；版本门控与回退见兼容记录 |
| Render hooks | `src/main/java/com/rtest/mixin/` | Minecraft/NeoForge seam；修改前核对目标方法调用时序 |

## 渲染概览

1. F8 请求启用/停用。`RtPlatformHooks` 与 `NeoForgeRayTracingHooks` 解耦生命周期；Probe 采集可见场景快照，交由多线程 Worker 与 `LoadedWorldMeshService` 并发构建。
2. 远景 LOD 由 Rust `native/scene`（`SaveRegionLodLoader` 并行读取 `.mca` + `rtest_lod_cache/*.lod` 区域缓存 + Binary Greedy Meshing）与 `MultiplayerLodCache` 提供，按 `128³` Region 合并提交至 `RayTracingVulkanPass` 构建 BLAS/TLAS。
3. 静态地形/材质与动态实例数据提交给 RT pass；场景、视距和 LOD 更新按实现接受并发布。
4. RT 输出进入 NRD 或原始路径；随后可选体云 march/合成，再进入所选 FSR3 / DLSS 重建（DLSS RR 替代 NRD）。大气合成、云与后处理的具体先后顺序以 `RtestFsr3` 为准。
5. 原生后续阶段继续负责未替换的内容，包括手部与 UI。对象无法进入动态 RT 时由其 raster fallback 策略处理。

细节随代码变化；不要从本页推导 descriptor binding、buffer stride、具体模型白名单或帧预算。

原生 Linux FSR 4 与漫反射光线采样密度见 [集成记录](fsr4-ray-resolution-plan.md)。体积云的接入范围、许可边界与未验证项见 [阶段记录](cloud-volume-integration-2026-11-22.md)。

## 修改与核对

- 新配置放在 `RayTracingClientConfig`，界面映射见 `RayTracingSettingsScreen`。
- 清理 shader 状态时核对生成源码中的写入、消费与跨文件拼接；修改 CPU/shader ABI 时同步检查 writer、descriptor、声明和已有 contract tests。
- 修改捕获 seam 时核对 Mixin 目标、原版调用顺序及失败回退；避免重复绘制或吞掉原生对象。
- 修改 GPU 资源时检查创建、异常清理、重建、关闭和 submission 生命周期。
- Terrain traversal ABI 如有修改，更新 `terrain-traversal-abi.md`；其中 GPU traversal 是集成于 RT pass 的实验路径，当前配置定义默认开启，实际激活仍受能力/LOD 条件与回退控制。

按需运行 `./gradlew test --no-configuration-cache` 或 `./gradlew build`。测试不替代 Vulkan GPU 与画面验收。实机证据写入 `instance-validation.md`，记录日期和测试范围。
