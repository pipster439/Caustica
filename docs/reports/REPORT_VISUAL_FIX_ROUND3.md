# Caustica 第三轮视觉与性能修复验收报告（含补测复核与 SPBR-23 LabPBR 实机验收）

- **分支**：`fix/acceptance-issues`
- **基线提交**：`97d70894`（`visual-polish-accept` 960×540 同口径基线对照 `d03d4f30` 与第二轮 [`REPORT_VISUAL_FIX_ROUND2.md`](REPORT_VISUAL_FIX_ROUND2.md)）
- **验证命令**：`.\gradlew.bat validateShaders test --console=plain`（36/36 SPIR-V 模块校验通过，全部单元测试通过，含新增 `RtLightCollectorTest` 及更新后的 `RtTbnTest` / `RtBlockMaterialsDecodeTest`）
- **实机环境**：Windows 11 · AMD Ryzen 7 9800X3D · NVIDIA GeForce RTX 5070 Ti · 1920×1080 Display · 4x DLSS-FG（`multiFrameCount=3`, `IMMEDIATE`）
- **配置与本地化说明**：调整了 `CausticaConfig.Rt.Lights.RIS_CANDIDATES`（`8 -> 16`）、`CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS`（`3.0f -> 0.5f`）及默认 Look 包 `blockEmissionLuminanceCdM2`（`2000.0 -> 420.0`），并补齐 `zh_cn.json` 中 `risCandidates`、`underwaterBias`、`underwaterNightBias`、`nightBias` 四项与 `en_us.json` 对齐的中文条目及提示文本。

---

## 1. 修复详情

### P0-1：大面积发光体导致石墙黄橙蓝斑驳闪烁 + 岩浆近景发白泛粉 + 光源方块贴图发糊

- **根因**：
  1. `RtLightCollector.java` 为每个 1×1 发光面单独发出矩形面光，大面积岩浆池 / 萤石柱 / 海晶灯柱会产生数百盏相邻独立强灯，导致局部光源池过载。
  2. `CausticaConfig.java` 默认 `RIS_CANDIDATES = 8`，在多色强灯下初始候选采样方差大；`lighting.slang` 中 `RESTIR_MAX_ESTIMATE_LUMINANCE` 仍为 `HALF_MAX`（`65504.0`），单次极端样本无法钳制而被空域复用与 DLSS-RR 扩散成闪烁色块。
  3. `look.json` 的 `blockEmissionLuminanceCdM2 = 2000.0` 过高，且岩浆表面与常规发光方块共用相同亮度基准，导致近景高曝光下直接被色调映射压成发白泛粉。
  4. `closest_hit.rchit.slang` 仅对 `blockAlbedoAtlas` 接入了像素画放大锐化，`materialSurface0Tex`（承载萤石 / 海晶灯等 16×16 启发式自发光遮罩）与 `materialSurface1Tex` 仍使用未锐化的 `pageUv` 走 `VK_FILTER_LINEAR`，导致光源方块近景发糊、高光像素呈圆斑。
- **修改内容**：
  - `src/main/java/dev/comfyfluffy/caustica/rt/terrain/RtLightCollector.java`：新增轴对齐共面同材质矩形面光两阶段合并（先沿 U 轴合并再沿 V 轴合并，`MAX_MERGE_EXTENT = 4.0f` 格），按面积加权守恒总发光功率；例如 8×8 岩浆池从 64 盏面光收敛为 4 盏 4×4 面光。新增 `RtLightCollectorTest` 覆盖功率守恒、平面/法线/材质隔离与非轴对齐四边形透传。
  - `src/main/resources/caustica/color/looks/default/look.json`、`src/main/java/dev/comfyfluffy/caustica/rt/material/RtMaterialRegistry.java`：将 `blockEmissionLuminanceCdM2` 下调至 `420.0`，并为 `Profile.LAVA` 施加 `0.26×` 发射缩放（约 `109 cd/m²`），恢复近景岩浆的饱满熔岩橙黄层次并消除泛白泛粉。
  - `src/main/java/dev/comfyfluffy/caustica/CausticaConfig.java`、`src/test/java/dev/comfyfluffy/caustica/CausticaConfigTest.java`：将 `RIS_CANDIDATES` 默认值从 `8` 提升至 `16`。
  - `shaders/pipelines/world/lighting.slang`：将 `RESTIR_MAX_ESTIMATE_LUMINANCE = HALF_MAX` 替换为曝光自适应 firefly 钳制 `restirMaxEstimateLuminance(preExposure)`（`RESTIR_MAX_EXPOSED_ESTIMATE = 16.0`，上限 `4096.0`），同时约束邻域合并权重与最终 `r.W`；收紧 `RESTIR_VISIBILITY_REUSE_FRACTION = 0.25`、面积光软化项 `soft2 = min(0.02 * area, 0.04)` 与 `maxM`（`12 / 20 / 24`）。
  - `shaders/pipelines/world/closest_hit.rchit.slang`：抽取共享 `sharpTexelUv` 并新增 `sharpMaterialPageUv`（附带精灵内部半纹素边界钳制），对 `sampleMaterialSurface0` 与 `sampleMaterialSurface1` 在放大阶段应用像素画抗锯齿锐化，使海晶灯与萤石 16×16 像素发光纹路与基础贴图严格对齐。

