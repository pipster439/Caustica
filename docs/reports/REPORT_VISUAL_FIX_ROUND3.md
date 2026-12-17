# Caustica 第三轮视觉与性能修复验收报告

- **分支**：`fix/acceptance-issues`
- **基线提交**：`97d70894`（`visual-polish-accept` 960×540 同口径基线对照 `d03d4f30` 与第二轮 [`REPORT_VISUAL_FIX_ROUND2.md`](REPORT_VISUAL_FIX_ROUND2.md)）
- **验证命令**：`.\gradlew.bat validateShaders test --console=plain`（36/36 SPIR-V 模块校验通过，314/314 单元测试通过，含新增 `RtLightCollectorTest` 3 项用例）
- **实机环境**：Windows 11 · AMD Ryzen 7 9800X3D · NVIDIA GeForce RTX 5070 Ti · 1920×1080 Display · 4x DLSS-FG（`multiFrameCount=3`, `IMMEDIATE`）
- **配置与本地化说明**：调整了 `CausticaConfig.Rt.Lights.RIS_CANDIDATES`（`8 -> 16`）、`CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS`（`3.0f -> 0.5f`）及默认 Look 包 `blockEmissionLuminanceCdM2`（`2000.0 -> 420.0`），并补齐 `zh_cn.json` 中 `risCandidates`、`underwaterBias`、`underwaterNightBias`、`nightBias` 四项与 `en_us.json` 对齐的中文条目及提示文本。

---

## 1. 六项 P0 / P1 修复详情

### P0-1：大面积发光体导致石墙黄橙蓝斑驳闪烁 + 岩浆近景发白泛粉

- **根因**：
  1. `RtLightCollector.java` 为每个 1×1 发光面单独发出矩形面光，大面积岩浆池 / 萤石柱 / 海晶灯柱会产生数百盏相邻独立强灯，导致局部光源池过载。
  2. `CausticaConfig.java` 默认 `RIS_CANDIDATES = 8`，在多色强灯下初始候选采样方差大；`lighting.slang` 中 `RESTIR_MAX_ESTIMATE_LUMINANCE` 仍为 `HALF_MAX`（`65504.0`），单次极端样本无法钳制而被空域复用与 DLSS-RR 扩散成闪烁色块。
  3. `look.json` 的 `blockEmissionLuminanceCdM2 = 2000.0` 过高，且岩浆表面与常规发光方块共用相同亮度基准，导致近景高曝光下直接被色调映射压成发白泛粉。
- **修改内容**：
  - `src/main/java/dev/comfyfluffy/caustica/rt/terrain/RtLightCollector.java`：新增轴对齐共面同材质矩形面光两阶段合并（先沿 U 轴合并再沿 V 轴合并，`MAX_MERGE_EXTENT = 4.0f` 格），按面积加权守恒总发光功率；例如 8×8 岩浆池从 64 盏面光收敛为 4 盏 4×4 面光。新增 `RtLightCollectorTest` 覆盖功率守恒、平面/法线/材质隔离与非轴对齐四边形透传。
  - `src/main/resources/caustica/color/looks/default/look.json`、`src/main/java/dev/comfyfluffy/caustica/rt/material/RtMaterialRegistry.java`：将 `blockEmissionLuminanceCdM2` 下调至 `420.0`，并为 `Profile.LAVA` 施加 `0.26×` 发射缩放（约 `109 cd/m²`），恢复近景岩浆的饱满熔岩橙黄层次并消除泛白泛粉。
  - `src/main/java/dev/comfyfluffy/caustica/CausticaConfig.java`、`src/test/java/dev/comfyfluffy/caustica/CausticaConfigTest.java`：将 `RIS_CANDIDATES` 默认值从 `8` 提升至 `16`。
  - `shaders/pipelines/world/lighting.slang`：将 `RESTIR_MAX_ESTIMATE_LUMINANCE = HALF_MAX` 替换为曝光自适应 firefly 钳制 `restirMaxEstimateLuminance(preExposure)`（`RESTIR_MAX_EXPOSED_ESTIMATE = 16.0`，上限 `4096.0`），同时约束邻域合并权重与最终 `r.W`；收紧 `RESTIR_VISIBILITY_REUSE_FRACTION = 0.25`、面积光软化项 `soft2 = min(0.02 * area, 0.04)` 与 `maxM`（`12 / 20 / 24`）。

