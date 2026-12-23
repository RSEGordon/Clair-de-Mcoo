# Clair de Mcoo

**4.0.7** 修复 FlyMe 第一人称车窗遮住前灯光束的问题，保留引擎盖、仪表盘等实体遮挡。地面页新增大灯亮度和张角，车底灯改为两端渐隐的连续灯带。支持 FlyMe 的飞行表演彩色拉烟接口，需开启 Iris 光影、FlyMe 联动和「飞机凝结尾迹总开关」。

**4.0.6** 修复车底氛围灯照到车门和轮胎侧壁的问题。车底灯只照亮朝上的路面，并将长侧灯带拆成多个柔和光池，消除平板状光带。

**4.0.5** 多束光和折射光先在半精度浮点缓冲中合成，减少交叉和穿水时的色带。光束倒影逐格检查遮挡，修复平台下方的条纹漏光。车辙沿每个车轮的接地曲线连续绘制，高速尾灯流光在末端逐渐收细、淡出。

**FlyMe 车灯** 在 FlyMe 的载具外观中设置主灯、副灯和车底灯。Clair 使用 FlyMe 传入的颜色和动态亮度，根据画面深度照亮底盘附近的可见表面。车底灯不改变方块亮度，开关跟随 FlyMe，旧版 FlyMe 无需额外配置。验证环境：Minecraft 26.2、Iris 1.11.2、Complementary Unbound、FlyMe 26.74.140 / 26.74.145。

在 Clair 面板的 **地面** 页可独立调整车底灯照射范围（默认 65%，可调 30%–150%）和亮度（默认 150%，可调 0%–400%）。范围主要控制车身两侧的光晕宽度。配置文件 `config/clair_de_mcoo.properties` 中对应 `flyme.underglowSpread=0.65` 和 `flyme.underglowIntensity=1.50`。

**大灯随动**（地面页，默认关闭，`flyme.headlightSteering=true` 开启）：前灯光束随前轮水平偏转，灯口位置和俯角保持不变。用「最大偏转角」设置左右各自的偏转上限（默认 8°，范围 0°–20°，`flyme.headlightSteeringAngle=8.0`）。前轮转到 14° 时达到设定值的一半，转到 28° 时达到上限。前轮回正或缺少转角数据时恢复车型原有灯光方向。

地面页还提供大灯「亮度」（0%–300%，默认 100%）和「张角」（25%–250%，默认 100%）两个滑块，对前灯光束独立调节。车包原始灯光方向保持不变。

**4.0.3** 世界灯的光晕、光芯和星芒随距离衰减，近处灯光检查到相机的整段遮挡，Voxy 远灯搜索范围扩展至 1024 格。[四组海晶灯实机对照](docs/world-lights-4.0.3.md)

**4.0.2** 修复密集连发烟花时后续彩色火花缺少光晕和星芒的问题，并在 Voxy 远景遮挡数据就绪前暂缓显示对应灯光。[烟花对照](docs/evidence/v4.0.2/fireworks.jpg) · [远景遮挡对照](docs/evidence/v4.0.2/voxy.png)

**4.0.1** 改善暗场射灯下的材质显色，平滑染色玻璃投影的圆形接缝，并修复旁观者相机遮挡光束的问题。[实机对照与技术说明](docs/spotlight-color.md)

开发：[渲染入口、帧数据生命周期与回归检查](docs/render-pipeline.md) · [4.0.0 实机回归记录与截图](docs/verification-4.0.0.md)

摄影模组接入：[HDR API v2（3.3.0 起）](docs/hdr-photography-v2.md) · [Java 调用示例](docs/examples/ClairPhotoBridgeV2.java) · [v1 光束接口](docs/hdr-photography-v1.md)。v2 可按帧订阅场景光、Bloom、星芒和光源可见度，场景层已包含 v1 光束。

**4.0.0** 沿用 3.x 的模组 ID、配置文件和 HDR 摄影接口。升级时移除旧版 JAR，保留 `config/clair_de_mcoo.properties`。密集反射和折射场景会自动降低二次光路的绘制分辨率，主光束和遮挡采样不变。需要固定原有二次光路精度时可选 256 射线；HDR 场景拍摄时自动恢复原精度。

在高级选项中开启 PBR 和「PBR 光束倒影」（`optics.beamMirror`）后，兼容的 Complementary / Euphoria 光影会使用 colortex4 的世界法线和反射强度显示主光束倒影。倒影可单独关闭。

面向 **Minecraft 26.2 / Fabric 0.19.3 / Iris 1.11.2 / Sodium 0.9.1** 的**纯客户端** Iris 光影增强模组。