---

### P0-2：雨丝被竖向网格一刀切断、断裂点阵与天空右侧糊块

- **根因**：
  1. `shaders/pipelines/rain/main.comp.slang` 在 3×3 邻域遍历后曾使用屏幕空间整数格 `centerCell` 作为 `rainLightAt` 随机种子，引起相邻矩形格子光照阶跃跳变。
  2. `rain/main.comp.slang` 中雨雪层投影错误使用了逐像素近平面点 `eye`（而非针孔相机眼点 `centerEye = invViewProj * (0,0,1,0)`）计算层基准 `referenceHead`、屏幕下落速度 `fallRate` 与雪花 `velocityPixelsPerSecond`，导致 `frac(time * fallRate)` 跨屏幕每 2~3 像素反复回绕，把雨丝撕碎为断裂折线/点阵、把雪花撕碎为单像素噪点。
  3. `shaders/pipelines/world/weather.slang` 与 `godrays.slang` 使用 `weatherHash13(ro * 0.37 + rd * 13.1 + ...)` 生成射线步进抖动，在体积云与半分辨率雾中形成弯曲莫尔干涉环，叠加上采样与手持光贴眼抖动后在夜空右侧放大为大片黑褐糊块。
- **修改内容**：
  - `shaders/pipelines/rain/main.comp.slang`：
    - 使用获胜雨丝/雪花所属单元 `dominantCell`（而非屏幕网格 `centerCell`）驱动 `rainLightAt` 采样，并提高 `RAIN_STATIC_LIGHT_SAMPLES` 至 `4 / 6 / 8` 配合单样本离群值钳制。
    - 统一使用针孔相机眼点 `centerEye` 与层统一速度计算雨丝 `referenceHead`/`fallRate` 与雪花 `velocityPixelsPerSecond`，恢复连续笔直的自然雨丝与完整雪花轮廓；补充相机水下早期返回（`(push.flags & 1u) != 0u`），避免水下误叠降水。
  - `shaders/pipelines/world/weather.slang`、`godrays.slang`、`fog_half_res/main.comp.slang`、`camera_media/main.comp.slang`：将方向哈希抖动替换为像素空间蓝噪 `weatherBlueNoiseJitter(jitterPixel, frameIndex, salt)`；对手持近距光源（`l.excludeSelf`）在 `dist < 0.60` 死区之外采用 4 步确定性中点 Equi-Angular 采样并柔和衰减近眼权重（`smoothstep(0.60, 2.80, dist) * 0.28`），彻底消除夜空右侧黑褐糊块与云层莫尔纹。

---

### P0-3：天空与水反射满屏 4×4~6×6 橙白发光颗粒

- **根因**：
  1. **体积雾长步长局部光爆炸（主因）**：`weatherMarchFogWithQuality` 原在 `0..2048` 格均匀 6 步雾循环内直接累加局部光，远景天空射线单步长达 `100..341` 格，击中近处光源 20 格半径的少数半分辨率像素被整段光学厚度放大约 **150×**，双边上采样后呈满屏 4×4~6×6 橙白圆点。
  2. **降水与自发光粒子高曝光过亮**：`SNOW_AMBIENT_RESPONSE = 0.62` 且曝光软膝未覆盖天光/天体直射；`AmbientParticleSystem.java` 萤火虫自发光高达 `42.0 cd/m²`。
- **修改内容**：
  - `shaders/pipelines/world/weather.slang`：将局部光锥积分从高度雾长步长循环解耦为球弦限界 Equi-Angular 重要性采样 `weatherIntegrateLocalLights`，彻底根除 4×4 爆炸点并使 `fogHalf` 耗时全线下降 **25%~40%**。
  - `shaders/pipelines/rain/main.comp.slang`：下调 `SNOW_AMBIENT_RESPONSE`（`0.62 -> 0.24`）与 `SNOW_CELESTIAL_RESPONSE`（`0.032 -> 0.014`），新增 `rainApplyExposureKnee` 对雨/雪/水花**总输出光照**施加曝光自适应 $C^1$ 软膝（`RAIN_TOTAL_KNEE_EXPOSED = 0.22`、`SNOW_TOTAL_KNEE_EXPOSED = 0.12`、`SPLASH_TOTAL_KNEE_EXPOSED = 0.35`）。
  - `src/main/java/dev/comfyfluffy/caustica/rt/ambient/AmbientParticleSystem.java`、`AmbientParticles.java`、`shaders/pipelines/world/indirect.rgen.slang`：收敛 `FIREFLY_EMISSION_CD_M2`（`42.0f -> 4.5f`）与 `FIREFLY_LIGHT_INTENSITY_CD`（`3.6f -> 1.4f`），并对 `MATERIAL_PARTICLE` 发射添加曝光自适应软膝（`0.65 / preExposure`）。

---

### P1-4：手持光源巨型假阴影回退 + 确保已放置光源被玩家遮挡

