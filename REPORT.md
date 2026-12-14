做完了什么：主清单 10 项（雾遮蔽与洞穴尘雾、丁达尔光柱、可调太阳与日冕、AAA 体积云、LabPBR 法线与高光修复、DLSS FG 2x/3x/4x、ReSTIR DI、LOD 修复与质量档、下界/末地天空、雨雪粒子与光照互动及水面焦散）全部实现并验收；另按约定完成 3 个额外项（云/雾 DLSS-RR 运动矢量、解析雾尾、LabPBR 孔隙度湿润）。全部在独立分支 `feat/aaa-visual-upgrade`，`main` 未动。
没做完什么：`IDEAS.md` 中其余 35 条想法及额外候选 C、E 按约定未做；未在 HDR 显示器上复测 FG/HDR；4x FG 的实显帧率受本机 60Hz 刷新率限制（内部 4x 生成与 FIFO 输出已验证）；LOD 合成场景和少数最重视角 FPS 略低于 120（见性能汇总）。
哪里需要我看：① 验收使用本地 `run/config/caustica.toml`（云 32 步/6 光步、密度 0.8、detail 4；DLSS-RR `quality=3` 即 Ultra Performance 640×360→1920×1080），代码默认配置更轻但 DLSS 默认 Performance(960×540)，默认档 FPS 会不同；② 云 High 质量档在本配置下只有 54 FPS，High 档较吃性能；③ 4x FG 需在你的 120Hz+ 显示器上确认实显效果；④ 下界天穹只在露天/基岩顶上方可见，屋顶下按设计为猩红雾；⑤ 方块 LabPBR 没有单独开关/质量档（由资源包是否提供 `_n`/`_s` 决定，实体 PBR 有开关）。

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
5. **LabPBR 开关/档位**：方块 LabPBR 无独立开关/质量档，由资源包 `_n`/`_s` 是否存在启用；实体 PBR 有开关。若需要显式开关可后续加。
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