本模组**独立于上游主模组**：玩家无需替换或魔改官方 `mcoo-lights-client`（及后续适配的 `flymetothemcoo`），只需将本附加模组 JAR 直接放入 `mods/` 目录，**仅在 Iris 开启 Shaderpack 时**自动接管渲染增强；未安装 Iris 或关闭光影时，本模组完全休眠，原模组行为 100% 保持原样。

---

## 核心特性

### 1. Shaderpack 无关的 Iris 统一渲染接入层
- 无需修改任何光影包（不写针对特定光影的 `gbuffers_*` 分支），已覆盖实测：**Complementary Reimagined/Unbound**、**Photon**、**Iteration T**、**Iteration RP**。
- 在 `FinalPassRenderer.renderFinalPass()` 之后、HUD/GUI 绘制之前统一合成回 `gameRenderer.mainRenderTarget()`，并直接采样 Iris 场景深度纹理（`depthtex1` / `depthtex0`）：绝不被天空 composite 或路径追踪链擦除，严格跳过 Shadow Pass，零 `Missing program` 报错。
- 全部外部模组挂钩均采用独立条件 `IMixinConfigPlugin`：缺 Iris / 缺 `mcoo_lights` / 缺 `flymetothemcoo` / 缺 `hiore` 时自动跳过对应 Mixin，零崩溃、零硬依赖。

### 2. 探照灯单层真体积光锥 + 纯 GPU 3D 环绕体素 DDA 遮挡
- 自动挂钩官方未改动的 `mcoo-lights-client`，完整复用现有探照灯识别、方向、`BeamConfigStore` 逐灯参数（**亮度 10–150% / 张角 5–80° / 射程 10–200 格**）与玻璃染色逻辑。
- **单层封闭外包络真体积光锥**（反转剔除只画背面，走进光束内部不消失），彻底消除 3 层空心壳的同心洋葱圈与多边形分片缝隙。
- **纯 OpenGL 3.3 GPU 3D 体素 DDA（`GpuVoxelGrid` + `GpuBeamOcclusionPass`）**：
  - `256 × 128 × 256` `GL_TEXTURE_3D`（`GL_R8`，8 MB），环形滑窗按 `16×16×16` 区块段增量上传（每帧最多 6 段 / 0.6 ms 预算），玩家放墙拆墙放玻璃后 1 秒内实时更新；
  - 每体素 1 字节：`0` 空气 / `1` 不透明实心块 / `2` 无色玻璃 / `3..18` 16 种染色玻璃；
  - 全屏三角形片元着色器对 **`64×64`（默认，4096 条射线）/ `128×128`（16384 条射线）** 逐条执行 Amanatides & Woo 3D 网格 DDA，命中实心块即为 `cut`，穿过染色玻璃最多记录两层颜色（第二层与第一层相乘后重新拉满亮度）；
  - 每盏灯绘制前实时烘焙（RTX 4070 上单张 `64×64` 约 0.2 ms），动态光束零延迟实时阴影；保留 `ConeOcclusion2D` 作为 `beam.occlusionMode=cpu` 兼容路径。

### 3. 屏幕空间延迟光斑伪照亮（Deferred Spotlight Illumination）
- 复用同一套封闭外包络锥体与同一张刚烘焙好的 GPU DDA 遮挡/染色图，把探照灯真正“打亮”墙面与地面：
  - 每帧在世界画面写回前，用 `glCopyTexSubImage2D` 把 `mainRenderTarget` 拷到同尺寸 `RGBA8` 原场景颜色副本（`GL_TEXTURE4`），**绝不边读边写**；
  - 由 `depthtex1` 反投影 + `dFdx/dFdy` 硬件偏导重建真实方块面法线，天空像素与跨深度断层自动跳过；
  - `ndotl` 只照亮朝向灯口的表面（墙背面不亮），同时用 GPU DDA 的 `cut` 做 **0.85 格体素容差的实时阴影**：柱子后方干净落入真实暗影；
  - 染色玻璃直接投影成红/蓝彩色光斑；提亮公式保留原方块纹理（砖缝/黄线清晰），并走 Screen Blend 与体积光束柔和合成。

