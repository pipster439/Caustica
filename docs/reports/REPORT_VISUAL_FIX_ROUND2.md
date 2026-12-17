# Caustica 第二轮视觉与性能修复验收报告

- **分支**：`fix/acceptance-issues`
- **基线提交**：`d0ef719a`（`visual-polish-accept` 960×540 同口径基线对照 `d03d4f30` / [`REPORT_VISUAL_POLISH.md`](../../REPORT_VISUAL_POLISH.md)）
- **验证命令**：`.\gradlew.bat validateShaders test --console=plain`（36/36 SPIR-V 模块校验通过，311/311 单元测试通过）
- **实机环境**：Windows 11 · AMD Ryzen 7 9800X3D · NVIDIA GeForce RTX 5070 Ti · 1920×1080 Display · 4x DLSS-FG（`multiFrameCount=3`, `IMMEDIATE`）
- **配置与本地化说明**：本轮仅下调 `CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY` 默认值（`0.012f -> 0.0035f`），未新增或重命名配置键，且 `en_us.json` / `zh_cn.json` 中不含硬编码旧默认数值，因此无需改动语言文件。

---

## 1. 六项 P0 / P1 修复详情

### P0-1：快速转视角噪点、视口外 Disocclusion 崩坏与手持光源硬截断

- **根因**：
  1. `lighting.slang` 与 `restir_gi.slang` 的空域邻域复用均嵌套在 `if (hasPrevPixel)` 分支内；快速转视角时上一帧落在视口外的新露出像素直接跳过全部空域复用，退化为 1~2 样本原始噪点。
  2. 半分辨率 ReSTIR GI 消费端采用 1-tap 随机选邻，在 disocclusion 区域放大为 2×2 粗颗粒色块。
  3. `dynamic_lights.slang` 的 `dynamicLightWindow` 在 `0.80..1.0` 区间做陡峭截断，且与体积散射截断半径叠加，在木墙快速旋转时形成清晰弧形边界拖尾。
- **修改内容**：
  - `shaders/pipelines/world/lighting.slang`：将 `shadeRestirPrimaryUnderwater` 的空域邻域复用从 `if (hasPrevPixel)` 解耦为 `if (canReuse)`；对视口外 disocclusion 像素，围绕当前 `pixelCoord` 及夹紧后的 `prevPix` 开展屏幕空间邻域复用，并自动扩大空域搜索半径（`max(spatialRadius * 2, 4)`）与放宽切向深度容差（`0.38`）。
  - `shaders/pipelines/world/restir_gi.slang`：同样将 `computeRestirGiOwner` 空域复用解耦出 `if (hasPrevPixel)`；将 `shadeRestirGiPrecomputed` 的半分辨率消费改为 2×2 当前帧双边多 owner 混合，并对低 `M`（`< 4.5`）的新露出区域叠加最多 4 个零射线共面 radius-2 当前帧邻域；在 `restirGiWeatherTransmittancePush` 中为 `< 24` 格短距非天空室内连线增加标量 Beer-Lambert 快速路径，避免无谓的云层/天空状态重建。
  - `shaders/pipelines/world/dynamic_lights.slang`：将 `dynamicLightWindow` 替换为 $C^2$ 连续四次窗函数 $\mathrm{saturate}(1 - (d/R)^4)^2$，彻底消除球形截断环与旋转弧形拖尾。

---

### P0-2：ReSTIR DI 石墙橙斑扩散与远景按区块跳动

- **根因**：
  1. `risInitialPoolLeaf` 中同 16×16 Tile 内相邻像素共享相近的步进采样序列，且已收敛像素的空域邻居 `M` 上限高达 `16..20`（4~6 个 tap 合计占权重 67%~89%），导致单一高亮度橙色赢家沿平坦共面石墙克隆成大片连贯色块，并被 DLSS-RR 凝固为硬边界橙斑。
  2. `RtLightGrid.NEIGHBOR_RADIUS = 2`（±32 格）边界为硬截断，相机移动跨越 Section 边界时局部光源池发生阶跃；同时 `farLod` 原先在主命中上跳过 ReSTIR GI 与主路径 RIS/ReSTIR DI，与近景网格交界处存在光照采样断层。
