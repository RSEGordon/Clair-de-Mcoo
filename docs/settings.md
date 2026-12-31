# Clair de Mcoo 配置速查

[返回首页](../README.md) · [English](settings.en.md)

首次启动后，在当前实例的 `config/clair_de_mcoo.properties` 里可以找到配置。手动编辑前先关掉面板，保存文件后游戏约每秒检查一次变化。下表列出新配置的常用值，已有配置和性能档位可能会覆盖这些值。倍率 `1.0` 对应面板的 100%。

## 光束与材质

| 配置键 | 默认值 | 作用 |
| --- | --- | --- |
| `beam.enabled` | `true` | 体积光束总开关 |
| `beam.intensity` | `1.0` | 空气中的光束亮度，0–3.0。设为 0 可单独保留光斑 |
| `beam.edgeSharpness` | `0.72` | 边缘锐度，0.30–0.92 |
| `beam.maxOpacity` | `0.68` | 光束不透明度上限，0.20–0.90 |
| `beam.occlusionMode` | `gpu` | 遮挡计算，可选 gpu 或 cpu |
| `beam.gridSize` | `64` | 遮挡采样网格边长，可选 16、32、64、128。GPU 模式下，实体投影贴图边长分别为 128、256、512、1024 像素 |
| `beam.entityOcclusionEnabled` | `true` | 实体遮挡，建议驾驶时保留 |
| `beam.surfaceLightEnabled` | `true` | 墙面与地面的光斑 |
| `beam.surfaceLightIntensity` | `1.0` | 墙面、地面和人物等表面的光斑亮度，0–3.0。设为 0 可单独保留光束 |
| `beam.refractionEnabled` | `true` | 水和玻璃的折射 |
| `beam.opticalRays` | `144` | 反射和折射基础射线数，可选 64、144、256 |
| `optics.pbr` | `true` | LabPBR 材质解码 |
| `optics.beamMirror` | `true` | 兼容光影上的 PBR 光束倒影 |

## 激光

想让亮芯更清晰，先调低光晕强度，再酌情提高亮芯亮度。如果只有镜面反射后的光线太宽，可以把扩散倍率调到 0。

| 配置键 | 默认值 | 作用 |
| --- | --- | --- |
| `beam.laserCoreIntensity` | 1.5 | 亮芯亮度，0.1–3 |
| `bloom.laserHaloEnabled` | true | 单独开关激光光晕，独立于展示实体光晕 |
| `laser.haloStrength` | 1 | 在全局光晕强度上再乘以这个倍率，0.1–3 |
| `laser.reflection` | `optics.reflection` | 镜面反射与介质边界的菲涅耳反射 |
| `laser.refraction` | `beam.refractionEnabled` | 水和玻璃中的折射与全反射 |
| `laser.maxReflections` | 12 | 每条光路允许反射 0–64 次，全反射计次，透射不计次 |
| `laser.spread` | 1 | 镜面反射后的额外扩散倍率，0–3 |

加载配置时，缺少的激光反射、折射开关分别沿用对应的普通光束设置。写入后可以独立调整。每盏激光灯的所有分支共用 128 段光路，达到射程、能量过低或用完段数时都会提前结束。

## 光晕与星芒

| 配置键 | 默认值 | 作用 |
| --- | --- | --- |
| `bloom.enabled` | `true` | 方块展示实体光晕 |
| `bloom.minBrightness` | `8` | 最低触发亮度，0–15 |
| `bloom.strength` | `1.0` | 光晕强度 |
| `bloom.radius` | `1.0` | 光晕半径倍率 |
| `bloom.gamma` | `1.5` | 亮度响应曲线 |
| `bloom.resolutionScale` | `0.5` | 光晕分辨率比例，面板提供 0.25、0.50、0.75、1.00 |
| `bloom.worldBlockHaloEnabled` | `true` | 世界与 Voxy 方块光晕 |
| `starburst.enabled` | `true` | 镜头星芒总开关 |
| `starburst.apertureBlades` | `6` | 光圈叶片数，4–9。五片形成十道星芒，六片形成六道。 |
| `starburst.intensity` | `0.85` | 星芒强度，0.10–2.50 |
| `starburst.length` | `1.0` | 星芒长度倍率，0.40–2.00 |
| `starburst.worldBlocksEnabled` | `true` | 世界与 Voxy 方块星芒 |
| `fireworks.haloEnabled` | `true` | 烟花光晕 |
| `fireworks.starburstEnabled` | `true` | 烟花星芒 |

## FlyMe 车辆与飞机

Clair 6.x 需要搭配 [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) 才能使用「飞行特效」和「地面特效」。从 Clair 6.0.10 和 Sillage 1.1.1 起，点击 HiOre 模组中心的跑车标志可直接打开「飞行特效」。两个入口共用一份配置，附属读取其中的 `flyme.*` 键。[查看载具配置](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/blob/main/docs/settings.md)

## 常见问题

- **所有效果都没出现。** 确认当前世界的 Iris 光影包已启用。安装了 HiOre 的玩家还可以在「关于模组」页查看联动状态。没有 HiOre 只会影响面板。
- **看不见光束倒影。** 在「光线追踪」页检查「LabPBR 材质解码总开关」和「PBR 光束倒影」。光影包还需提供法线和反射数据，可用兼容的 Complementary / Euphoria 组合对照。
- **灯多时掉帧。** 固定机位，每次只改一项。夜景灯光密集时试试 `bloom.resolutionScale=0.25`，反射和折射多时试试 `beam.opticalRays=64`。

[反馈问题](https://github.com/RSEGordon/Clair-de-Mcoo/issues)时请附上模组版本、光影包、性能档位和截图。涉及载具时请一并注明载具包和相机视角。