### 4. Block Display 真实模型轮廓多级 HDR 光晕（Bloom）
- 独立生效（不依赖 `mcoo_lights`），读取任意 `Display.BlockDisplay` 的 `brightnessOverride`，按连续响应曲线产生平滑亮度梯度（4 / 8 / 10 / 12 / 15 清晰递增）。
- 复用原始 `BlockModelRenderState` / `BakedQuad` 真实方块模型几何与贴图图集颜色（支持镂空 Alpha 裁剪，如末地烛、灯笼、楼梯、红石灯，绝不用包围盒），不改变原对象原始材质。
- 采样 `depthtex1` 精确防隔墙发光；3 级 HDR `RGBA16F` Ping-Pong 高斯模糊 + Screen Blend 软肩合成；空场景零 GPU 开销跳过。

### 5. HiOre 实时可视化配置面板（Round 3 / Round 4）
- **HiOre 是可选依赖**：安装 HiOre `>= 26.52.57` 后自动注册配置面板与跨模组切换条目；未安装或版本过旧时只记录一条日志并跳过 UI，**光束 / Bloom / 飞机灯光渲染完全照常**。`fabric.mod.json` 只把 HiOre 放在 `suggests`，不会产生硬依赖或 `NoClassDefFoundError`。
- **左上角汉堡跨模组抽屉**：本模组以 `clair_de_mcoo:panel`、优先级 `110` 注册到 `HiOreScreenRegistry`；从 Mcoo Lights / Fly Me to the Mcoo 任意面板左上角汉堡按钮即可切换到 `Clair de Mcoo`，风格、顺序、图标与 HiOre 原面板一致。
- **五个页签实时调参**：光束（开关 / GPU DDA 或 CPU 2D / 16–128 射线栅格 / **实体遮挡射线** / 强度 / 边缘锐度 / 透光上限 / 光斑伪照亮）、光晕（Block Display Bloom / 触发亮度 / 强度 / 半径 / Gamma / 分辨率比例）、**星芒（开关 / 4–9 片光圈分段按钮 + 实时星芒数说明 / 强度 / 长度）**、飞机（着陆灯与 PSF 点光源参数）、关于（版本 / 集成状态 / 恢复默认 / GPL-3.0-only）。
- **实时生效**：开关、分段按钮、滑条直接写 `IrisAddonConfig` 运行时值，下一帧立即读取；切换遮挡后端、栅格或 Bloom 分辨率时渲染器自行平滑重建 GL 目标。`完成` / `Esc` 落盘到 `config/clair_de_mcoo.properties`。
- **可选快捷键**：默认 **未绑定**（`InputConstants.UNKNOWN`），不与 Mcoo Lights / Fly Me to the Mcoo 的 `L` 或 Iris 的 `K`/`R`/`I` 冲突；可在「按键设置 → Clair de Mcoo」中自行绑定「打开 Clair de Mcoo 面板」。
- **自适应窗口**：`420×312` 逻辑面板使用 `FitPolicy.CONTAIN`，在 `854×480` 与 `1920×1080` 下均居中完整显示；所有控件用低层 widget API + 明确宽度，避免按钮塌成 0 宽。

### 6. 镜头光圈星芒（Starburst / Aperture Diffraction，Round 4）
- **真实摄影光学规则**：`spikeCount = (blades % 2 == 0) ? blades : blades * 2` —— `4→4 芒`、`5→10 芒`、`6→6 芒`、`7→14 芒`、`8→8 芒`、`9→18 芒`；着色器用 `|cos(spikes/2 · θ)|` 生成数学上完全对称的锐利芒尖，并随芒数自适应锐度（18→42），高芒数不会粘连成一团。
- **覆盖视野中所有小点光源**：
  - 飞机外部航行灯 / 防撞灯 / 频闪灯（自动跳过 `worldHalf <= 0.25` 的座舱微小仪表灯）；
  - 视野中的小发光 `BlockDisplay`（跑道边灯、中线灯、PAPI 灯、信号灯、探照灯灯罩、灯笼、末地烛……）：按真实模型顶点求世界包围中心/半径，按方块主色（`BlockState#getMapColor` 归一化）与贴图 tint 求平均发光色；
  - **只对小灯出手**：屏幕投影直径 `<= 42 px` 且 `worldRadius <= 0.95` 才叠加纯星芒；贴脸的大发光墙面/大立方体只保留 Bloom，绝不乱发星芒；
  - 两颗星芒都走 `IrisPointLightRenderer` 的 9 点 `depthtex0` 可见性测试（灯体自遮挡额外加世界半径容差），被墙挡住的小灯绝不会隔墙射出星芒。
