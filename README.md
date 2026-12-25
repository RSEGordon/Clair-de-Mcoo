# Clair de Mcoo

**简体中文** · [English](README.en.md)

Clair de Mcoo 是 **Minecraft Java 26.2** 的客户端光影增强模组。开启 Iris 光影后，探照灯能透过染色玻璃在墙上投出彩色光斑，车灯能随前轮照进弯道，飞机也能在云层上方留下彩色烟迹。

[**下载最新版**](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) · [配置速查](docs/settings.md) · [更新记录](https://github.com/RSEGordon/Clair-de-Mcoo/releases) · [反馈问题](https://github.com/RSEGordon/Clair-de-Mcoo/issues)

![实机画面，从左至右为棱镜分光、S15 过弯时的尾灯流光和云上表演拉烟](docs/images/clair.jpg)

## 安装

需要 **Java 25 或更高版本**、**Fabric Loader 0.19.2 或更高版本**，以及适配 Minecraft 26.2 的 Iris 和 Sodium。只装在客户端，服务器无需安装。

1. 从 [Releases](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) 下载文件名以 `+mc26.2.jar` 结尾的运行版。
2. 退出游戏，把 JAR 放进当前实例的 `mods/`。升级时移除旧版 Clair 和测试包，保留配置、Mcoo Lights 和 FlyMe 原版文件。
3. 启动游戏，在 Iris 中选中并启用光影包。关闭光影后，Clair 会停止增强渲染。无需修改光影包。

## 想看哪种效果？

- **[夜景](docs/world-lights-4.0.3.md)与[烟花](docs/evidence/v4.0.2/fireworks.jpg) · 基础安装即可**。世界灯光随距离淡出，方块展示实体按模型轮廓发光。烟花的光晕和星芒可以分别开关。安装 Voxy 后还能显示远景区块里的灯光。
- **[探照灯](docs/spotlight-color.md) · Mcoo Lights**。支持[小光束灯、普通光束灯和大摇头灯](docs/images/beam-lamps.jpg)，光锥随灯口尺寸和朝向变化。光束穿过染色玻璃会变色，照到墙面仍能看清纹理。方块和经过的人物会在光斑里投下阴影。
- **[驾驶](docs/images/driving.jpg) · Fly Me to the Mcoo（FlyMe）和车包**。透过挡风玻璃能看见前灯，引擎盖仍会遮光。转弯时，尾灯流光和轮胎印沿各自的轨迹延伸。
- **[飞行](docs/evidence/v180-contrail/02_high_alt_volumetric_sunset.png) · FlyMe 和机包**。从起飞到巡航，可以看到着陆灯、航行灯、喷口尾焰和凝结尾迹。表演时想拉出彩烟，还需要支持拉烟接口的 FlyMe 版本。

**光影兼容性**　S15 夜间驾驶实测使用 Iris 1.11.2、Sodium 0.9.1、Complementary Unbound r5.10.1 和 Euphoria Patches 1.11.6。其他光影的测试范围见[实机记录](docs/verification-4.0.0.md)。PBR 光束倒影需要光影包提供法线和反射数据。

## 激光与摄影

![实机光路，从左至右为镜面反射、穿过玻璃时的折射、玻璃内的全反射](docs/images/laser-optics.jpg)

上图使用 Mcoo Lights Client 26.12.30 和 [26.46.0 数据包](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases/tag/v26.46.0)。让激光斜穿玻璃，能看到光线在进出玻璃时各拐一次。想拍右图的折返光路，就让光线从玻璃内部出发，贴着表面斜射。[调整亮芯、光晕和反射次数](docs/settings.md#激光)

摄影模组可以通过 [HDR 摄影接口 v2](docs/hdr-photography-v2.md) 分别获取场景灯光、光晕和星芒的线性光照层，以及光源和可见度数据。曝光和 Log 编码由摄影端处理。

## 在 Flashback 里布光

打开回放，在「窗口 → Clair 光线追踪」勾选「接管 Vector3 灯光渲染」。继续用 Vector3 时间轴调整点光源、面光源和聚光灯。Clair 可单独调整阴影、反射、折射和间接光，默认关闭接管。[支持版本和拍摄设置](docs/vector3.md)

## 调整画面

安装可选的 **HiOre 26.52.57 或更高版本**，即可边看画面边调参数。从 Mcoo Lights 或 FlyMe 面板左上角的 **☰** 选择 **Clair de Mcoo**，也可以在「选项 → 控制 → 按键绑定」中搜索「打开 Clair de Mcoo 面板」并分配按键。默认未绑定。

| 想调整的效果 | 在面板里怎么调 |
| --- | --- |
| 路中央够亮，弯道内侧却看不清 | 在「地面 → 大灯」增大「张角」，或打开「大灯随动」。只想调车灯亮度，也在这里改。 |
| 车底灯照得太宽 | 先在 FlyMe 外观设置里选颜色，再到「地面」调低「车底灯范围」。 |
| 烟花太刺眼 | 在「星芒」关闭「烟花星芒」，保留「光晕」里的「烟花光晕」。 |
| 夜景掉帧 | 先点「存为自定义」保留当前设置，再试 Med 档，或单独调低「光晕 → 分辨率比例」。 |

没有 HiOre 也能用。首次启动后可直接编辑 `config/clair_de_mcoo.properties`，游戏会自动重载。[查看配置键、取值范围与排查步骤 →](docs/settings.md)

<details>
<summary><strong>开发者 · 本地构建与摄影接口</strong></summary>

使用 JDK 25 和仓库自带的 Gradle Wrapper。编译完整源码需要 Iris、Mcoo Lights、FlyMe 和 HiOre 的 26.2 版 JAR。若 [构建脚本](build.gradle) 没有找到它们，可显式指定路径。

```powershell
.\gradlew.bat build "-Piris_jar=C:/mods/iris.jar" "-Pmcoo_lights_jar=C:/mods/mcoo-lights.jar" "-Pflymetothemcoo_jar=C:/mods/flyme.jar" "-Phiore_jar=C:/mods/hiore.jar"
```

版本号取自 [VERSION](VERSION)，产物位于 `build/libs/`。`-sources.jar` 仅供开发使用。

[渲染管线](docs/render-pipeline.md) · [HDR 摄影 API v2](docs/hdr-photography-v2.md) · [Java 示例](docs/examples/ClairPhotoBridgeV2.java) · [旧版 v1 接口](docs/hdr-photography-v1.md)

</details>

[GPL-3.0-only](LICENSE) · RSEGordon
