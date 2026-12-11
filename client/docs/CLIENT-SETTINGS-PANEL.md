# 客户端渲染面板（L 键，HiOre）

> 本文是 `client/` 里“L 键打开的客户端渲染面板”的实现契约：入口、按键、面板内容、开关/精度语义、
> 持久化与复用方式。与 25 号探照灯的右键面板（`SEARCHLIGHT-PANEL.md`）是**两个独立入口**：
> 右键面板管“点中的那盏灯”，本面板管**本机全局渲染设置**。

## 1. 入口与按键

| 项 | 值 |
| :--- | :--- |
| 默认快捷键 | **L**（原版 `KeyMapping`，可改键） |
| 按键分类 | 自定义分类 `Mcoo Lights`（`key.category.mcoo_lights.client`） |
| 按键名 | `key.mcoo_lights.open_render_panel`（中/英 lang 都有） |
| 注册 | `McooLightsKeys`：客户端 init 时构造 `KeyMapping` + 注册分类；**不依赖 Fabric API** |
| 进按键列表 | `OptionsMixin` 注入 `Options.load()V` HEAD，把本模组的 `KeyMapping` 追加进 `Options.keyMappings`（在逐项读取 `options.txt` 的 `key_*` 之前），所以能显示在“选项 → 控制 → 按键绑定”、可改键、可持久化 |
| 触发 | `KeyboardHandlerMixin` 注入 `KeyboardHandler.keyPress(JILKeyEvent;)V` HEAD：仅 `action == GLFW_PRESS`、无界面、玩家存在、`KeyMapping.matches(event)` 时打开面板；**成功打开才 cancel 这个按键事件** |

**为什么不在 tick 里 `consumeClick()`**：`L` 同时是原版「进度（Advancements）」的默认键，
`Gui.handleKeybinds()` 会先在 tick 里消费 `keyAdvancements`、打开进度界面，`setScreen` 触发的
`KeyMapping.releaseAll()` 又会清掉本模组的 clickCount —— 结果只会弹出「进度」。所以在按键进入
游戏逻辑前拦截：面板打开成功 → 取消整个按键事件（这一下进度也不会弹）；**HiOre 不可用导致面板
打不开 → 不取消，L 继续走原版进度**。

**冲突说明**：默认 L 与「进度」同键；只要本模组的键还是 L，按 L 会优先进本面板（进度可改到别的键）。
玩家把本模组的键改到别处后，L 自动恢复成原版「进度」（`matches` 每次按键都读当前键位）。
**只拦截键盘按键**：改键界面也能绑鼠标、但当前实现只走 `KeyboardHandler.keyPress`，绑到鼠标键不会触发面板
（默认 L 是键盘，够用；以后要做鼠标再挂 `MouseHandler`）。

**HiOre 可选**：面板需要 HiOre ≥ 26.52.57（用 `OreSurface`/`OreToggle`）；没装 HiOre 时
`ClientRenderPanelUi.open()` 返回 false，按键放行、只记一次日志。**装了但版本更低**：
启动阶段 `SearchlightUi.checkRequirementOrCrash()` 直接抛错终止并提示更新（与右键面板共用检查）。

## 2. 面板内容

`ClientRenderPanelScreen`（HiOre 低层 widget API，反射实例化）。26.12.17 起顶部两行：
**标题行 = 汉堡 + 模组名 `Mcoo Lights Client`**，**下一行 = `OreTabs`「⚙ 设置 / ⓘ 关于」**
（AUTO 宽度，自定义 8×8 齿轮/info 图标，选中项绿色强调条）；默认打开设置页，点「关于」切到关于页。设置页内容保持原样：

```text
[☰]  Mcoo Lights Client        ← 标题行：汉堡（HiOre 跨模组切换）+ 模组名（HEADING）
  ⚙ 设置    ⓘ 关于            ← 页签行：OreTabs（PanelIcons 自定义图标）；设置页/关于页
客户端渲染                    ← 分区标题（TypeRole.HEADING）
┌──────────────────────────────────────────────────┐
│ PAPI灯            [开关]   探照灯          [开关] │  ← OreSurface(CARD)，两个半格并排
└──────────────────────────────────────────────────┘
关 = 未启用模组效果（仅本机）   ← 小字注释（TypeRole.LABEL）
探照灯                        ← 分区标题（TypeRole.HEADING）
┌──────────────────────────────────────────────────┐
│ 光束精度    [16][24][32][48][64][128]            │  ← OreSegmentedControl，六档
└──────────────────────────────────────────────────┘
32 段 = 32 条遮挡射线；越高越细，越吃 CPU   ← 动态小字注释
[ 完成 ]                      ← PRIMARY，满内容宽，onClose()
```

