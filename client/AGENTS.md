# AGENTS.md — Mcoo-Lights-Addition 客户端模组（`client/`）开发约束

> 本目录是 `E:\Harness\Mcoo-Lights-Addition`（灯光数据包）仓库里的**客户端模组子项目**；
> 仓库根 `AGENTS.md` 的通用约束仍然适用，本文件只写客户端部分。
> 单一事实源：功能与契约见 `README.md` 与 `docs/PAPI-OVERRIDE.md`；**客户端版本号 = `client/VERSION`**（独立于数据包，构建时自动读取）。

---

## 1. 定位与技术基线

**定位**：Minecraft Java **26.2 / Fabric** 的**纯客户端**模组，为同一仓库的数据包提供"每个玩家各自正确"的渲染增强。
数据包负责全部可玩内容；本模组只做**客户端渲染覆盖**，服务端不安装、不改协议。

| 项 | 值 |
|---|---|
| 目标游戏版本 | 26.2 |
| Fabric Loader | 0.19.3（`fabric.mod.json` 声明 ≥ 0.19.2） |
| Fabric Loom | 1.19.4 |
| Java | 25（toolchain 锁定） |
| Mappings | 无（26.x 不再混淆） |
| mod id | `mcoo_lights` |
| 包名 | `dev.mcoo.lights` |
| 环境 | `client` |

## 2. 构建与验证

环境（与 Mcoo-Flight-Simulator 相同）：

- JDK 25：`C:\Users\Lenovo\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon`
- Gradle 9.9.1：`E:\Harness\_tools\gradle-9.9.1\bin\gradle.bat`

```powershell
$env:JAVA_HOME = "C:\Users\Lenovo\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon"
& "E:\Harness\_tools\gradle-9.9.1\bin\gradle.bat" -p "E:\Harness\Mcoo-Lights-Addition\client" build --no-daemon --console=plain
```

产物：`client\build\libs\mcoo-lights-client-<VERSION>+mc26.2.jar`（`<VERSION>` 来自 `client/VERSION`，独立于数据包 `VERSION`）。

**完成标准**：构建通过 + 客户端能启动且无 Mixin 报错 + 日志出现 `Mcoo Lights Client 已加载`。
只编译通过不算完成。

## 3. 铁律

### 铁律一：纯客户端，服务端零改动

- `fabric.mod.json` 必须保持 `"environment": "client"`。
- 不注册任何 registry 内容，不发自定义网络包，不要求服务端安装。
- 没装本模组的玩家必须能正常游玩（数据包自己的兜底逻辑照常）。

### 铁律二：只读客户端拿得到的数据

- 可以读：`block_state`、`transformation`（scale/translation/left_rotation）、`brightness`、`view_range`、
  实体位置/朝向/类型、**实体 `CustomName`**（26.12.18 起：探照灯张角/射程的共享总线就是写在
  与灯同格的 0 尺寸 `interaction` 的 `CustomName` 上；它是原版本来就同步的实体元数据，
  且 0 尺寸没有碰撞盒 → 原版不渲染、Jade 指不到）。
- **不能读**：实体 `Tags`、任意自定义 NBT 字段、计分板、storage（都不同步到客户端）。
- 也不要指望服务端"发文件/发自定义包"：纯客户端模组收不到，原版数据包也发不出来；
  跨玩家同步只能借上面这些**已经同步**的字段。
- 识别条件必须能用"方块 + scale"这类稳定特征表达，且与数据包契约文档一致。

### 铁律三：契约变更两边同步

- 数据包侧改灯头几何 / 识别 `block_state` / `scale` / 阈值 → 本项目必须同步改，并升 `client/VERSION`。
- 判定必须走**每帧** `Display.BlockDisplay#blockRenderState()` 路径；不要退回 `getBlockState()`
  （那只在同步数据变化时调用，多人各自视角会失效）。
- 不要为了让功能变简单去要求服务端改协议或加字段。

### 铁律四：不与 MFS 同装

- MFS 目前仍带同名 PAPI 覆盖；两个模组同时装会重复改写同一方法。
- MFS 移除该功能由 MFS 项目负责；**本项目不得修改 MFS 任何文件**。

### 铁律五：版本号

