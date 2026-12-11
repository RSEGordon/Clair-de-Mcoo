# PAPI 客户端覆盖契约

> 本文是本模组与 **Mcoo-Lights-Addition** 数据包之间的识别/判定契约。
> 数据包侧契约文档：`../../docs/PAPI-MOD-CONTRACT.md`。

## 1. 数据包提供什么

一盏 `PAPI灯` 由 **1 个灯体 + 4 个灯头** 组成，全部是 `minecraft:block_display`：

| 件 | `block_state` | `transformation.scale` | 说明 |
|---|---|---|---|
| 灯体（7 块） | `minecraft:gray_concrete` | 底座/立柱/横梁/面板各自不同 | **不参与识别** |
| 灯头（4 个） | `minecraft:white_concrete`（白）或 `minecraft:red_concrete`（红） | `[0.6, 0.6, 0.075]` | 识别依据 |

- 灯罩中心 = 实体 **y + 1.5**；
- 灯头沿灯面方向间距 **1.1667 格**；i0（local X 最小）→ i3；
- 灯头 `left_rotation` 是朝向；
- **实体 `Tags` 不同步到客户端**，不能用来识别。

## 2. 识别条件（必须与服务端一致）

同时满足：

1. `block_state` 是 `white_concrete` 或 `red_concrete`；
2. `transformation.scale ≈ (0.6, 0.6, 0.075)`，每个分量容差 `0.01`。

## 3. 判定规则

```text
local   = R⁻¹ · (eye - headPos)          // R = 灯头 left_rotation
forward = -local.z                       // 灯面法线（局部 -Z）
height  = eye.y - (headPos.y + 1.5)
angle   = atan2(height, forward)          // 度
白 ⇔ angle > THRESHOLDS[i]                // 否则红
THRESHOLDS = [6.2, 4.6, 1.4, -0.2]        // 度，对应 i0..i3
```

- 只对灯面正面生效：`forward <= 0.5` 时沿用它上一次的颜色（背面不变色）；
- 服务端兜底是"最近玩家"逻辑（每 5 tick），本模组在客户端**每帧**按本地玩家重算，因此多人各自正确。

## 4. 四灯头顺序

`Tags` 不同步，所以顺序从几何恢复：

1. 取灯头周围 5 格内、同样满足识别条件的 `block_display`；
2. 距离最近的 4 个（含自身）；
3. 在这些灯头的局部 X 上排序，i0 = 最小、i3 = 最大。

结果按实体 UUID 缓存（`HEAD_INDEX`）。

## 5. 实现约束

- 注入点必须是 `Display.BlockDisplay#blockRenderState()` 的 `HEAD`，可取消并返回替换后的
  `BlockRenderState`（每帧路径）。
- 读取相邻灯头时走 `PapiBlockDisplayAccessor` 的 `@Accessor`，**不要**调用 `blockRenderState()`，
  否则会递归。
- 颜色只用两个静态 `BlockRenderState`（白/红），不要每帧 new。
- 异常必须吞掉并退回原状态（渲染层不能因为本模组崩游戏）。

## 6. 版本要求

- 数据包 **26.8.0+**（灯头改混凝土之后）；
- ≤ 26.7.0 的旧灯头是 `light[level=8]` / `cave_air`、`scale = [1.6667, 1.0, 1.6667]`，本模组不识别，
  会退回服务端兜底（能看，但多人各自视角失效）。

## 7. 来源

识别与判定规则取自 **Mcoo Flight Simulator 26.4.0**（MIT，作者 RSDPolarbear）的
`PapiDisplayMixin` / `PapiBlockDisplayAccessor`；本项目只改包名与注释。见 `NOTICE.md`。