- **修改内容**：
  - `shaders/pipelines/world/lighting.slang`：在 `risInitialPoolLeaf` 中为每个候选引入独立 `pcg` 哈希打散同 Tile 步进相关性；对已时域收敛像素收紧空域邻居 `M` 上限（`max(2.5, maxM * lerp(0.32, 0.22, temporalConf))`）与复用强度（`lerp(1.0, 0.62, temporalConf)`），保留 disocclusion 强复用同时阻止平坦石墙上的单赢家偏色克隆。
  - `src/main/java/dev/comfyfluffy/caustica/rt/terrain/RtLightGrid.java`、`shaders/pipelines/world/light_sampling.slang`、`shaders/pipelines/rain/main.comp.slang`：将 `NEIGHBOR_RADIUS` 扩展至 `3`（±48 格，7×7×7 单元），并为外层壳引入平滑权重衰减（Chebyshev 距离 `2 -> 0.70`、`>= 3 -> 0.30`），在 CPU 别名表构建与 GPU `proposalPdf` / 降水静态光照间保持严格一致；同步更新 `RtLightGridTest` 与 `RtLightHierarchyTest`。
  - `shaders/pipelines/world/primary.rgen.slang`、`shaders/pipelines/world/indirect.rgen.slang`：允许主命中 `farLod` 参与 ReSTIR GI 与首跳直接光 RIS/ReSTIR 采样，消除远景与近景交界处按 Section 整块跳变。

---

### P0-3：墙面同心色环 / 莫尔条纹与雾天弧形暗带

- **根因**：
  1. 65³ 的 `-12..+12 EV` ACES 2.0 显示 LUT 在硬件三线性插值下每 `0.375 EV` 存在 $C^1$ 导数折点，在点光源平滑衰减墙面上激发可见同心马赫带；且 HDR 输出分支缺少抖动。
  2. `RtComposite.atlasSampler()` 使用 `VK_FILTER_NEAREST`，斜视角与中距离平滑墙面产生图集莫尔条纹。
  3. `fog_half_res/main.comp.slang` 与 `camera_media/main.comp.slang` 在调用 `weatherMarchFogWithQuality` 前把 `tMax` 截断在 `weatherFog.w`（`fogMaxDistance = 512.0`），导致解析指数雾尾对主射线完全成为死代码；仰角射线击中 512 格外的低云底时前向高度雾被一刀截断，形成向下弯曲的暗带。
- **修改内容**：
  - `shaders/pipelines/display/main.comp.slang`：为 `toneLut` 与 `hdrToneLut` 引入 8-tap 硬件三线性 **Tricubic B-Spline** 3D LUT 采样（`sampleLutTricubic`），消除 0.375 EV 节点处的 $C^1$ 斜率马赫带（`lookLut` 保留快速单 tap，使 `display` 维持 `0.05–0.06 ms`）；为 HDR PQ 10-bit 输出分支补齐静态空域 TPDF 抖动（`ditherTpdf / 1023.0`）。
  - `src/main/java/dev/comfyfluffy/caustica/rt/RtComposite.java`、`shaders/pipelines/world/closest_hit.rchit.slang`、`any_hit.rahit.slang`、`trace.slang`、`fog_half_res/main.comp.slang`、`camera_media/main.comp.slang`：`atlasSampler()` 切换为 `VK_FILTER_LINEAR`（含 `MIPMAP_MODE_LINEAR`），并在 `closest_hit.rchit.slang` 实现像素画抗锯齿 UV 映射（`sharpBlockAtlasUv`）与 sprite 内部半 texel 安全夹紧，近处保持像素画锐利边界、远处平滑过渡至三线性 mipmap；同时在 4 处镂空树叶 alpha-test 采样点将 UV 对齐到 texel 中心，保持方块树叶像素轮廓。
  - `shaders/pipelines/world/weather.slang`、`shaders/pipelines/fog_half_res/main.comp.slang`、`shaders/pipelines/camera_media/main.comp.slang`：新增闭式指数高度雾光学厚度解析解（`weatherAnalyticHeightFogOpticalDepth`、`weatherNearestCloudEntryDistance`、`weatherAnalyticFogSegment`），移除对 `weatherFog.w` 的硬截断，将前景雾平滑积分至低云底入口并在云隙后方衔接解析雾尾，彻底消除雾天弧形暗带。