关于页（参考 MFS 的关于页，内容换成本模组；**没有完成按钮**，用 Esc 或切回设置页关闭）：

```text
[☰]  Mcoo Lights Client        ← 标题行不变
  ⚙ 设置    ⓘ 关于（选中）     ← 页签行
        MCOO LIGHTS CLIENT       ← TITLE，居中
        v26.12.17+mc26.2         ← 从 Fabric mod metadata 动态读
  面向 Minecraft 26.2 / Fabric 的客户端灯光渲染扩展
  L 键全局面板 · HiOre 跨模组切换
  本模组遵循 GPL-3.0 开源协议发布，不修改服务端
  感谢 HiOre 提供 UI 框架与界面组件
  感谢 Mcoo 社区的测试与反馈
      作者：RSDPolarbear / McooServers
        Copyright © McooServers
```

**页签图标**：HiOre 内置只有 CHECK / CHEVRON_DOWN / CLOSE / SEARCH / DOT / PLUS / MENU，没有齿轮/info；
新增 `ui/PanelIcons`，在面板 `init()` 里 `PanelIcons.ensureRegistered()` 用
`IconRegistry.register(IconKey, IconSpec.ofStrings(...))` 注册 8×8 `mcoo_lights:gear` / `mcoo_lights:info`，
页签通过 `OreTabs.Tab.of(label, icon)` 显示。

**尺寸**：`320×250`（标题行 20 + 行距 4 + 页签 22 + 行距 4 + 设置页 184 + 上下 padding 16；
设置页内 7 行 + 6 个 4px 行距 = 184）。HiOre 公开构造器只接受 `SizeToken` 高度，这里照
`SearchlightPanelScreen` 的写法反射包私有 `SceneModel(float,float,OreTheme,Space,Space,List,FitPolicy,float,float,float)`，
带 `FitPolicy.CONTAIN`（min 0.5 / max 1 / margin 4），854×480 这类小窗口等比缩小后完整显示；失败回退 `320×200`。
padding = `Space.SM`(8)、行距 = `Space.XS`(4)。页签切换只换 root 下的页面 `OreBox`，不重建 HiOre host。

**网格**：内容宽 `304`；卡片内边距 = `OreSurface` 固定的 `Space.MD`(12)，卡片内容宽 `280`；
开关卡片里两个半格各 `(280-8)/2 = 136`，格内左标签 + 右开关（`justifyContent(SPACE_BETWEEN)`）。
开关宽显式 `28`（`SizeToken.TAB_HEIGHT_LG`）——`OreToggle` 按 28 居中绘制，控件更宽会内缩。
光束精度行：左标签 `88` + 右侧分段控件 `188`（六段各约 31，`OreSegmentedControl` 自带 `select(int)`）。

**加新菜单**：在 `settingsPage()` 里加“分区标题行 + 卡片行”（`headingRow` / `toggleCard` /
`segmentCard` 就是模板），再按需加 `PANEL_H`（每行高度 + `Space.XS`）。不要用
`SceneBuilder` 的 `row()` 放按钮（宽度会塌成 0，见 `SEARCHLIGHT-PANEL.md` §3）。

## 3. 开关语义（关 = 没装模组的效果）

| 开关 | 开（默认） | 关 |
| :--- | :--- | :--- |
| **PAPI灯** | `PapiDisplayMixin` 每帧按本地玩家视线改灯头 `white/red_concrete`（多人各自正确） | mixin 直接返回，灯头保持服务端同步的红/白 = 数据包“最近玩家”兜底，也就是没装模组的玩家看到的效果 |
| **探照灯** | 画 3 层锥形光束 + N 扇区方块遮挡/玻璃透光染色 + 扩展剔除盒（N = 光束精度） | `SearchlightCone.submit` 不画、`cullingBox` 不扩、`BeamOcclusion.tick` 不算；只剩灯体（没装模组的样子）。右键面板与每灯射程/张角配置保留，重新打开开关后按原配置显示 |

### 光束精度（探照灯，26.12.14）

| 项 | 说明 |
| :--- | :--- |
| 六档 | **16 / 24 / 32 / 48 / 64 / 128 段**（默认 32）；同时是**锥面圆周分段数**与**遮挡射线数**，两者必须一致 |
| 含义 | 段数越高，墙边/建筑边缘的截断越细；代价是每盏灯每 4 tick 的 `ClientLevel.clip` 射线数和锥面三角形数线性增加 |
| 实现 | `RenderSettings.segments()`；`SearchlightCone.radials()` / `emitCone` 与 `BeamOcclusion.cast` 都读它；`setSegments()` 会 `BeamOcclusion.reset()` 清缓存，下一轮（≤0.2s）按新段数重算 |
| UI | `OreSegmentedControl`（HiOre 没有 onChanged 回调）→ 屏幕 `tick()` 每 tick 轮询 `selected()`，变化才写盘/清缓存 |
| 选中条 | 两个面板共用 `PanelTheme.DARK_GLOW`：`OreTokens.DARK` 基础上把 `ColorRole.ACCENT_LIP` 覆盖成淡黄 `0xFFFFE08A`（HiOre 选中段下唇 + PRIMARY 按钮下唇共用该角色） |
| 默认 | 32（约 11.25°/段；45° 锥、200 格射程时远端弦长约 16 格，柔光下够用；128 段约 4 格） |

