# Caustica 视觉修复与 HDR 第一人称手部验收报告

- **分支**：`fix/acceptance-issues`
- **基线提交**：`c014f129`
- **最终提交**：`d03d4f30`
- **验证命令**：`.\gradlew.bat validateShaders test --console=plain`（36/36 SPIR-V 模块验证通过，全部单元测试通过）
- **实机环境**：Windows 11 · AMD Ryzen 7 9800X3D · NVIDIA GeForce RTX 5070 Ti（Driver 621.01）· 1920×1080 Display / 960×540 DLSS-RR Performance · 4x DLSS-FG（`multiFrameCount=3`）· HDR

## 1. 修改前后 GPU 帧耗时对比（`RtGpuProfiler`）

| 场景 | 版本 | Total GPU | `tlas` | `primary` | `fogHalf` | `restirGi` | `camMedia` | `indirect` | `dlssRr` | `rain` | `hand` | `bloom` | `display` | 4x DLSS-FG Present FPS |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `rain-outdoor` | `c014f12`（前） | 10.54 ms | 0.33 | 0.43 | 0.62 | 0.42 | 0.16 | 5.40 | 1.03 | 1.88 | — | 0.05 | 0.02 | ~376 FPS（94 real） |
| `rain-outdoor` | `d03d4f3`（后） | **9.62 ms** (**−0.92 ms**) | 0.32 | 0.36 | 0.61 | 0.41 | 0.15 | 5.62 | 0.99 | **0.90** (**−52%**) | 0.04 | 0.04 | 0.02 | 334–336 FPS（0 fallback） |
| `rain-sheltered` | `c014f12`（前） | 8.30 ms | 0.29 | 0.39 | 0.80 | 0.27 | 0.14 | 2.66 | 1.03 | 2.47 | — | 0.05 | 0.02 | ~472 FPS（118 real） |
| `rain-sheltered` | `d03d4f3`（后） | **7.36 ms** (**−0.94 ms**) | 0.30 | 0.34 | 0.88 | 0.29 | 0.14 | 2.74 | 0.99 | **1.38** (**−44%**) | 0.05 | 0.05 | 0.02 | **415–419 FPS**（0 fallback） |
| `dynamic-close`（手持火把靠墙） | `c014f12`（前） | 8.65 ms | 0.31 | 0.34 | 0.46 | 0.33 | 0.15 | 5.42 | 1.01 | 0.44 | — | 0.05 | 0.02 | 360.5 FPS（90.1 real） |
| `dynamic-close`（手持火把靠墙） | `d03d4f3`（后） | **8.63 ms** (**−0.02 ms**) | 0.31 | 0.32 | 0.45 | 0.32 | 0.14 | 5.46 | 1.00 | 0.31 | 0.14 | 0.04 | 0.02 | **366.8 FPS**（91.7 real） |

## 2. 六大验收场景实测（`visual-polish-accept`，4x DLSS-FG）

| 场景 | Total GPU | `primary` | `fogHalf` | `restirGi` | `indirect` | `dlssRr` | `rain` | `hand` | `bloom` | `display` | Real / 4x FG Present FPS | 截图检查结果 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1. 正午 (`noon-hand`) | **6.90 ms** | 0.36 | 0.77 | 0.32 | 3.70 | 0.99 | — | 0.05 | 0.04 | 0.02 | 109.3 / 437.3 FPS | 天空与 IGN 云层干净无颗粒；金属块无镜面双计萤火虫；手持铁剑按正午天光与太阳自然受光 |
| 2. 低太阳风暴 (`low-sun-storm`) | **7.88 ms** | 0.35 | 0.81 | 0.34 | 2.97 | 0.99 | 1.61 | 0.08 | 0.04 | 0.03 | 97.7 / 390.9 FPS | 朝低太阳满风暴无 fp16 溢出或 NaN；天空/雾/云去饱和色调统一且无 8-bit 渐变色带；铁剑呈冷灰风暴环境光 |
| 3. 雨夜水洼 (`rain-night-puddles`) | **10.05 ms** | 0.39 | 0.72 | 0.40 | 5.41 | 1.00 | 1.37 | 0.06 | 0.04 | 0.03 | 80.8 / 323.3 FPS | 湿石面无靶心环，仅水洼起柔和涟漪并清晰反射灯笼/灵魂灯笼/萤石；手持火把焰心自然进入 HDR 泛出 Bloom |
| 4. 水下焦散 (`underwater-caustics`) | **9.09 ms** | 0.32 | — | 0.23 | 6.77 | 1.00 | — | 0.12 | 0.04 | 0.02 | 87.7 / 350.8 FPS | 单次遍历解析 Hessian 焦散流畅无椒盐混叠，带细微色散；水下铁剑按水深衰减并呈现蓝绿水下色调 |
| 5. 室内手持火把 (`indoor-held-torch`) | **9.04 ms** | 0.33 | 0.54 | 0.32 | 6.11 | 0.99 | — | 0.06 | 0.05 | 0.02 | 88.3 / 353.0 FPS | 火把焰心 ACES 高光滚降 + 自然 Bloom 光晕，木柄受火光柔和照亮不自发光；副手对比场景中空手按火把方向受暖橙光与暗面塑形 |
| 6. 室内手持萤石 (`indoor-held-glowstone`) | **9.13 ms** | 0.35 | 0.53 | 0.33 | 6.18 | 0.99 | — | 0.08 | 0.05 | 0.02 | 87.4 / 349.5 FPS | 萤石发光晶格进入 HDR 并带动 6 级 Bloom，暗石缝保持质感；聊天栏/准星/快捷栏等 2D HUD 保持锐利无糊边 |

## 3. 分批提交记录

1. `942f0784` — **第一批（正确性与除噪）**：P0-1、P0-5、P0-6、P0-7、P0-8、P0-9
2. `8619d8e3` — **第二批（雨雪与水洼涟漪重塑）**：P0-2、P0-3、P0-4、P1-1、P1-2、P1-3
3. `2b37f200` — **第三批（大气/焦散/GI 一致性与零开销 P2）**：P1-4、P1-5、P1-6、P1-7、P1-8（解析 Hessian + LOD）、P1-9、P2-1、P2-2 ring-probe、P2-3 sky-view LUT 减负、P2-4 HDR UI 预乘解码
4. `c1d436de` — **第四批（场景线性 HDR 手部与手持物 Bloom）**：新增 `hand_composite/main.comp.slang` 与 `RtHandCompositePipeline`，将手部合成前移至 Bloom / ACES displayMap 之前并保留 `RtHandFgGuidePipeline` 对 4x DLSS-FG 的深度/运动修补
5. `e4ed7d13` — **实机验收精修**：注册 `frame.hand` 统计项、将雨雪 `worldScroll` 改为按 band 参考点统一滚动消除每像素透视扭曲，并微调手持光源包裹系数
6. `d03d4f30` — **自动化视觉验收场景**：在 `VisualTestDriver` 中新增 `visual-polish-accept` 场景
