# Mcoo Lights Client

[Mcoo-Lights-Addition](../README.md) 灯光数据包仓库里的**客户端模组子项目**（目录 `client/`）。

> 客户端版本独立维护（`client/VERSION`，当前 `26.12.23`）　|　Minecraft **26.2**　|　Fabric　|　**服务端不用装**

## 功能

### PAPI 灯头逐人着色

PAPI 灯（数据包 26.8.0+）的 4 个灯头在服务端只按"最近玩家"更新红/白。
本模组在客户端每帧按**你自己的**视线高度重新判色，所以：

- 多人同时看同一台 PAPI，每个人看到的红白各自正确；
- 服务端仍然保持数据包原有的兜底逻辑，**没装的玩家完全不受影响**；
- 不改变灯的任何几何、材质和数据包行为。

判定规则与数据包完全一致：下滑角阈值 `6.2° / 4.6° / 1.4° / -0.2°`（灯头 i0..i3），
视线角大于阈值 → 白，否则 → 红；只对灯面正面生效，背面保持上一次颜色。

### 客户端渲染面板（L 键）

默认按 **L** 打开本机渲染设置面板（HiOre）：

- 当前两节「客户端渲染」/「光束灯」：
  - **客户端渲染**：两个并排拨动开关 **PAPI灯**、**光束灯**；
  - **光束灯 → 光束精度**：六档 **16 / 24 / 32 / 48 / 64 / 128 段**（默认 32）——同时是遮挡射线数和
    锥面分段数，越高墙边截断越细，越吃 CPU；
- **开 = 本模组现在的效果；关 = 没装模组的效果**：
  - 关 PAPI灯 → 不再按本地玩家改灯头颜色，显示服务端同步的红/白（数据包“最近玩家”兜底）；
  - 关 光束灯 → 不画锥形光束、不算方块遮挡，只剩灯体（右键光束灯面板仍可正常打开）；
- 设置只影响你自己的画面，不同步给服务器/其他玩家；存在 `config/mcoo_lights_render.txt`，重启读回；
- 按键是原版按键绑定（分类 **Mcoo Lights**），在“选项 → 控制 → 按键绑定”里可改键；
  **默认 L 与原版「进度」同键**：本模组用 L 时优先打开本面板（进度可按 L 不再触发，改掉任意一个键即可）；
- 面板需要 **HiOre ≥ 26.52.57**；没装 HiOre 时按 L 不会弹面板（继续走原版「进度」）。

### 光束灯锥形光束 + 控制面板（原「探照灯」）

数据包 26.25.0+ 的 25 号光束灯只有灯体，**光束完全由本模组在客户端绘制**：

- 3 层锥面（自建无雾管线），右键灯开 HiOre 面板可调**电源 / 转向 / 俯仰 / 张角 / 射程**；
  落地灯和吊在天花板上的灯都支持（光束方向从灯罩本身算，不区分安装方式）；
- **光柱会被方块截断**：每 4 tick 沿锥面 N 个方向做射线（N = 光束精度，默认 32），逐扇区缩到第一个
  碰撞方块处（纯客户端，只算玩家 208 格内、已加载区块，服务端零开销）；
- **玻璃/玻璃板透光**（遮光玻璃除外），**染色玻璃/玻璃板会把穿过它的光染成对应颜色**——玻璃前仍是
  白色，过玻璃后那一段变红/蓝/绿…，分界就在玻璃面上；
- **支持 Iris 光影**：开着 shaderpack 时自动改用原版自发光半透明渲染（自建管线不被 shaderpack 支持），
  光柱在光影下照常可见；不开光影仍走自建无雾管线；
- 射程 10..200 格（默认 **100**）、张角 15/30/45/60°（默认 **45°**）、亮度 10..150%（默认 **100%**，
  无极滑条）：**每盏灯一份、全服共享**——26.29.0 数据包把射程/张角、26.30.0 把亮度写在灯的共享总线上，
  客户端只读（一个人调好，所有人都看到同样的光柱）；
  **需要数据包 26.29.0+（亮度需要 26.30.0+）**，配旧数据包时这些选项不会生效，保持默认值；
- 没有共享值的灯（新灯/旧灯）= 默认 100 格 / 45°；回收灯时数据包会删掉共享值，重放回到默认；
- 关灯（灯罩亮度 2）时不画光束；没装模组的玩家只看得到灯体。

只读客户端同步的数据（灯罩方块 + `transformation` + `brightness` + 共享总线的实体 `CustomName`），不改服务端、不发网络包。
契约见 `docs/SEARCHLIGHT-BEAM.md`、`docs/SEARCHLIGHT-PANEL.md`。

### Iris 渲染增强（探照灯真体积光锥 + Block Display HDR 光晕）

装了 Iris 并启用 shaderpack 时，本模组在 Iris 的 `final pass` 之后、HUD 之前接管两件事
（纯客户端，服务端零改动）：

