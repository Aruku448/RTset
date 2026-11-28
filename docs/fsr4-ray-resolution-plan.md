# RTset 集成记录：原生 Linux FSR 4 与漫反射光线采样密度

2026-11-06 将已有实验实现合入 RTest 源码。先前计划中的独立光照追踪网格仍是后续工作。

## 原生 Linux Vulkan FSR 4.1.1 INT8

F9 选择 FSR 时，设备功能、尺寸和资源满足条件即启用原生 FSR 4。初始化或调度失败、超出 3840×2160 或打开 FSR 概览时回退到 FSR 3。实际启用时日志会出现 `RTest using native Vulkan FSR 4.1.1 INT8`。现有测试 JAR 的实例日志已在 RX 7800 XT / RADV NAVI32 记录该行，画质及性能仍需单独验收。

桥接源码位于 `native/fsr4`，使用 [FSR-4.1.1-linux](https://github.com/johnpanos/FSR-4.1.1-linux) 的 C++20 Vulkan 后端及预处理资产。运行时使用 Linux 共享库、SPIR-V 和模型权重。

```sh
cmake -S native/fsr4 -B build/fsr4 -DFSR411_SOURCE=/absolute/path/FSR-4.1.1-linux-main
cmake --build build/fsr4
```

本地测试可通过 JVM 参数 `-Drtest.fsr4.library=/absolute/path/librtest_fsr4.so` 和 `-Drtest.fsr4.assets=/absolute/path/assets` 指定外部库与资产。也可把库与上游 `assets/`、`LICENSE`、`NOTICE.md`、`notices/` 放在 ZIP 根目录，再以 `./gradlew build -PrtestFsr4Bundle=/absolute/path/bundle.zip` 将其嵌入 JAR。保留上游许可、资产声明和对应源码。

## 漫反射光线采样密度

F9 的「漫反射光线采样密度」提供 100%、75%、50%、37.5%、25%、12.5% 六档，默认 100%。低档随机减少主命中后的漫反射续射，并以概率倒数补偿保留样本的权重。此设置保持主 RT 派发、深度和运动矢量的尺寸，离线渲染、诊断视图和 ReSTIR Suffix 活跃时保持全密度。

实机对比时固定重建画质和场景，检查各档 RT GPU 时间、漫反射噪声和时域稳定性。

## 本轮验证

Java 25 全量编译主源码通过，CMake 原生桥接构建通过，八种 ReSTIR/大气 raygen 组合经 shaderc 编译通过。Gradle 在沙箱中无法初始化文件锁服务，因此测试 JAR 使用现有 Gradle JAR 的元数据与依赖资源，替换为本轮编译的主类和当前资源，再嵌入新编译的 FSR 4 原生库与资产。已核对 ZIP 完整性、六档双语文本及四组模型权重。新测试 JAR 尚未部署到游戏实例或运行实机验证。
