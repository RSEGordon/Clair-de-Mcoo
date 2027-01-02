# Clair de Mcoo

**简体中文** · [English](README.en.md)

为 **Minecraft Java 26.2（Fabric + Iris）** 补上体积灯光、激光光学、PBR 反射与 Flashback 回放布光的客户端光影增强模组。适合在游戏里做夜景布光、使用探照灯与编辑回放镜头。

[下载最新版本（6.0.15）](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) · [配置速查](docs/settings.md) · [光照与渲染参考文献](REFERENCE.md) · [反馈问题](https://github.com/RSEGordon/Clair-de-Mcoo/issues)

![棱镜分光、回放布光与激光反射](docs/images/clair-6.jpg)

## 快速开始

| 项目 | 要求 |
| --- | --- |
| 运行环境 | Minecraft Java 26.2、Java 25+、Fabric Loader 0.19.2+ |
| 必需前置 | 适配 26.2 的 Iris、Sodium（仅客户端安装，服务器无需安装） |
| 可选联动 | [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage)（载具特效）、HiOre 2.0（设置面板入口）、Mcoo Lights（探照灯与激光）、Flashback + Vector3（回放布光）、[One Mcoo in Time](https://github.com/RSEGordon/One-Mcoo-in-Time)（HDR 摄影） |

1. 从 [最新发行版](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) 下载以 `+mc26.2.jar` 结尾的运行版（`-sources.jar` 仅供开发）。
2. 退出游戏，将 JAR 放进客户端实例的 `mods/`。升级时移除旧版 Clair 与测试包，保留配置文件及原有 Mcoo Lights / FlyMe 文件。
3. 启动游戏并在 Iris 中启用任意光影包（无需修改光影包；关闭光影后 Clair 会自动停止增强渲染）。

> **从 5.x 升级提示**：自 6.0 起，车灯、轮胎烟尘、尾焰与凝结尾迹已拆分为独立附属 **[Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/releases/latest)**。开车或飞行时想保留原有特效，请同时安装两份 JAR（共用同一面板与原有配置）；仅用灯光与摄影则只需安装本体。

## 核心效果

- **[夜景](docs/world-lights-4.0.3.md)与[烟花](docs/evidence/v4.0.2/fireworks.jpg)（基础安装）**：世界灯光随距离平滑淡出，方块展示实体按模型轮廓发光；烟花光晕与星芒可分别开关；配合 Voxy 支持远景区块灯光。
- **[探照灯](docs/spotlight-color.md)（配合 Mcoo Lights）**：支持[小光束灯、普通光束灯和大摇头灯](docs/images/beam-lamps.jpg)，光锥随灯口尺寸与朝向变化；穿过染色玻璃会染色，照亮墙面时保留纹理，方块与实体均会投下阴影。
- **[驾驶与飞行](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage)（配合 Sillage 与 FlyMe）**：随动大灯、尾灯流光、轮胎烟尘、尾焰与凝结尾迹。

**光影兼容性**：夜间驾驶与光束已在 Iris 1.11.2、Sodium 0.9.1、Complementary Unbound r5.10.1 与 Euphoria Patches 1.11.6 下实测（见 [6.0.3 适配说明](docs/release-6.0.3.md) 与 [载具实机记录](docs/verification-4.0.0.md)）。PBR 光束倒影需要光影包提供法线和反射数据。

## 激光、摄影与回放布光

![实机光路，从左至右为镜面反射、穿过玻璃时的折射、玻璃内的全反射](docs/images/laser-optics.jpg)

- **激光光学**：配合 Mcoo Lights Client 26.12.30 与 [26.46.0 数据包](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases/tag/v26.46.0)，支持镜面反射、斜穿玻璃折射及玻璃内部全反射。详见[调整亮芯、光晕和反射次数](docs/settings.md#激光)。
- **HDR 摄影接口**：摄影模组可通过 [HDR 摄影 API v2](docs/hdr-photography-v2.md) 分别获取场景灯光、光晕与星芒的线性光照层，以及光源与可见度数据，曝光与 Log 编码交由摄影端处理。
- **Flashback 回放布光**：打开回放后，在「窗口 → Clair 光线追踪」勾选「接管 Vector3 灯光渲染」，继续用 Vector3 时间轴控制点光源、面光源与聚光灯，并由 Clair 独立调节阴影、反射、折射与间接光（默认关闭）。详见[支持版本和拍摄设置](docs/vector3.md)。

## 界面与调参

使用 HiOre 2.0 时按 **H** 在模组中心打开 **Clair de Mcoo**（早期 HiOre 26.52.57+ 可通过兼容模组的 **☰** 菜单进入，或在「选项 → 控制 → 按键绑定」设置快捷键；未装 HiOre 时直接编辑 `config/clair_de_mcoo.properties`）。

![Clair 6.0 单装时的设置面板](docs/images/panel-6.jpg)

- **Vision 玻璃主题**：点击右上角「主题」切到 **Vision** 即可[对着实景调灯](docs/images/vision-6.0.13.png)，磨砂仅覆盖面板区域，中央画面保持清晰。
- **多浮窗并排调节**：左栏点分类名切换主面板，点分类右侧 **↗** 弹出独立浮窗以[并排调节多页参数](docs/images/windows-6.0.13.png)；点向下箭头收到底栏，双击主面板标题复位布局。

| 常见场景 | 调整方法 |
| --- | --- |
| 光柱边缘太硬 | 在「体积光束」提高「边缘柔化」，再用「中心聚光」调整亮芯 |
| 保留烟花光晕、去掉星芒 | 在「镜头星芒」关闭烟花星芒，保留「镜头光晕」里的烟花光晕 |
| 夜景灯光多、帧率偏低 | 先点「存为自定义」保存设置，再切至 Med 档或降低光晕分辨率 |
| 找不到「飞行特效 / 地面特效」 | 安装 [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage)，两页会出现在「场景」分组 |

更多参数与排查见 [配置速查](docs/settings.md)。

## 最近更新

- **[6.0.15](docs/release-6.0.15.md)** · Vision 窗口重叠时保持半透明；安装 Sillage 后「关于模组」并排显示双标志。
- **[6.0.14](docs/release-6.0.14.md)** · Flashback 射灯斜照墙面时沿入射方向拉长光斑，减轻连续亮区弧形条纹。
- **[6.0.13](docs/release-6.0.13.md)** · Vision 将性能档位与操作按钮合并至顶部通栏，底栏专用于收起的窗口。
- **[6.0.12](docs/release-6.0.12.md)** · 修复新版 HiOre 下 Vision 鼠标错位与磨砂失效问题。
- **[6.0.11](docs/release-6.0.11.md)** · 新增 Vision 玻璃主题与多浮窗并排调灯。

<details>
<summary>查看 6.0.2 – 6.0.10 历史更新</summary>

- **[6.0.10](docs/release-6.0.10.md)** · 调整 HiOre 模组中心圆标；装上 Sillage 1.1.1 后点击其卡片直接进入「飞行特效」。
- **[6.0.9](docs/release-6.0.9.md)** · 平滑玩家与手持物阴影，修正强光边缘明暗并改进载具车灯光晕着色器兼容性。
- **[6.0.8](docs/release-6.0.8.md)** · Clair 面板与 Flashback Vector3 接管窗口支持独立调节光束与光斑亮度；手持物透明区域透光且投影跟随第三人称握姿。
- **[6.0.7](docs/release-6.0.7.md)** · 左下角新增「模组中心」入口，可直接返回 HiOre 2.0 模组中心。
- **[6.0.6](docs/release-6.0.6.md)** · 修复第三人称动作下望远镜重影。
- **[6.0.4](docs/release-6.0.4.md)** · 修复皮肤第二层透明区域投影遮罩（已验证 3D Skin Layers）；GPU 无法生成遮挡图时回退 CPU 计算。
- **[6.0.3](docs/release-6.0.3.md)** · 宽面光斜射入水支持动态光柱；修正鱼眼与半幅深度错位；普通灯具独立编译光束程序。
- **[6.0.2](docs/release-6.0.2.md)** · 减少棱镜彩色细线，修复面光源微转时玻璃后方变暗，支持固定光束灯复用遮挡图。

</details>

<details>
<summary><strong>开发与构建</strong></summary>

使用 JDK 25 和 Gradle Wrapper，将 `-PmodsDir` 指向包含 26.2 版 Iris、HiOre 与 Mcoo Lights Client 的目录。加入 Flashback 0.43.6 和 Vector3 后会自动编译回放支持并运行 `editorShaderTest`。本体编译无需 FlyMe 和 Sillage。

```powershell
.\gradlew.bat build "-PmodsDir=C:/mods"
```

版本号取自 [VERSION](VERSION)，产物位于 `build/libs/`。缺少任一回放依赖或传入 `-PwithoutEditor` 时，产物带有 `-noeditor` 后缀（不含回放接管）。

[渲染管线](docs/render-pipeline.md) · [HDR 摄影 API v2](docs/hdr-photography-v2.md) · [Java 示例](docs/examples/ClairPhotoBridgeV2.java) · [旧版 v1 接口](docs/hdr-photography-v1.md)

</details>

---

**Mcoo 系列**：[One Mcoo in Time](https://github.com/RSEGordon/One-Mcoo-in-Time) · **Clair de Mcoo** · [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) · [Mcoo Like Jagger](https://github.com/RSEGordon/Mcoo-Like-Jagger)

[GPL-3.0-only](LICENSE) · RSEGordon
