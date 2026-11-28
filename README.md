# RTest

Minecraft 26.2 / NeoForge 26.2 的 Vulkan 光追实验 Mod。

## 功能

- F8 切换 RT，F9 打开设置。管线为场景捕获 → Vulkan RT → NRD 降噪（或原始 RT）→ 体积云 → FSR 3.1.5 / FSR 4 / DLSS 超分 → 后处理 → 原生手部与 UI；DLSS 光线重建直接重建原始 RT 并替代 NRD。
- 地形：增量 Section 捕获与 terrain LOD；`native/scene`（Rust + Rayon）并行读取 `.mca`、维护 `.lod` 区域缓存并做 Binary Greedy Meshing，单人与多人分别有各自的 LOD 来源与磁盘缓存。动态实体、方块实体及部分粒子走动态实例路径，未捕获对象回退原生栅格。
- ReSTIR 直接光照与条件后缀重放 / final gather，默认关闭。
- PBR companion map、流体捕获、太阳与天空、体积光；模型级发光让灯罩、底座随灯芯一致自发光。
- Prime 26.3 物理天空、方向透射、四波长有限段空气透视与独立 Sun/Moon SkyView。
- 可开关的半分辨率积云（`cloud*` 配置）。
- 材质与实例数据按脏区间差分上传。
- DLSS / DLSS RR：Windows NVIDIA RTX；原生 FSR 4.1.1 INT8：Linux，桥接源码在 `native/fsr4`。不满足条件的设备使用 FSR 3。

配置默认值见 `RayTracingClientConfig`，界面映射见 `RayTracingSettingsScreen`。

## 环境与构建

- Minecraft `26.2`，NeoForge `26.2.0.84`，Java `25`，Gradle wrapper。

```bash
./gradlew build
./gradlew test --no-configuration-cache
./gradlew runClient -Pgame_directory=/path/to/instance -Pgraphics_backend=vulkan
./gradlew installToInstance -Pinstance_directory=/path/to/instance/mods
```

Linux 默认开发实例为 `/home/aruku/.minecraft/versions/RTest/`，用上述属性可指向其他实例。Windows 实例准备 Java 25 与对应 NeoForge，在 `config/fml.toml` 设置 `earlyWindowControl = false`，启动器游戏参数加入 `--graphicsBackend vulkan`。NRD bridge 构建见 [`native/nrd/README.md`](native/nrd/README.md)。

## 许可

组合发行按 **GPL-3.0-only** 标识，见 `LICENSE`；第三方代码与资产保留各自许可，Prime 的附加许可只覆盖其声明部分。大气来源为 Prime `26.3` commit `3ab5f75e33de3f6947e96f4a4dd1406588e9e98b`，移植修改见 [`third_party/prime-atmosphere-26.3/PROVENANCE.md`](third_party/prime-atmosphere-26.3/PROVENANCE.md)。`./gradlew correspondingSource` 生成对应源码归档。

## 文档

- [`docs/README.md`](docs/README.md)：文档导航。
- [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md)：模块、数据流与修改入口。
- [`docs/MAINTENANCE.md`](docs/MAINTENANCE.md)：资源生命周期与排障。
- [`docs/restir-implementation.md`](docs/restir-implementation.md)：ReSTIR 实现。
- [`docs/prime-atmosphere-integration.md`](docs/prime-atmosphere-integration.md)：大气接线。
- [`docs/fsr4-ray-resolution-plan.md`](docs/fsr4-ray-resolution-plan.md)、[`docs/cloud-volume-integration-2026-11-22.md`](docs/cloud-volume-integration-2026-11-22.md)：FSR 4 与体积云接入记录。
- [`docs/CATALOG.md`](docs/CATALOG.md)：历史记录与证据目录。
