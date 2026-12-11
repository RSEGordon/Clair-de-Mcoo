# 探照灯控制面板（客户端，HiOre）

> 本文是 `client/` 里"25 号探照灯控制面板"的实现契约：入口、依赖、动作协议、如何给别的灯复用。
> **对外名**：26.31.0 起纸名/UI 文案叫**光束灯**（D64），旧纸名「探照灯」不再转换；代码/标签里的
> `Searchlight` / `search` 是内部类型名，保持不变。
> 数据包侧动作函数见 `../../datapack/data/airport/function/ui_*.mcfunction`；证据见
> `../../docs/evidence/2026-12-09-searchlight-panel.md`。

## 1. 依赖

| 项 | 说明 |
| :--- | :--- |
| HiOre | 服主的统一 UI 库（客户端模组，LGPL-3.0），`mod id = hiore`，本模组在 `fabric.mod.json` 里 `suggests: >=26.52.57`（面板用到 `OreBox`/低层 widget API） |
| 编译 | `client/build.gradle` 用 `compileOnly files(<hiore.jar>)`；默认找客户端 mods 目录的 `hiore-*.jar`，可用 `-Phiore_jar=<path>` 覆盖 |
| 运行 | **没装 HiOre**：面板入口跳过，右键回退数据包原生交互（可选依赖）；**装了但版本 < 26.52.57**：客户端启动阶段直接抛错终止并提示更新（26.12.10 起；旧版没有 `OreBox`，静默跳过只会表现为"右键没反应"） |
| class 版本 | HiOre 是 Java 25（class 69），本模组编译到 21（Mixin 上限），所以屏幕类只反射实例化 |

## 2. 打开流程

1. `SearchlightPanelMixin` 注入 `MultiPlayerGameMode.interact` 的 HEAD（客户端右键实体）。
2. 放行的情况：**潜行**（数据包回收）、非探照灯交互箱、没装 HiOre。
3. 否则 `SearchlightUi.open(boxEntityId)` → 反射 `SearchlightPanelScreen` → `Minecraft.setScreenAndShow`，
   并 `InteractionResult.SUCCESS` 取消这次交互（不发交互包，服务端不会同时跑原生动作）。

**交互箱识别**：客户端拿不到实体 Tag，只用同步的碰撞盒尺寸判断——
新灯只有 **`0.5×0.25`（底座箱）**；26.26.0 之前摆的老灯还有 `0.5×0.5`（灯头转向箱）和 `0.375×0.25`（后盖俯仰箱），
三种尺寸都认（老灯照样能开面板）。改箱子尺寸时**必须同步** `SearchlightUi.isSearchlightBox`。

**状态归属**：面板顶部的开关/俯仰读的是"点中的箱子**同方块角**的灯罩"（`blockPosition()` 相等，优先最近），
**不能**只按包围盒半径找——相邻灯只隔 1~2 格，半径会把邻居灯罩圈进来，多灯时状态会串台。

## 3. 面板内容

`SearchlightPanelScreen` **不用 SceneBuilder DSL**，而是低层 widget API：
`SceneModel` + `HiOreHost.mount(screen, model)`。**26.12.20 起七行**（电源 / 转向 / 俯仰 / 张角 / 射程 / 亮度 / 完成），
没有单独的标题/状态行，张角/射程下面**不再有注释行**。离散档位（俯仰 7 档、张角 4 档）用
`OreSegmentedControl`；射程、亮度是无极滑条。

**尺寸**：`320×180`（`8+8` padding + `7×20` 行 + `6×4` 行距；26.12.19 是 320×156 六行，26.12.18 及更早是 320×184 八行）。
HiOre 公开构造器只接受 `SizeToken`（高度只有 160/200 这种值），这里用
**包私有 float 构造器**反射精确指定（`SceneModel(float w, float h, OreTheme, Space padding, Space gap, List)`，
`setAccessible(true)`），失败时回退公开 token `320×200`。padding = `Space.SM`(8)、行距 = `Space.XS`(4)。
**加/删行要按这个公式重算高度**，否则「完成」会被裁掉。