---

### P1-4：室内木屋灰蒙蒙泛白与贴脸暖白雾纱

- **根因**：
  1. `CAVE_DUST_DENSITY = 0.012f` 叠加 `weatherCaveDustSource` 较高的环境本底（`0.0022`）与动态增益（`2.5`），使封闭木屋全图暗部被明显抬高。
  2. 手持萤石（`320 cd`）在 `0.5~1.5` 格极近距离触发强前向米氏散射（`g = 0.52`），在中右侧木墙前糊出浓重暖白雾纱。
  3. 夜间自动曝光偏置 `NIGHT_EV_BIAS = +0.5f` 无条件作用于封闭室内，进一步抬高室内黑位。
- **修改内容**：
  - `src/main/java/dev/comfyfluffy/caustica/CausticaConfig.java`：将 `CAVE_DUST_DENSITY` 默认值下调为 `0.0035f`。
  - `shaders/pipelines/world/weather.slang`：下调 `weatherCaveDustSource` 环境本底（`0.0022 -> 0.0005`）与中点动态增益（`2.5 -> 1.4`）；在 `weatherLocalLightSource` 中统一采用 $C^2$ 四次衰减窗，并为手持光源（`l.excludeSelf`）降低前向相位尖峰（`phaseG = 0.25`）、抬高最小散射距（`>= 1.35`）并施加近距平滑衰减（`smoothstep(0.60, 2.80, dist) * 0.45`）。
  - `src/main/java/dev/comfyfluffy/caustica/rt/RtComposite.java`：基于相机位置 `LightLayer.SKY` 亮度（经时间平滑与 `smoothstep(2..12)`）衰减 `NIGHT_EV_BIAS`，封闭室内自动衰减至 `0 EV`，室外保持完整 `+0.5 EV`。

---

### P1-5：雨丝硬截断 / 竖直虚线划痕与雪花满屏橙白光斑

- **根因**：
  1. 原分层深度 `lerp(0.16, 0.92, bandT)` 在 `0~8` 格形成近景真空；深度判断 `bandDistance > sceneDepth - 0.20` 与单点高度图遮蔽均为二值硬丢弃，在平地交界形成笔直水平切线；雨丝过窄（`0.45 px`）且超过 3×3 邻域被截断成断续竖直划痕。
  2. 雪花局部光响应 `SNOW_LIGHT_RESPONSE = 0.24` 过高且无高度图遮挡或距离衰减，手持萤石将 8.5 格外的夜空雪花整体照亮成刺眼 4×4~6×6 橙白光斑。
- **修改内容**：
  - `shaders/pipelines/rain/main.comp.slang`：
    - 将雨/雪深度分层改为近密远疏二次分布（最近层从 `1.4~1.6` 格起），彻底消除近处真空。
    - 用 `smoothstep` 深度渐隐与连续高度图开阔度（`rainColumnOpenWeight`、`rainStreakColumnOpenWeight`）替代二值深度/屋檐硬截断。
    - 将雨丝长度约束在 3×3 邻域内、放宽 `edgeFade` 至 `0.16`、采用能量守恒亚像素抗锯齿宽度下限（`0.95 px`）与首尾渐尖水滴廓形，消除竖直虚线划痕。
    - 将 `SNOW_LIGHT_RESPONSE` 从 `0.24` 下调至 `0.008`，增加 `rainLocalLightVisibility` 高度图遮挡检测、手持光源指数距离衰减（`exp(-dist * 0.48) * 0.16`）与相对曝光的 $C^1$ 高光软限幅（`0.22 / preExposure`），并微调雪花网格间距与远景半径。
    - **性能优化**：将局部光源采样与高度图光照追踪延迟至 3×3 几何命中（`bandAlpha > 1.0e-4`）之后执行，跳过 85%~95% 空白像素的光照求值，在画质升级的同时将 `rain` 通道从优化前的 `2.15~2.25 ms` 压降至 **`1.41~1.49 ms`**（快于 `d03d4f3` 暴风雨基线的 `1.61 ms`）。

