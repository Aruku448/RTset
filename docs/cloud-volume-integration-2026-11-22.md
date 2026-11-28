# 体积云接入 RT 管线（2026-11-22）

> **文档状态：阶段实现记录** · 记录本轮接入范围、构建证据与未验证项。当前行为以源码为准。

## 起因与边界

用户希望参考本地 Ray 着色器包（`/home/aruku/桌面/ray`）的体积云与后处理，把相应能力接入 RTest 的 Vulkan RT 管线。

许可边界：Ray Shader License 1.0 允许学习并在**不同作品**中实现其技术/算法（§1.6），但禁止把代码复制进其他作品，也禁止把其噪声、LUT、镜头数据等生成资产单独取出再分发（§2.2）。因此本轮：

- 只参考算法与视觉方法，shader、Java、Python 全部独立重写；
- 3D/2D 噪声由本仓库 `tools/gen_cloud_noise.py` 用自己的实现生成，没有复制 Ray 的 `.dat`；
- 没有移植 Ray 的 Iris 专用接口（customTexture、colortex、FrameData、设置宏）。

## 本轮实现

RT 之前只有 Prime 大气/有限段空气透视与后处理里的雨雾，没有云。新增单层积云：

| 部分 | 文件 |
|---|---|
| 噪声生成 | `tools/gen_cloud_noise.py` → `src/main/resources/rtest/cloud/*.bin` |
| 视线 march | `src/main/resources/rtest/shaders/cloud_march.comp(.spv)` |
| 深度感知上采样/合成 | `src/main/resources/rtest/shaders/cloud_composite.comp(.spv)` |
| Vulkan pass | `src/main/java/com/rtest/client/fsr/CloudVolumePass.java` |
| 管线接入 | `RtestFsr3`：NRD/原始路径之后、FSR3/DLSS 之前 |
| 配置/UI | `RayTracingClientConfig`（`cloud*`）、`RayTracingSettingsScreen`、`en_us`/`zh_cn` |

数据流：

1. 半分辨率 march 读取全分辨率 RT 深度（`0.05 / viewZ` 的倒数换回视距），把射线截断在不透明表面；
2. 云层用世界高度平面求交（`cloudBaseY` 与 `cloudThickness`），参照空间厚度固定 2200 m，水平缩放由层厚反推；
3. 密度 = 天气图 2D 覆盖 × 积云高度剖面 × 3D Perlin-Worley/billow 侵蚀 × 高频细节侵蚀；
4. 光方向做指数步长 march，用幂律衰减的八度和多阶散射 + 双叶相函数 + powder，避免厚云中心全黑；
5. 输出 `rgb = in-scatter, a = transmittance`；
6. 全分辨率合成按深度双边上采样后写入 `sceneColor = scene * T + S`。

默认 `cloudEnabled=false`，避免未实测的新画面改变现有默认输出。参数：`cloudCoverage`、`cloudDensity`、`cloudBaseY`（默认 192）、`cloudThickness`（256）、`cloudBrightness`、`cloudAmbient`、`cloudViewSteps`（32）、`cloudLightSteps`（5）。

失败处理：云 pass 初始化或录制抛异常时记录 `RTest volumetric clouds disabled after initialization failure` 并停止重试，不中断 RT 主路径。

## 验证

已执行：

- `glslangValidator -V --target-env vulkan1.2` 编译两个 compute shader；
- `spirv-val` 校验 SPIR-V；
- `./gradlew compileJava --offline` 通过；
- `./gradlew cloudVolumeContractTest` 通过：push constant 128/16 字节、descriptor 绑定、SPIR-V 魔数与噪声文件尺寸与 Java 侧一致；
- `./gradlew jar --offline` 通过，确认 `rtest/cloud/*.bin` 与 `cloud_*.comp.spv` 已进入 jar；
- 用同一套 Python 噪声与密度/光照公式做 128×80 CPU 预览，确认云层出现、透射率与散射量级非零（mean T≈0.55，S 均值≈0.8，取太阳强度 12 的相对单位）。

未执行/未证明：

- 没有启动游戏，`vkCreateImage3D`、descriptor、barrier、上传与合成顺序未经过 Vulkan validation 或实机画面验收；
- 未测半分辨率 march 的 GPU 耗时；
- 云的亮度与 Prime 天空的绝对辐射匹配仅按 `sunIntensity` 近似，未对实机色阶；
- `./gradlew test` 在既有 `lightingLogicRepairTest`（TLAS UPDATE 拓扑断言）处失败，与本轮文件无关，未作为云验证证据。