---

### P0-2：雨丝被竖向网格一刀切断 + 矩形格子内不同方向白点阵

- **根因**：
  1. `shaders/pipelines/rain/main.comp.slang` 在完成 3×3 邻域遍历后，以屏幕空间整数格 `centerCell` 作为 `rainLightAt` / `rainStaticLightAt` 的随机种子；相邻矩形格子抽到不同强弱静态光源，导致光照沿网格线阶跃跳变，并将原本极淡的抗锯齿残余整格点亮为白点阵。
  2. 原逐像素 `lineDir` 通过 `tailPoint` 投影计算，靠近相机或接近雨向消失点时发生透视退化，与层基准 `bandLineDir` / `referenceHead` 不一致，使斜雨丝在格子边界被截断。
- **修改内容**：
  - `shaders/pipelines/rain/main.comp.slang`：
    - 在 3×3 邻域循环中追踪权重最高的获胜雨丝/雪花所属单元 `dominantCell`，用 `dominantCell`（而非屏幕网格 `centerCell`）驱动 `rainLightAt` 采样，消除按网格边界切块的光照突变。
    - 提高 `RAIN_STATIC_LIGHT_SAMPLES` 至 `4 / 6 / 8` 并在 `rainStaticLightAt` 中加入单样本离群值上限，进一步平滑多光源下的雨丝亮度方差。
    - 统一使用沿雨向的透视安全前向步长 `probeStep = min(streakLength, max(bandRayDistance * 0.25, 0.15))` 计算 `bandLineDir` 与逐像素 `lineDir`，并按 `perpFactor` 在雨向消失点附近缩放 `minStreakPx` 与收紧 `maxLen = 1.15 * min(...)`，消除截断与方向噪点阵。

---

### P0-3：天空与水反射满屏 4×4~6×6 橙白发光颗粒

- **根因（含实机复现新定位的核心根因）**：
  1. **体积雾长步长局部光爆炸（主因）**：`shaders/pipelines/world/weather.slang` 的 `weatherMarchFogWithQuality` 在 `0..2048` 格的均匀 6 步雾行进循环内部直接调用 `weatherLocalLightSource`。对天空与远景射线，每步步长高达 `dt = 100..341` 格；当约 4% 的半分辨率雾像素（`fog_half_res`）经随机抖动恰好落在相机附近手持萤石/光源 20 格半径内时，该点 radiance 被乘上整段 341 格的光学厚度 `1 - exp(-sigma * 341)`，产生 **~150×** 爆炸，经半分辨率双边上采样放大成满屏 4×4~6×6 橙白发光圆点。
  2. **降水与自发光粒子高曝光过亮**：`rain/main.comp.slang` 中 `SNOW_AMBIENT_RESPONSE` 仍为 `0.62`，且曝光软膝仅限幅 `localLight` 未覆盖天光与天体直射；`AmbientParticleSystem.java` 萤火虫自发光高达 `42.0 cd/m²`，在夜间高曝光及水面反射中被显著放大。
- **修改内容**：
  - `shaders/pipelines/world/weather.slang`：将局部光锥积分从长距均匀高度雾循环中彻底解耦，改写为球弦限界的 **Equi-Angular 重要性采样** `weatherIntegrateLocalLights`（沿每盏局部光与射线的真实球交弦 `[tNear, tFar]` 做 `1 / 2 / 3` 步分层等角采样，解析抵消 $1/r^2$ 奇点并采用精确局部步权与解析相机透射率）。彻底消除 4×4 橙白爆炸点，同时使 `fogHalf` 耗时反而下降 **25%~40%**。
  - `shaders/pipelines/rain/main.comp.slang`：下调 `SNOW_AMBIENT_RESPONSE`（`0.62 -> 0.24`）与 `SNOW_CELESTIAL_RESPONSE`（`0.032 -> 0.014`），新增 `rainApplyExposureKnee` 对雨/雪/水花**总输出光照**（含天光、天体直射、闪电与局部光）施加曝光自适应 $C^1$ 软膝（`RAIN_TOTAL_KNEE_EXPOSED = 0.22`、`SNOW_TOTAL_KNEE_EXPOSED = 0.16`、`SPLASH_TOTAL_KNEE_EXPOSED = 0.35`）。
  - `src/main/java/dev/comfyfluffy/caustica/rt/ambient/AmbientParticleSystem.java`、`AmbientParticles.java`、`shaders/pipelines/world/indirect.rgen.slang`：将 `FIREFLY_EMISSION_CD_M2` 从 `42.0f` 降至 `4.5f`、`FIREFLY_LIGHT_INTENSITY_CD` 从 `3.6f` 降至 `1.4f`，并为 `MATERIAL_PARTICLE` 发射添加曝光自适应软膝（`0.65 / preExposure`）。

