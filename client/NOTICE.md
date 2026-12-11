# NOTICE

本模组自身源码：**GPL-3.0-only**（见 `LICENSE`），Copyright (C) 2026 **McooServers**。

## 代码来源

PAPI 灯头客户端着色覆盖的**识别与判定规则**取自：

- 项目：**Mcoo Flight Simulator**（`E:\Harness\Mcoo-Flight-Simulator`，客户端）
- 版本：`26.4.0+mc26.2`
- 文件：`client/src/main/java/dev/betterelytra/mixin/PapiDisplayMixin.java`、
  `client/src/main/java/dev/betterelytra/mixin/PapiBlockDisplayAccessor.java`
- 许可：MIT（同作者 RSDPolarbear）

复制到本项目时只做了两件事：

1. 包名改为 `dev.mcoo.lights.mixin`；
2. 补充注释与文档，不改识别条件、阈值、scale 判据或四灯头排序算法。

MFS 侧的 PAPI 功能由 MFS 项目自行决定何时移除；**本项目没有修改 MFS 的任何文件**。

## 依赖

- Minecraft 26.2（Mojang）
- Fabric Loader（FabricMC，Apache-2.0）
- 不内嵌任何第三方 jar；不依赖 HiOre、ModMenu、FlightAssistant 或 Do a Barrel Roll。

## 数据包

灯本身来自 **Mcoo-Lights-Addition** 数据包（`E:\Harness\Mcoo-Lights-Addition`）。
本项目只做客户端渲染，不包含任何数据包内容。