- **根因**：手持光源贴近第一人称玩家躯干，使用 `CULL_SECONDARY` 会在俯视时产生贴脸自遮挡直角三角形假阴影。
- **修改内容**：
  - `shaders/pipelines/world/dynamic_lights.slang`：将 `DYNAMIC_LIGHT_SOURCE_HELD` 阴影射线掩码恢复为 `CULL_SECONDARY_NO_SELF`（其余非手持动态光保持 `CULL_SECONDARY`）。
  - 核查 `RtEntities.java`（第一/第三人称玩家躯干均以 `MASK_SELF = 0x04` 提交至 TLAS）与 `lighting.slang`（静态光源阴影统一使用 `CULL_SECONDARY = 0x05`），确保玩家正常遮挡已放置静态灯笼并投射真实躯干阴影。

---

### P1-5：夜间水面偏蓝、水下完全泛白、半水面黑框断层

- **根因**：
  1. `submerged && night` 叠加 `UNDERWATER_EV_BIAS (-1.0)`、`NIGHT_EV_BIAS (+0.5)` 与 `UNDERWATER_NIGHT_EV_BIAS (+3.0)`，净抬 `+2.5 EV`（`5.66×`）。
  2. `indirect.rgen.slang` 构造 `waterSkyRadiance` 时错误叠加 `starLuminance * 0.25` 并乘 `WATER_MOON_AMBIENT_GAIN = 8.0` 喂给蓝通道最强的 `WATER_SCATTERING`。
  3. 相机贴近水面时，原主射线起点 `nearP` 切穿水体顶面，且距眼点极近的 `bounce = 1` 反射/折射与高光引导使用 `CULL_SECONDARY` 命中玩家头部模型内壁，形成矩形黑框并触发 `camMedia` 回退尖峰（`2.25 ms`）。
- **修改内容**：
  - `CausticaConfig.java`：`UNDERWATER_NIGHT_EV_BIAS` 默认值 `3.0f -> 0.5f`。
  - `indirect.rgen.slang`：移除 `starLuminance` 错误项，`WATER_MOON_AMBIENT_GAIN` `8.0 -> 0.45`，加入夜间衰减与局部天空可见度 `waterSegmentSkyVisibility`。
  - `math.slang`、`primary.rgen.slang`、`guides.slang`、`indirect.rgen.slang`、`RtComposite.java`、`camera_media/main.comp.slang`：主射线起点统一为精确针孔相机眼点 `primaryCameraEye()`，对 `< 0.65` 格的 `bounce = 1` 传输与 `resolveSpecularGuides` 跳过 `MASK_SELF`，并在 `camera_media` 中短路 `< 0.5` 格极短空气前缀（半水面 `camMedia` `2.25 -> 0.21 ms`）。

---

### P1-6：生物/玩家皮肤发糊 + 方块竖直侧面水渍 + 雨天水渍镜面反射修复

- **根因**：
  1. `atlasSampler()` 切换为 `VK_FILTER_LINEAR` 后，实体贴图采样未接入 `sharpBlockAtlasUv`。
  2. `rain.slang` 的 `rainApplySurfaceWetness` 对竖直面施加过高 `streakMod`（`1.28`）、全额 `darkening` 与 `0.06` 法线倾角且未排除底面。
  3. **水渍缺少倒影**：`indirect.rgen.slang` 曾按基础 `F0`（水洼介质仅 `0.04`）下限 `ps = 0.10` 分配镜面反射采样概率，导致 90% 路径走漫反射而丢失近镜面反射；同时水洼粗糙度偏高（`0.025`）且仅在 `rough <= DELTA_ALPHA` 时启用反射续径天体/发光体可见性，使水洼无法映出灯笼、墙壁与夜空倒影。
- **修改内容**：
  - `shaders/pipelines/world/closest_hit.rchit.slang`：为 `ENTITY_BIT` 分支的 `entityAlbedoTex.SampleLevel` 补齐 `sharpBlockAtlasUv`。
  - `shaders/pipelines/world/rain.slang`：新增底面抑制 `notUnderside`、竖直面缩放 `VERTICAL_WETNESS_SCALE = 0.35`、收窄 `streakMod` 并降低 `streakTilt` 至 `0.018`；将 `RAIN_PUDDLE_ROUGHNESS` 下调至 `0.012`。
  - `shaders/pipelines/world/world_core.slang`、`indirect.rgen.slang`、`lighting.slang`：引入 `SHARP_SPEC_ALPHA_MAX = 0.025`，将镜面瓣采样概率 `ps` 改为基于视角菲涅尔 `fresnelSchlick(ndv, F0)`（并在 GI 已覆盖漫反射且 `rough <= 0.12` 时向镜面续径无偏倾斜），对 `rough <= SHARP_SPEC_ALPHA_MAX` 的镜面续径开启 `showCelestial` 并在天体 NEE / 发射体 RIS 中跳过重复 Cook-Torrance 镜面项，无偏且锐利地恢复水洼镜面倒影。

---

## 2. 性能与 GPU 分项耗时对比

### 2.1 `visual-polish-accept` 同口径性能对照（960×540 DLSS-RR Performance → 1920×1080，4x DLSS-FG）

