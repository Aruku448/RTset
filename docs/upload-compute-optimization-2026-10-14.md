# 上传与计算优化阶段报告

日期：2026-10-14。检查基线：`f4a238c5b24132da470b2312ee685f21958b4b54`。

## 范围与结果

本轮检查逐帧动态实例、运动元数据、PBR 追加、光树页差分和大气月光准备。优化采用精确字节差分、连续记录分组与区间并集，保持采样预算、光照模型、GPU buffer ABI 和前帧 fence/host barrier 语义。

- `PackedBufferDelta` 比较实际序列化记录，输出相邻脏记录的最大连续段；没有变化时不映射、不写入。动态实例按最终 GPU 输入判断 TLAS 更新，重复捕获和仅运动历史标志变化不再触发无效实例重写。BLAS 构建后刷新 TLAS 的独立条件仍由 pass 保留。
- 动态实例和运动元数据仅写变化槽位；首次使用、场景发布或实例范围重置时，实例数据强制完整恢复。上传快照只在 mapped flush 成功后提交。
- PBR 元数据及 normal/specular 像素改为批量内存复制，仅登记新增区间及计数头；初始化也仅刷新实际初始化范围。固定 64 MiB 分配保持不变。
- PBR 初始进度取自已上传快照，追加进度取自批次最后一个 mapIndex。场景发布复用 PBR 缓冲时不再把 registry 当前数量误作上传进度，避免跳过新纹理或提前公布缺失数据。
- `NativeBuffer.Mapped` 在登记有序相邻区间时直接合并，结束时取精确并集，再每最多 128 段调用一次 `vmaFlushAllocations`；空差分不调用 native flush。VMA 负责非一致内存的 atom 对齐和一致内存的跳过。
- 光树页比较使用 JDK 数组比较接口；无有效月光源时不再准备未使用的月光相函数表插值。
- 动态日志补充实例和运动元数据累计写入字节。性能比较应使用同一 pass 的窗口增量。

## 数学开销边界

设槽位数为 N，每条记录 s 字节，实际变化 C 个槽位，组成 R 个连续段。

- 精确比较最坏 O(Ns)，写入量从任一变化即 Ns 降为 Cs。既定整记录写入粒度下，每个脏记录至少需写一次，最大连续段分组达到不覆盖干净记录条件下的最少写入段数。
- 有序区间并集为线性扫描；乱序先排序，最坏 O(R log R)。并集后的原生批量调用数为 `ceil(R / 128)`。这不是包含设备缓存、PCIe 和驱动固定开销的全局最小延迟证明。
- 新增两份动态实例字节数组共 8192 字节；最终实例序列化与比较会增加固定 CPU 工作，是否由少写入和少 TLAS 更新抵消，需游戏内测量。

64 槽且仅一槽变化的例子：

| 数据 | 原写入量 | 新写入量 | 减少 |
|---|---:|---:|---:|
| 实例记录 | 4096 B | 64 B | 98.4375% |
| 运动元数据 | 7168 B | 112 B | 98.4375% |
| 完全相同的实例输入 | 可能因重复捕获的运动/历史状态而重写 | 0 B | 以最终字节为准 |

新增一套两张 32×32 RGBA PBR 纹理的请求刷新覆盖从整个 64 MiB 分配降为 `2×32×32×4 + 10×4 + 4 = 8236 B`，不含 VMA 的 atom 对齐。这是 CPU 写入/请求刷新覆盖的分析，不能直接解释为总线传输量或帧时间：一致内存原本就可由 VMA 跳过刷新。

## 验证证据

最终针对性验证与打包：

```bash
./gradlew jar dynamicUploadBatchTest dynamicTlasInstanceContractTest mappedUploadMathTest rayTracingPbrMaterialsTest vulkanResourceLifecycleTest rayTracingAtmosphereShaderTest incrementalGeometryContractTest -Pupload_gpu_validation --no-configuration-cache
```

结果：成功，6 秒，15 项任务中 12 项执行、3 项缓存/无变化。包括：两种记录步长各 300 组随机差分及强制写入，与完整写入参考逐字节一致；单槽变化、首次全零初始化、重复捕获、BLAS 地址替换、强制恢复和非法布局检查；PBR payload/头/干净间隙的精确写入与 flush 覆盖；实际 legacy/physical raygen shader 编译。

原生 GPU 检查：`AMD Radeon RX 7800 XT (RADV NAVI32)`。300 个非对齐且离散的区间跨越 3 次 VMA 批量调用；GPU 复制后的全部 64 KiB 回读与独立 CPU 参考一致，空批次也通过。所选内存 flags 为 `0xe`（HOST_VISIBLE、HOST_COHERENT、HOST_CACHED）；此检查没有覆盖非一致内存的实际 flush，也没有启用 Vulkan validation layer。它验证原生批次参数、分批、GPU 复制和回读，不是 Minecraft 画质或性能实测。

全量构建先运行 `./gradlew build --continue --no-configuration-cache`，发现四个原有失败：

| 任务 | 失败原因 |
|---|---|
| `lightingLogicRepairTest` | 仍要求旧的原地 UPDATE snapshot 源码语句 |
| `playerAnimationContractTest` | Hand map capture 旧源码断言不匹配 |
| `rayTracingCostAuditTest` | `sunDiffuseContribution` 替换 seam 与当前 shader 不匹配 |
| `rtActivationContractTest` | 仍要求 `gpuTraversalEnabled &= terrainLodPending.isEmpty();` |

四项已在独立导出的未修改 HEAD 源码中重新执行，复现相同失败；基线使用当前已生成的 Minecraft artifacts，排除重复生成任务。本轮未更改这四项功能或断言。另一个原有 `incrementalGeometryContractTest` 引用已删除的 `restirHistoryReady`，已按当前源码改为验证 `restirHistoryReadyMask` 的 domain/DI/suffix 保留规则。

排除四项已复现基线失败后的构建：

```bash
./gradlew build --no-configuration-cache -x lightingLogicRepairTest -x playerAnimationContractTest -x rayTracingCostAuditTest -x rtActivationContractTest
```

结果：成功，40 秒，73 项任务中 69 项执行、4 项无变化。随后增加上传字节日志并运行前述最终针对性验证和 jar 打包，结果通过。

最终产物：`build/libs/rtest-0.1.0.jar`。
SHA-256：`b553d383038442d01311c06d01e8f2412851676c64a25d2372771353f7d46ee5`。

原始命令日志保存在 `build/reports/upload-optimization-2026-10-14/`，属于可清理的本地构建证据；本报告保留关键结果。未部署游戏实例，未测 FPS、游戏内 CPU/GPU 帧时间或渲染图像差异；这些仍需实机验证。保留前帧 fence 的原因是当前资源复用依赖它，不适合直接删除等待来减少延迟。