当前版本 `26.12.22+mc26.2`（日期制 `YY.M.D`：26.12.9 = 2026-12-09 客户端首版，26.12.10 = HiOre 版本硬性检查，
26.12.11 = 探照灯光柱方块遮挡，26.12.12 = 玻璃透光 + 染色玻璃染色，26.12.13 = L 键客户端渲染面板，
26.12.14 = 光束精度六档 + 默认射程 100 / 上限 200，26.12.15 = 单灯面板俯仰/张角改分段按钮，
26.12.16 = 选中条改淡黄 + 单灯面板张角/射程对调，26.12.17 = 接入 HiOre 跨模组切换（左上角汉堡 +
`mcoo_lights:panel` 注册）+ 设置/关于页签（齿轮/info 图标，关于页无完成按钮），单灯交互面板不动，
**26.12.18 = 探照灯张角/射程改服务端共享**（读 0 尺寸交互箱 `CustomName` 总线；删除本地
`config/mcoo_lights_beam.txt` 读写与残留清理；面板改值走 trigger + 10 tick 防抖），
**26.12.19 = 单灯面板删掉张角/射程注释行**（八行 320×184 → 六行 320×156，无死代码），
**26.12.20 = 光束亮度全服共享**（第二条 0 尺寸总线 `mcoo_beam_light`；面板第七行「亮度」无极滑条
10–150%；`apexAlpha × 亮度/100`），
**26.12.21 = 25 号改名「光束灯」**（仅 UI 文案：单灯面板标题、L 面板分节/开关、HiOre 提示；
数据包 26.31.0 同时把纸名改成「光束灯」，旧纸名不再转换），
**26.12.22 = 「灯光参数复制器」**（紫水晶碎片铁砧改名；潜行 + 左键复制整灯参数、普通左键覆盖粘贴；
数据包 26.32.0 新增 `airport.dir` 绝对朝向 + `airport.power` 绝对电源 trigger，D65）。
**版本事实源：`client/VERSION`**（`build.gradle` 直接读取，不在 `gradle.properties` 里再写一份）；
客户端版本**独立于数据包**，不再跟随仓库根 `VERSION`；以后改客户端递增这里。

### 铁律六：许可

- 本模组 **GPL-3.0-only**（`client/LICENSE`，Copyright (C) 2026 McooServers）。
- PAPI 规则代码来源为 MIT（见 `NOTICE.md`）；MIT 与 GPL-3.0 兼容，必须保留来源声明。

## 4. 目录