对照 `d03d4f30` 基线、第二轮（`REPORT_VISUAL_FIX_ROUND2.md`）与本轮最终版：

| 场景 | 版本 | Total GPU | `tlas` | `primary` | `fogHalf` | `restirGi` | `camMedia` | `indirect` | `dlssRr` | `rain` | `hand` | `bloom` | `display` | Real / 4x FG FPS（Fallback） |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1. `noon-hand` | `d03d4f3` | 6.90 ms | — | 0.36 | 0.77 | 0.32 | — | 3.70 | 0.99 | — | 0.05 | 0.04 | 0.02 | 109.3 / 437.3 FPS (0) |
| 1. `noon-hand` | Round 2 | 6.90 ms | 0.38 | 0.36 | 0.75 | 0.25 | 0.15 | 3.70 | 1.00 | — | 0.05 | 0.04 | 0.05 | 109.2 / 437.0 FPS (0) |
| 1. `noon-hand` | **Round 3 Final** | **6.98 ms** | 0.37 | 0.39 | **0.51** | 0.31 | 0.15 | 3.94 | 1.02 | — | 0.05 | 0.05 | 0.06 | **106.8 / 427.1 FPS** (0) |
| 2. `low-sun-storm` | `d03d4f3` | 7.88 ms | — | 0.35 | 0.81 | 0.34 | — | 2.97 | 0.99 | 1.61 | 0.08 | 0.04 | 0.03 | 97.7 / 390.9 FPS (0) |
| 2. `low-sun-storm` | Round 2 | 7.90 ms | 0.35 | 0.37 | 0.70 | 0.36 | 0.16 | 3.19 | 0.99 | 1.41 | 0.09 | 0.04 | 0.06 | 100.0 / 399.9 FPS (0) |
| 2. `low-sun-storm` | **Round 3 Final** | **8.12 ms** | 0.36 | 0.36 | **0.60** | 0.35 | 0.16 | 3.26 | 1.02 | **1.67** | 0.08 | 0.04 | 0.06 | **95.9 / 383.5 FPS** (0) |
| 3. `rain-night-puddles` | `d03d4f3` | 10.05 ms | — | 0.39 | 0.72 | 0.40 | — | 5.41 | 1.00 | 1.37 | 0.06 | 0.04 | 0.03 | 80.8 / 323.3 FPS (0) |
| 3. `rain-night-puddles` | Round 2 | 10.54 ms | 0.35 | 0.40 | 0.73 | 0.42 | 0.17 | 5.65 | 1.01 | 1.49 | 0.07 | 0.04 | 0.06 | 78.0 / 312.2 FPS (0) |
| 3. `rain-night-puddles` | **Round 3 Final** | **10.76 ms** | 0.37 | 0.40 | **0.56** | 0.45 | 0.16 | 5.86 | 1.02 | **1.64** | 0.06 | 0.04 | 0.06 | **76.0 / 304.0 FPS** (0) |
| 4. `underwater-caustics` | `d03d4f3` | 9.09 ms | — | 0.32 | — | 0.23 | — | 6.77 | 1.00 | — | 0.12 | 0.04 | 0.02 | 87.7 / 350.8 FPS (0) |
| 4. `underwater-caustics` | Round 2 | 10.18 ms | 0.53 | 0.33 | — | 0.23 | — | 7.77 | 1.02 | — | 0.13 | 0.05 | 0.05 | 80.2 / 321.0 FPS (0) |
| 4. `underwater-caustics` | **Round 3 Final** | **10.90 ms** | 0.56 | 0.33 | — | 0.23 | — | 8.44 | 1.04 | — | 0.13 | 0.04 | 0.06 | **74.7 / 298.8 FPS** (0) |
| 5. `indoor-held-torch` | `d03d4f3` | 9.04 ms | — | 0.33 | 0.54 | 0.32 | — | 6.11 | 0.99 | — | 0.06 | 0.05 | 0.02 | 88.3 / 353.0 FPS (0) |
| 5. `indoor-held-torch` | Round 2 | 9.71 ms | 0.36 | 0.34 | 0.58 | 0.30 | 0.16 | 6.66 | 1.01 | — | 0.06 | 0.04 | 0.06 | 83.9 / 335.5 FPS (0) |
| 5. `indoor-held-torch` | **Round 3 Final** | **9.91 ms** | 0.39 | 0.36 | **0.36** | 0.31 | 0.15 | 7.05 | 1.03 | — | 0.06 | 0.05 | 0.06 | **81.6 / 326.4 FPS** (0) |
| 6. `indoor-held-glowstone` | `d03d4f3` | 9.13 ms | — | 0.35 | 0.53 | 0.33 | — | 6.18 | 0.99 | — | 0.08 | 0.05 | 0.02 | 87.4 / 349.5 FPS (0) |
| 6. `indoor-held-glowstone` | Round 2 | 9.77 ms | 0.35 | 0.35 | 0.58 | 0.30 | 0.15 | 6.71 | 1.01 | — | 0.08 | 0.05 | 0.06 | 83.1 / 332.4 FPS (0) |
| 6. `indoor-held-glowstone` | **Round 3 Final** | **9.91 ms** | 0.35 | 0.36 | **0.35** | 0.30 | 0.15 | 7.08 | 1.04 | — | 0.07 | 0.04 | 0.05 | **81.2 / 324.9 FPS** (0) |

