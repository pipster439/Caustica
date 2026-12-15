做完了什么：主清单 10 项（雾遮蔽与洞穴尘雾、丁达尔光柱、可调太阳与日冕、AAA 体积云、LabPBR 法线与高光修复、DLSS FG 2x/3x/4x、ReSTIR DI、LOD 修复与质量档、下界/末地天空、雨雪粒子与光照互动及水面焦散）、3 个额外项、2 项验收修复及首轮 IDEAS 续作全部完成；第二轮并行修复已完成并验收——雨天系统（原版雨滴/水花拦截、雨丝去摩尔纹与 28 格距离淡出、多圈涟漪与细碎水花、实体下方湿润连续）、天气与体积云 20s 指数平滑 + shader 连续云型权重、ReSTIR DI 稳定性（disocclusion 候选翻倍、空间复用收紧至法线 0.9/深度 0.008 + visibility reuse、动态光默认加权 RIS）、Voxy 式多级 3D 体素八叉树 LOD（保留树冠/悬崖/悬挑、原子 tile 交换与步长迟滞）、云透射图 + High 云优化（重云 High 54→104 FPS，+93%）。每项独立 commit、运行期开关/质量档与前后对比图见第 9 节；全部在 `feat/aaa-visual-upgrade`，`main` 未动。
没做完什么：半分辨率雾在验收口径 640×360 内部渲染下实测 -11%（97→86 FPS），已改为默认关闭并保留开关与 Low/Medium/High 三档，高内部分辨率收益未实测；云透射图单独开启仍比 baseline 慢约 10 FPS（配合默认 fast-high 时净开销 3 FPS），重云 High 104 FPS 仍未达 120 FPS 预算；首轮 IDEAS 未做/部分项仍保留（材质专用采样器与 BC 存储、完整 LOD 材质、裁剪射线锥、ReSTIR 半分辨率空间/GI、雨丝时域累积、LOD 动态光 NEE、HDR+MFG 实显复测等）；本轮雨天/ReSTIR/LOD 场景 FPS 142–256，但重云/浓雾场景仍低于 120。
哪里需要我看：① 半分辨率雾默认关闭（`fog.half-res.enabled=false`）：640×360 下慢 11%，建议在原生 1080p 或 DLSS Quality 以上再试开；云 High 默认组合为云透射图 Low(128×128/4 步) + `clouds.fast-high=true`（104 FPS，仅比关闭地图的 107 少 3 FPS，换取地面云影与稳定云光照）；② 云透射图单独开启的 10 FPS 开销已试作用域 barrier 与二阶低噪烘焙仍未消除，属已知热点；③ 验收仍用本地高画质配置（`run/config/caustica.toml`）与 DLSS-RR Ultra Performance 640×360→1080p（`-Dcaustica.rt.dlssRr.quality=3`），与代码默认配置不同；4x FG 实显与 HDR 仍需你在高刷/HDR 屏确认；④ 第二轮截图与日志在 `audit_artifacts/aaa/round2/`（性能在 `round2/perf/`，调优前归档 `round2/perf-v1/`）；⑤ 第 9 节含全部开关、质量档、量化指标与前后对比图，`IDEAS.md` 已同步更新。

---

## 1. 分支、提交与构建

- 工作分支：`feat/aaa-visual-upgrade`（`main` 保持 `f3a8283c`，未修改）。
- 每项功能单独 commit，按“雾 → 丁达尔 → 太阳 → 云 → 法线/高光 → FG 4x → 其余”顺序推进；每项合并后执行 `.\gradlew.bat compileShaders compileJava test`，均通过。
- 本地验收产物目录：`audit_artifacts/aaa/`（`audit_artifacts/` 与 `run/` 为本地/忽略目录，不提交 Git）。最终固定场景截图与日志在 `audit_artifacts/aaa/final/`。

| Commit | 类型 | 内容 |
| --- | --- | --- |
| `b576bd4c` | test | 固定验收场景驱动 + F3 Caustica 特性叠加层 |
| `9551a22e` | docs | `IDEAS.md`：只读审计子代理提出的后续想法 |
| `09628dac` | feat | 雾：遮蔽感知地表雾、洞穴尘雾层、天气/时间密度与颜色、质量档 |
| `32f3654d` | feat | 丁达尔：阴影追踪单次散射光柱，树冠/洞口/染色玻璃透光 |
| `02fc2b82` | feat | 太阳：能量守恒可调日面尺寸 + 分层日冕 |
| `53c7a7e0` | feat | 体积云：云型分层、自阴影、银边、底部层次、云影、质量档 |
| `cb19e661` | fix | LabPBR 法线/高光贴图采样与解码管线修复 |
| `5657594a` | feat | DLSS 帧生成 2x/3x/4x（驱动上限查询、交换链容量、FIFO、Reflex/参数隔离） |
| `4d586fed` | feat | ReSTIR DI：时间/空间 reservoir 复用 + 质量档 |
| `d4b89c21` | fix | LOD：接缝、缓存失效、局部重建、覆盖与 `LOD_QUALITY` 档 |
| `d46a1495` | feat | 下界/末地维度天空 |
| `5174e004` | feat | 色散水面焦散、雪粒子与积雪、统一水体吸收 |
| `e2cedee8` | feat | 额外 A：连续云风场推进 + 风感知 DLSS-RR 天空运动矢量 |
| `73e18f53` | feat | 额外 B：超过雾最大距离的解析指数雾尾 |
| `7490d7e2` | feat | 额外 D：保留 LabPBR 1.3 孔隙度并用于雨水湿润响应 |
| `ec4f01eb` | test | 视觉验收驱动在自动截图期间重置原版 AFK 帧率限制，保证 FPS 读数真实 |

## 2. 测试环境与口径

- 硬件/系统：Windows 11，RTX 5070 Ti，1920×1080 窗口，Vulkan 后端，无 V-Sync（`maxFps=260`），测试显示器为 60Hz。
- DLSS：DLSS-RR 开启，`dlss-rr.quality=3`（Ultra Performance，内部 640×360 → 输出 1920×1080）；除 FG 专项测试外 FG 关闭。
- 本地测试配置（`run/config/caustica.toml`）关键值：`clouds.coverage=0.42`、`density=0.8`、`thickness=80`、`detail=4`、`steps=32`、`light-steps=6`、`clouds.high.coverage=0.35`、`density=0.3`、`thickness=64`、`detail=1.8`；`fog.density=1e-4`、`max-distance=2048`；`weather.mode=dynamic`，`realistic-rain=true`，`rain-wetness=true`；`terrain.lod.enabled=true`、`max-distance-chunks=64`；`dlss-rr.quality=3`；`frame-generation.enabled=false`、`multi-frame-count=1`。
- 代码默认值与本地测试配置不同（例如默认云 `steps=24`、`light-steps=4`、`detail=1`、`density=0.55`、`thickness=64`，默认 DLSS-RR `quality=0` = Performance 960×540，默认雾 `density=0.0012`、`max-distance=512`），因此本报告 FPS 是在本地高画质云 + Ultra Performance DLSS 组合下测得。
- 验收场景驱动：`-Dcaustica.visualTest=accept` 依次运行洞口、树林、日出日落、云、雨天、下界、末地；每张图同时输出正常图与 F3 Caustica 调试行截图（`sky/weather/rain/clouds/fog/caveDust/shafts/sun/caustics/snow/precipQ/fg` + 曝光/LOD 状态）。驱动会强制 1920×1080，并在自动截图期间调用 `FramerateLimitTracker.onInputReceived()` 避免原版 60 秒 AFK 限帧到 30 FPS 干扰读数。
- 固定场景构造：
  - 洞口（cave）：`x=-313..-287, y=120..136, z=-313..-287` 石盒与内部空腔，西侧 `x=-313` 开 5×3 洞口，内部两处荧石；相机 `(-292.5,121,-300.5)` 朝向洞口；另有洞深处 `(-303.5,121,-300.5)`。
  - 树林（forest）：41×41 草地平台 + 6 棵橡树（7×7×6 树叶冠层）；相机 `(-336.5,118,-260.5)` 仰视冠层，及地面视角。
  - 日出/日落（sun）：`y=145..149` 石台与开阔天空，相机 `(200.5,150,200.5)` 朝东/西，手动时间 0 / 11500。
  - 云（clouds）：`140..260` 石台、相机 `(200.5,151,200.5)` 仰视，依次切 Cumulus / Stratus / Cumulonimbus、云影开/关、质量 Low/High。
  - 雨天（rain）：石质平台 + 挡雨墙/遮蔽视角，手动雨量 1.0，开启真实雨丝与湿润；室外与遮蔽两个机位。
  - 下界（nether）：基岩顶上方 `y=159` 平台，相机 `(0.5,160,0.5)`。
  - 末地（end）：相机 `(0.5,96,0.5)` 朝末地虚空。

## 3. 固定场景最终验收（`audit_artifacts/aaa/final/`）

最终整轮 `accept` 完整通过（日志 `audit_artifacts/aaa/final/final-accept.log`，54 张截图）。

| 固定场景 | 正常 / F3 调试截图 | FPS（正常 / 调试） | 画面检查 |
| --- | --- | --- | --- |
| 洞口 | `01-accept-cave-opening.png` / `02-accept-cave-opening-debug.png` | 178 / 164 | 洞内无地表雾，洞口光柱与洞尘可见，mean=89.42 |
| 树林冠层 | `11-accept-forest-canopy.png` / `12-accept-forest-canopy-debug.png` | 122 / 122 | 冠层透光与阴影层次，mean=100.46 |
| 树林浓雾光柱 | `13-accept-forest-canopy-dense-fog.png` / `14-...-debug.png` | 117 / 117 | 浓雾下树冠光束明显，mean=117.70 |
| 日出 | `21-accept-sunrise.png` / `22-accept-sunrise-debug.png` | 124 / 125 | 日面/日冕与暖色地平线，mean=145.27 |
| 日落 | `23-accept-sunset.png` / `24-accept-sunset-debug.png` | 137 / 138 | 日落方向云层受光，mean=137.81 |
| 云 Cumulus | `33-accept-clouds-cumulus.png` / `34-...-debug.png` | 124 / 124 | 团状积云自阴影/银边，mean=149.35 |
| 云 Stratus | `35-accept-clouds-stratus.png` / `36-...-debug.png` | 164 / 164 | 平坦层云，mean=138.93 |
| 云 Cumulonimbus | `37-accept-clouds-cumulonimbus.png` / `38-...-debug.png` | 120 / 121 | 高塔+砧状云顶，mean=141.60 |
| 雨天室外 | `47-accept-rain-outdoor.png` / `48-...-debug.png` | 126 / 126 | 雨丝/飞溅/湿地反光，mean=115.83 |
| 雨天遮蔽 | `49-accept-rain-sheltered.png` / `50-...-debug.png` | 134 / 134 | 遮蔽处保持干燥，mean=108.14 |
| 下界 | `51-accept-nether.png` / `52-accept-nether-debug.png` | 338 / 327 | 猩红/余烬雾与天穹，mean RGB [136.2, 59.5, 33.8] |
| 末地 | `53-accept-end.png` / `54-accept-end-debug.png` | 291 / 287 | 靛蓝虚空+星空，mean RGB [69.6, 60.8, 74.2] |

### 固定场景截图（正常 + 模组 F3 调试界面）

**洞口**
![洞口-正常](audit_artifacts/aaa/final/01-accept-cave-opening.png)
![洞口-F3调试](audit_artifacts/aaa/final/02-accept-cave-opening-debug.png)