## 已知限制与后续候选

- 只有单层积云，没有中/高层云、云影贴图、天气图时间演进、时间累积去噪；半分辨率边缘依赖深度双边滤波。
- 未处理相机进入云内时的均匀雾；云不改变 RT 表面光照。
- 后处理方面，RTest 已有自动曝光、DOF、运动模糊、bloom、AgX/ACES、色差、CAS、暗角与色调映射，覆盖了 Ray 后处理的大部分环节。尚未移植且值得单独评估的是：物理镜头预设/畸变/鱼眼、镜头 ghost/flare、局部 tonemap、3D LUT 与更细的 grade 曲线。它们应作为独立任务接入 `RtestPostProcessing`，不要和云 pass 混在一起。

重新生成与编译：

```bash
python3 tools/gen_cloud_noise.py
scripts/compile_cloud_shaders.sh
```

## 第二轮：按 Ray 的尺度与结构重写（同日）

首轮实机截图显示云呈大量小碎块、颜色偏青灰、远景无融合。根因是参照尺度比 Ray 小一个数量级（`SHAPE_PERIOD` 2.6 km vs Ray 默认 10.8 km）、侵蚀过强、覆盖映射过满、光照缺少近场/天空光学深度与远景淡出。

重写 `cloud_march.comp`：

- 参照层厚 2200 m → 4500 m；默认云底 180、厚度 320 格。
- 尺度按 Ray 默认：cell 周期 54 km（大/中/小 6.8/3/1.7 km）、shape 10.8 km、detail 270 m、curl 5.4 km、weather 131 km。
- 密度改为 Ray 的层次结构：大/中/小 cumulus cell（份额 0.55/0.55/0.3，背高 1.0/0.65/0.4）+ 穹顶高度剖面 + 相邻大云清空 + 底噪/底 ramp + 3D shape/billow/turret 分级侵蚀 + 边缘 haze/core ramp + 液水量。
- 光照：幂律透射、近场 `odNear`（前 4 步）、太阳方向 7 步指数步长、天空光学深度 2 步、4 octave 多重散射 + `MS_GAIN`、powder 方向修正、银边、底暗/环境光衰减。
- 远景：读取合成前场景色作为云后天空，按距离 fade（不再 8000 格硬截断），并加指数空气透视。
- 资源：新增 `cloud_cells.rgba8.bin`（大/中/小 cell）与 `cloud_weather.rgba8.bin`（25 km 级覆盖）；`cloud_noise` 移除。march 绑定增至 7（新增 cells/weather/sceneColor）。

新的默认配置（同时更新实例 `rtest-client.toml`，原文件已备份）：`cloudCoverage=0.5`、`cloudDensity=0.35`、`cloudBaseY=180`、`cloudThickness=320`、`cloudAmbient=0.3`。

仍未移植：相机内均匀雾、云影贴图、中/高/积雨云、Bayer 时间累积与重投影、天空 LUT 色彩匹配。实机验证未执行。

## 第三轮：云色接入 Prime SkyView LUT（同日）

云的后方天空色、远景淡出与天顶环境光改为读取 Prime 26.3 的太阳侧 SkyView LUT：

- `RtestFsr3.setAtmosphereSky(view, eyeRadiusKm)` 每帧接收 `RayTracingAtmosphere.skyView()` 与当前眼半径；
- `CloudVolumePass` 新增 binding 7（`rgba32f` SkyView）与 1×1 零辐射占位图，LUT 不可用或 `primeAtmosphereEnabled=false` 时回退到 `sceneColor`/近似天色；
- 眼半径通过既有 push constant 的 `up.w` 传入（单位 km），shader 内用 `RayTracingAtmosphereShader` 的 chart 坐标与对数辐射解码查询；
- `skyRadiance`（云的天顶环境光）与 `skyBehind`（远景/空气透视融合色）均来自 LUT，并为夜间保留 `sunIrradiance * 0.03/0.05` 的微弱下限。

LUT 每帧在 RT ray dispatch 前由 `RayTracingAtmosphere.recordSky` 更新，云 pass 在其后录制，读取的是当前太阳状态的 LUT。未实机验证。

## 水面涟漪场（已回退）

水面模拟/水波法线实验在实机验证中出现近场规则条纹、TIR 死黑且无法稳定复现参考效果，相关 `WaterFieldPass`、`water_simulation.comp`、raygen 水场绑定与配置已全部移除。Ray 的水面模拟思路不再作为当前 RT 管线的一部分。