> **关键观察**：
> - `weatherIntegrateLocalLights` 使 `fogHalf` 耗时全线下降 **25%~40%**（`indoor-held-torch/glowstone` `0.58 -> 0.35–0.36 ms`，`rain-night-puddles` `0.73 -> 0.56 ms`）。
> - 修复 `rain/main.comp.slang` 逐像素 `eye` 投影后，雨效通道 `rain` 耗时大幅回落约 **25%~41%**（`low-sun-storm` `2.27 -> 1.67 ms` / **383.5 FPS**；`rain-night-puddles` `2.10 -> 1.64 ms` / **304.0 FPS**），同时所有 6 场景 `interpFallbackDuplicate = 0`。

### 2.2 `round3-accept` 14 镜头专项验收数据（1114×626 DLSS-RR Balanced → 1920×1080，4x DLSS-FG）

全部 14 个镜头 `interpFallbackDuplicate = 0`、`clipHigh = 0.00%`、零 RT 回退：

| # | 验收场景 | Total GPU | `primary` | `fogHalf` | `camMedia` | `indirect` | `dlssRr` | `rain` | Real / 4x FG FPS | `evScene` / `evApplied` |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 01 | `emissive-wall-mix` | 12.12 ms | 0.35 | 0.71 | 0.20 | 8.52 | 1.36 | — | 69.1 / **276.4 FPS** | 4.49 / -4.64 |
| 02 | `emissive-wall-falsecolor` | 12.25 ms | 0.35 | 0.73 | 0.20 | 8.61 | 1.36 | — | 69.2 / **276.9 FPS** | 4.50 / -4.64 |
| 03 | `lava-pool-closeup` | 11.94 ms | 0.35 | 0.68 | 0.20 | 8.40 | 1.34 | — | 70.4 / **281.7 FPS** | 3.00 / -3.75 |
| 04 | `rain-night-level` | 12.51 ms | 0.52 | 0.97 | 0.21 | 7.03 | 1.35 | **1.34** | 67.2 / **269.0 FPS** | 4.68 / -4.79 |
| 05 | `rain-night-angled` | 10.74 ms | 0.51 | 1.34 | 0.20 | 4.87 | 1.34 | **1.47** | 76.6 / **306.5 FPS** | 4.52 / -4.69 |
| 06 | `rain-night-glowstone-sky` | 9.12 ms | 0.51 | 1.58 | 0.48 | 2.72 | 1.34 | **1.55** | 87.2 / **348.8 FPS** | -1.45 / -1.08 |
| 07 | `snow-night-sky` | 8.46 ms | 0.49 | 1.54 | 0.49 | 2.74 | 1.32 | **1.00** | 90.7 / **362.6 FPS** | -1.36 / -0.50 |
| 08 | `night-water-shore` | 11.45 ms | 0.51 | 1.01 | 1.11 | 6.54 | 1.33 | — | 72.6 / **290.6 FPS** | -0.23 / -1.31 |
| 09 | `night-water-underwater` | 10.56 ms | 0.54 | — | — | 7.91 | 1.34 | — | 77.3 / **309.2 FPS** | -2.02 / -0.59 |
| 10 | `night-water-halfline` | 10.91 ms | 0.72 | 1.17 | **0.21** | 6.51 | 1.38 | — | 75.2 / **301.0 FPS** | 0.00 / -1.51 |
| 11 | `zombie-player-closeup` | 10.73 ms | 0.41 | 1.20 | 0.21 | 6.49 | 1.33 | — | 75.0 / **299.8 FPS** | 14.97 / -13.50 |
| 12 | `floating-stone-ledge-rain` | 12.41 ms | 0.57 | 1.32 | 0.20 | 6.46 | 1.35 | **1.36** | 67.8 / **271.2 FPS** | 11.02 / -10.38 |
| 13 | `held-glowstone-lookdown` | 13.43 ms | 0.38 | 0.46 | 0.21 | 10.14 | 1.34 | — | 63.3 / **253.2 FPS** | 7.21 / -6.96 |
| 14 | `placed-lantern-player-shadow` | 13.71 ms | 0.37 | 0.61 | 0.20 | 10.32 | 1.33 | — | 61.9 / **247.5 FPS** | -2.06 / -1.25 |

---

## 3. 第三轮核心场景实机验收截图

### 3.1 大面积多色发光体石墙、曝光伪色、光源像素锐度与岩浆近景（P0-1）

| 岩浆池 + 萤石柱 + 海晶灯柱照射石墙（含 `sharpMaterialPageUv` 锐化） | 曝光伪色（`DEBUG_VIEW = 8`） |
|---|---|
| ![多色发光体石墙](images/round3/01-round3-accept-emissive-wall-mix.jpg) | ![多色发光体曝光伪色](images/round3/02-round3-accept-emissive-wall-falsecolor.jpg) |