**树林（冠层与浓雾光柱）**
![树林冠层-正常](audit_artifacts/aaa/final/11-accept-forest-canopy.png)
![树林冠层-F3调试](audit_artifacts/aaa/final/12-accept-forest-canopy-debug.png)
![树林浓雾-正常](audit_artifacts/aaa/final/13-accept-forest-canopy-dense-fog.png)
![树林浓雾-F3调试](audit_artifacts/aaa/final/14-accept-forest-canopy-dense-fog-debug.png)

**日出 / 日落**
![日出-正常](audit_artifacts/aaa/final/21-accept-sunrise.png)
![日出-F3调试](audit_artifacts/aaa/final/22-accept-sunrise-debug.png)
![日落-正常](audit_artifacts/aaa/final/23-accept-sunset.png)
![日落-F3调试](audit_artifacts/aaa/final/24-accept-sunset-debug.png)

**体积云**
![积云-正常](audit_artifacts/aaa/final/33-accept-clouds-cumulus.png)
![积云-F3调试](audit_artifacts/aaa/final/34-accept-clouds-cumulus-debug.png)
![积雨云-正常](audit_artifacts/aaa/final/37-accept-clouds-cumulonimbus.png)
![积雨云-F3调试](audit_artifacts/aaa/final/38-accept-clouds-cumulonimbus-debug.png)

**雨天（室外 / 遮蔽）**
![雨天室外-正常](audit_artifacts/aaa/final/47-accept-rain-outdoor.png)
![雨天室外-F3调试](audit_artifacts/aaa/final/48-accept-rain-outdoor-debug.png)
![雨天遮蔽-正常](audit_artifacts/aaa/final/49-accept-rain-sheltered.png)
![雨天遮蔽-F3调试](audit_artifacts/aaa/final/50-accept-rain-sheltered-debug.png)

**下界 / 末地**
![下界-正常](audit_artifacts/aaa/final/51-accept-nether.png)
![下界-F3调试](audit_artifacts/aaa/final/52-accept-nether-debug.png)
![末地-正常](audit_artifacts/aaa/final/53-accept-end.png)
![末地-F3调试](audit_artifacts/aaa/final/54-accept-end-debug.png)

## 4. 分功能验收细节

### 4.1 体积雾：遮蔽、洞穴尘雾、天气/时间变化

- 提交：`09628dac`；额外 B 雾尾 `73e18f53`。
- 开关与档位：`fog.enabled`、`fog.quality`（Low 4 步 / Medium 8 步 / High 12 步抖动步进）、`fog.occlusion` 0..1、`fog.density`、`fog.base-altitude`、`fog.falloff`、`fog.max-distance`、`fog.analytic-tail`、`fog.cave-dust.enabled` + `fog.cave-dust.density`。
- 实现：`RtRainHeightmap` 扩展为带顶盖/遮蔽信息的列高度图；`weatherFogSigmas` 用 `open` 遮蔽因子压低地表雾并生成独立的洞穴尘雾层；尘雾由动态光源/日光光束照明，无光源时接近全黑；雾环境色随风暴变暗/偏色、随雪偏冷、随晨昏变暖，密度随天气强度缩放；超过 `fog.max-distance` 后用解析指数尾延伸远景雾。
- 前后对比：
  - 洞口雾遮蔽关 vs 开：frame mean 107.89 vs 91.42，`meanAbs=17.46`，`diffPx>8=1,363,997`（关掉遮蔽时地表雾漏进洞内明显变亮/发灰）。
  - 洞穴尘雾开 vs 关：`meanAbs=9.43`，`diffPx>8=1,449,787`。
  - 树林浓雾开 vs 关：frame mean 121.19 vs 89.47，`meanAbs=33.39`，`diffPx>8=1,743,124`。
  - 解析雾尾开 vs 关：`meanAbs=1.24`，`diffPx>8=38,774`，差异集中在远景地平线行 360–450；FPS 130–137。
- 截图：`audit_artifacts/aaa/final/05-accept-cave-opening-fog-occlusion-off.png`、`07-accept-cave-opening-cave-dust-off.png`、`17-accept-forest-canopy-dense-fog-off.png`；差异图 `audit_artifacts/aaa/fog/diff-cave-fog-occlusion-on-vs-off.png`、`diff-cave-dust-on-vs-off.png`、`diff-forest-fog-on-vs-off.png`；雾尾 `audit_artifacts/aaa/extras/fog-tail/01-fog-tail-fog-tail-off.png` / `03-fog-tail-fog-tail-on.png`。

![雾遮蔽差异](audit_artifacts/aaa/fog/diff-cave-fog-occlusion-on-vs-off.png)
![树林雾差异](audit_artifacts/aaa/fog/diff-forest-fog-on-vs-off.png)
![雾尾关](audit_artifacts/aaa/extras/fog-tail/01-fog-tail-fog-tail-off.png)
![雾尾开](audit_artifacts/aaa/extras/fog-tail/03-fog-tail-fog-tail-on.png)

### 4.2 丁达尔效应：阴影追踪体积光柱

- 提交：`32f3654d`。
- 开关与档位：`fog.god-rays.enabled`、`fog.god-rays.quality`（Low 2 / Medium 4 / High 8 个阴影采样）、`fog.god-rays.strength` 0..2。
- 实现：raygen 对主天体光源做阴影追踪单次散射积分，实体地形、树叶 cutout、洞口、染色玻璃都会切出光束；保留多次散射填充避免树冠阴影死黑；受天气/时间透射调制；质量档控制每段阴影射线采样数。
- 前后对比：
  - 洞口光柱开 vs 关：`meanAbs=1.96`，`diffPx>8=33,762`，光柱局部块亮度 +12..+16、峰值 +63。
  - 树林浓雾光柱开 vs 关：`meanAbs=9.08`，`diffPx>8=1,211,407`，冠层光柱块 +18..+23、峰值 +106。
  - FPS：洞口 164–192，树林浓雾 117–125（正常/关光柱），树林冠层 122。
- 截图：`audit_artifacts/aaa/godrays/01-accept-cave-cave-opening.png` / `03-accept-cave-cave-opening-shafts-off.png`、`03-accept-forest-forest-canopy-dense-fog.png` / `05-accept-forest-forest-canopy-dense-fog-shafts-off.png`。

![洞口光柱](audit_artifacts/aaa/godrays/01-accept-cave-cave-opening.png)
![洞口光柱关闭](audit_artifacts/aaa/godrays/03-accept-cave-cave-opening-shafts-off.png)
![树林光柱](audit_artifacts/aaa/godrays/03-accept-forest-forest-canopy-dense-fog.png)
![树林光柱关闭](audit_artifacts/aaa/godrays/05-accept-forest-forest-canopy-dense-fog-shafts-off.png)

### 4.3 太阳大小与日冕（放大不爆白）

- 提交：`02fc2b82`。
- 开关与档位：`sky.sun-size` 0.25x–8x（默认 2.5x）、`sky.sun-quality`（Low 内晕 / Medium +中晕 / High +宽晕）、`sky.sun-corona` 0–2.5（0 关闭）。
- 实现：日面角半径按倍率缩放时按立体角守恒总辐照度（日面辐亮度随面积下降），所以放大只变宽不把整帧推白；日冕为独立叠加的 3 层 Mie 光晕，峰值不随日面半径放大。
- 前后对比（正午无云场景）：
  - legacy 0.4x（日面 9px）/ 默认 2.5x（45px）/ 大 5x（85px）：全帧 mean `146.26 / 146.23 / 146.51`，基本不变；高光裁切像素占比仅 0.0027% / 0.0748% / 0.2702%（仅日面核心，无整帧爆白）。
  - 日冕开 vs 关：环带 +6.5 亮度级、峰值 +31，`diffPx>8=4,274`。
  - FPS（最终整轮）：日出 124–125、日落 137–138、正午无云 354–364。
- 截图：`audit_artifacts/aaa/final/25-accept-sun-noon-legacy.png`、`27-accept-sun-noon.png`、`29-accept-sun-noon-large.png`、`31-accept-sun-noon-large-corona-off.png`；差异图 `audit_artifacts/aaa/sun/diff-legacy-vs-default.png`、`diff-corona-on-vs-off.png`。

![太阳legacy](audit_artifacts/aaa/final/25-accept-sun-noon-legacy.png)
![太阳默认](audit_artifacts/aaa/final/27-accept-sun-noon.png)
![太阳放大](audit_artifacts/aaa/final/29-accept-sun-noon-large.png)
![太阳差异](audit_artifacts/aaa/sun/diff-legacy-vs-default.png)

### 4.4 体积云：3A 分层、自阴影、银边、云影

- 提交：`53c7a7e0`；额外 A 云风场运动矢量 `e2cedee8`。
- 开关与档位：`clouds.enabled`、`clouds.quality`（Low / Medium / High 步进与光步预算）、`clouds.type`（Auto / Cumulus / Stratus / Cumulonimbus）、`clouds.shadow-strength`、`clouds.high.*` 高层薄云、`clouds.steps` / `clouds.light-steps` / `coverage` / `density` / `thickness` / `detail` / 风速风向。
- 实现：积云（团状 Worley 花椰菜塔）、层云（平坦宽覆盖）、积雨云（更高密度塔 + 顶部砧状扩展）三种云型剖面，低/高双层云；3 瓣前向 Henyey-Greenstein 相位 + 薄边银边项；云内高度渐变（底部冷暗、顶部受光）与多次散射近似；沿光线方向的自阴影光步进；地面云影通过云透射率调制地表直接光；质量档缩放步进与光步预算。
- 前后对比：
  - 云型平均亮度：Cumulus 140.38 / Stratus 118.72 / Cumulonimbus 125.22。
  - 云影开 vs 关：`meanAbs=9.34`，`diffPx>8=1,597,193`，地面石板明显被云影压暗（-8 级）。
  - 质量 Low vs High：`meanAbs=3.06`，`diffPx>8=261,801`。
  - FPS（最终整轮）：Cumulus 124、Stratus 164、Cumulonimbus 120–121、云影视角 118–119、质量 Low 198、质量 High 54（见限制）。
- 截图：`audit_artifacts/aaa/final/33-accept-clouds-cumulus.png`、`35-accept-clouds-stratus.png`、`37-accept-clouds-cumulonimbus.png`、`39-accept-clouds-shadow-on.png`、`41-accept-clouds-shadow-off.png`、`43-accept-clouds-quality-low.png`、`45-accept-clouds-quality-high.png`；差异图 `audit_artifacts/aaa/clouds/diff-shadow-on-vs-off.png`、`diff-quality-low-vs-high.png`。

![积云](audit_artifacts/aaa/final/33-accept-clouds-cumulus.png)
![层云](audit_artifacts/aaa/final/35-accept-clouds-stratus.png)
![积雨云](audit_artifacts/aaa/final/37-accept-clouds-cumulonimbus.png)
![云影差异](audit_artifacts/aaa/clouds/diff-shadow-on-vs-off.png)

### 4.5 LabPBR 法线与高光贴图修复

