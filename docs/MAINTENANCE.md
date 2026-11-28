# 维护与排障

> **文档状态：维护入口** · 整理核对：2026-10-11。当前事实以源码为准；旧验证不自动延续。[文档索引](README.md)

实现变化频繁，故障处理先查日志和源码。此页只保留排查入口，避免过期的绑定号、阈值和历史配置误导诊断。

## 资源与同步

- `RayTracingVulkanPass` / `VulkanAccelerationResources` 是 Vulkan RT 资源生命周期的主要入口；不要从 Probe 或 facade 越权释放其内部 handle。
- 对象的所有权、共享 frame encoder 规则、BLAS/TLAS 更新与 fence 语义以当前代码为准。录制、提交、等待和释放必须作为一个完整生命周期核对。
- 资源新增或更改时检查成功创建、部分失败清理、替换、关闭幂等性，以及 GPU 尚在使用资源时的退休策略。
- 不要把 `waitIdle()` 添加到常规逐帧路径；具体允许位置以实现与验证为准。
- 上传延迟从 `RayTracingMaterialBuffer`、`PackedBufferDelta` 和 `NativeBuffer.Mapped` 检查：PBR 仅发布批次内的追加数据；动态实例与运动元数据按最终 ABI 字节差分，实例缓冲重置后必须强制重写；脏区间取并集后由 VMA 批量刷新。保持前帧 fence 退休与 host→GPU barrier，不能以省上传为由跳过。
- 动态调度日志中的 `material bytes`、`instance bytes`、`metadata bytes` 是 pass 生命周期内累计写入字节，比较采样窗口增量；结合 `DYNAMIC_UPDATE`、`PBR_SYNC`、`FENCE_WAIT_CPU` 及 GPU AS/RT 计时判断瓶颈。2026-10-14 的数学验证、GPU 回读及构建边界见[上传与计算优化阶段报告](upload-compute-optimization-2026-10-14.md)。
- GPU 优化先用实例的 `gpu_steps` 确认耗时占比，再做同场景前后比较；`gpu_post_steps` 是后处理内部的嵌套时间，不能再加到 command total。离线 shader 回读可验证算法，但不能替代游戏帧时间。2026-10-14 的后处理候选撤回与实例瓶颈核对见[GPU 优化筛选记录](gpu-optimization-review-2026-10-14.md)。

## 常见问题定位

### RT 无法启动

检查是否使用 Vulkan 后端、Mixin 是否应用、设备 RT 扩展/功能是否可用，以及最近的 RT 初始化异常。查看 `RayTracingSupport`、`RayTracingProbe`、`RayTracingSmokeTest` 日志。

### 黑屏、旧帧或缺块

依次检查捕获数量与失败原因、场景/窗口/LOD 发布状态、RT dispatch 是否完成、保留上一帧图像的分支、输出图像和同步。`centerPixel` 单个值不能区分有效纯黑与未完成输出，结合状态日志判断。

### 灯罩、底座随灯芯一起自发光

世界光照与表面发光不是同一个量。检查 `RayTracingModelEmission` 和 `RayTracingScene.materialProperties`：完整模型包含任意正 `light_emission` 时，所有面只使用各自的模型发光值，零值面不能再被方块世界光照抬亮；完全未标注发光的原版/旧模型仍回退到方块亮度。检测必须在邻居面剔除前进行，不能按贴图或仅按可见面猜测。

Sodium 入口为 `SodiumDefaultModelEmitterMixin`、`SodiumBlockRendererMixin` 与 `SodiumTerrainCapture`。每个模型独立收集并快照其发光模式；未知上下文或Sodium不能保留的1–14发光值回退CPU，不读取顶点烘焙光反推自发光。运行 `./gradlew modelEmissionTest --no-configuration-cache`。更换JAR后重启并重新捕获区块；材质/灯树缓存必须来自新捕获。构建与测试边界见[局部发光修复报告](local-model-emission-2026-10-25.md)。

### 动态对象消失或重复

查看动态 admission/fallback 诊断与 raster fallback 条件；检查 capture 是否运行在最终顶点/模型提交 seam、RT 显示时序是否与原生绘制重叠。不要仅凭早期动态 placeholder 验证记录推断当前行为。

### FSR/NRD/DLSS 或后处理异常

检查资源是否打包、设备格式支持、shader 编译错误、输入尺寸与 history reset 日志。NRD native bridge 及版本/许可说明见 [`native/nrd/README.md`](../native/nrd/README.md)。DLSS/RR 还需核对平台、设备、运行库加载与回退日志，见 [集成记录](dlss-integration-2026-10-09.md)。当前不存在 Sundial 降噪器；参考 Sundial 的后处理由 `RtestPostProcessing` 管理。

### 体积云不显示、过暗或过亮

云由 `CloudVolumePass` 在 NRD 之后、上采样之前写入，半分辨率 march 读取 RT 深度截断，因此先确认 RT 本身出图、`cloudEnabled` 已开启，并检查日志中 `volumetric clouds disabled after initialization failure`。若只有云缺席，核对 `src/main/resources/rtest/cloud/*.bin` 与 `cloud_*.comp.spv` 是否打包、3D 纹理格式/尺寸是否与 `CloudVolumePass` 一致。亮度由 `cloudBrightness` / `cloudAmbient` 与太阳强度共同决定；云后天空与远景融合色读取 Prime SkyView LUT，关闭 Prime 大气或 LUT 不可用时回退到场景天空色/近似天色；云的位置与层厚由 `cloudBaseY` / `cloudThickness` 决定（世界高度，不是参照米）。性能问题先降低 `cloudViewSteps` / `cloudLightSteps`；当前实现没有时间累积与云影，不要用旧 Sundial 或 Prime 的云参数解释画面。重新生成噪声用 `python3 tools/gen_cloud_noise.py`，重新编译 shader 用 `scripts/compile_cloud_shaders.sh`。

Linux FSR 4 原生桥接的构建、打包和启用方式，以及漫反射光线采样密度六档，见 [集成记录](fsr4-ray-resolution-plan.md)。

### Shader 编译或 Vulkan validation 错误

从首个 shader compiler/validation 错误开始，核对 CPU 写入、descriptor layout、shader 声明、payload/SBT、图像 layout 与 barrier。避免先通过增大资源预算或插入全队列等待掩盖错误。

### 窗口、HDR 或显示颜色异常

记录后端、平台、surface formats/color spaces、配置和复现步骤；核对 `HdrSupport`、`NativeColorManagement` 及目标合成器行为。跨平台历史观察不能泛化为普遍结论。

## 构建与实机

```bash
./gradlew test --no-configuration-cache
./gradlew build
```

只在相关变更需要时运行。Java contract tests 不执行完整 GPU/画质验收；需分别说明构建结果和实机结果。实例与环境记录见 [`instance-validation.md`](instance-validation.md)。
