# Mcoo Light Iris Addon

面向 **Minecraft 26.2 / Fabric 0.19.3 / Iris 1.11.2 / Sodium 0.9.1** 的**纯客户端** Iris 光影渲染增强附加模组。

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

---

## 安装方式

1. 保留官方原版 `mcoo-lights-client`（可选）与 `Iris 1.11.2+mc26.2` + `Sodium 0.9.1+mc26.2`；
2. 将构建产物 `build/libs/mcoo-light-iris-addon-<version>+mc26.2.jar` 放入客户端 `mods/` 目录；
3. 无需服务端安装，不修改数据包与网络协议。

---

## 配置文件

首次启动自动生成 `config/mcoo_light_iris_addon.properties`：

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
| `bloom.enabled` | `true` | Block Display HDR 光晕总开关 |
| `bloom.minBrightness` | `8` | 最低触发光晕亮度（`0`–`15`） |
| `bloom.strength` | `1.0` | 光晕总强度 |
| `bloom.radius` | `1.0` | 模糊半径倍率 |
| `bloom.gamma` | `1.5` | 亮度响应曲线 |
| `bloom.resolutionScale` | `0.5` | Emission Mask 与模糊分辨率比例 |

---

## 本地构建

环境要求：JDK 25（编译目标 `release 21` 兼容 Mixin 0.8.7）。

```powershell
$env:JAVA_HOME = "C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon"
.\gradlew.bat clean build --no-daemon --console=plain
```

构建产物位于：`build/libs/mcoo-light-iris-addon-<VERSION>+mc26.2.jar`

---

## 路线图

- [x] 独立纯客户端附加模组架构 + Iris 1.11.2 统一 `onAfterFinalPass` 管线
- [x] 单层真体积光锥 + 2D 圆盘均匀射线遮挡 + 10 点 IGN 抖动半影 + 锐利探照灯轮廓
- [x] Block Display 真实模型轮廓多级 HDR Bloom
- [x] **GPU 3D 环绕体素 DDA 遮挡后端**（`64×64` / `128×128`，200m 超高精度 + 移动光束实时体积阴影）
- [x] **屏幕空间延迟光斑伪照亮**（真实方块面法线 + GPU DDA 实时阴影 + 染色玻璃彩色光斑，保纹理提亮）
- [ ] **`flymetothemcoo` 飞机灯光 Iris 光影适配**（着陆灯体积光锥、机翼/尾灯/频闪灯多点深度可见性防裁切光晕、驾驶室/灯罩 Bloom）
- [ ] **HiOre 实时可视化配置面板**（含左上角汉堡跨模组切换按钮）

---

## 许可

本项目采用 **GPL-3.0-only** 许可（见 `LICENSE`）。
