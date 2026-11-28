# GPU 优化筛选与实际瓶颈核对

日期：2026-10-14。本轮用户要求继续检查 GPU 优化，随后指出离线测试不能代表真实收益。

## 结论与代码状态

本轮后处理候选已撤出主代码：包括工作组曝光归约、按阶段创建九个 specialized pipeline、关闭景深时跳过 CoC，以及对应的打包 SPIR-V。源码及二进制恢复到本轮开始时状态；上一轮上传优化保留。

候选补丁和离线回读证据保存在 `build/reports/gpu-compute-optimization-2026-10-14/`。这些记录只能用于独立算法的正确性和局部开销探索，不能证明 Minecraft 帧时间收益，也不能据此宣称哪种方案是实际最快。

原因：离线工具不执行实际场景的路径追踪、动态 BLAS/TLAS 更新和实时几何发布；测试时设备还可能运行游戏，进程间存在资源争用，计时波动明显。本轮尝试过保留原求和顺序、树形归约、pipeline specialization 和白平衡预计算，最终均未作为已验证的 GPU 性能优化保留。

## 当前实例的实际日志

来源：`/home/aruku/.minecraft/versions/RTest/logs/latest.log`。摘录和统计分别保存在上述本地证据目录的 `instance-telemetry.log`、`instance-summary.json`。

末尾十个 `baseline` 样本：extent 为 `854x480`，frame 30360–31440。以下是 GPU 分段时间的中位数：

| 阶段 | 时间 |
|---|---:|
| trace | 9.6735 ms |
| dynamic BLAS | 0.0855 ms |
| TLAS/sync | 0.3055 ms |
| post/display | 0.1715 ms |
| command total | 10.6095 ms |

按每个样本计算再取中位数，trace 占 command total 的约 92.8%，post/display 约 1.63%。后处理不是这组记录的主要瓶颈；即使把它完全消除，受测 command total 的理论节省也只在约 0.17 ms 的量级。上述样本不是固定场景的前后 A/B，也未排除额外 GPU 工作，不能用于证明优化增益或推算实际 FPS。

同期磁盘配置：`sunShadowSamples=16`、`giBounces=4`、`volumetricLightingQuality=3`、`volumetricShadowSamples=0`、`fsrQuality=native_aa`。按源码，高质量体积积分为 16 步，体积阴影预算 0 表示全步检查。该配置使表面太阳与体积可见性查询成为优先排查方向；仍需核对运行版本与受控场景。

## 后续性能选择条件

优先分析 trace 内部的表面光源可见性、体积光可见性、透明 any-hit/POM 与反弹开销。在同一世界、相机、分辨率和配置下比较实际游戏的 GPU trace/command total 中位数与长帧，而不是更改采样量后只比较 FPS。

当前源码已经把 BSDF directional energy 准备移到接收点并复用，并已有整数五次幂等优化；不把这些已有措施重新当成本轮新增。进一步外提 GGX/材质常量是否值得，需要同时检查 RT shader 寄存器生命周期和真实 trace 时间，不能只计数减少了多少次运算。

已有 `rayTracingCostAuditTest` 在未修改基线也失败，某些诊断 profile 的替换 seam 与当前 shader 不一致。使用该工具进行真实场景消融前必须修复并验证，不应把失败或未生效的 profile 当成测量证据。

## 构建与部署

撤出候选后执行 `./gradlew jar --no-configuration-cache`，成功，3 秒。

产物 `build/libs/rtest-0.1.0.jar` 的 SHA-256 恢复为 `b553d383038442d01311c06d01e8f2412851676c64a25d2372771353f7d46ee5`，与上一轮上传优化的已验证产物一致。未安装本轮 GPU 后处理候选，未重启或操控当前游戏；本轮没有新增的真实游戏 A/B 性能结论。
