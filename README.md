# Clair de Mcoo

**简体中文** · [English](README.en.md)

Clair de Mcoo 为 **Minecraft Java 26.2** 的 Iris 光影补上灯光与镜头效果。它适合想在游戏里做布光、拍摄夜景、使用探照灯和编辑回放镜头的玩家。

[下载最新版本（6.0.15）](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) · [配置速查](docs/settings.md) · [光照与渲染参考文献](REFERENCE.md) · [反馈问题](https://github.com/RSEGordon/Clair-de-Mcoo/issues)

![棱镜分光、回放布光与激光反射](docs/images/clair-6.jpg)

## 30 秒开始

Clair 只装在客户端。准备 Java 25 或更高版本、Fabric Loader 0.19.2 或更高版本，以及适配 Minecraft 26.2 的 Iris 和 Sodium。

1. 从[最新发行版](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest)下载文件名以 `+mc26.2.jar` 结尾的运行版。
2. 退出游戏，把 JAR 放进当前实例的 `mods/`。升级时移除旧版 Clair 和测试包，保留配置文件。
3. 启动游戏，在 Iris 中启用光影包。关闭光影后，Clair 会停止增强渲染。服务器无需安装。

想保留车灯、轮胎烟尘、尾焰和凝结尾迹，请再安装 [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/releases/latest)。

## 从 5.x 升级

**开车或飞行时想保留原来的效果，请同时安装 [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/releases/latest)。** 从 6.0 起，车灯、轮胎烟尘、尾焰和凝结尾迹由这个附属提供。两份 JAR 共用一个面板和原有配置。只用灯光与摄影的玩家下载 Clair 即可。

## 安装细节

需要 **Java 25 或更高版本**、**Fabric Loader 0.19.2 或更高版本**，以及适配 Minecraft 26.2 的 Iris 和 Sodium。只装在客户端，服务器无需安装。

1. 在 [最新发行版](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) 下载文件名以 `+mc26.2.jar` 结尾的运行版。
2. 退出游戏，把 JAR 放进当前实例的 `mods/`。升级时移除旧版 Clair 和测试包，保留配置、Mcoo Lights 和 FlyMe 原版文件。
3. 启动游戏，在 Iris 中选中并启用光影包。关闭光影后，Clair 会停止增强渲染。无需修改光影包。

## 想看哪种效果？

- **[夜景](docs/world-lights-4.0.3.md)与[烟花](docs/evidence/v4.0.2/fireworks.jpg) · 基础安装即可**。世界灯光随距离淡出，方块展示实体按模型轮廓发光。烟花的光晕和星芒可以分别开关。安装 Voxy 后还能显示远景区块里的灯光。
- **[探照灯](docs/spotlight-color.md) · Mcoo Lights**。支持[小光束灯、普通光束灯和大摇头灯](docs/images/beam-lamps.jpg)，光锥随灯口尺寸和朝向变化。光束穿过染色玻璃会变色，照到墙面仍能看清纹理。方块和经过的人物会在光斑里投下阴影。
- **[驾驶与飞行](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) · Clair de Mcoo: Sillage**。配合 Fly Me to the Mcoo 和相应的载具包，体验随动大灯、尾灯流光、轮胎烟尘和凝结尾迹。

**光影兼容性**　S15 夜间驾驶实测使用 Iris 1.11.2、Sodium 0.9.1、Complementary Unbound r5.10.1 和 Euphoria Patches 1.11.6。新一轮光束测试见[6.0.3 适配说明](docs/release-6.0.3.md)，另有[载具实机记录](docs/verification-4.0.0.md)。PBR 光束倒影需要光影包提供法线和反射数据。

## 激光与摄影

![实机光路，从左至右为镜面反射、穿过玻璃时的折射、玻璃内的全反射](docs/images/laser-optics.jpg)

上图使用 Mcoo Lights Client 26.12.30 和 [26.46.0 数据包](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases/tag/v26.46.0)。让激光斜穿玻璃，能看到光线在进出玻璃时各拐一次。想拍右图的折返光路，就让光线从玻璃内部出发，贴着表面斜射。[调整亮芯、光晕和反射次数](docs/settings.md#激光)

摄影模组可以通过 [HDR 摄影接口 v2](docs/hdr-photography-v2.md) 分别获取场景灯光、光晕和星芒的线性光照层，以及光源和可见度数据。曝光和 Log 编码由摄影端处理。

## 在 Flashback 里布光

打开回放，在「窗口 → Clair 光线追踪」勾选「接管 Vector3 灯光渲染」。继续用 Vector3 时间轴调整点光源、面光源和聚光灯。Clair 可单独调整阴影、反射、折射和间接光，默认关闭接管。[支持版本和拍摄设置](docs/vector3.md)

## 调整画面

使用 HiOre 2.0 时，按 **H** 在模组中心打开 **Clair de Mcoo**。左侧选择分类，右侧滚动调整参数。右上角的四宫格打开「模组中心」，旁边的 **×** 保存并退出整个设置面板。浮窗上的 **×** 只关闭该浮窗。

面板默认跟随模组中心配色。点右上角「主题」切到 **Vision**，就能[对着游戏实景调灯](docs/images/vision-6.0.13.png)。面板随鼠标反向移动，边缘的高光跟随指针。磨砂只覆盖面板，中央实景保持清晰。在主菜单打开设置时，中央会显示样灯。

**点名称切页，点 ↗ 弹出。** 左侧的浅色磨砂底跟随右侧主面板。把鼠标移到另一分类上，点右端的 ↗，就能[并排调整两页参数](docs/images/windows-6.0.13.png)。可以同时打开多个调试浮窗。再次点 ↗ 会找回原窗。

想把浮窗放回右侧，直接点击左栏的分类名称，也可以点浮窗标题栏的「移回主面板」或双击标题。点向下箭头收起窗口，点下方的圆形图标还原。× 只关闭这一扇浮窗，已调参数保留。

Vision 顶栏从左到右排列性能档位、主题、恢复默认、存为自定义、完成、模组中心和退出。左右卡片放在顶栏下方，底部留给收起的窗口。双击主面板标题可将各窗移回默认位置。Clair 会记住 Vision，切换性能档位也会保留这个主题。点顶栏的「主题」退出 Vision，下次打开时恢复跟随 HiOre。

![Clair 6.0 单装时的设置面板](docs/images/panel-6.jpg)

| 场景 | 调整方法 |
| --- | --- |
| 光柱边缘太硬 | 在「体积光束」提高「边缘柔化」，再用「中心聚光」调整亮芯 |
| 想保留烟花光晕，去掉星芒 | 在「镜头星芒」关闭烟花星芒，保留「镜头光晕」里的烟花光晕 |
| 夜景灯光多，帧率偏低 | 点「存为自定义」保留当前设置，再试 Med 档或降低光晕分辨率 |
| 找不到「飞行特效」和「地面特效」 | 安装 [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage)。两页会出现在「场景」分组中 |

早期 HiOre（26.52.57+）可从兼容模组的 **☰** 菜单进入。也可以在「选项 → 控制 → 按键绑定」给「打开 Clair de Mcoo 面板」分配快捷键。

没有 HiOre 时，直接编辑 `config/clair_de_mcoo.properties`。本体会保留未安装附属的配置键。[查看配置与常见问题](docs/settings.md)

<details>
<summary><strong>开发者 · 本地构建与摄影接口</strong></summary>

使用 JDK 25 和 Gradle Wrapper。将 `-PmodsDir` 指向包含 26.2 版 Iris、HiOre 和 Mcoo Lights Client 的目录。加入 Flashback 0.43.6 和 Vector3 后，构建会包含回放支持并运行 `editorShaderTest`。本体编译无需 FlyMe 和 Sillage。

```powershell
.\gradlew.bat build "-PmodsDir=C:/mods"
```

版本号取自 [VERSION](VERSION)，产物位于 `build/libs/`。缺少任一回放依赖或传入 `-PwithoutEditor` 时，文件名和模组版本会带有 `-noeditor`，该包不含回放接管功能。`-sources.jar` 仅供开发使用。

[渲染管线](docs/render-pipeline.md) · [HDR 摄影 API v2](docs/hdr-photography-v2.md) · [Java 示例](docs/examples/ClairPhotoBridgeV2.java) · [旧版 v1 接口](docs/hdr-photography-v1.md)

</details>

[GPL-3.0-only](LICENSE) · RSEGordon

## 最近更新

**[6.0.15 更新说明](docs/release-6.0.15.md)** · Vision 窗口重叠时仍保持半透明。安装 Sillage 后，「关于模组」会并排显示 Clair 和 Sillage 的标志。
**[6.0.14 更新说明](docs/release-6.0.14.md)** · Flashback 中，射灯斜照墙面时会沿入射方向拉长光斑，减轻连续亮区里的弧形条纹。
**[6.0.13 更新说明](docs/release-6.0.13.md)** · Vision 将性能档位和操作按钮合并到顶部通栏，右上角可打开模组中心或退出设置，底部留给收起的窗口。
**[6.0.12 更新说明](docs/release-6.0.12.md)** · 修复新版 HiOre 下 Vision 面板的鼠标错位和磨砂失效问题。直接点击向下箭头即可收起窗口，面板背后的场景恢复局部模糊。
**[6.0.11 更新说明](docs/release-6.0.11.md)** · 新增 Vision 玻璃主题。把不同分类弹成独立浮窗，边看游戏实景边调灯。列表边缘会渐隐，提示还有内容可滚动。
**[6.0.10 更新说明](docs/release-6.0.10.md)** · 调整 HiOre 模组中心的圆标大小。装上 Sillage 1.1.1 后，点击它的卡片就能直接进入「飞行特效」。
**[6.0.9 更新说明](docs/release-6.0.9.md)** · 玩家和手持物投到墙上的影子更平滑。修正强光下的边缘明暗，改进载具车灯光晕的着色器兼容性。
**[6.0.8 更新说明](docs/release-6.0.8.md)** · Clair 面板和 Flashback 的 Vector3 接管窗口都能单独调节光束与光斑亮度。手持物的透明区域可以透光，投影跟随第三人称握姿。
**[6.0.7 更新说明](docs/release-6.0.7.md)** · 左下角的「切换模组」下方新增「模组中心」。使用 HiOre 2.0 时，可以从 Clair 面板直接返回模组中心。
**[6.0.6 更新说明](docs/release-6.0.6.md)** · 修复第三人称动作下望远镜的重影。开启实体遮挡时，镜筒跟着手抬起，贴眼后的投影也与画面保持一致。
**[6.0.4 更新说明](docs/release-6.0.4.md)** · 修复光束扫过玩家时皮肤第二层透明区域留下的遮罩。已验证 3D Skin Layers 的近景立体模型和远景平面模型。GPU 无法生成遮挡图时，灯具会改用 CPU 计算。
**[6.0.3 更新说明](docs/release-6.0.3.md)** · 宽面光斜射入水时，可以看到随回放时间变化的光柱。修正部分光影中灯光与鱼眼画面、半幅深度错位的问题。普通灯具单独编译光束程序，保留原有采样精度。
**[6.0.2 更新说明](docs/release-6.0.2.md)** · 减少棱镜出射光里的彩色细线，修复面光源微转时玻璃后方突然变暗的问题。多盏固定光束灯可以复用遮挡图，灯头移出画面后，照进镜头的光仍参与计算。