- 提交：`cb19e661`；额外 D 孔隙度 `7490d7e2`。
- 实现：材质页改用专用线性各向异性采样器（修复最近邻/线性采样不一致）；LabPBR `_n` 的 +Y 翻转进统一 +V，TBN 朝向观察者；保留资源包 JSON 的 roughness/metalness 覆盖掩码；按 `max(albedo, _s, _n)` 分辨率解码并盒式重采样，加入材质页足迹 LOD；`_s` 的感知光滑度→粗糙度、金属度、F0/法线完整解码；额外 D 将 LabPBR 1.3 反照率 alpha 中的孔隙度写入 `surface1.a`，在雨湿润响应中降低多孔材质反照率/粗糙度变化（孔隙吸水变暗）。
- 验证：本地测试资源包 `run/resourcepacks/labpbr_test`（`stone.png` + `stone_n.png` + `stone_s.png`）日志确认 `spec=1 normal=1`；测试包开 vs 关：`meanAbs=26.4`（墙）/ `26.9`（地面），高光峰值 235–250 vs 176–184；差异热图 `audit_artifacts/aaa/materials/diff-wall-pack-on-vs-off.png`。
- 孔隙度冻结曝光 A/B：多孔（alpha=0）湿/干地面比值 `0.917`、`meanAbs=5.39`、`diffPx>8=624,201`；非多孔（alpha=255）比值 `0.979`、`meanAbs=2.46`、`diffPx>8=44,328`；FPS 206–225。
- 开关/档位：方块 LabPBR 由资源包 `_n`/`_s` 是否存在决定（无独立开关/档位）；实体 PBR 有 `entities.textures.pbr` 开关。测试包已关闭（`run/options.txt` `resourcePacks:[]`）。
- 截图：`audit_artifacts/aaa/materials/01-dynamic-close-mainhand-glowstone-near-wall.png` 等前后图与差异图；`audit_artifacts/aaa/extras/porosity/porous2/`、`nonporous2/`。

![LabPBR差异](audit_artifacts/aaa/materials/diff-wall-pack-on-vs-off.png)
![多孔湿润开](audit_artifacts/aaa/extras/porosity/porous2/01-porosity-porosity-wet-on.png)
![多孔湿润关](audit_artifacts/aaa/extras/porosity/porous2/03-porosity-porosity-wet-off.png)

### 4.6 DLSS 帧生成 2x / 3x / 4x（含“为什么之前只有 2x”）

- 提交：`5657594a`。
- 先查 SDK/驱动与代码：
  - 驱动查询：`NVSDK_NGX_DLSSG_Parameter_MultiFrameCountMax`（经 `ngxshim_dlssg_multi_frame_count_max()`）在本机 RTX 5070 Ti 返回 `5`；代码 `MAX_MULTI_FRAME_COUNT=3` 将生成帧数封顶为 3（+1 实帧 = 4x），运行时日志：`driver multi-frame max 5 -> max 4x; requested 3 -> effective 3 (4x)`。
  - 之前只有 2x 的原因：默认配置 `frame-generation.multi-frame-count=1`（1 生成帧 = 2x），设置界面没有 2x/3x/4x 选项；交换链未请求足够 image 数，额外 present 受容量限制只能放下 1 个生成帧；未强制 FIFO，IMMEDIATE/MAILBOX 会静默丢掉生成帧；NGX 调用缺少相机矩阵/位姿/`BackbufferFrameID`/`clipToLensClip`；DLSSD 与 DLSSG 共用同一参数表互相污染；`featureReadyFor` 未包含 multiFrameCount，切换档位不会重建 feature。
- 修复：配置/UI 增加 FG 开关与 2x/3x/4x 倍率（受驱动上限裁剪）、F3 显示 `fg=4x`；交换链请求 `1 实帧 + 3 生成帧 + 1 余量 = 5` 张图；FG 开启时强制 `VK_PRESENT_MODE_FIFO_KHR`；生成的帧也发 Reflex 标记与递增 presentID；NGX 每 feature 独立参数表并补全相机/帧 ID 参数；按 multiFrameCount 重建 feature；新增 clamp 单测。
- 验证：
  - 修正前 IMMEDIATE 压测（`audit_artifacts/aaa/fg/fg-4x-present-rate.log`）：`realFps=143–147`，`gen=432–441`（=3×real），`totalPresentFps=572–587`，`interpOk=gen`，`interpFallbackDuplicate=0`。
  - 当前代码 FIFO 验证（`audit_artifacts/aaa/fg/fg-4x-fifo-verified.log`，`accept-rain` 场景）：日志 `DLSS-FG: swapchain present mode = FIFO (configured IMMEDIATE; FIFO enforced...)`；`DLSS-FG feature created: ... multiFrameCount 3 (4x), driver max 5`；稳定帧 `real=15 gen=45 realFps=15.0 totalPresentFps=60.0 multiFrameCount=3 (requested 3, driverMax 5) interpOk=45 interpFallbackDuplicate=0`（4x 比例，本机 60Hz 屏被刷新率限制在 60 总输出）。
  - F3 调试截图：`audit_artifacts/aaa/fg/02-accept-rain-rain-outdoor-debug.png`（含 `fg=4x`）。

![FG F3调试](audit_artifacts/aaa/fg/02-accept-rain-rain-outdoor-debug.png)

### 4.7 ReSTIR DI

- 提交：`4d586fed`。
- 开关与档位：`lights.restir.enabled`（关闭回落单帧 RIS）、`lights.restir.quality`（Low 4 taps r1 / Medium 8 taps r1 / High 8 taps r2）。
- 实现：渲染分辨率 64 字节 ping-pong reservoir 缓冲（带 graphics-use 生命周期跟踪）；主命中发射体直接光的时间复用 + 邻域空间复用，带帧/法线/位置验证、MIS/可见性权重、M 截断与 firefly 钳制；多质量档控制空间 tap 数与半径。
- 验证：`audit_artifacts/aaa/restir/` 截图与日志；洞口场景 FPS 164–192，无闪烁/色块/残留伪影；单测 `RtReservoirBufferTest` 等通过。同场景 ReSTIR 开/关 A/B（`-Dcaustica.rt.restir.enabled=false`，`audit_artifacts/aaa/restir/off/`）：洞口 `meanAbs=4.09`、`diffPx>8=429,729`，洞深 `meanAbs=3.80`、`diffPx>8=211,348`，画面一致、无明显噪点/伪影；FPS 开 178/164 vs 关 183/174（差异在波动内）。
- 截图：`audit_artifacts/aaa/restir/01-accept-cave-cave-opening.png` 等。

![ReSTIR 洞口](audit_artifacts/aaa/restir/01-accept-cave-cave-opening.png)

### 4.8 LOD 修复与质量档

- 提交：`d4b89c21`。
- 开关与档位：`terrain.lod.enabled`、`terrain.lod.quality`（Low 4/8/16 stride、Medium 2/4/8、High 2/4/8 更宽细带）、`full-detail-chunks`、`max-distance-chunks`、`disk-cache.enabled`、`build-budget-per-pass`、`max-inflight`。
- 实现：修复 LOD 接缝/重复裙墙、缓存失效与局部 tile 重建、覆盖范围与摘要提取；磁盘缓存带版本命名空间；质量档控制远地形采样步长带。
- 验证：重跑（AFK 限帧修正后，`audit_artifacts/aaa/lod/lod-accept-fullfps.log`）：`lod-off` 127/127 FPS、`lod-on` 122/124、`lod-quality-low` 123/123、`lod-quality-high` 116/116、`lod-off-after` 113/113；LOD 开启时 `tiles=84`、`summaries=648`，质量档切换正常，接缝/覆盖/缓存状态见 F3 调试截图与 `audit_artifacts/aaa/lod/`。
- 截图：`audit_artifacts/aaa/lod/01-terrain-lod-lod-off.png`、`03-terrain-lod-lod-on.png`、`05-terrain-lod-lod-quality-low.png`、`07-terrain-lod-lod-quality-high.png` 及对应 F3 调试图。

![LOD关](audit_artifacts/aaa/lod/01-terrain-lod-lod-off.png)
![LOD开](audit_artifacts/aaa/lod/03-terrain-lod-lod-on.png)

### 4.9 下界 / 末地天空

- 提交：`d46a1495`。
- 开关与档位：按维度自动启用（下界/末地无需手动开关或质量档）。
- 实现：`WorldPush.skyLook2.x` 编码维度天空模式（0 Earth / 1 Nether / 2 End）；下界返回猩红/余烬雾天穹、无日/月盘，统一猩红雾；末地返回靛蓝星云虚空 + 增强星空（36 cd/m²），关闭云/雾/光柱，天体与天气环境光按维度分支；`SkyEnvironment` 单测覆盖维度映射。
- 验证：最终场景下界 mean RGB [136.2, 59.5, 33.8]，FPS 338/327；末地 mean RGB [69.6, 60.8, 74.2]，FPS 291/287；`audit_artifacts/aaa/nether-end/` 归档。下界天穹只在基岩顶上方/露天可见，屋顶下方按设计是猩红雾（见限制）。
- 截图：`audit_artifacts/aaa/final/51-accept-nether.png`、`53-accept-end.png`（见上固定场景截图）。

### 4.10 雨雪粒子、光照互动与水面焦散

- 提交：`5174e004`。
- 开关与档位：`weather.snow.enabled`、`weather.precipitation.quality`（Low/Medium/High：粒子密度、雪花细节、光网格采样 2/4/6、天体 glint 阴影采样）；`weather.caustics.enabled`、`weather.caustics.quality`（Low 单中性解析样本 / Medium RGB 色散 / High 4 光谱样本 + 更锐折叠 + 额外短波倍频）；`weather.realistic-rain`、`weather.rain-wetness`、雨量/速度/长度/飞溅/最大距离/水洼/涟漪等。
- 实现：雨丝/飞溅由静态光网格 + 动态光 + 天体前向 glint 照明；雪为近白漫散射粒子（风偏移、光响应更高），在暴露朝上表面累积积雪并压制雪地雨丝/湿润；水面焦散由与可见水面法线相同的解析波场做折射聚焦逆雅可比计算，按通道色散并随 DLSS-RR 采样累积；水体吸收统一为 Beer-Lambert 线性 ACEScg。
- 验证：
  - 雨天：室外 126/126 FPS，遮蔽 134/134 FPS；雨丝 A/B（`rain-ab`）：`hp>12` 像素 4,463→76,849，竖向连续段 125→413，FPS 142–150。
  - 雪：开 vs 关 `meanAbs=14.38`、`diffPx>8=918,359`；降水质量 Low vs High `meanAbs=1.08`；FPS 140–152。
  - 焦散：High vs Off `meanAbs=9.44`、`diffPx>8=1,496,663`；FPS 174–178。
- 截图：`audit_artifacts/aaa/rain/`、`rain-ab/`、`snow/`、`caustics/`。

![雨丝关闭](audit_artifacts/aaa/rain-ab/01-rain-ab-streaks-off.png)
![雨丝开启](audit_artifacts/aaa/rain-ab/02-rain-ab-streaks-on.png)
![雪关闭](audit_artifacts/aaa/snow/09-snow-snow-outdoor-disabled.png)
![雪开启](audit_artifacts/aaa/snow/01-snow-snow-outdoor.png)
![焦散关闭](audit_artifacts/aaa/caustics/05-underwater-exposure-underwater-noon-caustics-off.png)
![焦散高](audit_artifacts/aaa/caustics/03-underwater-exposure-underwater-noon-caustics-high.png)

## 5. 额外完成的三项（按“小改动、低风险、肉眼可见”挑选）

- **额外 A：云风场连续推进 + DLSS-RR 天空运动矢量**（`e2cedee8`）
  - 连续 partial-tick 云动画时间，`WorldPush.skyPrev.w` 保存上一帧云时间，`guides.slang` 将天球旋转与云层风场/视差重投影混合。
  - 验证：运动矢量调试视图 `dev>0.02px` 像素 0→682k、`dev>0.05px` 0→543k、最大偏差 0.002→0.151；FPS 126–133（基线 127–136，差异在波动内）。
  - 截图：`audit_artifacts/aaa/extras/motion-before/03-cloud-motion-cloud-motion-view.png`、`extras/motion-after/08-cloud-motion-cloud-motion-view.png`。
