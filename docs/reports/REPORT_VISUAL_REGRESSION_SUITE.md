# Caustica 半自动视觉回归检查套件与首次实机基线报告

- **分支**：`fix/acceptance-issues`（基于 `f8cf13a1` 之上收尾与基线固化）
- **实机环境**：Windows 11 · AMD Ryzen 7 9800X3D · NVIDIA GeForce RTX 5070 Ti · 1920×1080 Display · DLSS-RR Balanced (`1114×626`) · 4x DLSS-FG (`multiFrameCount=3`, `IMMEDIATE`)
- **套件组件**：
  - 场景驱动：`src/main/java/dev/comfyfluffy/caustica/client/VisualTestDriver.java`（新增 22 镜头整合回归场景 `regression-suite` + 复用 10 镜头 `labpbr-accept`）
  - 批跑与断言脚本：`tools/visual_regression.py` + 单元测试 `tools/test_visual_regression.py`
  - 首次基线快照：`docs/reports/baselines/visual_regression_baseline.json`
  - 技能与连带必测规则：`.agents/skills/caustica-visual-acceptance/SKILL.md`、`AGENTS.md`

---

## 1. 一键用法与工作流

```powershell
# 1) 完整一键回归（22 镜头原版 regression-suite + 临时挂载 SPBR-23.zip 跑 10 镜头 labpbr-accept）
#    脚本在 finally 块中自动删除 run/resourcepacks/ 内的临时 zip 并恢复 run/options.txt -> resourcePacks:[]
python tools/visual_regression.py run `
  --out-dir run/regression/latest `
  --spbr-zip "C:\Users\ROG\Downloads\Compressed\SPBR-23.zip" `
  --baseline docs/reports/baselines/visual_regression_baseline.json

# 2) 无 SPBR 材质包环境（自动跳过 LabPBR 检查项并标记 SKIP，其余 6 项全跑）
python tools/visual_regression.py run `
  --out-dir run/regression/latest `
  --baseline docs/reports/baselines/visual_regression_baseline.json

# 3) 离线复算已归档运行目录（< 1 秒，支持 --strict-warn 将 WARN 视为非零退出码）
python tools/visual_regression.py analyze `
  --run-dir run/regression/baseline-round3 `
  --baseline docs/reports/baselines/visual_regression_baseline.json `
  --strict-warn
```

- **退出码契约**：`0` = `PASS`（或未启用 `--strict-warn` 时的 `WARN`），`1` = `--strict-warn` 下的 `WARN`，`2` = `FAIL`。
- **工作区卫生保障**：脚本在 `run` 结束后自动卸载临时挂载的 SPBR zip 并恢复 `run/options.txt`（精确匹配 `^resourcePacks:`，不误改 `incompatibleResourcePacks`），确保 Git 工作区及本地测试目录均无临时资源包残留。

---

## 2. 默认自动断言阈值说明（`tools/visual_regression.py`）

全部阈值均已通过首次实机基线校准，确保无误报同时能秒抓历史硬伤：

