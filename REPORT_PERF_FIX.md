# Caustica 着色器编译与 RT 管线冷启动性能修复报告

**分支**：`feat/aaa-visual-upgrade`  
**测试环境**：Windows 11 x64 / AMD Ryzen 7 9800X3D (16T) / 32 GB DDR5 / NVIDIA GeForce RTX 5070 Ti (16 GB VRAM, 驱动 `621.01`, Vulkan `1.4.357`, `EXT SER` + `OMM` 开启) / Java 25.0.2 (`-Xmx8G -XX:+UseZGC`) / Minecraft 26.2 Fabric

> 所有 Wave 1 与 Wave 2 渲染特性及配置开关均完整保留（体积云、半分辨率雾与局部光锥、丁达尔光柱、ReSTIR DI/GI、LabPBR、DLSS-RR/FG、LOD 重构、植被风场与环境微粒），未删减任何功能。

---

## 1. 架构与核心改动概览

```mermaid
flowchart LR
    Primary["world primary.rgen<br/>(156.5 KB, 仅几何求交与 Guide)"] --> CloudMap["cloud_map.comp<br/>(58.7 KB)"]
    CloudMap --> FogHalf["fog_half_res.comp<br/>(151.6 KB, 半分辨率雾/光锥/光柱)"]
    FogHalf --> CamMedia["camera_media.comp (新增)<br/>(296.2 KB, 双边上采样/全分辨率回退 + 主体积云)"]
    Primary --> CamMedia
    CamMedia --> Indirect["world indirect(_ser).rgen<br/>(1.19 MB, 单次读取 cameraMedia + 路径追踪/ReSTIR)"]
    Indirect --> Post["DLSS-RR -> Exposure -> Bloom -> Display"]
```

1. **治理 Mega-Raygen 与循环展开爆炸**：
   - 在 `weather.slang`、`water.slang`、`indirect.rgen.slang`、`restir_gi.slang`、`ambient_effects.slang`、`rain.slang`、`godrays.slang`、`lighting.slang`、`dynamic_lights.slang`、`closest_hit.rchit.slang`、`sky.slang`、`guides.slang`、`fog_half_res/main.comp.slang` 及 `rain/main.comp.slang` 中为所有非极小固定循环显式添加 `[loop]`。
   - 结构化折叠重复展开的噪声、云层、水体焦散、雾段与光网格遍历（`weatherNoise2Periodic` / `weatherNoise3Periodic` / `weatherCloudDomainWarpPrepared` / `weatherFbm*Octaves` / `weatherWorleyFbmPeriodicOctaves` / 合并统一 `weatherCloudDensityPrepared` / 双层云循环合并 / 8 邻角扁平化 `weatherGatherStaticLightsAt` / 合并 `weatherGatherLocalLights` / `waterCaustic` / `waterGodRayShafts` / NEE 与 SSS 共享 `weatherCelestialTransmittance`），并修复 `weatherMarchDeckInternalAt` 两处 `continue` 未推进步长 `p/t` 的隐患。
   - 拆分主相机段体渲染至独立渲染分辨率计算管线 **`RtCameraMediaPipeline`**（`shaders/pipelines/camera_media/main.comp.slang`），将半分辨率雾双边上采样、轮廓回退、全分辨率雾/局部光锥/丁达尔光柱及主视角双层体积云统一输出至 `cameraMedia`（`RGBA16F`）；`indirect.rgen` 主段仅做一次贴图读取，次级反射/间接段使用无阴影遍历的轻量 `weatherMarchFogSecondary`。
   - 针对 NVIDIA Blackwell (`621.01`) RT 后端特性保持 `OpTraceRayKHR` / `RayQuery` 调用链无 `DontInline`，仅对 `weather.slang` 中 4 个纯数学云/雾核心函数保留 `[noinline]`，兼顾编译期零崩溃与 GPU 稳定运行。
2. **消除着色器变体与死代码冗余**：
   - 确认运行期仅按设备 `EXT SER` 能力创建唯一一条世界 RT 管线（`indirect_ser.rgen.spv` 或 `indirect.rgen.spv`），所有质量档位与开关均通过 `WorldPush` / Push Constants 动态控制；`CAUSTICA_ENABLE_EXT_SER` 为唯一编译期宏分支。
   - 删除完全未使用的死着色器 `shaders/pipelines/world/shadow.rmiss.slang`。
   - 为 `GenerateRtBindings` 反射调用添加 `-no-codegen`，消除反射阶段冗余生成的 `10.2 MB` 临时 SPIR-V。