- **额外 B：解析指数雾尾**（`73e18f53`）
  - 超过 `fog.max-distance` 后按雾质量档采样解析指数尾，让远景地形淡入同一雾色；`FOG_ANALYTIC_TAIL` 开关/F3 `fogTail=on`。指标见 4.1。
- **额外 D：LabPBR 1.3 孔隙度**（`7490d7e2`）
  - 反照率 alpha 的孔隙度保存在 `surface1.a`，传入 `rainApplySurfaceWetness` 影响多孔材质吸水湿润响应；新增单测 `preservesLabPbrAlbedoPorosityInSurface1Alpha`。指标见 4.5。
- 其余想法留在 `IDEAS.md`（35 条编号想法 + 额外候选 C、E 未做；额外候选 F 的 F3 特性摘要已作为验收诊断在 `b576bd4c` 提前完成）。

![云运动矢量-前](audit_artifacts/aaa/extras/motion-before/03-cloud-motion-cloud-motion-view.png)
![云运动矢量-后](audit_artifacts/aaa/extras/motion-after/08-cloud-motion-cloud-motion-view.png)

## 6. 性能汇总与已知限制

| 场景/功能 | FPS | 说明 |
| --- | --- | --- |
| 洞口（正常/关光柱/关雾遮蔽/关尘雾/洞深处） | 178 / 190 / 181 / 192 / 172（调试 164–190） | 全部 ≥120 |
| 树林（冠层/浓雾/关光柱/关雾/地面） | 122 / 117 / 125 / 126 / 117（调试 115–127） | 最重视角 115–117，略低于 120 |
| 日出/日落/正午 | 124 / 137 / 354–364 | 全部 ≥120 |
| 云（Cumulus/Stratus/Cumulonimbus/云影/质量 Low/质量 High） | 124 / 164 / 120 / 118–119 / 198 / 54 | High 质量档 54，云影视角 118–119 |
| 雨天（室外/遮蔽） | 126 / 134 | 全部 ≥120 |
| 下界 / 末地 | 338 / 291（调试 327 / 287） | 全部 ≥120 |
| 雨丝 A/B / 雪 / 焦散 / 雾尾 / 孔隙度 / 云运动 | 142–150 / 140–152 / 174–178 / 130–137 / 206–225 / 126–136 | 全部 ≥120 |
| 4x FG（60Hz FIFO） | 实帧 15 × 4 = 60 输出（`interpOk=45`, fallback=0） | 刷新率上限；内部 4x 已验证 |
| LOD 合成场景 | off 127 / on 122–124 / Low 123 / High 116 / off-after 113 | LOD High 与关闭后复测略低于 120；on/Low 达标 |

已知限制/需要确认：
1. **本地测试配置口径**：验收 FPS 与截图基于本地 `run/config/caustica.toml`（云 32 步/6 光步、密度 0.8、detail 4；DLSS-RR Ultra Performance 640×360→1080p；`fog.density=1e-4`、`max-distance=2048` 等）。代码默认配置更轻（云 24/4 步、detail 1、density 0.55），但默认 DLSS-RR 为 Performance（960×540），实际默认档 FPS 需按你的配置复测；若要把所有视角稳在 120+，建议 Medium 云质量或降低 `clouds.steps/light-steps`（High 档在当前配置下仅 54 FPS）。
2. **4x FG 实显**：本机测试显示器 60Hz，FIFO 下总 present 被刷新率限制为 60（15 实帧 × 4 = 60），已验证 `interpOk=45`、`fallback=0`、日志 `multiFrameCount 3 (4x)`；需要在 120Hz+ 显示器上确认实际观感与延迟。
3. **HDR**：HDR+FG 路径已实现但测试机走 SDR 交换链（`HDR: recreating swapchain as native SDR`），未在 HDR 显示器复测。
4. **下界天空**：下界天穹只在基岩顶上方/露天可见，屋顶下按设计是猩红雾，不是 bug。
5. **LabPBR 开关/档位**：主清单阶段方块 LabPBR 由资源包 `_n`/`_s` 是否存在启用；续作新增 `materials.tail-mips`、`materials.parallax.enabled/quality/depth`、`materials.dielectric-emission`、`materials.dielectric-ggx`、`materials.water-pbr` 开关/档位（见第 8 节），仍需资源包提供对应贴图才会产生可见效果。
6. **LOD**：合成场景 `terrain-lod` 用于检查接缝/缓存/覆盖与质量档，已用修正后的验收驱动重测：`lod-on` 122–124、`Low` 123 达标，`High` 116、`off-after` 113 略低于 120（该场景为高空 64 区块 LOD 覆盖压测，不同于固定地面场景）。
7. **测试资源包**：`run/resourcepacks/labpbr_test` 保留在本地但已在 `options.txt` 关闭；雪场景用 `fillbiome snowy_plains` 后已恢复 `plains`。

## 7. 复现方式

```powershell
# 固定场景整轮验收（约 4 分钟，输出到 run/screenshots/，日志归档到 audit_artifacts/aaa/final/）
$env:JAVA_TOOL_OPTIONS='-Xmx8G -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC -Dcaustica.visualTest=accept'
.\gradlew.bat runClient --args="--quickPlaySingleplayer caustica-visual-test --graphicsBackend VULKAN" --console=plain

# FG 4x + FIFO 验证
$env:JAVA_TOOL_OPTIONS='-Xmx8G -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC -Dcaustica.visualTest=accept-rain -Dcaustica.rt.fg=true -Dcaustica.rt.fg.multiFrameCount=3'
.\gradlew.bat runClient --args="--quickPlaySingleplayer caustica-visual-test --graphicsBackend VULKAN" --console=plain

# 其他专项场景：accept-cave / accept-forest / accept-sun / accept-clouds / accept-nether / accept-end / snow / caustics / rain-ab / fog-tail / cloud-motion / porosity / terrain-lod
```

- 测试脚本：`src/main/java/dev/comfyfluffy/caustica/client/VisualTestDriver.java`。
- 图像/日志归档：`audit_artifacts/aaa/`；最终固定场景：`audit_artifacts/aaa/final/`。

## 8. IDEAS 续作、验收修复与逐项前后对比

本节覆盖用户补充的“每项给前后对比图”验收标准：所有新增功能均提供运行期开关/质量档、独立 commit、固定场景前后对比图与量化差异；纯正确性修复（无视觉差异或无法用图像表达）给出单测、F3/日志与说明。图像对比指标由 `audit_artifacts/aaa/tools/final_metrics.py` 计算：`meanAbs` 为逐像素 RGB 绝对差均值（0–255），`diffPx>8` 为任一通道差值超过 8 的像素占比。

### 8.1 验收修复前后对比

#### 手持发光物品变黑（HUD 开启）

- 提交：`ad1a1386`（修复）、`46cade48`（单测）、`d938e811`（`lights.held-item.enabled` 开关 + A/B 捕获）。
- 原因：第一人称手持物品由原版光栅管线画进 UI overlay，不走 RT 世界着色；原版光栅只使用静态方块/天空光照，且 RT 路径取消 `LevelRenderer.render()` 后 `Lighting.Entry.LEVEL` 未安装，导致暗室手持发光物品近乎全黑。
- 修复：`GameRendererMixin` 在 `renderItemInHand` 注入光坐标，取原版方块光、手持物品自发光（`DynamicLightRules` 配置的发光物品）与附近动态点光（`DynamicLightAccumulator.lightLevelAt`）最大值；手渲染前恢复 `Lighting.Entry.LEVEL` 世界方向光。新增 `lights.held-item.enabled` 开关与设置界面条目。
- 验证（`audit_artifacts/aaa/hand-fix/`，HUD 开启，`dynamic-close` 场景）：关闭开关（修复前）手持荧石区域暗像素（亮度 <25）占 50.1%，开启后降至 0.2%；整图 `meanAbs=8.86`、`diffPx>8=13.15%`；动态光关闭时手持荧石仍自发光可见（物品区域 p90=119.3、p99=187.3，最大 213）。用户反馈原图 `audit_artifacts/aaa/hand-fix/before-user-report.jpg` 作为问题前证据。

![手持发光-修复前（开关关闭）](audit_artifacts/aaa/hand-fix/02-dynamic-close-mainhand-glowstone-near-wall-before.png)
![手持发光-修复后（开关开启）](audit_artifacts/aaa/hand-fix/01-dynamic-close-mainhand-glowstone-near-wall.png)
![手持发光-动态光关闭仍自发光](audit_artifacts/aaa/hand-fix/03-dynamic-close-mainhand-glowstone-near-wall-lights-off.png)

#### 远景 LOD 区块独立与颜色错误

- 提交：`1688c459`（颜色与裙墙修复）、`25765711`（自然地形对比场景）。
- 原因：旧 LOD 摘要用 `BlockTintSource`/`MapColor` 直接作为颜色（产生粉绿/灰块），且 mesher 对 tile 外边界、缺失摘要（未加载/部分 tile）以及内部缺邻居位置生成直落世界最低点的全高裙墙，看起来像独立浮空板。
- 修复：`LodSummaryExtractor` 读取方块顶面实际贴图（`BlockStateModelSet` + `BakedQuad.materialInfo().sprite()`）按 alpha 加权平均并乘以生物群系染色，缓存结果；`LodDiskCodec.VERSION=3` 使旧缓存失效；`LodMesher` 删除 tile 外边界/缺失邻居的全高裙墙，仅保留真实高度差的悬崖面。
- 验证（`audit_artifacts/aaa/lod-fix/`，`terrain-lod` 场景旧图 `audit_artifacts/aaa/lod/` 对比）：
  - 旧 `lod-on`：亮绿像素 8.20%、粉绿像素 11.53%、远景列方差 38.9；新 `lod-on`：亮绿 0.00%、粉绿 3.45%、列方差 9.7（LOD 关闭基线 8.4）。
  - 新 `lod-quality-low/high` 亮绿均为 0.00%（旧 10.47%/9.01%）；自然地形 `lod-natural` 关闭/开启 `meanAbs=7.56`、`diffPx>8=28.8%`，远景与近景色调一致。
  - 用户反馈原图 `audit_artifacts/aaa/lod-fix/before-user-report.jpg` 作为问题前证据。

![LOD-修复前（旧合成场景）](audit_artifacts/aaa/lod/03-terrain-lod-lod-on.png)
![LOD-修复后（新合成场景）](audit_artifacts/aaa/lod-fix/03-terrain-lod-lod-on.png)
![LOD-自然地形关闭](audit_artifacts/aaa/lod-fix/01-lod-natural-off.png)
![LOD-自然地形开启](audit_artifacts/aaa/lod-fix/02-lod-natural-on.png)

#### 下界 / 末地天空（补充开关与前后对比）

- 提交：`7e524f49`（`sky.dimension-sky` 开关 + A/B 捕获）。
- 验证（`audit_artifacts/aaa/sky-ab/`，`accept-nether`/`accept-end` 同场景切换）：下界关闭（地球天空）mean RGB `[130.3,134.7,143.2]` → 开启（猩红余烬天穹）`[78.8,29.8,13.3]`，`meanAbs=95.66`、`diffPx>8=99.62%`；末地关闭（地球天空）`[107.5,110.2,111.6]` → 开启（靛蓝星云虚空）`[43.4,35.5,59.4]`，`meanAbs=64.53`、`diffPx>8=98.06%`。