**网格**：左列标签固定 `LABEL_W = 88`，右侧所有控件（开关/按钮/滑条/分段按钮）从同一 x 开始、
到同一右边距结束（`CONTROL_W = 304 - 88 - 4 = 212`）；转向两个按钮各 `(212-4)/2 = 104` 宽并排。
俯仰 7 档分段按钮每段约 30 宽、张角 4 档每段约 53 宽（`OreSegmentedControl` 内部按标签数平分）。
电源开关用 `justifyContent(SPACE_BETWEEN)` 右对齐；**开关控件宽必须显式设成 28**
（`SizeToken.TAB_HEIGHT_LG.value()`）——HiOre 的 `OreToggle.renderBackground` 按 28 居中绘制
（`x = bounds.x + (width - 28) / 2`），控件比 28 宽会导致开关整体内缩、右边缘对不齐滑条。

> 注释行（`OreBox(ROW)` + `OreLabel(TypeRole.LABEL)`，行高 10）随 26.12.19 一起删了；
> 如果以后再加小字说明，记得 label 外面要包一层 ROW——26.26.0 实测直接挂 `OreBox(COLUMN)` 不显示。

| 控件 | 动作 id（`/trigger airport.ui set N`） |
| :--- | :--- |
| **电源行**：`OreBox(ROW)` 内 左"电源"标签 + 右 `OreToggle`（右对齐） | 1（初始 `setOn(brightness)`：绿 = 开、灰 = 关） |
| **转向行**：左"转向"标签 + 两个 `OreButton`，各 `style().width(104f)` | 左「逆时针旋转」= 3（−22.5°），右「顺时针旋转」= 2（+22.5°） |
| **俯仰行**：左「俯仰」标签 + 右 **7 档 `OreSegmentedControl`**（-45° / -30° / -15° / 0° / +15° / +30° / +45°） | **10..16** = 直接设到第 0..6 档；**分段控件无 onChanged，屏幕 `tick()` 轮询选中项**，变化才发 trigger |
| **张角行**：左「张角」标签 + 右 **4 档 `OreSegmentedControl`**（15° / 30° / 45° / 60°，外锥全角） | **全服共享**：`/trigger airport.fov set 15\|30\|45\|60`（面板先写本机乐观值，停手 10 tick 才发，见 §3.1） |
| **射程行**：左「射程：100 格」+ 右 `OreSlider`（10..200 格，**无极**） | **全服共享**：`/trigger airport.range set <10..200>`（与 fov 成对，**fov 先发**） |
| **亮度行**（26.12.20 起）：左「亮度：100%」+ 右 `OreSlider`（**10..150%**，无极，100 = 原效果） | **全服共享**：`/trigger airport.beamlight set <10..150>`（**独立通道**，与射程/张角各自 10 tick 防抖） |
| **完成**（`ButtonVariant.PRIMARY`，绿色，满内容宽 304） | 直接 `onClose()`（不走 trigger） |

**行顺序（26.12.20 起）**：电源 → 转向 → **俯仰 → 张角 → 射程 → 亮度** → 完成。
**26.12.19 起**张角/射程的注释行已删除（全服共享后不需要解释），面板从八行收成六行；**26.12.20 加回第七行「亮度」**。
**选中条颜色（26.12.16 起）**：两个面板共用 `PanelTheme.DARK_GLOW`——在 `OreTokens.DARK` 基础上把
`ColorRole.ACCENT_LIP` 覆盖成淡黄 `0xFFFFE08A`。HiOre 的 `OreSegmentedControl` 选中段下方 2px 条、
以及 PRIMARY 按钮（"完成"）的下唇都读这个角色，所以会一起变淡黄；其余主色/文字不变。