3. **异步管线创建 + 磁盘持久化 `VkPipelineCache`**：
   - 新增 `RtPipelineCache`（`cache/<name>.vkcache`），以 72 字节校验头（`MAGIC=CRPC`、`vendorID`、`deviceID`、`driverVersion`、16B `pipelineCacheUUID`、32B 配置+SPIR-V SHA-256 哈希，原子落盘）接入 `RtPipeline` 及 4 条天气计算管线，并补充单元测试 `RtPipelineCacheTest`。
   - 将世界 RT 管线与天气计算管线创建移至后台守护线程 `Caustica-RT-Pipeline-Compiler`（带 generation 取消与 `destroy()` 安全回收）；编译期间主线程保持 `glfwPollEvents()` 响应、暂停 `RtTerrain.update`，并通过 `GuiMixin` 在屏幕顶部显示 `"Compiling RT pipelines (first launch)..."` 进度提示；`VisualTestDriver` 等待 `isWorldPipelineReady()` 再推进测试。
   - 清理临时最小化规避脚本 `audit_artifacts/aaa/tools/watch_scene_hidden.ps1`，并将 `run_wave2.ps1` 恢复为 `fullscreen:false`。
4. **Gradle 构建串行化与按文件增量编译**：
   - 在 `gradle.properties` 设置 `org.gradle.parallel=false` 与 `org.gradle.workers.max=1`，并在 `build.gradle` 新增 `SlangCompilerLock`（`maxParallelUsages=1`）串行化所有 `slangc` 任务。
   - 将 `CompileShaders` 改造为基于 Slang import 依赖图的 `@Incremental` 增量任务；默认关闭 SPIR-V 调试符号（`-g0`，可通过 `-PshaderDebug=true` 按需开启）；仅对变更产物执行 `spirv-val`，并拆出独立校验任务 `validateShaders`。
5. **联调中同步修复的稳定性与画质缺陷**：
   - 修复 `AmbientParticleSystem.scanSections` 中所有 `ScanTask` 扫描完 `4096` 方块后 `step=0` 导致主渲染线程死循环卡死的问题。
   - 修复雨效合成切换输入视图时 `RtDisplayPipeline` / `RtBloomPipeline` 触发 `VUID-vkUpdateDescriptorSets-None-03047` 的描述符同步问题。
   - 修复 ReSTIR 画面中的 `16×16` 方块色块问题：将次级/玻璃透射/反射/粒子/ReSTIR GI 命中改为按实际 3D 命中点执行逐像素光网格采样（`allowTilePool=false`），同时将 `RtRisPool` 扩至 128 槽位、按槽位分层采样 tile 深度与独立混合抽样，并在主表面读取时采用抖动 `3×3` 邻域 tile 混合（1,152 候选），彻底消除 `x % 48 == 0` 网格块状伪影（旋转场景边界梯度比由 `2.59×` 降至 `0.87×`）。

---

## 2. 着色器产物前后对比

| 产物 / 指标 | 改造前 | 改造后 | 变化 |
|---|---:|---:|---:|
| `.spv` 产物总数 | 32（含死着色器 `shadow.rmiss.spv`） | 32（移除 `shadow.rmiss.spv`，新增 `camera_media/main.comp.spv`） | 结构拆分净持平 |
| 全部 `.spv` 总体积 | **~53.3 MB** | **3.37 MB (3,449.0 KB)** | **缩小 15.8×** |
| `world/indirect_ser.rgen.spv` | **24,247.5 KB**（318,455 指令，832 循环，54 `OpTraceRayKHR`，76.8% DebugInfo） | **1,191.8 KB**（67,947 指令，155 循环，35 `OpTraceRayKHR`，0.8% DebugInfo） | **体积缩小 20.3×，指令减少 4.7×，循环减少 5.4×** |
| `world/indirect.rgen.spv` | **24,239.4 KB**（318,285 指令，832 循环，55 `OpTraceRayKHR`） | **1,189.4 KB**（67,831 指令，155 循环，36 `OpTraceRayKHR`） | **体积缩小 20.4×，指令减少 4.7×** |
| `camera_media/main.comp.spv` | *(原内联于 `indirect*.rgen`)* | **296.2 KB**（16,077 指令，42 循环） | 独立计算 Pass |
| `world/primary.rgen.spv` | **1,055.2 KB**（9,307 指令） | **156.5 KB**（8,045 指令） | **缩小 6.7×** |
| `fog_half_res/main.comp.spv` | **1,090.0 KB**（8,505 指令） | **151.6 KB**（7,821 指令） | **缩小 7.2×** |
| `rain/main.comp.spv` | **644.4 KB**（6,476 指令） | **124.2 KB**（6,493 指令） | **缩小 5.2×** |
| `world/closest_hit.rchit.spv` | **540.8 KB**（5,559 指令） | **108.2 KB**（5,519 指令） | **缩小 5.0×** |
| `cloud_map/main.comp.spv` | **614.7 KB**（4,707 指令） | **58.7 KB**（2,943 指令） | **缩小 10.5×** |
| `world/sky.rmiss.spv` | **241.8 KB**（1,612 指令） | **39.8 KB**（1,612 指令） | **缩小 6.1×** |
| `world/shadow.rmiss.spv` | **44.6 KB**（未使用） | **已删除** | 消除死产物 |
| 反射阶段临时 SPIR-V（`generateRtBindings`） | **10,187.2 KB** | **0 KB**（`-no-codegen`） | 消除冗余代码生成 |
| 运行期创建的 RT 管线数量 | 1（按硬件 SER 能力单选） | **1**（按硬件 SER 能力单选，无双管线冗余） | 确认唯一 |