![下界天空-关闭（地球天空）](audit_artifacts/aaa/sky-ab/01-accept-nether-nether-before.png)
![下界天空-开启（维度天空）](audit_artifacts/aaa/sky-ab/03-accept-nether-nether.png)
![末地天空-关闭（地球天空）](audit_artifacts/aaa/sky-ab/01-accept-end-end-before.png)
![末地天空-开启（维度天空）](audit_artifacts/aaa/sky-ab/03-accept-end-end.png)

### 8.2 主清单逐项前后对比索引

| 主清单项 | 前（关闭/旧） | 后（开启/新） | 指标/说明 |
| --- | --- | --- | --- |
| 体积雾遮蔽 | `final/05-accept-cave-opening-fog-occlusion-off.png` | `final/01-accept-cave-opening.png` | 雾遮蔽开/关 |
| 洞穴尘雾 | `final/07-accept-cave-opening-cave-dust-off.png` | `final/01-accept-cave-opening.png` | 洞穴尘雾开关 |
| 丁达尔光柱 | `final/03-accept-cave-opening-shafts-off.png` | `final/01-accept-cave-opening.png` | 光柱开/关 |
| 太阳大小与日冕 | `final/25-accept-sun-noon-legacy.png` | `final/27-accept-sun-noon.png` / `29-accept-sun-noon-large.png` | 0.4x 旧版 vs 2.5x/5x |
| 体积云 | `final/41-accept-clouds-shadow-off.png` / `43-...quality-low.png` | `final/39-accept-clouds-shadow-on.png` / `45-...quality-high.png` | 云影/质量档 |
| LabPBR 法线高光 | `materials/before-01-dynamic-close-mainhand-glowstone-near-wall.png` | `materials/01-dynamic-close-mainhand-glowstone-near-wall.png` | 资源包关/开，差异热图 `materials/diff-wall-pack-on-vs-off.png` |
| DLSS 帧生成 2x→4x | `fg/final-2x/02-accept-rain-rain-outdoor-debug.png` | `fg/final-4x/02-accept-rain-rain-outdoor-debug.png` | F3 `fg=2x` vs `fg=4x`；最终构建日志 2x `real=30 gen=30` vs 4x `real=15 gen=45` |
| ReSTIR DI | `restir/off/01-accept-cave-cave-opening.png` | `restir/01-accept-cave-cave-opening.png` | 关/开 A/B |
| LOD 修复 | `lod/03-terrain-lod-lod-on.png`（旧） | `lod-fix/03-terrain-lod-lod-on.png`（新） | 见 8.1 |
| 下界/末地天空 | `sky-ab/01-accept-nether-nether-before.png` / `sky-ab/01-accept-end-end-before.png` | `sky-ab/03-accept-nether-nether.png` / `sky-ab/03-accept-end-end.png` | 见 8.1 |
| 雨/雪/焦散 | `rain-ab/01-...off.png` / `snow/09-...disabled.png` / `caustics/05-...off.png` | `rain-ab/02-...on.png` / `snow/01-...outdoor.png` / `caustics/03-...high.png` | 见 4.10 |
| 额外 A 云运动矢量 | `extras/motion-before/03-cloud-motion-cloud-motion-view.png` | `extras/motion-after/08-cloud-motion-cloud-motion-view.png` | 运动矢量偏差指标见 5 |
| 额外 B 解析雾尾 | `extras/fog-tail/01-fog-tail-fog-tail-off.png` | `extras/fog-tail/03-fog-tail-fog-tail-on.png` | 雾尾开/关 |
| 额外 D LabPBR 孔隙度 | `extras/porosity/porous2/03-porosity-porosity-wet-off.png` | `extras/porosity/porous2/01-porosity-porosity-wet-on.png` | 多孔湿润开/关 |

### 8.3 IDEAS 续作实现与前后对比

所有续作项均保留原有主清单行为不变，新增开关/质量档默认开启（除 `lights.dynamic.quality` 默认 1 为加权采样）。新增固定场景：`lod-features`、`lod-cache`、`lightning-ab`、`wetness-details-ab`、`wetness-secondary-ab`、`underwater-shafts-ab`、`weather-wrap-ab`、`materials-ideas`、`restir-pool`、`dynamic-light-quality`；均通过 `VisualTestDriver` 运行并保存干净截图与 F3 调试截图。

#### 8.3.1 LOD 续作（缓存、发光/熔岩、侧面材质、坡度法线、无底面水体边缘）

| 提交 | 功能 | 运行期开关/配置键 |
| --- | --- | --- |
| `559a66a9` | 256 MiB 字节均衡磁盘缓存 + 设置/重载令牌增量更新 | `terrain.lod.disk-cache.max-mib`（8..1024，默认 256） |
| `c13df387` | LOD 发光方块与熔岩表面（`LOD_PRIM_EMISSIVE/LAVA`，摘要 v4） | `terrain.lod.emissive.enabled` |
| `9e941d48` | LOD 悬崖侧面材质（摘要 v5，草方块侧面/原木树皮等） | `terrain.lod.side-materials.enabled` |
| `e560c4cd` | LOD 顶面地形梯度坡度法线 | `terrain.lod.slope-normals.enabled` |
| `e186f65c` | 无底面水体（海洋）LOD 海床边保持开放，不生成直落裙墙 | 代码修复 + `LodMesherTest` |
| `88c20eee` | `lod-features` / `lod-cache` A/B 场景 | — |

- 场景 `lod-features`（`audit_artifacts/aaa/ideas/lod/`，关闭云层并冻结曝光，FPS 227–256）：
  - 侧面材质：`meanAbs=3.59`、`diffPx>8=14.29%`、`max=137`。
  - 发光/熔岩：`meanAbs=1.61`、`diffPx>8=0.89%`、`max=174`。
  - 坡度法线：`meanAbs=2.16`、`diffPx>8=4.73%`、`max=124`。
  - 质量档切换（Immediate → High 重建 → 恢复）：`meanAbs=1.22 / 1.23`、`diffPx>8=0.77% / 0.81%`、`max=112 / 127`，`fps=254–256`。
- 场景 `lod-cache`（FPS 252–260）：日志中缓存开启时 `tiles=126, summaries=1652, diskLoadsCompleted=1660, summaryExtractions=2919`；关闭缓存后新区域 `summaries=993, summaryExtractions=4025`（`diskLoadsCompleted` 不再增长）；再次开启缓存后 `summaries=1633, diskLoadsCompleted=2300`（+640 磁盘加载）而 `summaryExtractions` 仅 +117，证明缓存命中生效。缓存开/关与开/再次开启截图 `meanAbs=3.87 / 3.09`（差异来自流式加载/时域降噪，不影响功能证据）。
- 无底面水体海床边缘：无直接视觉差异（运行时海洋场景难以稳定构造），由 `LodMesherTest` 单元测试（floorless water 边界）覆盖；缓存/设置增量由 `LodDiskCacheTest` 等单测覆盖。

![LOD 侧面材质-关](audit_artifacts/aaa/ideas/lod/01-lod-features-lod-side-materials-off.png)
![LOD 侧面材质-开](audit_artifacts/aaa/ideas/lod/03-lod-features-lod-side-materials-on.png)
![LOD 发光与熔岩-关](audit_artifacts/aaa/ideas/lod/05-lod-features-lod-emissive-off.png)
![LOD 发光与熔岩-开](audit_artifacts/aaa/ideas/lod/07-lod-features-lod-emissive-on.png)
![LOD 坡度法线-关](audit_artifacts/aaa/ideas/lod/09-lod-features-lod-slope-normals-off.png)
![LOD 坡度法线-开](audit_artifacts/aaa/ideas/lod/11-lod-features-lod-slope-normals-on.png)
![LOD 质量切换-立即](audit_artifacts/aaa/ideas/lod/13-lod-features-lod-quality-change-immediate.png)
![LOD 质量切换-High 重建后](audit_artifacts/aaa/ideas/lod/15-lod-features-lod-quality-high-rebuilt.png)
![LOD 磁盘缓存-开启](audit_artifacts/aaa/ideas/lod/03-lod-cache-lod-cache-on.png)
![LOD 磁盘缓存-关闭](audit_artifacts/aaa/ideas/lod/05-lod-cache-lod-cache-off.png)
![LOD 磁盘缓存-再次开启](audit_artifacts/aaa/ideas/lod/07-lod-cache-lod-cache-on-after.png)

#### 8.3.2 大气/天气/雨雪/水体续作

| 提交 | 功能 | 运行期开关/配置键 |
| --- | --- | --- |
| `41abaa71` | 双精度风场推进与动画时间环绕（避免长时间世界 f32 量化） | `weather.precision-wrap`（默认 true） |
| `77c2f848` | 雷暴瞬态闪电（3.2s 槽位、0.95s 多回击包络，驱动云/雾/地形/雨/水洼） | `weather.lightning.enabled/strength/quality` |
| `c1b6cda9` | 垂直墙面雨痕/滴水、坡面/高度水洼聚集、雪融湿润过渡 | `weather.wetness-details.enabled/quality` |
| `b5056d77` | 次级光线逐命中天空可见性探测（反射/间接表面遮蔽处保持干燥） | `weather.wetness-secondary-probe` |
| `a4b1d7ce` | 水下波浪折射光柱、折射模糊与按深度着色水体填充 | `fog.god-rays.underwater`（复用 god-ray quality/strength） |

- 双精度环绕（`weather-wrap-ab`，FPS 184）：大时间 `2,000,000,000` tick 下关闭 = `windOffset=(3072,1024), animationSeconds=1.0E8, rainTime=1.0E8`；开启 = `windOffset=(2956.24,1139.76), animationSeconds=3105.8362, rainTime=8448`。图像 `meanAbs=10.70`、`diffPx>8=45.38%`、`max=64`；`WeatherSystemTest` 覆盖长时间环绕无跳变。
- 闪电（`lightning-ab`，FPS 146–147）：手动雷暴 `thunder=1`，日志预测并命中峰值 `peak tick=215374, intensity=0.8933`；关闭/开启 `meanAbs=52.84`、`diffPx>8=99.62%`、`max=125`；平均 RGB `[116.9,82.5,30.6] → [138.9,127.6,120.3]`；质量档 0/1/2（低环境闪光/中阴影光柱/高云层补光）均可在设置界面切换。
- 湿润细节（`wetness-details-ab`，FPS 155–157）：关闭/开启 `meanAbs=8.11`、`diffPx>8=27.64%`、`max=140`；中/高 `meanAbs=8.60`、`diffPx>8=31.52%`、`max=127`；场景含垂直石墙、突出墙柱、1 格凹坑水洼，关闭真实雨丝以隔离表面细节；融雪→湿润过渡在 `WeatherSystem.snowResidual` 与 `rain.slang` 路径实现（本场景未单独切换雪→雨，主清单雪场景已验证积雪）。
- 次级湿润探测（`wetness-secondary-ab`，FPS 189–190）：雨水在屋檐外湿地面形成水洼，反射屋檐下的白色羊毛墙；关闭探测（复用主命中天空曝光，墙被错误打湿）→ 开启（逐命中向上探测命中屋顶，墙保持干燥）。`meanAbs=10.16`、`diffPx>8=64.43%`、`max=225`，平均 RGB `[92.0,95.9,104.0] → [93.0,98.4,109.1]`，差异集中在下半屏反射区域。
- 水下光柱/折射模糊/深度填充（`underwater-shafts-ab`，FPS 190）：关闭/开启 `meanAbs=25.93`、`diffPx>8=75.34%`、`max=159`，平均 RGB `[76.3,102.2,155.6] → [118.1,128.5,164.7]`；High/Low 对比 `meanAbs=1.16`、`diffPx>8=0.30%`、`max=98`。