- **彩色信号灯感知亮度补偿**：Rec.709 亮度下纯红只有白光的 ~25%，着色器用饱和度加权的 `vividColor / chromaBoost` 把红/绿/蓝航空灯的光晕提升到与白灯同等的视觉强度（白灯 `chromaBoost = 1.0` 不变，座舱小灯有上限，保持精致克制）。
- **不打架的炫光**：启用星芒时关闭大外部航空灯原有的硬编码横向 `streak`；星芒四边形按 `1.45 × length` 扩大让芒尖自然舒展，光晕仍按物理尺寸绘制（`vQuadScale` 补偿）。

### 7. 实体遮挡射线（GPU DDA + CPU 2D，Round 4）
- 每盏光束按光锥世界包围盒查询 `ClientLevel#getEntities(...)`，过滤掉 `Display` / `Interaction` / `Marker` / `AreaEffectCloud` / `ExperienceOrb` / `ItemEntity`，并排除包围盒中心距灯口 `< 0.65` 格的实体（防日蚀飞机/探照灯自遮挡，同时保留玩家站进光束内部 > 0.65 格后的真实人影）；按距离排序取最多 32 个，AABB 微扩 0.02 格。
- **GPU DDA**：`GpuBeamOcclusionPass` 新增 `uEntityCount` 与相对灯口的 `uEntityMin[32] / uEntityMax[32]`，在 3D 体素 DDA 求出的 `blockCut` 之后逐实体做解析 Slab Ray-AABB 求交，实时截断光束；每帧烘焙，玩家/生物/载具穿过光柱时空气中的体积人影与墙面/地面光斑里的实时阴影 60–120 FPS 丝滑跟随。
- **CPU 2D**：`ConeOcclusion2D#cast` 每盏灯只查询一次过滤实体列表，每条圆盘射线在 `level.clip` 之后用 `AABB#clip(from, to)` 取更近的实体截断距离；低配切回 `CPU 2D` 时开关同样完全生效。

![光束页签](docs/evidence/addon-r3/01_panel_beam_tab.png)
![光晕页签](docs/evidence/addon-r3/02_panel_bloom_tab.png)
![飞机页签](docs/evidence/addon-r3/03_panel_flyme_tab.png)
![跨模组切换抽屉](docs/evidence/addon-r3/04_panel_hamburger_switcher.png)

![6 片光圈 → 6 道星芒](docs/evidence/addon-r4/01_starburst_6blades_small_lamps.png)
![5 片光圈 → 10 道星芒](docs/evidence/addon-r4/02_starburst_5blades_10spikes.png)
![日蚀飞机彩色信号灯 + 星芒](docs/evidence/addon-r4/03_eclipse_colored_nav_starburst.png)
![实体遮挡体积阴影](docs/evidence/addon-r4/04_entity_occlusion_shadow.png)
![星芒页签](docs/evidence/addon-r4/05_hiore_panel_r4.png)

---

## 安装方式

1. 保留官方原版 `mcoo-lights-client`（可选）与 `Iris 1.11.2+mc26.2` + `Sodium 0.9.1+mc26.2`；
2. **可选**安装 HiOre `>= 26.52.57` 以启用实时配置面板与跨模组切换；不装 HiOre 时所有渲染功能照常工作；
3. 将 `clair-de-mcoo-4.0.7+mc26.2.jar` 放入客户端 `mods/` 目录；`-sources.jar` 仅供开发使用；
4. 无需服务端安装，不修改数据包与网络协议。

---

## 配置面板与快捷键

- **从汉堡按钮打开**：按 `L`（或对应模组快捷键）打开 Mcoo Lights / Fly Me to the Mcoo 面板 → 点击标题左侧 **☰** → 选择 `Clair de Mcoo`。
- **从快捷键打开**：进入「选项 → 控制 → 按键绑定 → Clair de Mcoo」，把「打开 Clair de Mcoo 面板」绑定到任意空闲按键（默认未绑定）。绑定后按该键直接打开面板。
- 面板透明背景保留实时世界画面；拖动滑条/点击开关时效果立即变化。`恢复默认` 会重置并保存全部参数（默认值见下表），`完成` / `Esc` 关闭并保存。
- 当 Iris 未开启光影、或未安装某个集成模组时，面板顶部状态与「关于」页会明确标注；这不会影响本模组渲染代码的安全休眠。

---

## 配置文件

首次启动自动生成 `config/clair_de_mcoo.properties`。所有项也可以在 HiOre 面板中实时调整；手动编辑文件会在 1 秒内热重载：