```text
src/main/java/dev/mcoo/lights/
  McooLightsClient.java            入口点、MOD_ID、日志；init 里登记探照灯自建管线
  client/SearchlightCone.java      探照灯客户端锥形光束（3 层锥面 / 剔除盒扩展 / 自建 position_color 管线 + entityTranslucent 回退）；每灯配置的读取入口；光束精度段数（16..128，默认 32）的运行时读取点
  client/BeamConfigStore.java      探照灯每灯射程/张角/亮度：**读服务端两条共享总线**（0 尺寸交互箱 `CustomName`：`mcoo_beam <射程> <张角>` + `mcoo_beam_light <百分比>`，每 20 tick 扫玩家 208 格并**按方块坐标合并**，射程 10..200 / 张角 5..80 / 亮度 10..150，默认 100 格 / 45° / 100%）+ 内存缓存；面板打开 `refreshAt` 即时读、改值 `setLocal` 乐观写
  client/BeamOcclusion.java        探照灯**光柱方块遮挡 + 玻璃透光/染色**：每 4 tick 对 208 格内每盏灯沿锥面 N 个方向（光束精度，默认 32）做 CPU 射线（ClientLevel.clip，COLLIDER）；玻璃/玻璃板（排除遮光玻璃）穿过并记染色，缓存 pos→Sector[N]（长度 + 玻璃交界面 + 每段颜色），只算已加载区块
  client/SearchlightCopyTool.java  「灯光参数复制器」（D65）：紫水晶碎片 + 铁砧改名识别；潜行左键复制整灯六参数、普通左键覆盖粘贴；内存剪贴板、按字段差异发 `/trigger`、动作条反馈；按住左键去抖
  client/IrisCompat.java           Iris 光影兼容：反射 Iris API v0（isShaderPackInUse / isRenderingShadowPass），光影下切原版自发光管线、跳过阴影 pass
  client/RenderSettings.java       客户端渲染设置（L 键面板）：PAPI灯 / 探照灯 / 光束精度六档，存 config/mcoo_lights_render.txt；关 = 未启用模组效果
  client/McooLightsKeys.java       原版 KeyMapping：自定义分类 Mcoo Lights + 默认 L 的「打开客户端渲染面板」（不依赖 Fabric API）
  ui/SearchlightUi.java            面板入口：HiOre 是否可用、交互箱尺寸识别、反射打开屏幕
  ui/PanelTheme.java               两个面板共用主题：OreTokens.DARK.derive() + ACCENT_LIP 淡黄 0xFFFFE08A（选中段下唇 / PRIMARY 按钮下唇）
  ui/SearchlightPanelScreen.java   HiOre 控制面板（低层 widget：电源行 / 转向并排 / 俯仰 7 档分段按钮 / 张角 4 档分段按钮 / 射程 10..200 滑条 / **亮度 10..150% 无极滑条** / 完成；**320×180 七行**网格对齐，26.12.19 起删掉张角/射程注释行）；张角/射程走 `/trigger airport.fov` + `airport.range`（先 fov 后 range），亮度走 `/trigger airport.beamlight`；两条通道各自 10 tick 防抖、都是全服共享
  ui/ClientRenderPanelUi.java      L 键面板入口：HiOre 可用性 + 反射实例化；返回 boolean 给按键层决定是否放行
  ui/ClientRenderPanelScreen.java  客户端渲染面板（320×250：标题行 汉堡 + 模组名；下一行 OreTabs「⚙ 设置/ⓘ 关于」；设置页 = 客户端渲染两个并排 OreToggle / 探照灯光束精度六档 / 完成；关于页 = 版本/简介/GPL-3.0/致谢/作者/Copyright，无完成按钮；FitPolicy.CONTAIN）
  ui/PanelIcons.java               页签图标：IconRegistry 注册 8×8 `mcoo_lights:gear` / `mcoo_lights:info`（HiOre 内置没有齿轮/info）
  ui/HiOreModSwitcher.java         跨模组切换注册：HiOreScreenRegistry 注册 `mcoo_lights:panel`（opener = L 面板），没装 HiOre 跳过
  mixin/PapiDisplayMixin.java      PAPI 每帧着色覆盖（RenderSettings.papi 关时直接不介入）
  mixin/PapiBlockDisplayAccessor.java  读取相邻灯头缓存状态（防递归）
  mixin/DisplayEntityRenderStateMixin.java  给展示实体渲染状态挂光束参数
  mixin/DisplayRendererExtractMixin.java    提取灯罩 → BeamState
  mixin/DisplaySubmitMixin.java             DisplayRenderer#submit → 提交锥形光束（RenderSettings.searchlight 关时不画）
  mixin/DisplayCullingMixin.java            扩大灯罩剔除盒（世界坐标；关探照灯时不扩）
  mixin/RenderTypeInvoker.java              @Invoker 打开包私有 RenderType.create
  mixin/RenderPipelinesInvoker.java         @Invoker 打开包私有 RenderPipelines.register（管线必须登记才有 program）
  mixin/OptionsMixin.java                   Options.load() HEAD 把本模组 KeyMapping 并进 keyMappings（可改键/存档，不依赖 Fabric API）
  mixin/KeyboardHandlerMixin.java           KeyboardHandler.keyPress HEAD 拦截 L：面板打开成功才 cancel（避开与「进度」同键）
  mixin/SearchlightPanelMixin.java          MultiPlayerGameMode.interact → 右键探照灯开面板（潜行放行）
  mixin/SearchlightCopyMixin.java           MultiPlayerGameMode.attack → 「灯光参数复制器」潜行复制 / 普通左键粘贴；命中灯则取消攻击包，按住去抖
  mixin/MinecraftTickMixin.java             Minecraft#tick TAIL → BeamConfigStore.tick + BeamOcclusion.tick + SearchlightCopyTool.tick（不依赖 Fabric API 的 tick 钩子）
src/main/resources/
  fabric.mod.json
  mcoo_lights.mixins.json
  assets/mcoo_lights/lang/{en_us,zh_cn}.json   按键名/分类翻译
  assets/mcoo_lights/shaders/core/searchlight_beam.{vsh,fsh}   自建无雾 shader（等价原版 position_color）
docs/PAPI-OVERRIDE.md              PAPI 识别与判定契约（与数据包对齐）
docs/SEARCHLIGHT-BEAM.md           探照灯光束契约（识别字段 / 开关 / 方向 / 长度 / 管线）
docs/SEARCHLIGHT-COPY.md           「灯光参数复制器」契约（工具 / 手势 / 六字段 / trigger 协议 / 剪贴板 / 限制）
docs/SEARCHLIGHT-PANEL.md          探照灯 HiOre 控制面板契约（入口 / 动作 id / trigger 协议 / 行顺序 / 选中条颜色 / 复用）
docs/CLIENT-SETTINGS-PANEL.md      L 键客户端渲染面板契约（按键 / 布局 / 开关+光束精度语义 / 持久化 / 复用）
```

**可选依赖 HiOre**（Java 25，LGPL-3.0）：`client/build.gradle` 用 `compileOnly` 引它（默认取客户端
mods 目录的 `hiore-*.jar`，可用 `-Phiore_jar=<path>` 覆盖）；`fabric.mod.json` 用 `suggests` 声明
（面板需要 **≥ 26.52.57**，用到 `OreBox` / `OreSurface` / `OreToggle`）。**没装 HiOre**：`SearchlightUi`
跳过面板，右键走数据包原生交互；L 键面板也打不开，按键放行给原版（L 仍是「进度」），模组其余功能照常；
**装了但版本 < 26.52.57**：客户端启动阶段直接抛 `IllegalStateException` 终止并提示更新
（旧版没有 `OreBox`，静默跳过只会表现为"右键没反应"，见 `SearchlightUi.checkRequirementOrCrash`）。
屏幕类只能**反射**实例化——本模组编译到 class 65，HiOre 是 class 69，直接 `new` 会在类加载
阶段出问题；新加 UI 代码照此办理。**面板用低层 widget API**（`SceneModel` 公开构造器 + `OreBox` +
`OreButton.style().width(...)`），不要用 `SceneBuilder` 的 `row()` 放动作按钮（宽度会塌成 0）。