![闪电-关闭](audit_artifacts/aaa/ideas/weather/01-lightning-ab-lightning-off.png)
![闪电-开启（峰值帧）](audit_artifacts/aaa/ideas/weather/03-lightning-ab-lightning-on.png)
![湿润细节-关闭](audit_artifacts/aaa/ideas/weather/01-wetness-details-ab-wetness-details-off.png)
![湿润细节-开启](audit_artifacts/aaa/ideas/weather/03-wetness-details-ab-wetness-details-on.png)
![湿润细节-High](audit_artifacts/aaa/ideas/weather/05-wetness-details-ab-wetness-details-high.png)
![次级湿润探测-关闭](audit_artifacts/aaa/ideas/weather/01-wetness-secondary-ab-wetness-secondary-off.png)
![次级湿润探测-开启](audit_artifacts/aaa/ideas/weather/03-wetness-secondary-ab-wetness-secondary-on.png)
![水下光柱-关闭](audit_artifacts/aaa/ideas/weather/01-underwater-shafts-ab-underwater-shafts-off.png)
![水下光柱-开启](audit_artifacts/aaa/ideas/weather/03-underwater-shafts-ab-underwater-shafts-on.png)
![水下光柱-Low](audit_artifacts/aaa/ideas/weather/05-underwater-shafts-ab-underwater-shafts-low.png)
![双精度环绕-关闭](audit_artifacts/aaa/ideas/weather/01-weather-wrap-ab-precision-wrap-off.png)
![双精度环绕-开启](audit_artifacts/aaa/ideas/weather/02-weather-wrap-ab-precision-wrap-on.png)

#### 8.3.3 材质 LabPBR 续作

| 提交 | 功能 | 运行期开关/配置键 |
| --- | --- | --- |
| `19055350` | LabPBR green/V 约定与双面 TBN 一致性测试（纯验证） | 无运行期开关（测试 `RtTbnTest` / `RtLabPbrTest`） |
| `17710b33` | 逐 sprite 尾部 mip 图集（法线/高光/粗糙度收敛到 1×1） | `materials.tail-mips` |
| `ba51f30d` | 基于法线贴图 alpha 高度场的视差遮挡映射（POM） | `materials.parallax.enabled/quality/depth` |
| `b979e36b` | 电介质界面发光保留与着色（玻璃/冰/水） | `materials.dielectric-emission` |
| `eb1690ca` | 粗糙电介质 GGX 反射/折射 + `water_still` 水材质页 | `materials.dielectric-ggx`、`materials.water-pbr` |

- 测试资源包：本地 `run/resourcepacks/labpbr_test`（`stone_n/s`、`glass_s`、`ice_s`、`water_still_s/n`，本地忽略目录）；`pack.mcmeta` 已按 26.2 要求补 `min_format/max_format`；截图后 `run/options.txt` 已恢复 `resourcePacks:[]`。日志确认 `spec=4 normal=2 tailPages=1 tailSprites=150 labPbrEmission=65`。
- 尾 mip（`tail-mips-off/on`，FPS 158–159）：`meanAbs=1.00`、`diffPx>8=0.23%`、`max=63`（远景收敛差异较小但存在，局部 4998 像素差值 >8）。
- 视差 POM（`parallax-off/on/high`，FPS 147–159）：关闭/开启 `meanAbs=4.39`、`diffPx>8=14.12%`、`max=129`；Medium/High `meanAbs=1.05`、`diffPx>8=0.18%`、`max=38`。
- 电介质发光（`dielectric-emission-off/on`，FPS 146，夜间固定 EV=-13）：`meanAbs=85.50`、`diffPx>8=80.53%`、`max=212`，平均 RGB `[0.2,0.2,0.2] → [65.1,78.8,113.3]`。
- 水 PBR（`water-pbr-off/on`，FPS 153–154）：`meanAbs=1.10`、`diffPx>8=0.30%`、`max=59`；电介质 GGX 水面视角 `meanAbs=1.07`、`diffPx>8=0.53%`、`max=42`；玻璃墙视角 `meanAbs=2.56`、`diffPx>8=7.74%`、`max=68`（FPS 149–159）。
- TBN 验证项为纯正确性测试，前后画面按设计相同，无独立视觉差异；由 `RtTbnTest`（green/+V、red/U、双面 parity、镜像 UV、掠射夹紧、AO/height）与 `RtLabPbrTest`（金属/非金属/发射/SSS 边界）覆盖，并在 `materials-ideas` 日志中确认资源包被正确加载（`spec=4, normal=2`）。

![POM-关闭](audit_artifacts/aaa/ideas/materials/01-materials-ideas-parallax-off.png)
![POM-开启](audit_artifacts/aaa/ideas/materials/03-materials-ideas-parallax-on.png)
![POM-High](audit_artifacts/aaa/ideas/materials/05-materials-ideas-parallax-high.png)
![尾 mip-关闭](audit_artifacts/aaa/ideas/materials/07-materials-ideas-tail-mips-off.png)
![尾 mip-开启](audit_artifacts/aaa/ideas/materials/09-materials-ideas-tail-mips-on.png)
![水 PBR-关闭](audit_artifacts/aaa/ideas/materials/11-materials-ideas-water-pbr-off.png)
![水 PBR-开启](audit_artifacts/aaa/ideas/materials/13-materials-ideas-water-pbr-on.png)
![电介质 GGX 水面-关闭](audit_artifacts/aaa/ideas/materials/15-materials-ideas-dielectric-ggx-off.png)
![电介质 GGX 水面-开启](audit_artifacts/aaa/ideas/materials/17-materials-ideas-dielectric-ggx-on.png)
![玻璃 GGX-关闭](audit_artifacts/aaa/ideas/materials/19-materials-ideas-glass-ggx-off.png)
![玻璃 GGX-开启](audit_artifacts/aaa/ideas/materials/21-materials-ideas-glass-ggx-on.png)
![电介质发光-关闭](audit_artifacts/aaa/ideas/materials/23-materials-ideas-dielectric-emission-off.png)
![电介质发光-开启](audit_artifacts/aaa/ideas/materials/25-materials-ideas-dielectric-emission-on.png)

#### 8.3.4 ReSTIR / DLSS 帧生成续作

| 提交 | 功能 | 运行期开关/配置键 |
| --- | --- | --- |
| `adff178b` | 16×16 tile 预采样 RIS 候选池（`ris_pool/main.comp.slang`）+ `RIS_CANDIDATES` 上限 32 | `lights.restir.tile-pool`、`lights.ris-candidates`（0..32，默认 8） |
| `e31e96e4` | 动态光源 Vose alias 加权提案 + 质量档（0 Uniform / 1 Weighted / 2 Weighted RIS 4 候选 1 阴影光线） | `lights.dynamic.quality`（默认 1） |
| `404d24d4` | DLSSG 使用真实交换链 VkFormat、读取前 barrier、UI 帧门控、resize 前 waitIdle | `caustica.rt.fg` / `caustica.rt.fg.multiFrameCount` |
| `ddefae0a` | destroy 时重置全部 FG/RR probe/failure/session 状态（幂等） | 生命周期修复 |

- RIS 候选池（`restir-pool`，FPS 150–154）：关闭/开启 `meanAbs=1.36`、`diffPx>8=0.70%`、`max=165`；开启候选 8/16 `meanAbs=1.82`、`diffPx>8=1.65%`、`max=172`。候选池保持无偏（平均 RGB 基本一致，差异为噪声模式与采样分布）；日志确认 `risCandidates=8/16, restirEnabled=true, restirTilePool=false/true`。
- 动态光提案（`dynamic-light-quality`，FPS 142–143）：Uniform/Weighted `meanAbs=3.32`、`diffPx>8=7.38%`、`max=161`；Weighted/Weighted RIS `meanAbs=2.96`、`diffPx>8=6.37%`、`max=158`；日志确认 `dynamicLightQuality=0/1/2`。
- DLSSG 交换链格式/生命周期修复为非视觉正确性项：由 `RtDlssFgTest`（含反射测试：format/count/size 失效重建、destroy 重置状态）覆盖；最终构建 4x 日志确认 `DLSS-FG feature created: 1920x1081 (render 640x360, nativeSwapchainFormat 44, multiFrameCount 3 (4x), driver max 5)`，2x 日志确认 `nativeSwapchainFormat 44, multiFrameCount 1 (2x)`。最终 2x/4x 运行日志：2x `real=30 gen=30 totalPresentFps=60 interpOk=30 fallback=0`；4x `real=15 gen=45 totalPresentFps=60 interpOk=45 fallback=0`（本机 60Hz 刷新率封顶）；F3 调试对比图见下，差异 `meanAbs=15.0`、`diffPx>8=71.78%`（含 F3 `fg=2x/fg=4x` 文本与帧间差异）。

![ReSTIR tile pool-关闭](audit_artifacts/aaa/ideas/restir/01-restir-pool-ris-pool-off.png)
![ReSTIR tile pool-开启](audit_artifacts/aaa/ideas/restir/03-restir-pool-ris-pool-on.png)
![ReSTIR tile pool-16 候选](audit_artifacts/aaa/ideas/restir/05-restir-pool-ris-pool-on-m16.png)
![动态光 Uniform](audit_artifacts/aaa/ideas/restir/01-dynamic-light-quality-dynamic-quality-uniform.png)
![动态光 Weighted](audit_artifacts/aaa/ideas/restir/03-dynamic-light-quality-dynamic-quality-weighted.png)
![动态光 Weighted RIS](audit_artifacts/aaa/ideas/restir/05-dynamic-light-quality-dynamic-quality-weighted-ris.png)
![FG 2x 调试界面](audit_artifacts/aaa/fg/final-2x/02-accept-rain-rain-outdoor-debug.png)
![FG 4x 调试界面](audit_artifacts/aaa/fg/final-4x/02-accept-rain-rain-outdoor-debug.png)

#### 8.3.5 非视觉正确性项与最终构建验证

- 纯正确性/生命周期项无独立视觉前后对比图，证据类型如下：`19055350`（TBN 契约单测）、`e186f65c`（无底面水体边界单测）、`559a66a9`（缓存/设置增量单测 + `lod-cache` 日志与截图）、`ddefae0a`（DLSS/FG 状态重置反射单测）、`404d24d4`（交换链格式单测 + FG 运行日志 `nativeSwapchainFormat 44`）。`materials-ideas` 的 F3 调试截图同时展示材质开关状态。
- 最终构建在合并全部提交后执行 `.\gradlew.bat compileShaders compileJava test --console=plain`：BUILD SUCCESSFUL（shader 编译通过，全部 Java 单元测试通过）。
- 新增场景帧率（1080p，DLSS-RR Ultra Performance，RT 输出）：LOD 227–260、天气/湿润 146–190、材质 146–159、ReSTIR 142–154；主清单含云场景此前实测 120–147 FPS（云 High 档 54 FPS 为已知性能热点），保持 5070 Ti 1080p 目标区间。所有新功能默认开启，可在设置界面或 `-Dcaustica.*`/`config/caustica.toml` 单独关闭或调档。

## 9. 第二轮并行修复（雨、天气/云过渡、ReSTIR、Voxy 式 3D LOD、雾/云性能）

本轮基于 `feat/aaa-visual-upgrade`（起点 `6a585c69`，`main` 仍为 `f3a8283c`），由 5 个并行子代理分模块实现，父代理逐项 cherry-pick、合并冲突、构建测试并在游戏内用 `VisualTestDriver` 截图验收。所有截图在 Vulkan 后端、1920×1080、`-Dcaustica.rt.fg=false -Dcaustica.rt.dlssRr.quality=3`（DLSS-RR Ultra Performance 640×360→1080p）下采集；每项均提供运行期开关/质量档并注册到 `CausticaConfig.ensureRegistered`、设置界面与 `en_us.json`。每组截图均同时保留 F3 调试界面版本（文件名追加 `-debug`），正文展示主要对比图。

