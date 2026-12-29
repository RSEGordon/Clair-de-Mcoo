# Clair de Mcoo 6.0.6

**Minecraft Java 26.2 · Fabric 客户端**

## 修复第三人称举起望远镜时的重影

使用 FA+ Player 等第三人称动作资源包时，如果同时开启光束的实体遮挡，望远镜抬到眼前后，画面里可能多出一截亮色镜筒。侧面近景尤其明显。

此前，绘制玩家和计算光束投影时会分别求取姿势，两次得到的头部和手臂位置可能不同。现在同一帧内按玩家、左右手分别记录望远镜的位置和朝向，抬手到贴眼的整个过程都复用这份姿势。无需关闭动作资源包或实体投影。

## 验证与安装

在 Minecraft 26.2、Fabric Loader 0.19.3、EMF 3.3.16 和 FA+ Player 1.1 下，使用同一段 Flashback 录像对照 6.0.5 和 6.0.6。检查了抬手、贴眼、停留时的近景和墙上的投影，也复测了关闭玩家动作资源包的情况。

退出游戏，用附件 `clair-de-mcoo-6.0.6+mc26.2.jar` 替换旧版 Clair。原有配置可以保留。本版包含 [6.0.5 的光束遮挡性能改进](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/docs/release-6.0.5.md)。

[完整改动](https://github.com/RSEGordon/Clair-de-Mcoo/compare/v6.0.5...v6.0.6) · [English](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.6/README.en.md)