---

## 3. 构建性能前后对比

| 指标 | 改造前 | 改造后 | 变化 |
|---|---:|---:|---:|
| 全量 `compileShaders`（`--rerun-tasks`，32/32 + `spirv-val`） | ~16 分钟总构建的主耗时 | **26.78 s** | **约提速 35×** |
| `compileShaders compileJava test`（增量 / 含全量着色器） | **~16 分钟** | **11.90 s**（增量）/ **~39 s**（含全量重编） | **提速 ~25×** |
| 单文件增量 `compileShaders`（改 `camera_media/main.comp.slang`） | 触发全量重编 | **2.59 s**（`compiled 1/32`） | 精确按文件增量 |
| 无变更 `compileShaders`（`UP-TO-DATE`） | — | **1.37 s** | 零重编 |
| 独立校验任务 `validateShaders`（32 模块全验） | 绑定于每次构建 | **3.12 s**（32/32 全通过） | 独立按需执行 |
| 最大并发 `slangc.exe` 进程数 | **2** | **1** | 严格串行 |
| 单进程 `slangc.exe` 峰值内存 | **13.3 GB** | **1.11 GB WS / 1.10 GB Private** | **降低 12.0×** |
| 多进程合计 `slangc.exe` 峰值内存 | **17.2 GB** | **1.11 GB WS / 1.10 GB Private** | **降低 15.5×** |

---

## 4. 运行期冷 / 热启动对比

| 指标 | 改造前 | 改造后（首次真冷启动，无驱动缓存与 `.vkcache`） | 改造后（清空 `.vkcache`，命中系统驱动缓存） | 改造后（二次热启动，命中磁盘 `.vkcache`） |
|---|---:|---:|---:|---:|
| `RtPipeline.create` 耗时 | **> 12 分钟**（主线程阻塞卡死未完成） | **19.54 s**（`19,535 ms`, `cache=MISS`, `blob=3047 KB`） | **152 ms**（`cache=MISS`，并重写 5 份 `.vkcache`） | **27 ms**（`cache=HIT, reason=validated`） |
| `java.exe` 峰值内存（JVM `-Xmx8G`） | **15.5 GB**（原生 `ptxas` 暴涨 +10.7 GB） | **~8.19 GB WS / 4.60 GB Private**（编译期）；实机全流程 **7.27 GB WS / 5.69 GB Private** | **7.27 GB WS / 5.69 GB Private** | **7.40 GB WS / 5.50 GB Private** |
| 窗口未响应（`AppHangB1`） | 持续未响应白屏 | **0 次未响应**（异步编译 + 屏幕提示） | **0 / 74 采样未响应** | **0 / 80 采样未响应** |
| 落盘缓存 `run/cache/*.vkcache` | 无 | 5 份共 **3,802.3 KB**（`world-rt-pipeline` 3,047.2 KB、`camera-media-compute` 348.8 KB、`fog-half-res-compute` 184.1 KB、`rain-compute` 148.3 KB、`cloud-map-compute` 73.9 KB） | 5 份校验落盘 | 5 份全部命中复用 |

---

## 5. 回归验证确认

1. **构建与单元测试全绿**：
   - `.\gradlew.bat compileShaders compileJava test --console=plain`：**`BUILD SUCCESSFUL`（退出码 `0`）**，包含新增 `RtPipelineCacheTest` 全部通过。
   - `.\gradlew.bat validateShaders --console=plain`：**32/32 SPIR-V 模块全部校验通过**。
2. **实机客户端验收（无黑屏、无回退原版）**：
   - 日志确认 `RT composite active (terrain): 1920x1080, RT output replaces the world target`，`DLSS-RR`（`640x360 -> 1920x1080`）、`EXT SER`、`OMM` 均正常激活。
   - **`fog-half-res` 场景（14/14 截图通过，`NOT_RESPONDING=0`）**：人工核验 `fog-halfres-off`、`fog-halfres-on`、`fog-halfres-edge-on` 截图，确认全分辨率/半分辨率体积雾一致、分层体积云与散射辉光正常、双边上采样边缘锐利无光晕、环境落叶微粒与 RT 阴影生效。
   - **`restir-gi` 场景（14/14 截图通过，`cache=HIT` 耗时 `27 ms`，`NOT_RESPONDING=0`）**：人工核验 `gi-off`、`gi-medium`、`gi-medium-fullres`、`gi-high`、`gi-medium-spin`、`gi-off-spin` 截图，确认 ReSTIR DI/GI 间接漫反射收敛、染色玻璃后方墙面与旋转去遮挡区域均平滑无 `16×16` 块状暗斑，镜面反射及实体阴影正常输出。