实现门控点：

- `PapiDisplayMixin#mcoo$renderPapi` HEAD：`!RenderSettings.isPapiEnabled()` → return（不取消，保持原状态）
- `SearchlightCone#submit` / `#cullingBox`：`!RenderSettings.isSearchlightEnabled()` → return / null
- `BeamOcclusion#tick`：关掉时不跑射线（省 CPU；重新打开后 4 tick 内重建缓存）

## 4. 持久化

- 文件：客户端 `config/mcoo_lights_render.txt`
- 格式：每行 `key=value`，`false` 才关；`#` 开头是注释：

  ```text
  # mcoo_lights 客户端渲染设置（L 键面板）：false = 与未安装模组的效果一致
  papi=true
  searchlight=true
  segments=32
  ```

- 启动时 `RenderSettings.load()` 读回（缺文件/坏行/缺项一律默认：全开 / 32 段；`segments` 只接受六档），
  日志打印 `客户端渲染设置已读取：PAPI=… 探照灯=… 光束精度=… 段`；开关/精度变化立即写文件，下一帧生效。
- 纯客户端，不同步给服务器/其他玩家；删掉文件等于恢复全开 + 32 段。
- **探照灯射程/张角不在这里**：它们在右键面板里按**每盏灯**存**服务端**（数据包写进灯的共享总线，
  客户端只读；默认射程 100、上限 200，见 `SEARCHLIGHT-PANEL.md` §3.1 / `SEARCHLIGHT-BEAM.md` §2.1）。

## 5. 验证

实机（测试服 25566，客户端 26.12.16 + HiOre 26.52.60）见
`../../docs/evidence/2026-12-10-client-render-panel.md`（L 开面板、开关 A/B、改键/持久化/右键面板保留）、
`../../docs/evidence/2026-12-10-client-beam-segments-range.md`（光束精度 16/32/128 切换、默认射程 100、
滑块最大 200、128 段 × 200 格耗时）与 `../../docs/evidence/2026-12-10-panel-lip-row-swap.md`
（选中条淡黄、单灯面板张角/射程对调）。26.12.17 的跨模组切换实机见
`../../docs/evidence/2026-12-10-hiore-mod-switcher.md`。

## 6. HiOre 跨模组切换（26.12.17，D59）

| 项 | 值 |
| :--- | :--- |
| 注册 id | `mcoo_lights:panel`（`HiOreModSwitcher.SCREEN_ID`） |
| 注册时机 | 客户端 init，`SearchlightUi.checkRequirementOrCrash()` 之后调 `HiOreModSwitcher.register()`；无 HiOre 直接跳过，注册异常只记日志 |
| 注册内容 | `HiOreScreenRegistry.Entry("mcoo_lights:panel", LiteralText("Mcoo Lights"), OreIcons.MENU, null, 100, SearchlightUi::available, () -> ClientRenderPanelUi.open())` |
| 抽屉入口 | 标题行最左 `OreIconButton(OreIcons.MENU, 16)` + `setHitPadding(4)`；点击 `host.openModSwitcher(SCREEN_ID)`（`host` 存 `HiOreHost.mount` 返回值）；设置页/关于页共用同一标题行 |
| 只注册主界面 | 右键单灯面板 `SearchlightPanelScreen` **不注册、不改**（灯光交互 UI 逻辑不变） |
| 版本要求 | HiOre **≥ 26.52.57**（`OreModSwitcherDrawer` / `HiOreScreenRegistry` 自该版起；26.52.60 修了抽屉独占输入与开关切换不叠层） |
| 没装 HiOre | 不注册；L 面板打不开（按键放行给原版「进度」），其余功能正常 |
| 抽屉行为 | HiOre 负责：左侧 160 逻辑像素、MODAL 层、当前项 `ACCENT` 强调条、点条目执行 opener、点遮罩/×/Esc 关闭；320 宽的 MLA 面板打开抽屉时左半被遮住属正常设计 |

实现文件：`ui/HiOreModSwitcher.java`（注册）、`ui/ClientRenderPanelScreen.java`（汉堡 + `host`）、
`McooLightsClient.java`（init 调用）。屏幕类仍反射实例化（class 65 vs HiOre class 69，见 §1）。