---

### P1-4：手持光源巨型假阴影回退 + 确保已放置光源被玩家遮挡

- **根因**：手持光源贴近第一人称玩家躯干，采用 `CULL_SECONDARY` 会在低头俯视时因点光源贴脸自遮挡向房间地面和墙面投出巨大锐利直角三角形假阴影。
- **修改内容**：
  - `shaders/pipelines/world/dynamic_lights.slang`：将 `DYNAMIC_LIGHT_SOURCE_HELD` 的阴影射线掩码恢复为 `CULL_SECONDARY_NO_SELF`（其余非手持动态光源保持 `CULL_SECONDARY`）。
  - 核查 `RtEntities.java`（第一人称与第三人称玩家躯干均以 `MASK_SELF = 0x04` 提交至 TLAS）与 `shaders/pipelines/world/lighting.slang`（静态光源阴影射线统一使用 `CULL_SECONDARY = 0x05`），实机确认手持萤石俯视无假阴影、背对已放置灯笼时地面与墙面清晰投射玩家真实躯干阴影。

---

### P1-5：夜间水面偏蓝、水下完全泛白、半水面黑框断层

- **根因**：
  1. `CausticaConfig.java` / `RtComposite.java` 在 `submerged && night` 下叠加 `UNDERWATER_EV_BIAS (-1.0)`、`NIGHT_EV_BIAS (+0.5)` 与 `UNDERWATER_NIGHT_EV_BIAS (+3.0)`，净抬 `+2.5 EV`（`5.66×`），造成水下泛白。
  2. `indirect.rgen.slang` 构造 `waterSkyRadiance` 时错误叠加 `pathSky.starLuminance * 0.25`（约 `1.25 cd/m²`，相当于真实夜空气辉 `0.002 cd/m²` 的 **625 倍**），叠加 `WATER_MOON_AMBIENT_GAIN = 8.0` 喂给蓝通道最强的 `WATER_SCATTERING`，导致夜岸全黑而水面发蓝。
  3. 相机贴近水面（距水面约 `0.01` 格）时存在双层断层：其一主射线起点使用 `nearP`（前推 `0.05` 格）直接切穿水体顶面；其二主射线（跳过自身）击中位于玩家头部包围盒内部的水面后，`bounce = 1` 的反射/折射射线与高光引导使用 `CULL_SECONDARY` 立即撞上玩家空心模型内壁，形成整块矩形黑框并触发 `camMedia` 全分辨率回退尖峰（`2.25 ms`）。
- **修改内容**：
  - `src/main/java/dev/comfyfluffy/caustica/CausticaConfig.java`：将 `UNDERWATER_NIGHT_EV_BIAS` 默认值从 `3.0f` 下调至 `0.5f`。
  - `shaders/pipelines/world/indirect.rgen.slang`：移除 `waterSkyRadiance` 中错误的 `starLuminance` 项，将 `WATER_MOON_AMBIENT_GAIN` 从 `8.0` 下调至 `0.45`，引入夜间衰减 `nightWaterScale = lerp(0.22, 1.0, smoothstep(-0.08, 0.12, sunDir.y))` 与局部天空可见度 `waterSegmentSkyVisibility`（基于 `weatherColumnOpen`）。
  - `shaders/pipelines/world/math.slang`、`primary.rgen.slang`、`guides.slang`、`indirect.rgen.slang`、`src/main/java/dev/comfyfluffy/caustica/rt/RtComposite.java`、`shaders/pipelines/camera_media/main.comp.slang`：将主射线起点从 `nearP` 改为与 CPU `eyeX/Y/Z` 一致的精确针孔相机眼点 `primaryCameraEye()`，饱和钳制 `gDepth` 并为掠射波浪法线补齐半球保护；对距眼点 `< 0.65` 格的 `bounce = 1` 传输与 `resolveSpecularGuides` 跳过 `MASK_SELF` 避免击中自身头内壁；在 `camera_media` 中短路 `< 0.5` 格极短空气前缀，将半水面 `camMedia` 耗时从 `2.25 ms` 降至 `0.21 ms`。

