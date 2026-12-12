# Round 3 验收记录：HiOre 实时可视化配置面板

- **版本**：`1.3.0+mc26.2`（`VERSION` = `1.3.0`）
- **基线**：Round 2B 验收通过版本 `1fa554e`（`v1.2.0`）
- **测试目录**：仓库根 `run/`（隔离 Loom 客户端，**未修改用户日常 `.minecraft`**）
- **测试日期**：2026-12-12

## 1. 构建

```powershell
$env:JAVA_HOME = "C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon"
$env:GRADLE_USER_HOME = "<repo>/.gradle-user"
.\gradlew.bat clean build --no-daemon --console=plain --no-watch-fs
```

结果：`BUILD SUCCESSFUL`。

产物：

- `build/libs/mcoo-light-iris-addon-1.3.0+mc26.2.jar`
- `build/libs/mcoo-light-iris-addon-1.3.0+mc26.2-sources.jar`

用 `javap -verbose` 核对：

- `dev.mcoo.irisaddon.ui.IrisAddonPanelScreen`：`major version: 65`（Java 21，符合 `release 21`）
- `dev.mcoo.irisaddon.ui.IrisAddonModSwitcher`：`major version: 65`
- HiOre 26.53.62 的 `dev.hiore.*` 是 class 69（Java 25），仅作为 `compileOnly` 编译输入，不进入 class 输出。

## 2. 实现要点

### 2.1 可选检测与反射隔离

- `ui/HiOreBridge`：只使用 Fabric Loader 元数据检测 `hiore` 与版本 `>= 26.52.57`，**不引用任何 `dev.hiore.*` 类型**。
- `ui/IrisAddonPanelUi`：`Class.forName("dev.mcoo.irisaddon.ui.IrisAddonPanelScreen")` + `getConstructor().newInstance()`，再 `Minecraft.getInstance().setScreenAndShow((Screen) screen)`。
- `ui/IrisAddonModSwitcher`：唯一直接引用 `HiOreScreenRegistry` / `LiteralText` / `OreIcons` 的注册类；由 `McooLightIrisAddon#onInitializeClient()` 在 `HiOreBridge.available()` 为 true 时**反射调用**。
- `IrisAddonPanelScreen` / `IrisAddonTheme` / `IrisAddonPanelIcons`：直接引用 HiOre 控件，只由上面的反射路径加载。
- `fabric.mod.json` 的 `depends` 仍只有 `fabricloader` / `minecraft` / `java`；HiOre 仅出现在 `suggests`（`>=26.52.57`）。
- 注册参数：`SCREEN_ID = "mcoo_light_iris_addon:panel"`、标题 `Mcoo Light Iris`、图标 `OreIcons.MENU`、`priority = 110`、打开回调 `IrisAddonPanelUi::open`。

### 2.2 按键绑定

- 新增常驻 `mcoo_light_iris_addon.client.mixins.json`：
  - `OptionsMixin` 在 `Options.load()` HEAD 把本模组 `KeyMapping` 追加进 `keyMappings`；
  - `KeyboardHandlerMixin` 在 `KeyboardHandler.keyPress` HEAD 匹配按键，只有面板成功打开才取消事件。
- 默认键位为 `InputConstants.UNKNOWN`（未绑定），不与 `L` / `K` / `R` / `I` 冲突。
- 语言键：`key.mcoo_light_iris_addon.open_panel`、`key.category.mcoo_light_iris_addon.client`；提供 `zh_cn.json` 与 `en_us.json`。
- 实机验证时只在 `run/options.txt` 临时把该键绑定到 `F8`，用于自动打开面板；这**不是**模组默认值。测试完成后未修改用户日常按键。

### 2.3 面板

- `400×300` 逻辑尺寸，`FitPolicy.CONTAIN`，根容器由 11 参数包私有 `SceneModel` 构造器反射创建；失败时回退公开 `320×200` token。
- 标题行：`OreIcons.MENU` 汉堡按钮 + `Mcoo Light Iris` + Iris 状态（`Iris 光影运行中` / `光影未开启` / `Iris 未安装`）。
- 四页签（`OreTabs`，`EQUAL`，显式 `contentWidth`）：光束 / 光晕 / 飞机 / 关于，使用 4 个自定义 8×8 图标。
- 控件全部为低层 widget API（`OreBox` / `OreToggle` / `OreSegmentedControl` / `OreSlider` / `OreButton` / `OreLabel`），每行显式设置标签/控件宽度，无 0 宽按钮。
- 所有值实时写 `IrisAddonConfig` 的 `volatile` 字段；`完成` / `Esc` / `removed()` 保存 properties；`恢复默认` 调用 `resetDefaults()` 后立即保存并刷新全部控件（开关、滑块、分段按钮、数值标签）。
- `isPauseScreen()` 返回 false，面板打开时世界继续实时渲染，便于观察滑条/开关的即时变化。

## 3. 实机测试环境

隔离 `run/mods/` 内容：