| 检查项 (`check_id`) | 目标历史硬伤 | 核心指标 | `WARN` 阈值 | `FAIL` 阈值 | 首次实机实测值 |
|---|---|---|---|---|---|
| `entity_sharpness` | `LINEAR` 采样漏锐化导致生物/玩家皮肤发糊 | 僵尸+玩家 ROI 拉普拉斯方差（1080p 实测 1.5px 模糊会暴跌 93%） | `< 0.80×` 基线 | `< 28.0` 或 `< 0.65×` 基线 | **47.11** (`1.00×`) |
| `rain_grid_discontinuity` | `centerCell` 竖向网格硬切断、天空右侧糊块 | 上半屏列/行均值梯度峰中比 + 天空左右均亮不对称度 | `col/row > 5.5` 或 `asym > 16.0` | `col/row > 8.5` 或 `asym > 28.0` | **3.43 / 1.27**，asym **1.99** |
| `temporal_flicker` | 大发光体石墙黄橙蓝斑驳闪烁 / 室内抖动 | 静止两帧 `|Y1 - Y0|` 均值与 `p99.5` 峰值（0..255） | `mean > 3.5` 或 `p995 > 24.0` | `mean > 6.5` 或 `p995 > 42.0` | 发光墙 **0.81 / 10.3**；木屋 **0.64 / 2.1** |
| `exposure_and_clipping` | 室内/水下黑位洗灰发白 + 岩浆/发光体炸白 | 封闭木屋/夜间水下 `p01` 黑位；`clipHigh%`；纯白像素占比 (`RGB≥250`) | `cabin p01 > 32` / `uw p01 > 30` / `clipHigh > 0.5%` / `lava白 > 12%` | `cabin p01 > 50` / `uw p01 > 48` / `clipHigh > 2.0%` / `lava白 > 25%` | 木屋 **29.87**、水下 **9.75**、岩浆白 **0.02%**、`clipHigh` **0.00%** |
| `night_water_luminance` | 夜间水面泛蓝发亮（`starLuminance` / 气辉透射过高） | 夜岸水体 ROI 均亮及相对暗岸草地的亮度比 | `water > 42` 或 `ratio > 2.8×` | `water > 60` 或 `ratio > 4.2×` | 水面 **34.36** / 岸 **51.47** (**0.67×**) |
| `perf_and_fallback` | 渲染线程异常静默回退原版 / 4x FG 丢帧 / GPU 回退 | 缺失 `RT GPU timings`、日志异常、`interpFallbackDuplicate > 0`；对比基线 GPU/FG | GPU `>+12%`（且 `>+0.8ms`）或 4xFG `>-12%` | 任意回退或 `fallback > 0` | **32/32 镜头 `fallback=0`**，无异常 |
| `labpbr_guides` | LabPBR `_n` 糊边或金属 `_s` 反射率异常（可选） | `DEBUG_VIEW=1` 法线缓冲拉普拉斯锐度 + `DEBUG_VIEW=6` 金属反射率均亮 | — | `normal_sharp < 80` 或 `spec_mean < 45` | 法线锐度 **138.86**，金属高光 **143.72** |

---

## 3. 跨模块“连带必测”矩阵（已同步写入 `caustica-visual-acceptance/SKILL.md`）

| 改动共享基础设施 | 必须连带回归的场景 | 必查自动断言与诊断图组 |
|---|---|---|
| 共享采样器 / UV 锐化（`atlasSampler`、`sharpTexelUv`、`sharpBlockAtlasUv`、`sharpMaterialPageUv`、`RtBlockMaterials`） | 常规方块 + 自发光遮罩 + 僵尸/玩家皮肤 + SPBR LabPBR（干/湿 + `DEBUG_VIEW=1/4/6`） | `entity_sharpness`、`labpbr_guides`、`diag_emissive_pack.jpg`、`diag_labpbr_pack.jpg` |
| 曝光 / 体积雾 / 水体散射（`exposure_*`、`RtComposite` EV 偏置、`weather.slang`、`fog_half_res`、`camera_media`、`water.slang`） | 密闭木屋黑位 + 夜间水岸/水下/半水面 + 白天水下焦散 + 雨夜仰望天空 | `exposure_and_clipping`、`night_water_luminance`、`diag_cabin_pack.jpg`、`diag_water_pack.jpg` |
| 光源合并 / RIS / ReSTIR / 动态光（`RtLightCollector`、`RtLightGrid`、`ris_pool`、`lighting.slang`、`restir_gi.slang`、`dynamic_lights.slang`） | 大面积异色发光体石墙（含伪色、关 RR 原始图、10×差分）+ 近景岩浆 + 木屋快转 disocclusion + 手持俯视无假阴影 + 已放置灯笼玩家投影 | `temporal_flicker`、`exposure_and_clipping`、`perf_and_fallback`、`diag_emissive_pack.jpg`、`diag_cabin_pack.jpg` |
| 降水 / 表面湿润 / 天气（`rain/main.comp.slang`、`world/rain.slang`、`world/weather.slang`、`godrays.slang`） | 雨夜平视（含 10×差分）/仰角/天空 + 悬空石台竖直侧面湿润 + SPBR 干湿对比 + 暴风云/水洼 | `rain_grid_discontinuity`、`perf_and_fallback`、`diag_rain_pack.jpg`、`diag_labpbr_pack.jpg` |

---

## 4. 首次实机回归结果与 32 镜头基线数据

执行 `python tools/visual_regression.py analyze --run-dir run/regression/baseline-round3 --baseline docs/reports/baselines/visual_regression_baseline.json --strict-warn` 返回 **退出码 `0`（7/7 `PASS`，0 `WARN`，0 `FAIL`）**：