| 配置项 | 默认值 | 说明 |
|---|---:|---|
| `beam.enabled` | `true` | Iris 探照灯体积光锥总开关 |
| `beam.occlusionMode` | `gpu` | 遮挡后端：`gpu`（3D 体素 DDA）/ `cpu`（`ConeOcclusion2D` 兼容路径） |
| `beam.gridSize` | `64` | 圆盘射线栅格（`16` / `32` / `64` / `128`；`128` = 16384 条射线） |
| `beam.intensity` | `1.0` | 光束整体亮度倍率（`0.1`–`3.0`） |
| `beam.edgeSharpness` | `0.72` | 光锥边缘锐度（`0.30`–`0.92`，越大边缘越利落） |
| `beam.maxOpacity` | `0.68` | Beer-Lambert 透光上限（`0.20`–`0.90`，越低越透出后方方块） |
| `beam.surfaceLightEnabled` | `true` | 屏幕空间延迟光斑伪照亮开关 |
| `beam.surfaceLightIntensity` | `1.0` | 光斑伪照亮强度（`0.0`–`3.0`） |
| `beam.entityOcclusionEnabled` | `true` | 实体（玩家/生物/载具）遮挡射线开关；GPU DDA 与 CPU 2D 两条路径都生效 |
| `starburst.enabled` | `true` | 镜头光圈星芒总开关 |
| `starburst.apertureBlades` | `6` | 光圈叶片数（`4` / `5` / `6` / `7` / `8` / `9`；偶数 → N 芒，奇数 → 2N 芒） |
| `starburst.intensity` | `0.85` | 星芒强度（`0.10`–`2.50`） |
| `starburst.length` | `1.00` | 星芒长度倍率（`0.40`–`2.00`） |
| `bloom.enabled` | `true` | Block Display HDR 光晕总开关 |
| `bloom.minBrightness` | `8` | 最低触发光晕亮度（`0`–`15`） |
| `bloom.strength` | `1.0` | 光晕总强度（面板范围 `10%`–`300%`） |
| `bloom.radius` | `1.0` | 模糊半径倍率（面板范围 `25%`–`250%`） |
| `bloom.gamma` | `1.5` | 亮度响应曲线（面板范围 `0.5`–`3.0`） |
| `bloom.resolutionScale` | `0.5` | Emission Mask 与模糊分辨率比例（`0.25` / `0.50` / `0.75` / `1.00`） |
| `flyme.enabled` | `true` | Fly Me to the Mcoo 飞机灯光光影适配总开关 |
| `flyme.beamIntensity` | `1.0` | 着陆灯光束强度（`0.1`–`3.0`） |
| `flyme.flareIntensity` | `1.0` | 点光源光晕强度（`0.1`–`3.0`） |
| `flyme.flareScale` | `1.0` | 点光源光晕大小（`0.4`–`2.0`） |

---

## 本地构建

环境要求：JDK 25（编译目标 `release 21` 兼容 Mixin 0.8.7）。

```powershell
$env:JAVA_HOME = "C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon"
.\gradlew.bat clean build --no-daemon --console=plain
```

构建产物位于：`build/libs/clair-de-mcoo-<VERSION>+mc26.2.jar`

---

## 路线图

- [x] 独立纯客户端附加模组架构 + Iris 1.11.2 统一 `onAfterFinalPass` 管线
- [x] 单层真体积光锥 + 2D 圆盘均匀射线遮挡 + 10 段自适应积分与遮挡边界细分 + 锐利探照灯轮廓
- [x] Block Display 真实模型轮廓多级 HDR Bloom
- [x] **GPU 3D 环绕体素 DDA 遮挡后端**（`64×64` / `128×128`，200m 超高精度 + 移动光束实时体积阴影）
- [x] **屏幕空间延迟光斑伪照亮**（真实方块面法线 + GPU DDA 实时阴影 + 染色玻璃彩色光斑，保纹理提亮）
- [x] **`flymetothemcoo` 飞机灯光 Iris 光影适配**（着陆灯体积光锥、机翼/尾灯/频闪灯多点深度可见性防裁切光晕、驾驶室/灯罩 Bloom）
- [x] **HiOre 实时可视化配置面板**（五页签实时调参、恢复默认/落盘、左上角汉堡跨模组切换按钮、可选未绑定快捷键）
- [x] **镜头光圈星芒 + 彩色飞机信号灯感知亮度补偿**（4–9 片光圈 / 4–18 芒、小发光 BlockDisplay 按真实模型中心/半径/主色、大灯块过滤、9 点深度可见性）
- [x] **实体遮挡射线**（GPU 3D DDA `uEntityMin/Max[32]` Slab 求交 + CPU 2D `AABB#clip`，玩家/生物/载具实时体积人影与光斑投影）

---

## 许可

本项目采用 **GPL-3.0-only** 许可（见 `LICENSE`）。