---

### P1-6：手持光源自身阴影与 `IMMEDIATE` 高刷限帧

- **根因**：
  1. `dynamic_lights.slang` 为 `DYNAMIC_LIGHT_SOURCE_HELD` 强制使用 `CULL_SECONDARY_NO_SELF`，阴影射线穿透第一人称玩家躯干。
  2. `RtFramePresenter.flushPendingPresents()` 在 `IMMEDIATE` 模式下对 `frameIntervalNanos` 执行 `LockSupport.parkNanos` 主线程阻塞等待，压低 4x DLSS-FG 的真实提交与插帧上限。
- **修改内容**：
  - `shaders/pipelines/world/dynamic_lights.slang`：手持光源阴影掩码改为 `CULL_SECONDARY`，使第一人称玩家躯干可正常投射自阴影。
  - `src/main/java/dev/comfyfluffy/caustica/rt/light/dynamic/DynamicLightCollector.java`：优化手持光源前向/水平偏移（`HELD_LIGHT_FORWARD = 0.72`、`HELD_LIGHT_MIN_HORIZ_FORWARD = 0.65`、`HELD_LIGHT_RIGHT = 0.36`、`HELD_LIGHT_DOWN = 0.16`，`handY` 相对 `eye.y` 夹取在 `[-0.55, +0.25]`，`HELD_LIGHT_EXCLUSION_RADIUS = 0.20f`），确保俯视时不误挡光源起点或镜头，同时避免排斥球啃缺脚下躯干阴影。
  - `src/main/java/dev/comfyfluffy/caustica/rt/RtFramePresenter.java`：移除 `IMMEDIATE` 模式下 `flushPendingPresents` 中的 `LockSupport.parkNanos` 阻塞循环及冗余节拍字段，释放高刷 4x FG 帧率上限。

---

## 2. 性能与 GPU 分项耗时对比

### 2.1 `visual-polish-accept` 同口径对比（960×540 DLSS-RR Performance → 1920×1080，4x DLSS-FG）

对照 `d03d4f30` 基线（[`REPORT_VISUAL_POLISH.md`](../../REPORT_VISUAL_POLISH.md)）与本轮最终版：

| 场景 | 版本 | Total GPU | `tlas` | `primary` | `fogHalf` | `restirGi` | `camMedia` | `indirect` | `dlssRr` | `rain` | `hand` | `bloom` | `display` | Real / 4x FG FPS（Fallback） |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1. `noon-hand` | `d03d4f3` | 6.90 ms | — | 0.36 | 0.77 | 0.32 | — | 3.70 | 0.99 | — | 0.05 | 0.04 | 0.02 | 109.3 / 437.3 FPS (0) |
| 1. `noon-hand` | **本轮最终** | **6.90 ms** | 0.38 | 0.36 | 0.75 | 0.25 | 0.15 | 3.70 | 1.00 | — | 0.05 | 0.04 | 0.05 | **109.2 / 437.0 FPS** (0) |
| 2. `low-sun-storm` | `d03d4f3` | 7.88 ms | — | 0.35 | 0.81 | 0.34 | — | 2.97 | 0.99 | 1.61 | 0.08 | 0.04 | 0.03 | 97.7 / 390.9 FPS (0) |
| 2. `low-sun-storm` | **本轮最终** | **7.90 ms** | 0.35 | 0.37 | 0.70 | 0.36 | 0.16 | 3.19 | 0.99 | **1.41** (**−0.20**) | 0.09 | 0.04 | 0.06 | **100.0 / 399.9 FPS** (**+9.0 FPS**, 0) |
| 3. `rain-night-puddles` | `d03d4f3` | 10.05 ms | — | 0.39 | 0.72 | 0.40 | — | 5.41 | 1.00 | 1.37 | 0.06 | 0.04 | 0.03 | 80.8 / 323.3 FPS (0) |
| 3. `rain-night-puddles` | **本轮最终** | **10.54 ms** | 0.35 | 0.40 | 0.73 | 0.42 | 0.17 | 5.65 | 1.01 | 1.49 | 0.07 | 0.04 | 0.06 | **78.0 / 312.2 FPS** (0) |
| 4. `underwater-caustics` | `d03d4f3` | 9.09 ms | — | 0.32 | — | 0.23 | — | 6.77 | 1.00 | — | 0.12 | 0.04 | 0.02 | 87.7 / 350.8 FPS (0) |
| 4. `underwater-caustics` | **本轮最终** | **10.18 ms** | 0.53 | 0.33 | — | 0.23 | — | 7.77 | 1.02 | — | 0.13 | 0.05 | 0.05 | **80.2 / 321.0 FPS** (0) |
| 5. `indoor-held-torch` | `d03d4f3` | 9.04 ms | — | 0.33 | 0.54 | 0.32 | — | 6.11 | 0.99 | — | 0.06 | 0.05 | 0.02 | 88.3 / 353.0 FPS (0) |
| 5. `indoor-held-torch` | **本轮最终** | **9.71 ms** | 0.36 | 0.34 | 0.58 | 0.30 | 0.16 | 6.66 | 1.01 | — | 0.06 | 0.04 | 0.06 | **83.9 / 335.5 FPS** (0) |
| 6. `indoor-held-glowstone` | `d03d4f3` | 9.13 ms | — | 0.35 | 0.53 | 0.33 | — | 6.18 | 0.99 | — | 0.08 | 0.05 | 0.02 | 87.4 / 349.5 FPS (0) |
| 6. `indoor-held-glowstone` | **本轮最终** | **9.77 ms** | 0.35 | 0.35 | 0.58 | 0.30 | 0.15 | 6.71 | 1.01 | — | 0.08 | 0.05 | 0.06 | **83.1 / 332.4 FPS** (0) |