- **探照灯真体积光锥**：沿用 CPU 锥面几何与玻璃/墙体遮挡结果，但改由自建 HDR 光锥 Pass
  绘制；按 Iris `depthtex1` 做逐像素软边遮挡、玻璃染色与 Beer-Lambert 衰减，不再走原版
  半透明回退管线。光束方向、射程、张角、玻璃染色与无光影模式一致，且不参与 Shadow Pass；
- **Block Display HDR 光晕（Bloom）**：对 `brightnessOverride` 达到门槛的 Block Display
  生成**真实模型轮廓**的 Emission Mask（复用 BakedQuad + 真实 UV / tint / Transformation，
  **不是包围盒**），经 3 级 HDR 高斯模糊金字塔（L0 小半径 / L1 中半径 / L2 大半径）后，
  以 Screen Blend 合成回当前世界画面：
  - 轮廓严格跟随末地烛、灯笼、楼梯、红石灯等非立方体模型，玻璃后自然透光，无方框边/黑边；
  - 采样 Iris 不透明深度做遮挡，不透明墙后的发光体 0% 漏光；
  - 不采样、不改写原 Block Display 的材质、颜色或 alpha；软肩上限 0.74，保留方块表面纹理；
  - 没有发光候选时整帧跳过 Mask/Blur/Composite，零额外 GPU 开销。

配置文件 `config/mcoo_lights_iris.properties`（缺省自动生成，保存后 1 秒内热重载）：

| 配置 | 默认 | 说明 |
|---|---:|---|
| `beam.enabled` | `true` | Iris 光影下自建光束 Pass 总开关 |
| `bloom.enabled` | `true` | Block Display Bloom 总开关 |
| `bloom.minBrightness` | `8` | 进入 Bloom 的最低亮度（0–15；4 档默认无光晕） |
| `bloom.strength` | `1.0` | 总强度倍率（0–8） |
| `bloom.radius` | `1.0` | 模糊半径倍率（0–8，三层同比缩放） |
| `bloom.gamma` | `1.5` | 亮度响应曲线（0.1–8） |
| `bloom.resolutionScale` | `0.5` | Mask/Blur 相对屏幕分辨率（0.125–1.0） |

**Iris 是可选依赖**：没装 Iris 或没有启用光影时，所有 Iris Pass 自动跳过，原有光束与渲染
行为不变；Iris 缺失时独立的 Iris Mixin 配置整体不应用，不会出现
`ClassNotFoundException` / `NoClassDefFoundError`。完整实测见 `docs/phase3-verification.md`。

## 安装

1. 安装 **Fabric Loader ≥ 0.19.2**（Minecraft **26.2**）；
2. Java **25**；
3. 把 `mcoo-lights-client-<VERSION>+mc26.2.jar` 放进 `mods/`；
4. 进游戏即可，**不需要装 Fabric API**，**服务端也不需要装**。

## 要求

- 数据包：**Mcoo-Lights-Addition 26.8.0 或更高**（PAPI 灯头是 `white_concrete` / `red_concrete`、`scale = [0.6, 0.6, 0.075]`）。
  更早的灯头（`light[level=8]` / `cave_air`）不会被覆盖，会退回服务端兜底。
- 光束灯长光束需要数据包 **26.25.0 或更高**（25 号灯罩 `yellow_concrete`、`scale = [0.3125, 0.3125, 0.0625]`）。
- 只支持客户端；装在服务端上不会生效（`environment: client`）。

## 兼容

- **不要和 Mcoo Flight Simulator 同时安装**（在 MFS 移除它自带的 PAPI 覆盖之前）：
  两个模组都会改写同一个 `blockRenderState()` 路径，行为不可预期。
- 与光影基本无关（只替换方块渲染状态，不碰 shader）。
- **Iris 可选**：Iris 1.11.2+ 且启用 shaderpack 时启用真体积光锥 + Block Display HDR 光晕
  （见上）；已在 Complementary Unbound、Photon v1.3b、Iteration T 3.2.0、Iteration RP Alpha 0.8.9
  实测。没装 Iris / 关闭光影时自动走原有路径，功能不受影响。
- 不需要 Fabric API、HiOre、ModMenu。
- **HiOre 面板需要 ≥ 26.52.57**：没装 HiOre 时面板跳过（其余功能照常、右键走数据包原生开关、L 走原版进度）；装了更旧版本时客户端会**启动报错终止**并提示更新 HiOre（旧版缺少面板用的 `OreBox`）。

## 卸载

删掉 jar 即可。持久化数据只剩两个客户端文件：`config/mcoo_lights_render.txt`（L 键面板的 PAPI灯/光束灯开关 + 光束精度）与 `config/mcoo_lights_iris.properties`（Iris 光束/Bloom 参数）；删不删都不影响游戏本身。旧版本的 `config/mcoo_lights_beam.txt`（光束灯射程/张角）已不再读取，可以手动删掉。

## 许可

GPL-3.0-only。PAPI 规则代码取自 Mcoo Flight Simulator 26.4.0（MIT，兼容 GPL-3.0），见 `NOTICE.md`；Copyright (C) 2026 McooServers。