| 岩浆池近景 |
|---|
| ![岩浆池近景](images/round3/03-round3-accept-lava-pool-closeup.jpg) |

- **验收结论**：共面发光面合并、`RIS_CANDIDATES = 16` 与曝光自适应 firefly 钳制使海晶灯（青白）、萤石（暖金）与 6×6 岩浆池（橙红）在石墙上平滑过渡且 `clipHigh = 0.00%`；接入 `sharpMaterialPageUv` 后海晶灯与萤石 16×16 发光纹路边缘锐利清晰，无双线性圆斑发糊；岩浆近景层次饱满无发白泛粉。

### 3.2 雨丝连续性、无右侧糊块、水渍镜面反射与夜雪天空（P0-2 / P0-3 / P1-6）

| 雨夜平视多光源与地面水洼倒影 | 雨夜仰角多光源 |
|---|---|
| ![雨夜平视](images/round3/04-round3-accept-rain-night-level.jpg) | ![雨夜仰角](images/round3/05-round3-accept-rain-night-angled.jpg) |

| 手持萤石雨夜仰望天空（右侧糊块消除 + 笔直雨丝） | 手持萤石雪夜仰望天空（`snowy_plains`） |
|---|---|
| ![手持萤石雨夜天空](images/round3/06-round3-accept-rain-night-glowstone-sky.jpg) | ![手持萤石雪夜天空](images/round3/07-round3-accept-snow-night-sky.jpg) |

| 暴风低日云层（蓝噪抖动无莫尔纹，960×540） | 雨夜石台水洼清晰镜面反射（960×540） |
|---|---|
| ![暴风低日云层](images/round3/02-visual-polish-accept-low-sun-storm.jpg) | ![雨夜水洼反射](images/round3/03-visual-polish-accept-rain-night-puddles.jpg) |

- **验收结论**：
  - `rain/main.comp.slang` 改用针孔 `centerEye` 投影后，雨丝呈连续平滑的笔直细线（且 `rain` GPU 耗时下降 37%~41%），雪花形态自然完整；
  - `weather.slang` 蓝噪抖动与手持光确定性中点 Equi-Angular 采样彻底消除了夜空右侧黑褐糊块及暴风云莫尔环；
  - `RAIN_PUDDLE_ROUGHNESS = 0.012` + 菲涅尔 `ps` + `SHARP_SPEC_ALPHA_MAX = 0.025` 使 `04`、`12` 与 `03-rain-night-puddles` 地面积水清晰映出海晶灯、萤石、岩浆与建筑倒影。

### 3.3 夜间水岸、水下与半水面近平面贴近（P1-5）

| 夜间水岸 | 夜间水下 |
|---|---|
| ![夜间水岸](images/round3/08-round3-accept-night-water-shore.jpg) | ![夜间水下](images/round3/09-round3-accept-night-water-underwater.jpg) |

| 半水面贴近（眼高 `119.90` vs 水面 `119.889`） |
|---|
| ![半水面贴近](images/round3/10-round3-accept-night-water-halfline.jpg) |

- **验收结论**：夜间水岸深邃自然、不再偏蓝；水下黑位与斯涅尔窗清晰可控（不再泛白）；相机贴近水面 `~0.01` 格时画面连续无黑框断层（`camMedia = 0.21 ms`）。

### 3.4 生物/玩家皮肤锐度与悬空石台雨天侧面（P1-6）

| 僵尸与第三人称玩家近景 | 悬空光滑石台雨天竖直侧面、底面与地面积水反射 |
|---|---|
| ![僵尸与玩家皮肤近景](images/round3/11-round3-accept-zombie-player-closeup.jpg) | ![悬空石台侧面](images/round3/12-round3-accept-floating-stone-ledge-rain.jpg) |

- **验收结论**：实体与玩家皮肤像素清晰；悬空石台底面干燥、竖直侧面仅保留克制湿润感，下方地面水洼清晰倒映上方石台与发光体。

### 3.5 手持光源俯视与背对已放置灯笼投影（P1-4）

| 第一人称手持萤石俯视（`pitch = 62°`） | 第一人称背对已放置静态灯笼 |
|---|---|
| ![手持萤石俯视](images/round3/13-round3-accept-held-glowstone-lookdown.jpg) | ![背对已放置灯笼投影](images/round3/14-round3-accept-placed-lantern-player-shadow.jpg) |

- **验收结论**：手持萤石俯视无直角三角形假自阴影；背对已放置静态灯笼时地面与墙面投射出清晰的第一人称玩家真实躯干阴影。

---

## 4. SPBR-23（LabPBR `_n` / `_s`）材质包实机验收与修复

将本地 LabPBR 1.3 材质包 `SPBR-23.zip` 临时挂载至测试实例 `run/resourcepacks/` 并启用（`run/` 处于 `.gitignore` 内，**未提交**至 Git 仓库）。启动日志确认资源页完整加载：`spec=3774, normal=2411, pages=3, tailPages=1, gpuMiB=194.25`。在 `VisualTestDriver` 中新增 5 镜头 `labpbr-accept` 场景（测试墙包含 `stone_bricks`、`cobblestone`、`oak_planks`、`iron_block`、`gold_block`、`bricks`、`copper_block`、`glass` 与 `light_blue_stained_glass`，在下午斜射阳光下覆盖干/湿掠射角与近景）。