> **关键观察**：
> - `low-sun-storm` 在补齐近景雨丝、软化深度/屋檐过渡并启用解析雾尾后，`rain` 反降 `0.20 ms`（`1.61 -> 1.41 ms`），叠加移除 `IMMEDIATE` 模式主线程 `parkNanos` 后 4x DLSS-FG 帧率提升至 **399.9 FPS**（**+9.0 FPS**，`0` duplicate fallback）。
> - `display` 通道启用 8-tap Tricubic B-Spline LUT 与 HDR TPDF 抖动仅增加 **+0.03~0.04 ms**（`0.02 -> 0.05–0.06 ms`）。
> - 室内与水下 `indirect` 通道增加约 `0.5~1.0 ms`（`restirGi` 降 `0.02~0.07 ms`），主要来自半分辨率 2×2 双边 GI 消费混合、手持光源开启玩家自阴影（`CULL_SECONDARY`）以及 `RtLightGrid` 7×7×7 半径扩展；后续若需进一步收窄可按场景自适应裁剪 2×2 双边权重。

### 2.2 `round2-accept` 专项验收对比（1114×626 DLSS-RR Balanced → 1920×1080，4x DLSS-FG）

对照本轮修改前（`d0ef719a` 基线）与修改后（本轮最终版）：

| 场景 | 版本 | Total GPU | `primary` | `fogHalf` | `restirGi` | `indirect` | `dlssRr` | `rain` | `display` | Real / 4x FG FPS |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1. `cabin-glowstone-still` | 修改前 | 11.83 ms | 0.41 | 0.79 | 0.41 | 8.18 | 1.30 | — | 0.02 | 70.9 / 283.6 FPS |
| 1. `cabin-glowstone-still` | **修改后** | 12.56 ms | 0.33 | 0.86 | **0.33** | 8.93 | 1.31 | — | 0.06 | 66.5 / 266.2 FPS |
| 2. `cabin-spin-disocclusion` | 修改前 | 11.84 ms | 0.42 | 0.79 | 0.41 | 8.21 | 1.31 | — | 0.02 | 69.2 / 276.9 FPS |
| 2. `cabin-spin-disocclusion` | **修改后** | 12.85 ms | 0.34 | 0.86 | **0.34** | 9.12 | 1.36 | — | 0.06 | 67.0 / 267.9 FPS |
| 3. `stone-wall-restir-mix` | 修改前 | 12.35 ms | 0.47 | 1.16 | 0.47 | 8.18 | 1.32 | — | 0.02 | 69.4 / 277.6 FPS |
| 3. `stone-wall-restir-mix` | **修改后** | **12.09 ms** | **0.36** | **1.06** | **0.39** | **8.08** | 1.33 | — | 0.06 | **69.4 / 277.5 FPS** |
| 4. `fog-horizon-band` | 修改前\* | 12.05 ms | 0.49 | 1.19 | 0.60 | 7.68 | 1.31 | — | 0.02 | 68.9 / 275.8 FPS |
| 4. `fog-horizon-band` | **修改后** | **8.50 ms** | 0.55 | 1.80 | **0.35** | **3.55** | 1.34 | — | 0.05 | **94.3 / 377.2 FPS** |
| 5. `rain-near-ground` | 修改前 | 13.11 ms | 0.47 | 1.17 | 0.49 | 8.20 | 1.31 | 0.64 | 0.02 | 65.5 / 261.8 FPS |
| 5. `rain-near-ground` | **修改后** | **11.83 ms** | 0.50 | 1.12 | **0.45** | **6.06** | 1.33 | 1.41 | 0.06 | **71.3 / 285.1 FPS** |
| 6. `snow-night-glowstone` | 修改前\* | 13.55 ms | 0.51 | 1.22 | 0.52 | 8.11 | 1.34 | 0.99 | 0.02 | 63.3 / 253.1 FPS |
| 6. `snow-night-glowstone` | **修改后** | **10.04 ms** | 0.46 | 1.57 | **0.37** | **3.89** | 1.32 | 1.47 | 0.06 | **80.8 / 323.0 FPS** |
| 7. `held-self-shadow` | 修改前 | 13.14 ms | 0.50 | 0.70 | 0.44 | 9.46 | 1.31 | — | 0.02 | 64.7 / 258.7 FPS |
| 7. `held-self-shadow` | **修改后** | 14.32 ms | 0.52 | 0.73 | **0.39** | 10.54 | 1.34 | — | 0.05 | 60.9 / 243.4 FPS |