| 模组 | 版本 |
|---|---|
| Minecraft | 26.2 |
| Fabric Loader | 0.19.3 |
| Iris | 1.11.2+mc26.2 |
| Sodium | 0.9.1+mc26.2 |
| Fabric API | 0.160.0+26.2 |
| HiOre | 26.53.62+26.2 |
| mcoo-lights-client | 26.12.22+mc26.2（官方原版，未修改） |
| flymetothemcoo | 26.35.67+26.2（官方原版，未修改） |
| Mcoo Light Iris Addon | 1.3.0+mc26.2（Gradle 开发类路径） |

Shaderpack：`ComplementaryUnbound_r5.10.1.zip`，`enableShaders=true`。

## 4. UI 截图自查

4 张截图均由游戏原生 F2 生成，**拍摄时未按 F1 隐藏 UI**，再逐张 `read_image` 目视检查。原始窗口为 `854×480`。

| 文件 | 尺寸 / 字节 | SHA-256 | 自查结果 |
|---|---|---:|---|
| `docs/evidence/addon-r3/01_panel_beam_tab.png` | 854×480 / 62162 | `60F33160FB58236D6E5A59B16A5EBBA8F9200E6B6068B029E18BED5112460C7C` | 左上角汉堡按钮、标题/状态、4 页签完整；8 行光束控件无重叠；中文正常；背景左侧可见实时光束亮部。 |
| `docs/evidence/addon-r3/02_panel_bloom_tab.png` | 854×480 / 62135 | `643B083819C0D9769A6353C285E8392300FDD92EA2A48A8A30DF06BD481C4854` | 光晕页 6 行 + 分辨率分段完整；说明行未截断；页签选中态正确。 |
| `docs/evidence/addon-r3/03_panel_flyme_tab.png` | 854×480 / 60766 | `6DF3A7CFC9853582333936009E20C69E93B1985805460B54D17078E32685895C` | 飞机页 4 行 + “已检测到 Fly Me to the Mcoo”说明完整；无重叠。 |
| `docs/evidence/addon-r3/04_panel_hamburger_switcher.png` | 854×480 / 58167 | `4880D064CCAF5ADEA4C72434D1669934F895A95DE301448CF6893A4FBD174743` | 汉堡抽屉展开，清晰可见 `Fly Me to the Mcoo`、`Mcoo Lights`、`Mcoo Light Iris` 三项；当前项 `Mcoo Light Iris` 有强调条。 |

补充：`05_no_hiore_title.png`（854×480）为无 HiOre 启动到主菜单的现场截图。

截图结论：**未发现文字截断、控件重叠、越界或中文乱码**。`400×300` 面板在 854×480 下等比缩放到约 `320×240`，仍可读；在另一轮将客户端窗口放大到约 1920×1080（客户区 1905×1042）后重新打开面板，确认居中完整、页签/滑条/按钮无越界。

## 5. 实时调参与 GL 稳定性

在实机面板中执行：

1. 光束页 `GPU DDA` → `CPU 2D`，栅格 `64` → `128`：界面选中态立即变化，无崩溃。
2. 光晕页分辨率 `0.50` → `1.00`：日志出现 `Bloom GPU 资源已按需分配：mask=854x480 ...（scale=1.0）`，旧目标被释放并重建，无 GL 错误。
3. 点击 `恢复默认`：日志写出配置保存；properties 恢复 `beam.occlusionMode=gpu`、`beam.gridSize=64`、`bloom.resolutionScale=0.5`，界面控件同步回到默认值。
4. `Esc` 关闭：日志 `附加模组配置已保存`，HiOre host 正常 detached/unmounted。

整个测试窗口内未出现本模组相关的 `NoSuchMethodError`、`NoClassDefFoundError`、`Exception` 或 `GL 错误`。开发环境离线账号的 401（玩家属性 / Realms）与 Iris 的 `BIOME_ICE_CAVES` 警告是既有环境噪声，与本轮 UI 无关。

## 6. 无 HiOre 启动验证

步骤：

1. 关闭所有测试 Java 进程。
2. 将 `run/mods/hiore-26.53.62+26.2.jar` 临时移出到 `.probe/`。
3. 使用 `-Pdev_mods=false` 启动，避免 `stageDevMods` 把 HiOre 重新复制回 `run/mods/`；不传 `mcoo_quickplay`，等待进入主菜单。
4. 检查 `run/logs/latest.log`。
5. 关闭客户端并把 HiOre jar 立即移回 `run/mods/`（已确认恢复）。

结果：

- 成功到达主菜单（见 `docs/evidence/addon-r3/05_no_hiore_title.png`）。
- 本模组日志：`未检测到 HiOre：配置面板与跨模组切换按钮已跳过（渲染功能不受影响）`。
- 本模组仍正常初始化：`Mcoo Light Iris Addon 已加载：iris=true mcoo_lights=true flymetothemcoo=true hiore=false`。
- 全日志检索 `NoClassDefFoundError` / `ClassNotFoundException` / Mixin apply 失败：**0 命中**。
- `fabric.mod.json` 未把 HiOre 写入 `depends`；无 HiOre 时 UI 类不会被加载，渲染路径照常可用。

## 7. 清理

- 所有测试 Java 进程已在最终构建前退出。
- `run/mods/` 的 HiOre jar 已恢复。
- 不提交 `run/`、`build/`、`.gradle/`、`.gradle-user/`、`.probe/`。
- 最终 `clean build` 与本地 commit 见交付汇报。