### 3.1 张角/射程：全服共享（26.12.18 起，D61）

射程/张角**不再存客户端文件**，而是"服务端权威、客户端只读"：数据包把 `mcoo_beam <射程> <张角>`
写进与灯同格的 **0 尺寸交互箱**（`airport_search_bus`）的 `CustomName`，所有客户端读同一份
（详细机制、为什么不用底座箱、宏/组件的坑见 `SEARCHLIGHT-BEAM.md` §2.1 与
`../../docs/evidence/2026-12-11-searchlight-beam-sync.md`）。

面板这一侧的约定：

- **协议**：一次改动发**两条** trigger，**先 `airport.fov` 再 `airport.range`**。数据包只按
  `airport.range=10..` 轮询，fov 单独到达时不会被消费——两条命令万一跨 tick 也不会丢角度。
- **防抖**：滑条/分段按钮变化时先 `BeamConfigStore.setLocal` 乐观写（本机光柱立刻变），
  停手 **10 tick** 才发 trigger；直接关面板（完成/Esc）时 `removed()` 里补发。
- **读**：面板打开时 `BeamConfigStore.refreshAt(level, lampPos)` 立刻读一次同格箱子，
  显示的是全服最新值（别人刚改过也能看到）。
- **默认**：没有总线的灯（新灯/老灯）显示 100 格 / 45°，第一次改值时才创建总线。
- **回收**：数据包回收时连带删总线，新灯自动回到默认值（不再有同坐标继承旧值的问题）。
- 旧版本的 `config/mcoo_lights_beam.txt` 不再读取，可以手动删。

### 3.2 亮度：第二条共享总线（26.12.20 起，D63）

亮度**不能**塞进上面的 `mcoo_beam` 字符串（旧客户端要求"正好两个数"，加第三个会让它整条作废）。
所以是**独立的第二条 0 尺寸总线** `airport_search_bus_light`，`CustomName = {text:"mcoo_beam_light <百分比>"}`：

- **协议**：`/trigger airport.beamlight set <10..150>`；数据包只按 `airport.beamlight=10..` 轮询，
  走 `ui_beam_light_apply` → `search_beam_light_publish` → 宏 `search_beam_light_name`。
- **防抖**：和射程/张角**各自独立**（各自 dirty 标记 + 10 tick），只改亮度时不会重发射程/张角，
  反之亦然。
- **读**：`BeamConfigStore` 按灯的方块坐标把两条总线**合并**成一份配置；缺哪条用哪条的默认值
  （100 格 / 45° / 100%）。
- **渲染**：`SearchlightCone.emitCone` 里 `apexAlpha = LAYERS[i].alpha × 亮度/100`；不参与遮挡。
- **默认/回收**：没有亮度总线 = 100%；回收时两条总线一起删。

**光束精度（16/24/32/48/64/128 段）不在这块面板**，在 L 键「客户端渲染 → 探照灯」里（见 `CLIENT-SETTINGS-PANEL.md`）。
俯仰/张角用 `OreSegmentedControl`（HiOre 没有 onChanged 回调）：`tick()` 每 tick 轮询 `selected()`，
档位没变就不发命令；俯仰发 `/trigger airport.ui set 10..16`，张角走上面对协议。
初始档位：俯仰读旁边灯罩的 `left_rotation`（`round(pitch/15)+3`，夹到 0..6）；张角/射程/亮度读该灯的共享值
（面板打开时即时刷新）。**射程与亮度都是无极滑条**（10..200 格 / 10..150%），不属于"多段固定数值"。

> **为什么不用 DSL**（2026-12-09 查作者 wiki + demo 实测）：`SceneBuilder` 的 `button` 只有在它是
> **场景直接子项**时才撑满宽度，放进 `row()`/`group()`/`box(w,h,content)` 都会塌成 ~0 宽
> （26.46.57 / 26.52.60 都试过）。作者自己的 demo 模组（`HiOreComponentShowcaseScreen.buildFooter()`
> / `addButton()`）也是用低层 `OreBox` + `OreButton.style().width(...)` 拼行的，本面板照此实现。
> 这条路径需要 **HiOre ≥ 26.52.57**（`OreBox` 在 26.52.57 才加入）；`SearchlightUi` 会检查版本，
> 更旧的版本不打开面板、右键回退数据包原生交互。