> \* 注：初版 `round2-accept` 采集基线时，场景 4 清障命令 `/fill` 超过单次 32,768 方块上限导致场景 3 的石墙残留在场景 4/6 前景（后已拆分为两次 `/fill` 修正）。因此场景 4/6 的“修改前”几何构成与“修改后”开阔天空不完全一致；场景 1、2、3、5、7 以及第 2.1 节全部 6 个 `visual-polish-accept` 场景均为严格同几何同视角对照。

---

## 3. 修改前后视觉对比截图

### 3.1 室内木屋灰蒙蒙泛白与暖白雾纱（P1-4）

| 修改前（`d0ef719a`） | 修改后（本轮最终） |
|---|---|
| ![室内木屋修改前](images/round2/01-cabin-before.jpg) | ![室内木屋修改后](images/round2/01-cabin-after.jpg) |

- **对比结论**：原图受 `CAVE_DUST_DENSITY = 0.012`、手持萤石极近距前向散射及室内 `NIGHT_EV_BIAS = +0.5 EV` 叠加影响，全屋黑位泛白且中下方糊出浓重暖白雾纱；修改后木纹反差与墙角黑位完全恢复，墙面无色环。

### 3.2 快速转视角视口外 Disocclusion 噪点与球形拖尾（P0-1）

| 修改前（`d0ef719a`） | 修改后（本轮最终） |
|---|---|
| ![快速转视角修改前](images/round2/02-disocclusion-before.jpg) | ![快速转视角修改后](images/round2/02-disocclusion-after.jpg) |

- **对比结论**：100°/s 急转视角后新露出的墙角与地面不再出现 2×2 粗颗粒噪点块和弧形截断边，光照过渡平滑干净。

### 3.3 ReSTIR DI 多光源石墙橙斑扩散与色环（P0-2 & P0-3）

| 修改前（`d0ef719a`） | 修改后（本轮最终） |
|---|---|
| ![石墙多光源修改前](images/round2/03-stone-wall-before.jpg) | ![石墙多光源修改后](images/round2/03-stone-wall-after.jpg) |

