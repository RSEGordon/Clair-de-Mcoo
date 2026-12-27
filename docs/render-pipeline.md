# 渲染代码导航

从 `src/main/java/dev/mcoo/irisaddon` 进入。`IrisStageHooks` 是 Mixin 入口，处理世界渲染标志、阴影跳过、诊断探针、重载和销毁。`FinalPassPipeline.render` 是实际绘制顺序，`FrameContext` 集中管理各收集器的启动、帧切换和重置。队列在渲染线程上复用，不复制整帧数据。

## 6.0 扩展接口

Clair 通过 Fabric 的 `clair:extension` 入口加载 [ClairExtension](../src/main/java/dev/mcoo/irisaddon/ClairExtension.java)。扩展先参与配置读取和预设切换，只有 Iris 渲染路径会请求 [ClairRenderExtension](../src/main/java/dev/mcoo/irisaddon/ClairRenderExtension.java)。关闭世界或重建光影管线时，扩展要释放自己的 GPU 资源和跨帧状态。保留的渲染器实例在下次绘制时重新初始化。

面板从 `clair:panel` 获取 [ClairPanelExtension](../src/main/java/dev/mcoo/irisaddon/ui/ClairPanelExtension.java) 提供的页面、SVG 标识和控件绑定。HiOre 控件由本体创建，扩展无需另注册启动入口。可参考 [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/tree/main/src/main/java/dev/mcoo/sillage) 的实现。

## 一帧里哪些数据还在用？

下列载具绘制步骤仅在载入附属并检测到 FlyMe 后执行。

1. 烟花粒子提取早于 `beginLevelRendering`。`FrameContext.begin()` 重置瞬时光源时要保留 `FireworkLights`，翼尖尾迹和地面痕迹也有独立寿命。
2. 最终合成前先恢复遗漏的探照灯，按需更新管线共享的 `GpuVoxelGrid`。光束、尾迹、喷焰、点光源和 Bloom 使用同一个网格。
3. 地面烟尘先快照散射光源，轮胎印先于光束绘制。HDR v1 光束捕获只包围光束阶段；v2 在此开始，在 Bloom 之后结束。光束阶段结束才清空候选。
4. 接着画尾迹、烟尘、灯罩。灯罩网格还要进入 Bloom 的发光遮罩，不能在灯罩绘制成功后清空。
5. 世界光源和烟花在点光源绘制前提交。尾焰、点光源、Bloom 各自的候选在最后一个使用者结束时清理。管线调用 `renderCandidates`；保留给独立调用方的 `render` 自行清理。
6. `finally` 结束 HDR 帧并恢复 clip control。`PassTimings.mark(1..9)` 的对应关系用于对比历史性能日志。

### 密集烟花

`FireworkLights` 为每帧保留最多 16 次爆闪和 1536 颗火花。`SparkBudget` 优先保留寿命前半段的火花，再按亮度和粒子自身的稳定权重选择。这样先出现的烟花拖尾不会挤掉下一发的彩色火花。预算用尽时仍保留原版火花粒子。烟花在世界灯筛选之后追加，不占用载具、展示实体与世界灯的 4096 个常规名额。

回归时开启 Ultra、AsyncParticles GPU 加速和 Particle Core，在夜空中相隔 11 tick 生成带拖尾的红色、蓝色大型球状烟花。第二发开始后 12 tick 同时检测两种 `FIREWORK` 来源，分别检查 HDR 场景光与星芒层。再用四发多色同时爆炸对照光晕、星芒和双关状态。只测试 `/particle firework` 无法覆盖拖尾挤占名额的情况。

## 改功能从哪里开始

- 光束二次光路：`OpticalRayTracer` 负责 CPU 追踪、预算、缓存和打包数据；`optics/RayMath` 是数学计算；`DynamicOpticalRayPass` 保留原入口，负责上传、绘制和合成。
- 新点光源：从 `IrisPointLightCollector.PointLight` 的来源工厂开始。检查 `kind()`、`sourceId`、光晕与星芒开关，以及只订阅摄影层的情况。
- 着色器：`src/main/resources/assets/clair_de_mcoo/shaders/`。`graphics/ShaderSource` 按类路径加载内置源码；改动源码后需重新构建并重启客户端。
- 配置：`config/ConfigValues` 解析旧文件格式，`IrisAddonConfig` 分组应用、限制范围和写回。缺省值与恢复默认共用读取路径。
- 摄影：[v1](hdr-photography-v1.md) 和 [v2](hdr-photography-v2.md) 的入口类留在原包，调用方可能用全限定名反射查找。

## 多射灯二次光路

`MirrorTiles` 在支持光束倒影的光影包上为至少 6 盏候选灯共享一张 16×16 像素分块的占用图，跳过不可能贡献倒影的区域。保留 `volume.fsh` 逐像素判据。少量灯、HDR 场景捕获或占用图不可用时仍走全屏路径。修改 `volume.fsh` 的镜面判据时需要同步检查 `mirror_tiles.fsh`，分块条件必须更宽松。

`OpticalRaySampling.dense` 只统计实际产生光段的灯（含缓存回放）。至少 6 盏且累计达到 4096 段时进入密集模式；低于 4 盏或 3072 段时退出，避免临界值附近反复切换。主光束、遮挡贴图、光线数量和反弹上限不随此模式改变。

密集模式下，若画面短边至少 720 像素，二次光路与光斑按每边 1/3 绘制，沿用深度引导的四点合成。`beam.opticalRays=256` 或 HDR 场景捕获帧仍用每边 1/2。离屏纹理始终按半尺寸分配；切换只调整视口。`optics/composite.fsh` 中深度采样仍覆盖全屏，光照采样限制在有效视口内。

性能对比时固定机位、分辨率和材质，在玻璃墙前布置两排各 8 盏灯。等区块和缓存预热后对照 `[PASSES]` 的 `beams=CPU/GPU`（微秒）及 `[BENCH]` 的 `dynSegs`、`dynSplats` 和 `halfTarget`（实际绘制尺寸）。分别关闭 `optics.beamMirror`、反射与折射可以区分倒影与二次光路的耗时。

## 回归检查

`gradlew build` 包含 `microRayTest`，覆盖旧配置、HDR 光源分类、体素求交、光学采样与 PBR。轮胎滑移、加力过渡与凝结尾迹条件由附属的 `vehicleTest` 验证。这些测试均不创建 OpenGL 上下文。

游戏内按同一视角对比：切换光影和世界后检查 HUD 与残影；用玻璃、玩家和实体模型遮挡探照灯；检查刹车印、尾迹和烟尘；组合切换烟花光晕和星芒并测试 AsyncParticles GPU；检查 Voxy 远灯与近距离灯芯；分别订阅 HDR v1 和 v2，在屏幕星芒关闭时验证摄影层。诊断开关为 `-Dmcoo.iris.probe=true` 和 `-Dmcoo.irisaddon.benchLog=true`。