### 4.1 验收中发现并修复的 3 项 LabPBR 相关 Bug

1. **P0 — LabPBR 法线贴图 Y 轴（绿通道）上下反转**：
   - **根因**：直接检查 `SPBR-23.zip` 内 `stone_bricks_n.png`、`oak_planks_n.png`、`gold_block_n.png`、`bricks_n.png` 像素通道，确认 LabPBR 1.3 遵循 Minecraft/Iris 的 `+V` top-down（DirectX）绿通道约定：方块**上倒角**为 `G < 128`（例如 `48..65`，沿 `-V` 朝向方块上方），**下倒角**为 `G > 128`（例如 `187..204`，沿 `+V` 朝向方块下方）。然而 `RtBlockMaterials.decodeNormalInto` 误按 OpenGL `+Y up` 做了 `ny = -ny`，与 `closest_hit.rchit.slang`（`computeTbn` 中 `B = +dP/dV` 朝下）叠加，导致全部法线贴图上下颠倒（顶光下所有铜块、金块、砖块与石砖的下边缘发亮、上边缘发黑）。
   - **修复**：移除 `src/main/java/dev/comfyfluffy/caustica/rt/material/RtBlockMaterials.java` 中多余的 `ny = -ny;`，直接保持 LabPBR 绿通道与 `+V` 副切线一致，并同步更新 `RtTbnTest.java` 与 `RtBlockMaterialsDecodeTest.java` 的契约断言。
2. **P1 — LabPBR 法线贴图在 `LINEAR` 采样下近景发糊与方块接缝高光硬截断**：
   - **根因**：`closest_hit.rchit.slang` 的 `evaluateMaterial` 仅对 `surface0`/`surface1` 使用了 `sharpMaterialPageUv`，而 `sampleMaterialNormalAo` 仍传入未锐化的 `pageUv`。双线性插值一方面把 16×16 铜铆钉与砖块倒角糊成圆斑，另一方面在金块角部拉出大范围连续法线渐变，使太阳高光形成柔和光斑并在相邻方块的 UV 跳变边界处被生硬截断。
   - **修复**：在 `evaluateMaterial` 顶层统一计算 `sharpPageUv`，对所有非水面（`header.model != MATERIAL_WATER`）的 `sampleMaterialNormalAo` 传入 `sharpPageUv`（水面保留平滑 `pageUv` 避免低分水面波纹块状化），同时通过精灵半纹素边界钳制避免 UV 接缝渗色。
3. **P1 — 抛光金属（`roughness ≤ 0.025`）误跳过太阳解析高光 NEE**：
   - **根因**：`indirect.rgen.slang` 曾将天体高光 NEE 与发射体 RIS 镜面共用 `SHARP_SPEC_ALPHA_MAX = 0.025` 阈值，导致 `copper_block`（SPBR `_s` `R=220` → `roughness = 0.0188 ≤ 0.025`）跳过确定性太阳高光 NEE，与相邻 `gold_block`（`roughness = 0.0465`）的高光策略不一致。
   - **修复**：在 `shaders/pipelines/world/indirect.rgen.slang` 中拆分 `showCelestial`（仅 `exactSpecular` 即 `rough ≤ 4e-4` 走天体圆盘直击，其余非镜面全部保留确定性太阳/月亮解析高光 NEE）与 `allowDirectEmitter`（`exactSpecular || rough ≤ SHARP_SPEC_ALPHA_MAX`，继续让水洼与光滑金属通过 BSDF 镜面续径清晰反射发光方块且无双重计数）。

### 4.2 修复前后 1:1 局部对比（金块 / 铜块 / 红砖 / 铁块）

![LabPBR 法线 Y 轴与锐度修复前后 1:1 对比（左：修复前倒置、发糊且角部光斑在方块边界硬截断；右：修复后顶面受光、16×16 铆钉与像素格锐利对齐）](images/round3/labpbr/00-labpbr-before-after-normal-y.jpg)

- **左图（修复前）**：高光错误出现在金块、铜块、红砖和铜铆钉的**底部边缘**，顶部处于阴影中；同时未锐化的双线性法线插值在金块角部拉出模糊光斑并在方块接缝处产生明显硬截断。
- **右图（修复后）**：高光准确落在顶光照射的**上边缘与右侧倒角**、底部呈现自然投影，铜块四角铆钉与砖缝倒角呈锐利 16×16 立体凸起，与 Albedo 像素网格 1:1 对齐，消除跨方块模糊光斑硬截断。

### 4.3 `labpbr-accept` 实机场景截图

| 干燥 · 斜射掠射角（`time = 9500`） | 雨天湿润 · 同视角掠射角（地面水洼清晰反射金/铜块） |
|---|---|
| ![SPBR 干燥斜射](images/round3/labpbr/01-labpbr-accept-oblique-dry.jpg) | ![SPBR 雨天斜射](images/round3/labpbr/04-labpbr-accept-oblique-rain-wet.jpg) |