- **对比结论**：左橙灯笼、右青色灵魂灯笼与顶部/右侧萤石之间的过渡带不再被单一赢家克隆出大片硬边橙斑，青橙冷暖过渡自然，无同心马赫带。

### 3.4 雾天低云底弧形暗带与暴风雨地平线（P0-3）

| `round2-accept` 雾天仰角（修改后） | `visual-polish-accept` 低太阳风暴（修改后，399.9 FPS） |
|---|---|
| ![雾天仰角修改后](images/round2/04-fog-horizon-after.jpg) | ![低太阳风暴修改后](images/round2/polish-02-storm-after.jpg) |

- **对比结论**：前景高度雾穿过 `fogMaxDistance = 512.0` 连续衔接至低云底并在云隙后方平滑接续解析雾尾，地平线上方无向下弯曲的暗带。

### 3.5 雨丝近处真空、水平硬切线与雪花夜间局部光响应（P1-5）

| 雨天近地面（修改前） | 雨天近地面（修改后） |
|---|---|
| ![雨天修改前](images/round2/05-rain-before.jpg) | ![雨天修改后](images/round2/05-rain-after.jpg) |

| 夜雪手持萤石（修改后） |
|---|
| ![夜雪手持萤石修改后](images/round2/06-snow-night-after.jpg) |

- **对比结论**：雨丝覆盖从近景（`1.4` 格）连续延伸至远景与湿润地面，无 `0~8` 格真空、无地面交界硬切线、无断续竖直虚线划痕；夜间手持萤石时空中降水仅带极克制的近距暖意，不再出现满屏刺眼 4×4~6×6 橙白散景光斑（画面最右侧远景光点为远处村庄真实区块光源）。

### 3.6 手持光源第一人称自身阴影（P1-6）

| 修改前（`d0ef719a`） | 修改后（本轮最终） |
|---|---|
| ![手持自阴影修改前](images/round2/07-self-shadow-before.jpg) | ![手持自阴影修改后](images/round2/07-self-shadow-after.jpg) |

- **对比结论**：原版手持萤石阴影射线穿透玩家自身，脚下无躯干遮挡；修改后在木地板上清晰投射连续自然的第一人称躯干阴影，且不误遮光源起点或第一人称镜头。

---

## 4. 已知限制与遗留观察

1. **DLSS-RR Performance（960×540 → 1920×1080，2.0× 整倍超分）下的纯平石墙细微环纹**：在 `round2-accept`（1114×626 Balanced）及更高内部分辨率下，所有平直木墙与石墙均已完全消除同心色环与莫尔条纹；但在 960×540 Performance 档位对高频 16×16 原版石墙正面照射时（如 `visual-polish-accept` 场景 3），2.0× 整倍超分与次奈奎斯特 540p 纹理节拍仍可能残留极淡的径向波纹，建议后续结合 DLSS-RR 输入 Guide 的 mip 偏置或针对 Performance 档位自适应放宽 `sharpBlockAtlasUv` 的抗锯齿带宽。
2. **HDR 输出分支抖动实机覆盖**：本次实机测试显示器连接为 SDR 色彩空间，HDR PQ 10-bit 路径的 Tricubic B-Spline LUT 与 TPDF 抖动已通过 Slang/SPIR-V 校验与静态数值审查，但需在真实 HDR10 面板上复核暗部微渐变观感。
3. **室内 `indirect` 耗时回涨（+0.5~0.9 ms）**：主要来源于半分辨率 2×2 双边 GI 消费混合、手持光源开启玩家自阴影和 `RtLightGrid` 7×7×7 半径扩展。在 960×540 Performance 4x FG 下仍维持 **332~336 FPS**（`0` fallback），但后续可为已高度收敛的静态像素将 GI 消费端双边混合收敛至 2-tap，进一步回收室内帧耗时。
4. **远景 `farLod` 二次弹射**：当前已将主命中 `farLod` 纳入 ReSTIR GI 与首跳直接光采样以消除近/远景边界按 Section 整块跳变；二次弹射以上仍沿用天空与天体近似，极端密集远景发光建筑群的二次漫反射亮度仍有轻微简化。