| 检查项 | 判定 | 摘要 |
|---|---|---|
| `entity_sharpness` | **PASS** | `Laplacian var=47.1 (1.00x baseline)` |
| `rain_grid_discontinuity` | **PASS** | `sky col/row=3.43/1.27, L/R asym=1.99` |
| `temporal_flicker` | **PASS** | `emissive-wall mean=0.81/p995=10.3; cabin-held-still mean=0.64/p995=2.1` |
| `exposure_and_clipping` | **PASS** | `cabin_p01=29.87, uw_p01=9.75, lava_white=0.0002, max_clipHigh=0.00%` |
| `night_water_luminance` | **PASS** | `water=34.4, shore=51.5, ratio=0.67x` |
| `perf_and_fallback` | **PASS** | `32 shots, fallback=0, GPU=9.28..29.72ms, 4xFG=124.8..343.7 FPS` |
| `labpbr_guides` | **PASS** | `normal_sharp=138.9, metal_spec_mean=143.7` |

### 32 镜头基线性能与曝光明细（`docs/reports/baselines/visual_regression_baseline.json`）

| 镜头文件 | 内部渲染 | Total GPU | `fogHalf` | `indirect` | `rain` | Real / 4x FG FPS（Fallback） | `evApplied` |
|---|---|---:|---:|---:|---:|---:|---:|
| `01-regression-suite-emissive-wall-t0.png` | 1114x626 | 11.81 ms | 0.71 | 8.23 | - | 70.6 / **282.5 FPS** (0) | -4.70 |
| `02-regression-suite-emissive-wall-t1.png` | 1114x626 | 11.84 ms | 0.71 | 8.26 | - | 70.6 / **282.5 FPS** (0) | -4.70 |
| `03-regression-suite-emissive-wall-falsecolor.png` | 1114x626 | 11.84 ms | 0.70 | 8.27 | - | 69.5 / **277.8 FPS** (0) | -4.69 |
| `04-regression-suite-emissive-wall-norr.png` | 1920x1080 | 29.72 ms | 2.15 | 24.37 | - | 31.2 / **124.8 FPS** (0) | -4.68 |
| `05-regression-suite-lava-closeup.png` | 1114x626 | 12.14 ms | 0.71 | 8.48 | - | 68.6 / **274.5 FPS** (0) | -3.93 |
| `06-regression-suite-cabin-held-still-t0.png` | 1114x626 | 12.93 ms | 0.53 | 9.55 | - | 65.1 / **260.3 FPS** (0) | -4.54 |
| `07-regression-suite-cabin-held-still-t1.png` | 1114x626 | 12.93 ms | 0.53 | 9.55 | - | 65.1 / **260.3 FPS** (0) | -4.54 |
| `08-regression-suite-cabin-held-falsecolor.png` | 1114x626 | 12.74 ms | 0.52 | 9.42 | - | 66.0 / **263.9 FPS** (0) | -4.56 |
| `09-regression-suite-cabin-held-spin.png` | 1114x626 | 12.73 ms | 0.51 | 9.45 | - | 66.4 / **265.5 FPS** (0) | -4.59 |
| `10-regression-suite-cabin-held-lookdown.png` | 1114x626 | 12.71 ms | 0.49 | 9.39 | - | 66.1 / **264.2 FPS** (0) | -6.79 |
| `11-regression-suite-cabin-placed-lantern-shadow.png` | 1114x626 | 12.89 ms | 0.66 | 9.40 | - | 65.6 / **262.2 FPS** (0) | -0.91 |
| `12-regression-suite-rain-night-level-t0.png` | 1114x626 | 12.85 ms | 1.09 | 7.02 | 1.50 | 66.1 / **264.6 FPS** (0) | -4.80 |
| `13-regression-suite-rain-night-level-t1.png` | 1114x626 | 12.72 ms | 1.08 | 7.04 | 1.40 | 66.1 / **264.6 FPS** (0) | -4.80 |
| `14-regression-suite-rain-night-angled.png` | 1114x626 | 10.98 ms | 1.45 | 4.88 | 1.50 | 74.9 / **299.8 FPS** (0) | -4.68 |
| `15-regression-suite-rain-night-sky.png` | 1114x626 | 9.28 ms | 1.63 | 2.72 | 1.64 | 85.9 / **343.7 FPS** (0) | -1.21 |
| `16-regression-suite-floating-stone-ledge-rain.png` | 1114x626 | 12.13 ms | 1.30 | 6.27 | 1.41 | 69.1 / **276.4 FPS** (0) | -10.01 |
| `17-regression-suite-night-water-shore.png` | 1114x626 | 11.99 ms | 1.09 | 6.75 | - | 69.9 / **279.8 FPS** (0) | -1.84 |
| `18-regression-suite-night-water-underwater.png` | 1114x626 | 10.70 ms | - | 7.98 | - | 76.2 / **304.7 FPS** (0) | -0.71 |
| `19-regression-suite-night-water-underwater-falsecolor.png` | 1114x626 | 10.72 ms | - | 8.03 | - | 76.5 / **305.9 FPS** (0) | -0.62 |
| `20-regression-suite-night-water-halfline.png` | 1114x626 | 10.99 ms | 1.23 | 6.58 | - | 75.1 / **300.5 FPS** (0) | -1.50 |
| `21-regression-suite-day-underwater-caustics.png` | 1114x626 | 10.91 ms | - | 8.18 | - | 75.5 / **302.0 FPS** (0) | -11.60 |
| `22-regression-suite-zombie-player-closeup.png` | 1114x626 | 10.35 ms | 1.33 | 5.95 | - | 78.9 / **315.7 FPS** (0) | -13.69 |
| `01-labpbr-accept-oblique-dry.png` | 1114x626 | 10.20 ms | 0.93 | 6.20 | - | 79.6 / **318.5 FPS** (0) | -13.79 |
| `02-labpbr-accept-closeup-stone-wood-dry.png` | 1114x626 | 11.34 ms | 0.39 | 8.10 | - | 73.1 / **292.2 FPS** (0) | -13.44 |
| `03-labpbr-accept-closeup-metal-glass-dry.png` | 1114x626 | 12.64 ms | 0.44 | 9.18 | - | 66.6 / **266.4 FPS** (0) | -12.99 |
| `04-labpbr-accept-debug-normals-dry.png` | 1114x626 | 12.60 ms | 0.44 | 9.16 | - | 66.7 / **267.0 FPS** (0) | -12.98 |
| `05-labpbr-accept-debug-roughness-dry.png` | 1114x626 | 12.55 ms | 0.43 | 9.18 | - | 67.1 / **268.5 FPS** (0) | -12.99 |
| `06-labpbr-accept-debug-specular-dry.png` | 1114x626 | 12.55 ms | 0.42 | 9.16 | - | 67.3 / **269.2 FPS** (0) | -12.99 |
| `07-labpbr-accept-oblique-rain-wet.png` | 1114x626 | 12.14 ms | 0.89 | 6.58 | 1.42 | 69.2 / **277.0 FPS** (0) | -10.07 |
| `08-labpbr-accept-debug-roughness-wet.png` | 1114x626 | 11.88 ms | 0.86 | 6.58 | 1.22 | 70.5 / **281.9 FPS** (0) | -9.89 |
| `09-labpbr-accept-debug-specular-wet.png` | 1114x626 | 11.88 ms | 0.85 | 6.62 | 1.23 | 70.5 / **282.0 FPS** (0) | -9.80 |
| `10-labpbr-accept-closeup-stone-wood-wet.png` | 1114x626 | 13.07 ms | 0.39 | 8.77 | 0.82 | 64.8 / **259.3 FPS** (0) | -8.77 |