## 4. 动作协议（数据包侧）

- 计分板 `airport.ui`（trigger 类型），由 `load.mcfunction` 创建，`tick.mcfunction` 每 tick
  `scoreboard players enable @a airport.ui` 并轮询 `@a[scores={airport.ui=1..}]`。
- `ui_apply.mcfunction` 按分数分发到 `ui_toggle` / `ui_rotate` / `ui_rotate_rev` /
  `ui_set_tilt_0..6`，最后把分数清 0。
- 动作函数取**玩家 4.5 格内最近的探照灯交互箱**，再调用 `search_*` / `search_set_tilt_*_lens`
  （与数据包原生交互共用一套姿态逻辑；`ui_set_tilt_*` 里必须 `at @s`，否则 0.2 半径选不到灯罩）。
- 新增动作 = 加一个 id + 一个 `ui_*.mcfunction` + 面板加一个控件；改 id 段记得同步本文档。

张角/射程走**另一条通道**（D61）：

- 计分板 `airport.range` / `airport.fov`（都是 trigger），`load.mcfunction` 创建，`tick.mcfunction`
  每 tick `enable @a`，并且只按 `@a[scores={airport.range=10..}]` 轮询 `ui_beam_apply`。
- `ui_beam_apply` → 取玩家 4.5 格内最近的 `airport_search_power` 交互箱 → `search_beam_publish`
  （`search_beam_bus_ensure` 保证同格有 0 尺寸 `airport_search_bus`；storage `airport:beam args`
  装两个整数）→ 宏 `search_beam_name` 写 `CustomName = {text:"mcoo_beam <range> <fov>"}`。
- 发布后分数清零；没找到箱子（玩家走远）也清零，避免卡在轮询里。
- **改动这条链路时**：宏函数每一行都必须带 `$(变量)`（原版拒绝无变量的宏行）；`CustomName` 必须写文本组件
  `{text:"..."}`，不能写字符串 `'{"text":...}'`（会被当字面文本）。

## 5. 给别的灯复用

1. 新建 `SearchlightPanelScreen` 同级的 `XxxPanelScreen`（HiOre 低层 widget）+ 一个 `XxxUi` 反射入口；
2. 在自己的 mixin 里判断"点中的交互箱属于这盏灯"（尺寸/位置，客户端可见的字段）；
3. 数据包侧加自己的 trigger 计分板和 `xxx_apply` 分发；
4. 若一个面板要管多种灯，可以按 HiOre 的 PageLayout / tabs 分页，或一个下拉（`choiceBox`）切换目标。

## 6. 红石灯联动（数据包 26.28.0，D60）

附着方块（地面灯下方 / 吊装灯上方）必须是**红石灯**；数据包按它的 `lit` 状态同步，客户端面板不参与该判断：

- 红石灯亮 → 探照灯强制开；`search_toggle_at` 开头 `return 0`，右键底座和面板“电源”触发的 `/trigger airport.ui set 1` 都不会改开关；
- 红石灯亮→灭 → 强制关一次；之后灭灯 = 手动模式，右键/面板可正常开关；
- 附着方块不是红石灯 → 完全维持原来的手动逻辑；
- 红石只锁**开关**；转向/俯仰/张角/射程仍可用（客户端面板与 `/trigger` 照旧）。

**面板副作用（26.28.0 未改客户端）**：红石灯亮时右键仍会弹出面板，点“电源”会发 trigger 但服务端拒绝，面板可能先把开关画成关；重开面板或等状态同步后恢复。用户已接受该副作用。