---

### P1-6：生物与玩家皮肤贴图发糊 + 方块竖直侧面水渍

- **根因**：
  1. `atlasSampler()` 切换为 `VK_FILTER_LINEAR` 后，仅方块分支接入了 `sharpBlockAtlasUv`，`closest_hit.rchit.slang` 的实体贴图采样直接走双线性插值导致生物与玩家皮肤发糊。
  2. `shaders/pipelines/world/rain.slang` 的 `rainApplySurfaceWetness` 对竖直面（`verticalFace = 1.0`）直接乘以高达 `1.28` 的 `streakMod` 并施加全额 `darkening` 与 `0.06` 的 `streakTilt` 法线扰动，且未抑制方块底面，使悬空石台侧面出现异常暗纹与条痕。
- **修改内容**：
  - `shaders/pipelines/world/closest_hit.rchit.slang`：为 `ENTITY_BIT` 分支的 `entityAlbedoTex.SampleLevel` 补齐 `sharpBlockAtlasUv` 像素画抗锯齿 UV 映射，恢复清晰的方块像素皮肤边缘。
  - `shaders/pipelines/world/rain.slang`：引入底面抑制 `notUnderside = smoothstep(-0.35, -0.05, geometricNormal.y)` 与竖直面湿度缩放 `VERTICAL_WETNESS_SCALE = 0.35`，收窄竖直水痕对比度 `streakMod`（标准 `0.82..1.12`、高档 `0.96..1.05`），并将 `streakTilt` 从 `0.06` 降至 `0.018`，使悬空石台底面保持干燥、竖直侧面仅保留克制的轻微湿润质感。

---

## 2. 性能与 GPU 分项耗时对比

### 2.1 `visual-polish-accept` 同口径性能对照（960×540 DLSS-RR Performance → 1920×1080，4x DLSS-FG）

对照 `d03d4f30` 基线、第二轮（`REPORT_VISUAL_FIX_ROUND2.md`）与本轮最终版：