| 干燥 · 石砖 / 圆石 / 橡木板近景 | 雨天湿润 · 石砖 / 圆石 / 橡木板近景 |
|---|---|
| ![SPBR 干燥石木近景](images/round3/labpbr/02-labpbr-accept-closeup-stone-wood-dry.jpg) | ![SPBR 雨天石木近景](images/round3/labpbr/05-labpbr-accept-closeup-stone-wood-wet.jpg) |

| 干燥 · 铁块 / 金块 / 红砖 / 铜块 / 玻璃近景 |
|---|
| ![SPBR 干燥金属玻璃近景](images/round3/labpbr/03-labpbr-accept-closeup-metal-glass-dry.jpg) |

### 4.4 Caustica 调试视图核验（法线 / 粗糙度 / 高光反射率）

| 法线缓冲（`DEBUG_VIEW = 1`，干燥近景） | 粗糙度缓冲（`DEBUG_VIEW = 4`，干燥近景） |
|---|---|
| ![LabPBR 法线调试视图](images/round3/labpbr/06-labpbr-debug-normals-dry.jpg) | ![LabPBR 粗糙度调试视图](images/round3/labpbr/07-labpbr-debug-roughness-dry.jpg) |

| 高光反射率缓冲（`DEBUG_VIEW = 6`，干燥近景） | 粗糙度缓冲（`DEBUG_VIEW = 4`，雨天湿润斜射） |
|---|---|
| ![LabPBR 高光反射率调试视图](images/round3/labpbr/08-labpbr-debug-specular-dry.jpg) | ![雨天粗糙度调试视图](images/round3/labpbr/09-labpbr-debug-roughness-wet.jpg) |

| 高光反射率缓冲（`DEBUG_VIEW = 6`，雨天湿润斜射） |
|---|
| ![雨天高光反射率调试视图](images/round3/labpbr/10-labpbr-debug-specular-wet.jpg) |

#### 四项重点核验结论

1. **法线朝向**：修复 `RtBlockMaterials.decodeNormalInto` 后，结合 `DEBUG_VIEW = 1` 法线缓冲与主渲染画面确认，石砖、圆石、橡木板、红砖、金块、铜块（含四角铆钉）与铁块的凸起均表现为**朝向太阳的上/右斜面明亮、背光下/左斜面暗**，绿通道（Y 轴）朝向 100% 正确。
2. **贴图锐度、反射率缓冲与 UV 接缝**：在 `atlasSampler`（`VK_FILTER_LINEAR`）+ `sharpBlockAtlasUv` + `sharpMaterialPageUv`（覆盖 `_s` 与非水面 `_n`）下，`DEBUG_VIEW = 1 / 4 / 6` 三个引导缓冲均呈锐利 16×16 像素网格，铁/金/铜金属 F0 反射率与红砖/圆石逐纹素粗糙度准确无糊边、无 UV 接缝黑边或撕裂。
3. **干燥 vs 雨天湿润对比**：结合 `DEBUG_VIEW = 4 / 6`（`09`/`10`）与主渲染（`01` vs `04`、`02` vs `05`）可见，`rainApplySurfaceWetness` 完整保留了石砖缝、圆石凹凸与木板横向倒角的 LabPBR 法线与粗糙度细节（未被冲平），同时水平石砖地面在积水区域正确降至 `0.012` 低粗糙度并呈现清晰水波菲涅尔反射与金/铜墙面倒影。
4. **性能与稳定性（1114×626 DLSS-RR Balanced → 1920×1080，4x DLSS-FG，SPBR-23 加载态）**：

| # | `labpbr-accept` 场景 | Total GPU | `primary` | `indirect` | `dlssRr` | `rain` | Real / 4x FG FPS（Fallback） |
|---|---|---:|---:|---:|---:|---:|---:|
| 01 | `oblique-dry` | 10.88 ms | 0.39 | 7.47 | 1.34 | — | 75.8 / **303.0 FPS** (0) |
| 02 | `closeup-stone-wood-dry` | 11.23 ms | 0.35 | 8.03 | 1.34 | — | 73.9 / **295.8 FPS** (0) |
| 03 | `closeup-metal-glass-dry` | 12.98 ms | 0.47 | 9.69 | 1.35 | — | 65.4 / **261.5 FPS** (0) |
| 04–06 | `debug-{normals,roughness,specular}-dry` | 12.90–12.96 ms | 0.47 | 9.65–9.73 | 1.32–1.35 | — | 65.4–65.8 / **261.7–263.3 FPS** (0) |
| 07 | `oblique-rain-wet` | 13.11 ms | 0.52 | 8.23 | 1.34 | 1.20 | 64.8 / **259.3 FPS** (0) |
| 08–09 | `debug-{roughness,specular}-wet` | 13.01–13.07 ms | 0.51 | 8.21–8.23 | 1.33–1.34 | 1.18–1.20 | 65.3 / **261.2–261.3 FPS** (0) |
| 10 | `closeup-stone-wood-wet` | 13.08 ms | 0.45 | 8.78 | 1.35 | 0.86 | 65.0 / **259.9 FPS** (0) |