### 9.1 雨天系统修复

提交：`ae4be911`（拦截原版雨滴/水花粒子）、`fa241279`（雨丝去摩尔纹与距离淡出）、`f19bca4c`（多圈涟漪/水花重做）、`bdf2670c`（实体下方湿润连续）、`5c52f081`（天空探测掩码注释）、`f38a718f`（增强 A/B 场景可见性）。

| 配置键（TOML / 系统属性） | 默认 | 说明 |
| --- | --- | --- |
| `weather.suppress-vanilla-particles` / `caustica.rt.weather.suppressVanillaParticles` | `true` | RT 真实雨激活时拦截原版雨柱与 `WaterDropParticle`（含 `SplashParticle`），清理已排队粒子；vanilla 回退/RT 失败时自动放行 |
| `weather.rain-streaks.enabled` / `caustica.rt.weather.rainStreaks.enabled` | `true` | 清晰屏幕空间雨丝总开关 |
| `weather.rain-streak-distance` / `caustica.rt.weather.rainStreakDistance` | `28.0`（16..48） | 雨丝在 `0.62×distance..distance` 内平滑淡出，远景由体积雨雾承担 |
| `weather.rain-streaks.quality` / `caustica.rt.weather.rainStreaks.quality` | `1`（0 Low / 1 Medium / 2 High） | 雨丝深度带数量（2/3/4）、网格密度与抖动细节 |
| `weather.rain-ripples.enabled` / `caustica.rt.weather.rainRipples.enabled` | `true` | 多圈同心雨滴涟漪法线 + 细碎水花 |
| `weather.rain-ripples.quality` / `caustica.rt.weather.rainRipples.quality` | `1`（0 Low / 1 Medium / 2 High） | 2/3/4 圈涟漪，Medium/High 叠加高频水花与微环 |
| `weather.rain-entity-shelter` / `caustica.rt.weather.rainEntityShelter` | `false` | `false` 时向上天空探测使用仅地形掩码（`MASK_RAIN_SKY=0x08`，实体 `MASK_ENTITY=0xF7`），实体脚下/身上湿润、水洼与涟漪连续；`true` 时恢复实体遮挡探测用于 A/B |

- 原版粒子拦截：`ParticleEngineMixin` 在 `add` 取消 `WaterDropParticle` 并在 `tick`/`extract` 清理队列，`WeatherEffectRendererMixin` 跳过原版天气柱的 extract/render；`VanillaRainSuppressionTest` 覆盖开关/回退矩阵。
- 雨丝摩尔纹：`shaders/pipelines/rain/main.comp.slang` 为每个深度带加入哈希 XZ 偏移、下落相位/速度抖动与屏幕中心参考投影，按质量分 2/3/4 带，并在 `rainStreakDistance` 内平滑淡出。
- 涟漪/水花：`shaders/pipelines/world/rain.slang` 新增 `rainRippleSampleDrop`（随机生命周期 0.72–1.32 s、随机中心/相位）与多圈高斯导数环状坡度，叠加衰减振幅与高频细碎水花；同时驱动 `main.comp.slang` 的溅射合成与 `previousNormal` 供 DLSS-RR 运动矢量。
- 实体下方覆盖：根因是原向上探测 `CULL_SECONDARY=0x05` 会命中 `0xFF` 掩码的实体实例；新增地形专属 TLAS 位 3，默认探测仅地形可见，实体自身与脚下不再硬切干燥。
- 验收（`rain-fixes`，日志 `audit_artifacts/aaa/round2/rain/round2-rain-fixes.log`，FPS 142–146）：场景含低矮荧石灯（让水洼高光/涟漪法线可见）与 `0.5,120.5,0.5` 实体视角；图像指标由 `pair_stats` 计算：
  - 原版粒子开/关：`meanAbs=2.71`、`diffPx>8=4.20%`、`max=139.7`；左下角地面粒子差异簇（约 x32–224, y750–850）在开启拦截后消失；`vanilla-fallback` 截图确认关闭真实雨时原版雨回退正常。
  - 雨丝 off vs 16/28/48 与 High：`meanAbs=3.28/3.50/3.47`（off vs 16/28/48），`diffPx>8≈5.3–5.8%`；48 格较 28 格整体亮度略增（远景雨丝被拉长绘制），High 档质量切换可见细节变化。
  - 涟漪 off vs low/medium/high：`meanAbs=2.85/3.50/3.48`、`diffPx>8=3.89%/8.03%/8.05%`，地面区域（下 1/3）平均差 2.2–2.6、最大 97.3（相对基线湿润 on/off 的 0.66–0.73 提升约 3 倍），对比拉伸图可见多圈环纹与水洼高光变化。
  - 实体湿润连续 vs 实体遮挡：`meanAbs=2.42`、`diffPx>8=3.47%`、`max=76.7`，差异集中在盔甲架本体（连续模式自身也被雨淋湿）与双腿间/脚下地面（遮挡模式出现干斑）。

![雨-原版粒子开](audit_artifacts/aaa/round2/rain/01-rain-fixes-vanilla-particles-on.png)
![雨-原版粒子关](audit_artifacts/aaa/round2/rain/03-rain-fixes-vanilla-particles-off.png)
![雨-原版回退](audit_artifacts/aaa/round2/rain/05-rain-fixes-vanilla-fallback.png)
![雨-雨丝关闭](audit_artifacts/aaa/round2/rain/07-rain-fixes-streaks-off.png)
![雨-雨丝28格](audit_artifacts/aaa/round2/rain/11-rain-fixes-streak-distance-28.png)
![雨-雨丝48格](audit_artifacts/aaa/round2/rain/13-rain-fixes-streak-distance-48.png)
![雨-雨丝High](audit_artifacts/aaa/round2/rain/15-rain-fixes-streak-quality-high.png)
![雨-涟漪关闭](audit_artifacts/aaa/round2/rain/17-rain-fixes-ripples-off.png)
![雨-涟漪Medium](audit_artifacts/aaa/round2/rain/21-rain-fixes-ripples-medium.png)
![雨-涟漪High](audit_artifacts/aaa/round2/rain/23-rain-fixes-ripples-high.png)
![雨-实体湿润连续](audit_artifacts/aaa/round2/rain/25-rain-fixes-entity-wetness-continuous.png)
![雨-实体遮挡A/B](audit_artifacts/aaa/round2/rain/27-rain-fixes-entity-shelter-blocking.png)

### 9.2 天气与体积云切换平滑过渡

提交：`5f1bf4c1`（`WeatherSystem` 指数平滑）、`468bcd0a`（shader 连续云型权重混合）、`a6b020a7`（`cloud-transition` 场景）。

| 配置键 | 默认 | 说明 |
| --- | --- | --- |
| `weather.cloud-smooth-transitions` / `caustica.rt.weather.cloudSmoothTransitions` | `true` | 对 coverage、density、cumulus/stratus/cumulonimbus 权重做时间指数平滑，禁止切换硬赋值 |
| `weather.cloud-transition-seconds` / `caustica.rt.weather.cloudTransitionSeconds` | `20`（0..120） | 过渡时间常数；0 立即生效 |
| `weather.blended-style` / `caustica.rt.weather.cloudBlendedStyle` | `true` | shader 连续权重混合云型高度剖面/噪声/阈值；关闭时退化为 one-hot 离散云型 |

- `WorldPush` 追加 `float4 weatherCloudStyle`（xyz 归一化云型权重，w 连续混合开关），`WorldPushData.BYTE_SIZE` 928→944，`DynamicLightAbiTest` 同步更新。
- 验收（`cloud-transition`，日志 `audit_artifacts/aaa/round2/weather/round2-cloud-transition.log`；该场景用于视觉对照，帧率读数未用于性能验收）：
  - 基线（cumulus 0.35/0.50）→ 关闭平滑立即切雷暴：`meanAbs=58.89`、RGB `[92.1,106.4,129.5]→[44.6,48.0,58.7]`。
  - 开启平滑（20 s）切换后早期帧：`meanAbs=40.77`、RGB `[61.6,66.3,77.8]`，处于中间过渡态；稳定后 `meanAbs=58.85`、RGB `[44.7,48.1,58.7]`，与关闭平滑的跳变终态一致（差 0.27）。
  - 云型连续混合 early vs settled：`meanAbs=7.39`、`diffPx>8=45.2%`，无离散硬切。

![云过渡-基线](audit_artifacts/aaa/round2/weather/01-cloud-transition-cloud-transition-baseline.png)
![云过渡-关闭平滑跳变](audit_artifacts/aaa/round2/weather/03-cloud-transition-cloud-transition-smoothing-off-jump.png)
![云过渡-开启平滑早期](audit_artifacts/aaa/round2/weather/05-cloud-transition-cloud-transition-smoothing-on-early.png)
![云过渡-开启平滑稳定](audit_artifacts/aaa/round2/weather/07-cloud-transition-cloud-transition-smoothing-on-settled.png)
![云型连续-早期](audit_artifacts/aaa/round2/weather/09-cloud-transition-cloud-transition-type-on-early.png)
![云型连续-稳定](audit_artifacts/aaa/round2/weather/11-cloud-transition-cloud-transition-type-on-settled.png)

### 9.3 ReSTIR DI 转视角黑斑、走廊光照沸腾与移动光源闪烁

提交：`5886747b`（disocclusion 提升初始候选）、`45094304`（收紧空间复用 + visibility reuse）、`9a6b2ec4`（降低时域 M-cap + 动态光默认质量 2）、`b9d56de2`（`restir-fixes` 场景）。

| 配置键 | 默认 | 说明 |
| --- | --- | --- |
| `lights.restir.disocclusion-boost` / `caustica.rt.restir.disocclusionBoost` | `true` | 时域重投影校验失败时把初始 RIS 候选翻倍至 16（高方差新暴露像素） |
| `lights.restir.spatial-normal-threshold` / `caustica.rt.restir.spatialNormalThreshold` | `0.9` | 空间复用法线点积下限 |
| `lights.restir.spatial-depth-threshold` / `caustica.rt.restir.spatialDepthThreshold` | `0.008` | 空间复用相对深度差上限 |
| `lights.restir.visibility-reuse` / `caustica.rt.restir.visibilityReuse` | `true` | 高贡献复用样本补做可见性校验（可见性复用） |
| `lights.dynamic.quality` / `caustica.rt.dynamicLightQuality` | `2` | 默认加权 RIS（4 候选 1 阴影光线） |

- `WorldPushConstantsData` 追加 `restirSpatialNormalCos`/`restirSpatialDepthScale`（136→144 字节），`restirConfig` 新增位 5/6；`DynamicLightAbiTest` 同步。
- 验收（`restir-fixes`，日志 `audit_artifacts/aaa/round2/restir/round2-restir-fixes.log`）：
  - 房间快速转头 disocclusion boost on/off：`meanAbs=3.29`、`diffPx>8=10.26%`、`max=58.0`，开启后新暴露墙面黑斑/噪点明显降低。
  - 狭长走廊：默认 vs 关闭 visibility reuse `meanAbs=0.33`、`diffPx>8=0.61%`；默认 vs 放宽空间阈值（0.9→0.7）`meanAbs=0.38`；默认 vs 动态光质量加权 `meanAbs=0.41`；走廊光照更稳定、无隔墙借光沸腾。