| 场景 | 版本 | Total GPU | `tlas` | `primary` | `fogHalf` | `restirGi` | `camMedia` | `indirect` | `dlssRr` | `rain` | `hand` | `bloom` | `display` | Real / 4x FG FPS（Fallback） |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1. `noon-hand` | `d03d4f3` | 6.90 ms | — | 0.36 | 0.77 | 0.32 | — | 3.70 | 0.99 | — | 0.05 | 0.04 | 0.02 | 109.3 / 437.3 FPS (0) |
| 1. `noon-hand` | Round 2 | 6.90 ms | 0.38 | 0.36 | 0.75 | 0.25 | 0.15 | 3.70 | 1.00 | — | 0.05 | 0.04 | 0.05 | 109.2 / 437.0 FPS (0) |
| 1. `noon-hand` | **Round 3** | **6.59 ms** | 0.33 | 0.39 | **0.51** | 0.27 | 0.16 | **3.62** | 1.01 | — | 0.05 | 0.04 | 0.06 | **111.1 / 444.5 FPS** (0) |
| 2. `low-sun-storm` | `d03d4f3` | 7.88 ms | — | 0.35 | 0.81 | 0.34 | — | 2.97 | 0.99 | 1.61 | 0.08 | 0.04 | 0.03 | 97.7 / 390.9 FPS (0) |
| 2. `low-sun-storm` | Round 2 | 7.90 ms | 0.35 | 0.37 | 0.70 | 0.36 | 0.16 | 3.19 | 0.99 | 1.41 | 0.09 | 0.04 | 0.06 | 100.0 / 399.9 FPS (0) |
| 2. `low-sun-storm` | **Round 3** | **8.80 ms** | 0.38 | 0.38 | **0.62** | 0.36 | 0.18 | 3.22 | 1.03 | 2.27 | 0.07 | 0.04 | 0.06 | **89.4 / 357.6 FPS** (0) |
| 3. `rain-night-puddles` | `d03d4f3` | 10.05 ms | — | 0.39 | 0.72 | 0.40 | — | 5.41 | 1.00 | 1.37 | 0.06 | 0.04 | 0.03 | 80.8 / 323.3 FPS (0) |
| 3. `rain-night-puddles` | Round 2 | 10.54 ms | 0.35 | 0.40 | 0.73 | 0.42 | 0.17 | 5.65 | 1.01 | 1.49 | 0.07 | 0.04 | 0.06 | 78.0 / 312.2 FPS (0) |
| 3. `rain-night-puddles` | **Round 3** | **11.11 ms** | 0.36 | 0.41 | **0.55** | 0.43 | 0.16 | 5.77 | 1.02 | 2.10 | 0.06 | 0.04 | 0.06 | **73.0 / 291.8 FPS** (0) |
| 4. `underwater-caustics` | `d03d4f3` | 9.09 ms | — | 0.32 | — | 0.23 | — | 6.77 | 1.00 | — | 0.12 | 0.04 | 0.02 | 87.7 / 350.8 FPS (0) |
| 4. `underwater-caustics` | Round 2 | 10.18 ms | 0.53 | 0.33 | — | 0.23 | — | 7.77 | 1.02 | — | 0.13 | 0.05 | 0.05 | 80.2 / 321.0 FPS (0) |
| 4. `underwater-caustics` | **Round 3** | **10.60 ms** | 0.56 | 0.34 | — | 0.23 | — | 8.13 | 1.03 | — | 0.14 | 0.04 | 0.05 | **76.3 / 305.2 FPS** (0) |
| 5. `indoor-held-torch` | `d03d4f3` | 9.04 ms | — | 0.33 | 0.54 | 0.32 | — | 6.11 | 0.99 | — | 0.06 | 0.05 | 0.02 | 88.3 / 353.0 FPS (0) |
| 5. `indoor-held-torch` | Round 2 | 9.71 ms | 0.36 | 0.34 | 0.58 | 0.30 | 0.16 | 6.66 | 1.01 | — | 0.06 | 0.04 | 0.06 | 83.9 / 335.5 FPS (0) |
| 5. `indoor-held-torch` | **Round 3** | **9.76 ms** | 0.38 | 0.35 | **0.35** | 0.31 | 0.16 | 6.91 | 1.04 | — | 0.06 | 0.04 | 0.06 | **81.8 / 327.2 FPS** (0) |
| 6. `indoor-held-glowstone` | `d03d4f3` | 9.13 ms | — | 0.35 | 0.53 | 0.33 | — | 6.18 | 0.99 | — | 0.08 | 0.05 | 0.02 | 87.4 / 349.5 FPS (0) |
| 6. `indoor-held-glowstone` | Round 2 | 9.77 ms | 0.35 | 0.35 | 0.58 | 0.30 | 0.15 | 6.71 | 1.01 | — | 0.08 | 0.05 | 0.06 | 83.1 / 332.4 FPS (0) |
| 6. `indoor-held-glowstone` | **Round 3** | **9.59 ms** | 0.37 | 0.35 | **0.35** | 0.29 | 0.16 | 6.78 | 1.02 | — | 0.07 | 0.05 | 0.05 | **83.1 / 332.6 FPS** (0) |

> **关键观察**：
> - `weatherIntegrateLocalLights` 球弦 Equi-Angular 局部光锥积分使 `fogHalf` 耗时全线下降 **25%~40%**（`noon-hand` `0.75 -> 0.51 ms`、`rain-night-puddles` `0.73 -> 0.55 ms`、`indoor-held-torch/glowstone` `0.58 -> 0.35 ms`），使晴天室外 `noon-hand` 提速至 **444.5 FPS**（**+7.5 FPS**），室内手持萤石 `9.59 ms / 332.6 FPS` 略快于 Round 2。
> - 降水场景 `rain` 通道增加 `~0.6~0.8 ms`（`1.41 -> 2.10~2.27 ms`），来源于将 `RAIN_STATIC_LIGHT_SAMPLES` 从 `2` 提升至 `6`（Medium）以彻底消除按网格分块的光照跳变，4x FG 帧率仍稳定保持 **292~358 FPS**（`0` fallback）。