---

## 5. 自动产出诊断图组索引（`docs/reports/images/regression/`）

### 5.1 大面积异色发光体石墙（最终成图 / 曝光伪色 / 关 DLSS-RR 原始图 / 10× 静止差分热力图）
![大发光体诊断图组](images/regression/diag_emissive_pack.jpg)

### 5.2 密闭木屋手持萤石（静止 / 曝光伪色 / 快转 Disocclusion / 10× 差分热力图）
![密闭木屋诊断图组](images/regression/diag_cabin_pack.jpg)

### 5.3 雨夜多角度与悬空石台侧面湿润（雨夜平视 / 10× 差分 / 仰望夜空 / 悬空石台）
![雨夜与侧面湿润诊断图组](images/regression/diag_rain_pack.jpg)

### 5.4 夜间水岸 / 夜间水下 / 水下曝光伪色 / 无漂移半水面
![夜间水体诊断图组](images/regression/diag_water_pack.jpg)

### 5.5 岩浆近景 / 白天水下焦散 / 僵尸与玩家皮肤锐度 / 已放置灯笼玩家投影
![核心检查诊断图组](images/regression/diag_core_checks_pack.jpg)

### 5.6 SPBR LabPBR 干燥与雨湿 + 调试缓冲（法线 `DV=1` / 粗糙度 `DV=4` / 高光反射率 `DV=6`）
![SPBR LabPBR 诊断图组](images/regression/diag_labpbr_pack.jpg)

> 独立 10× 差分热力图同时归档于：`images/regression/diff_emissive-wall.jpg`、`images/regression/diff_cabin-held-still.jpg`、`images/regression/diff_rain-night-level.jpg`。