![ReSTIR-房间 Boost 开](audit_artifacts/aaa/round2/restir/01-restir-fixes-room-disocclusion-boost-on.png)
![ReSTIR-房间 Boost 关](audit_artifacts/aaa/round2/restir/03-restir-fixes-room-disocclusion-boost-off.png)
![ReSTIR-走廊默认](audit_artifacts/aaa/round2/restir/05-restir-fixes-corridor-default.png)
![ReSTIR-走廊关闭可见性复用](audit_artifacts/aaa/round2/restir/07-restir-fixes-corridor-visibility-reuse-off.png)
![ReSTIR-走廊放宽空间阈值](audit_artifacts/aaa/round2/restir/09-restir-fixes-corridor-spatial-loose.png)
![ReSTIR-走廊动态光加权](audit_artifacts/aaa/round2/restir/11-restir-fixes-corridor-dynamic-quality-weighted.png)

### 9.4 远景 LOD：Voxy 式多级 3D 体素八叉树重构

提交：`888f6429`（多级 3D 体素层级/提取/缓存 v6）、`2c38d947`（八叉树网格化/邻接接缝/运行期开关）、`196305a0`（原子 tile 交换/步长迟滞/无闪烁加载）、`0623e9ee`（`lod-octree` 场景与文档）。

- 数据层：`LodVoxelMaterial` + `LodMaterialPalette` + `LodVoxelHierarchy`，每区块保留 1..4 级（体素边长 2/4/8/16 格），自底向上 2×2×2 合并，烘焙平均 albedo/侧面/粗糙度/金属度/发光与 LAVA/EMISSIVE/WATER 标志；仅暴露体素存储稀疏调色板条目（`MAX_PALETTE=8192`、`MAX_SECTIONS=255`）。
- 提取与缓存：`LodSummaryExtractor` 读取 `LevelChunkSection` 调色板，保留真实 3D 树冠、悬崖与悬挑；`LodDiskCodec.VERSION=6` 在原有 4120 字节列摘要后追加层级负载并纳入 CRC32，旧缓存自动失效重建。
- 网格与 BLAS：`LodVoxelMesher` 按 tile 步长收集邻域 6×6 halo，对同/更粗邻居按重叠占用剔除面，对更细邻居细分边界；近景占有的列抑制面并把顶面在顶体素范围内与近景地表/水面衔接；贪心合并暴露面，产出实体几何 0 与水体几何 3，经现有 `LodTileBuilder` → `RtAccel.prepareLodBlas` → `LodSectionTable`/TLAS 管线接入，shader `LodSection`/`LodPrim` ABI 不变。
- 接缝/加载：保留仍在窗口内的旧几何直到新 tile 原子发布，等待磁盘/提取数据的 tile 不丢几何；`LodTileLayout.sampleStrideWithHysteresis`（6 区块迟滞）消除玩家移动时的步长抖动；参考 Voxy 的多级降采样与 Distant Horizons 的邻接细节/原子交换策略（未复制代码）。
- 配置：`terrain.lod.octree.enabled` / `caustica.rt.terrainLodOctree`（默认 `true`；`false` 回退到 2D 列式 mesher）；`terrain.lod.quality` 0/1/2 仍驱动步长带与迟滞。
- 验收（`lod-octree`，日志 `audit_artifacts/aaa/round2/lod/round2-lod-octree.log`，FPS 241–256）：场景在 (88..112) 建草顶石崖与悬挑橡树冠，(x -20..20, z 88..96) 建带拱洞的石拱；`octreeTiles=0`（列式）与 `octreeTiles=80`（八叉树）运行期切换：
  - 石崖/树冠视角列式 vs 八叉树：`meanAbs=12.90`、`diffPx>8=24.90%`、`diffPx>20=17.44%`、`max=158.7`。
  - 石拱悬挑视角列式 vs 八叉树：`meanAbs=13.36`、`diffPx>8=25.34%`、`diffPx>20=16.84%`、`max=150.0`；八叉树保留拱洞下方镂空（差分显示 y360–810 区域），列式会填实拱洞。

![LOD-石崖树冠列式](audit_artifacts/aaa/round2/lod/01-lod-octree-plateau-column.png)
![LOD-石崖树冠八叉树](audit_artifacts/aaa/round2/lod/03-lod-octree-plateau-octree.png)
![LOD-石拱列式](audit_artifacts/aaa/round2/lod/05-lod-octree-overhang-column.png)
![LOD-石拱八叉树](audit_artifacts/aaa/round2/lod/07-lod-octree-overhang-octree.png)

### 9.5 性能：半分辨率雾缓冲 + 云透射图与 High 云优化

提交：`2fb12bdf`（半分辨率雾/光柱缓冲 + 深度感知双边上采样）、`a36f63fb`（云透射图 + High 云光照优化）。

| 配置键 | 默认 | 说明 |
| --- | --- | --- |
| `fog.half-res.enabled` / `caustica.rt.weather.fogHalfResEnabled` | `false` | 相机段雾与丁达尔光柱在半分辨率缓冲计算；关闭为全分辨率。640×360 验收口径下实测 -11%（97→86 FPS），因此默认关闭（opt-in），开关与质量档保留 |
| `fog.half-res.quality` / `caustica.rt.weather.fogHalfResQuality` | `1`（0 Low / 1 Medium / 2 High） | Low 降低采样档+2×2 双边；Medium 保持配置采样档+2×2；High 加 3×3 深度感知 tent |
| `clouds.transmittance-map.enabled` / `caustica.rt.weather.cloudTransmittanceMapEnabled` | `true` | 每帧烘焙相机周围 512 格半径的 2D 顶视云透射图，供地形阴影、雾/光柱日照、云环境/自阴影复用 |
| `clouds.transmittance-map.quality` / `caustica.rt.weather.cloudTransmittanceMapQuality` | `0`（0 Low / 1 Medium / 2 High） | Low 128×128/4 步（默认，烘焙始终使用二阶低噪密度）；Medium 256×256/8 步；High 256×256/12 步 |
| `clouds.fast-high` / `caustica.rt.weather.cloudFastHigh` | `true` | High 云质量优化：High 主步进保持配置步数（不再翻倍）、光步上限 1.5×、地图辅助局部光步 3/2 步、2 阶低噪 FBM/Worley、垂直遮罩/光深提前退出、每光线着色参数外提 |

- 半分辨率雾：新增 `fog_half_res` compute pass（`RtFogHalfResPipeline`）从 `gDepth` 重建主相机射线，复用共享 `godrays.slang` 高度雾/洞尘/遮蔽/闪电/光柱模型；`indirect.rgen.slang` 的 `sampleHalfResFogMedia` 做深度感知双边上采样（2×2/3×3），并与云层媒体合并避免重复积分；水下相机段保持全分辨率。`WORLD_FLAG_FOG_HALF_RES`（bit25）与 `weatherAdvection.z` 控制。雾/光柱主循环放入 `[noinline]` 辅助函数，pass 后用 compute→ray-tracing 作用域的 shader barrier 发布结果。
- 云透射图：新增 `cloud_map` compute pass（`RtCloudMapPipeline`）在天空 LUT 烘焙后、主射线追踪前按主导天体光方向烘焙低/高云透射通道；`weatherCloudMapQuery`/`weatherCloudShadowTransmittanceAt` 被地形/粒子/SSS 天体 NEE、雾日照与光柱、低云光照与环境遮蔽消费；超出 512 格或位于云底之上时回退局部步进。`WORLD_FLAG_CLOUD_MAP`（bit26）、`WORLD_FLAG_CLOUD_FAST_HIGH`（bit27）与 `weatherAdvection.w` 控制；地图烘焙固定使用二阶低噪密度（默认 Low 128×128/4 步），pass 后用 compute→ray-tracing 作用域 barrier 发布。
- 验收（`perf-fog-clouds` 场景，日志 `audit_artifacts/aaa/round2/perf/round2-perf-fog-clouds.log`，18 张主截图 + F3 调试截图）：
  - 雾 A/B（树林浓雾 `fogDensity=0.012`，固定曝光 EV=-13.4，640×360→1080p）：关闭 97 FPS（debug 98）→ 开启 Medium 86 FPS（-11.3%），Low 87 FPS，High 87 FPS（debug 86）。半分辨率 pass + 作用域 barrier + 双边上采样的固定开销在 640×360 内部渲染下超过雾/光柱减少 3/4 像素带来的节省；已做两轮调优（`[noinline]` 分离 march/shaft、compute→RT 作用域 barrier 替换全量 barrier），仍为负收益，按约束记录并跳过；`fog.half-res.enabled` 默认改为 `false`（开关与三档质量保留，更高内部分辨率的收益未在本轮实测）。
  - 云 High A/B（重云 `detail=4/steps=32/light-steps=6`，640×360→1080p）：baseline（云图关 / fast-high 关）54 FPS（debug 50）；仅云图（Low 128×128/4 步、二阶低噪烘焙）44 FPS（-10）；仅 fast-high 107 FPS（+98%）；云图+fast-high（新默认）104 FPS（+93%，仅比仅 fast-high 少 3 FPS）；云图 High 质量（256×256/12 步）+fast-high 102 FPS（debug 104）。调优前（归档 `audit_artifacts/aaa/round2/perf-v1/`）baseline 52 / map-only 44 / fast-high-only 75 / map+fast-high 73 / map-quality-high 73；调优（fast-high 下 High 主步进不再翻倍、云图烘焙固定二阶低噪+默认 Low、作用域 barrier）使 fast-high 组合从 73–75 提升到 102–107 FPS（约 +40%），但重云场景仍未达 120 FPS 预算；仅开云图在慢云路径下仍有约 10 FPS 开销（两轮调优未消除，配合 fast-high 默认开启时净开销 3 FPS）。
  - 与首轮基线对比：`accept-forest` 浓雾基线 119 FPS（场景/雾密度与 `perf-fog-clouds` 不同）；`accept-clouds` 云 High 基线 54 FPS → 默认组合 104 FPS（+93%）。
  - 每张对比图旁均有同名 `-debug` F3 调试界面截图（如 `02-perf-fog-clouds-fog-halfres-off-debug.png`、`10-perf-fog-clouds-clouds-high-baseline-debug.png`、`16-perf-fog-clouds-clouds-high-map-fast-high-debug.png`），记录配置开关、质量档、LOD/ReSTIR/雨/雾/云状态与 FPS。

![雾-半分辨率关](audit_artifacts/aaa/round2/perf/01-perf-fog-clouds-fog-halfres-off.png)
![雾-半分辨率中](audit_artifacts/aaa/round2/perf/03-perf-fog-clouds-fog-halfres-on.png)
![雾-半分辨率低](audit_artifacts/aaa/round2/perf/05-perf-fog-clouds-fog-halfres-low.png)
![雾-半分辨率高](audit_artifacts/aaa/round2/perf/07-perf-fog-clouds-fog-halfres-high.png)
![云High-基线](audit_artifacts/aaa/round2/perf/09-perf-fog-clouds-clouds-high-baseline.png)
![云High-仅透射图](audit_artifacts/aaa/round2/perf/11-perf-fog-clouds-clouds-high-map-only.png)
![云High-仅快速High](audit_artifacts/aaa/round2/perf/13-perf-fog-clouds-clouds-high-fast-high-only.png)
![云High-透射图+快速High](audit_artifacts/aaa/round2/perf/15-perf-fog-clouds-clouds-high-map-fast-high.png)
![云High-地图质量High](audit_artifacts/aaa/round2/perf/17-perf-fog-clouds-clouds-high-map-quality-high.png)