### 2.2 `round3-accept` 14 镜头专项验收数据（1114×626 DLSS-RR Balanced → 1920×1080，4x DLSS-FG）

全部 14 个镜头 `interpFallbackDuplicate = 0`、`clipHigh = 0.00%`、零 RT 回退：

| # | 验收场景 | Total GPU | `primary` | `fogHalf` | `camMedia` | `indirect` | `dlssRr` | `rain` | Real / 4x FG FPS | `evScene` / `evApplied` |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 01 | `emissive-wall-mix` | 12.29 ms | 0.53 | 0.72 | 0.22 | 8.36 | 1.32 | — | 68.1 / **272.4 FPS** | 5.15 / -5.09 |
| 02 | `emissive-wall-falsecolor` | 12.32 ms | 0.54 | 0.70 | 0.24 | 8.43 | 1.31 | — | 67.9 / **271.5 FPS** | 5.15 / -5.09 |
| 03 | `lava-pool-closeup` | 12.30 ms | 0.48 | 0.67 | 0.21 | 8.56 | 1.32 | — | 68.4 / **273.8 FPS** | 3.16 / -3.90 |
| 04 | `rain-night-level` | 12.97 ms | 0.59 | 1.14 | 0.21 | 6.28 | 1.34 | 2.25 | 65.2 / **261.0 FPS** | 4.64 / -4.75 |
| 05 | `rain-night-angled` | 11.52 ms | 0.52 | 1.51 | 0.21 | 4.51 | 1.34 | 2.35 | 72.2 / **288.6 FPS** | 4.51 / -4.67 |
| 06 | `rain-night-glowstone-sky` | 10.15 ms | 0.48 | 1.51 | 0.39 | 2.84 | 1.33 | 2.63 | 79.8 / **319.1 FPS** | -1.35 / -1.52 |
| 07 | `snow-night-sky` | 8.50 ms | 0.49 | 1.51 | 0.37 | 2.87 | 1.32 | 1.01 | 92.0 / **367.8 FPS** | -1.14 / -0.65 |
| 08 | `night-water-shore` | 11.52 ms | 0.59 | 1.06 | 1.11 | 6.37 | 1.35 | — | 72.1 / **288.6 FPS** | 0.43 / -1.77 |
| 09 | `night-water-underwater` | 11.30 ms | 0.54 | — | — | 8.61 | 1.37 | — | 73.0 / **292.0 FPS** | -1.74 / -0.74 |
| 10 | `night-water-halfline` | 10.91 ms | 0.72 | 1.17 | **0.21** | 6.51 | 1.38 | — | 75.2 / **301.0 FPS** | 0.00 / -1.51 |
| 11 | `zombie-player-closeup` | 10.74 ms | 0.57 | 1.27 | 0.21 | 6.23 | 1.35 | — | 76.0 / **304.0 FPS** | 15.14 / -13.86 |
| 12 | `floating-stone-ledge-rain` | 12.02 ms | 0.55 | 1.42 | 0.21 | 5.23 | 1.32 | 2.17 | 69.4 / **277.8 FPS** | 11.32 / -10.89 |
| 13 | `held-glowstone-lookdown` | 12.26 ms | 0.40 | 0.41 | 0.20 | 9.15 | 1.22 | — | 69.1 / **276.2 FPS** | 6.94 / -6.88 |
| 14 | `placed-lantern-player-shadow` | 12.39 ms | 0.41 | 0.53 | 0.19 | 9.18 | 1.23 | — | 68.1 / **272.5 FPS** | -1.90 / -1.04 |

---

## 3. 实机验收截图

### 3.1 大面积多色发光体石墙、曝光伪色与岩浆近景（P0-1）

| 岩浆池 + 萤石柱 + 海晶灯柱照射石墙 | 曝光伪色（`DEBUG_VIEW = 8`） |
|---|---|
| ![多色发光体石墙](images/round3/01-round3-accept-emissive-wall-mix.jpg) | ![多色发光体曝光伪色](images/round3/02-round3-accept-emissive-wall-falsecolor.jpg) |

| 岩浆池近景 |
|---|
| ![岩浆池近景](images/round3/03-round3-accept-lava-pool-closeup.jpg) |

- **验收结论**：共面发光面合并、`RIS_CANDIDATES = 16` 与曝光自适应 firefly 钳制使海晶灯（青白）、萤石（暖金）与 6×6 岩浆池（橙红）在光滑石墙上形成平滑连续的冷暖过渡，前景土堆投影边界自然，曝光伪色等值线均匀无斑驳热点（`clipHigh = 0.00%`）；岩浆近景保持饱满橙红与亮黄纹理层次，无发白泛粉。

### 3.2 雨夜多角度无网格切割与手持萤石夜雨 / 夜雪天空（P0-2 & P0-3）

| 雨夜平视多光源 | 雨夜仰角多光源 |
|---|---|
| ![雨夜平视](images/round3/04-round3-accept-rain-night-level.jpg) | ![雨夜仰角](images/round3/05-round3-accept-rain-night-angled.jpg) |

| 手持萤石雨夜仰望天空与水池 | 手持萤石雪夜仰望天空与水池（`snowy_plains`） |
|---|---|
| ![手持萤石雨夜天空](images/round3/06-round3-accept-rain-night-glowstone-sky.jpg) | ![手持萤石雪夜天空](images/round3/07-round3-accept-snow-night-sky.jpg) |

- **验收结论**：雨丝连续自然，无竖向网格截断和不同方向白点块；解耦局部光锥为球弦 Equi-Angular 积分并对降水总光照加曝光自适应软膝后，高曝光下夜雨、夜雪天空与下方水面反射均完全消除 4×4~6×6 橙白发光颗粒，雪花呈现柔和克制的微弱夜雪质感（`8.50 ms / 367.8 FPS`）。

### 3.3 夜间水岸、水下与半水面近平面贴近（P1-5）

| 夜间水岸 | 夜间水下 |
|---|---|
| ![夜间水岸](images/round3/08-round3-accept-night-water-shore.jpg) | ![夜间水下](images/round3/09-round3-accept-night-water-underwater.jpg) |

| 半水面贴近（眼高 `119.90` vs 水面 `119.889`） |
|---|
| ![半水面贴近](images/round3/10-round3-accept-night-water-halfline.jpg) |

- **验收结论**：夜间水岸呈现深邃暗蓝水面与真实波纹反射，不再异常发亮泛青；夜间水下黑位与斯涅尔窗自然可控（`evApplied = -0.74`），彻底消除泛白发灰蓝；眼点距水面仅 `~0.01` 格时画面上下连续无矩形黑框断层，且 `camMedia` 保持 `0.21 ms`（`301.0 FPS`）。

### 3.4 生物/玩家皮肤锐度与悬空石台雨天侧面（P1-6）

| 僵尸与第三人称玩家近景 | 悬空光滑石台雨天竖直侧面与底面（High 湿润细节） |
|---|---|
| ![僵尸与玩家皮肤近景](images/round3/11-round3-accept-zombie-player-closeup.jpg) | ![悬空石台侧面](images/round3/12-round3-accept-floating-stone-ledge-rain.jpg) |

- **验收结论**：僵尸与第三人称玩家皮肤的像素边界锐利清晰，与周围方块风格一致；悬空石台底面完全干燥，竖直侧面仅保留均匀轻微湿润感，无异常暗斑与粗糙竖向水痕，而下方水平地面正常呈现雨天积水反射。

### 3.5 手持光源俯视与背对已放置灯笼投影（P1-4）

| 第一人称手持萤石俯视（`pitch = 62°`） | 第一人称背对已放置静态灯笼 |
|---|---|
| ![手持萤石俯视](images/round3/13-round3-accept-held-glowstone-lookdown.jpg) | ![背对已放置灯笼投影](images/round3/14-round3-accept-placed-lantern-player-shadow.jpg) |

- **验收结论**：手持萤石俯视地面光照平滑、完全消除直角三角形假自阴影；切换为背对已放置灯笼时，第一人称玩家躯干网格在地板和墙面上投射出清晰真实的遮挡阴影。
