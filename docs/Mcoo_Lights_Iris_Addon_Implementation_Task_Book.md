# Mcoo Lights — Iris 渲染增强附加模块任务书

**任务性质：** 在现有 Mcoo Lights 客户端模组中增加 Iris 专用渲染路径  
**目标版本：** Minecraft 26.2 / Fabric Loader 0.19.3 / Java 25 / Iris 1.11.2 / Sodium 0.9.1  
**目标光影：** Complementary Reimagined、Photon、Iteration T、Iteration RP  
**核心功能：** Iris 管线内的探照灯光束 + Block Display 屏幕空间 Bloom  
**开发仓库：** [RSDPolarbear/Mcoo-Lights-Addition](https://github.com/RSDPolarbear/Mcoo-Lights-Addition)

---

## 1. 项目目标与边界

本任务不是为 Complementary、Photon 或 Iteration 分别编写兼容补丁，而是：

> **只针对 Iris 做一套独立的客户端渲染增强层。光束和发光对象由模组自己的 GPU Pass 渲染，再接入 Iris 当前 Shaderpack 的渲染流程。**

Iris 负责提供 Shaderpack 生命周期、渲染阶段和场景资源接入；模组负责自己的几何、Emission Mask、模糊和合成。

### 必须实现

1. **Searchlight Beam**
   - 保留现有探照灯识别、Transformation 方向、锥形几何、方块遮挡和玻璃染色。
   - Iris 开启 Shaderpack 时，不再把光束交给普通 `SubmitNodeCollector + RenderType` 路径。
   - 收集光束数据，在 Iris 管线合适阶段通过独立 GPU Pass 绘制。
   - 光束应有柔和边缘、轴向衰减、正确深度遮挡，并尽可能与当前 Shaderpack 的场景色彩、雾色和 HDR 范围协调。

2. **Display Entity Bloom**
   - 对指定 `BlockDisplay` 根据 `brightnessOverride` 产生不同强度的镜头光晕。
   - 生成独立 Emission Mask，执行多级模糊，再合成回 Iris 场景。
   - 保留原对象正常渲染；Bloom 只增加屏幕空间辉光，不改变对象本身的原始材质和亮度。
   - 正确处理深度遮挡，不能隔墙发光。

3. **Iris 可选兼容**
   - 未安装 Iris 时，现有 Mcoo 客户端功能保持原样。
   - 不要求服务器安装新模组，不修改数据包和网络协议。
   - Iris 相关 Mixin 必须在 Iris 存在时才加载。

### 明确不做

- 不修改 Complementary、Photon、Iteration 等 Shaderpack 文件。
- 不针对每个 Shaderpack 写独立的 `gbuffers_*` 适配分支。
- 不依赖某个 Shaderpack 独有的 Lightning、Emissive 或 Bloom 程序。
- 不修改 Minecraft 光照引擎，不产生真实方块光照或天空光传播。
- 第一阶段不做完整体积光 Ray Marching，不把任务扩展成真实光照模拟。
- 第一阶段 Bloom 目标是 `BlockDisplay`，不是所有原版 `BlockEntity`。注意：`BlockDisplay` 是 Display Entity，不是 Minecraft 的 BlockEntity。

---

## 2. 当前项目基础：先复用，不重写

现有仓库已经包含可复用的探照灯系统。开发前先阅读以下文件，不要另起一套探照灯识别和遮挡算法。

### 主仓库

- [Mcoo-Lights-Addition](https://github.com/RSDPolarbear/Mcoo-Lights-Addition)
- [当前 Releases](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases)
- [客户端子项目 README](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/blob/main/client/README.md)

### 必须阅读的现有代码

| 文件 | 当前职责 | 本任务要求 |
|---|---|---|
| `client/src/main/java/dev/mcoo/lights/client/SearchlightCone.java` | 探照灯识别、Transformation 方向、三层锥面几何、提交光束 | 保留几何与参数计算；增加 Iris 专用收集/绘制路径 |
| `client/src/main/java/dev/mcoo/lights/client/BeamOcclusion.java` | 方块遮挡、玻璃穿透和染色 | 继续复用，不重写 |
| `client/src/main/java/dev/mcoo/lights/client/IrisCompat.java` | 反射读取 Iris 状态、判断 Shaderpack 和 Shadow Pass | 扩展为 Iris 接入层，不再只做 RenderType 回退 |
| `client/src/main/java/dev/mcoo/lights/mixin/DisplayEntityRenderStateMixin.java` | 给 Display 渲染状态挂载自定义数据 | 扩展 Beam/Bloom 候选数据 |
| `client/src/main/java/dev/mcoo/lights/mixin/DisplayRendererExtractMixin.java` | Display Entity Extract 阶段提取探照灯信息 | 在此识别符合条件的 Bloom 候选 |
| `client/src/main/java/dev/mcoo/lights/mixin/DisplaySubmitMixin.java` | Display Renderer Submit 阶段追加光束 | Iris 开启时改为登记候选，不直接提交不受 Shaderpack 识别的自定义 RenderType |
| `client/build.gradle` | 客户端 Gradle 工程 | 增加可选 Iris 编译/运行依赖和测试运行配置 |
| `client/src/main/resources/mcoo_lights.mixins.json` | 现有 Mixin 配置 | Iris Mixin 独立配置、条件加载 |

现有 `SearchlightCone` 已使用 `brightnessOverride` 判断灯罩开关，方向来自 Display Transformation 的局部 `-Z`，光束几何和 `BeamOcclusion` 的扇区射线共用分段数。不要破坏这些既有契约。

---

## 3. 参考仓库与可借鉴内容

### A. BlockOfSky：Iris 管线接入的主要参考

- [BlockOfSky 项目主页](https://hotpad100c.github.io/BlockOfSky/#bsl)
- [BlockOfSky GitHub](https://github.com/hotpad100c/BlockOfSky)
- [1.0.0 Release](https://github.com/hotpad100c/BlockOfSky/releases/tag/1.0.0)

重点阅读：

| 文件 | 值得研究的内容 |
|---|---|
| [`IrisAccess.java`](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/iris/IrisAccess.java) | Iris API 状态、当前 Pipeline、RenderTarget/colortex、Shadow Depth 访问 |
| [`IrisRenderingPipelineMixin.java`](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/mixin/client/iris/IrisRenderingPipelineMixin.java) | Iris 渲染阶段注入点 |
| [`CommonTransformerMixin.java`](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/mixin/client/iris/CommonTransformerMixin.java) | Iris Shader AST 转换时机；仅作为了解 Iris 内部机制的参考 |
| [`ShaderSkyHoles.java`](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/ShaderSkyHoles.java) | Off-screen Texture、深度复制、RenderPass、屏幕空间合成 |
| [`SkyPipelines.java`](https://github.com/hotpad100c/BlockOfSky/blob/main/src/client/java/ml/mypals/sky/client/SkyPipelines.java) | 自定义 RenderPipeline、BindGroup、Sampler、深度状态 |

**重要限制：** BlockOfSky 1.0.0 的 `gradle.properties` 指向 Minecraft 26.3、Fabric Loader 0.19.5、Fabric API 0.162.0+26.3。当前项目目标是 Minecraft 26.2，因此它是源码架构参考，不能直接把 `sky-1.0.0.jar` 当作 26.2 依赖，也不能不经核对直接复制 26.3 API。

BlockOfSky 的 `IrisAccess.compiledAsIs()` / `runAsIs()` 会绕过 Iris 对自定义 RenderPipeline 的 Shaderpack Override，执行模组自己的 Pipeline。**这不等于自动使用 Shaderpack 自己的材质、雾效或体积光程序。** 本任务必须正确理解这一点：自定义 Pass 需要自己处理场景深度、颜色空间和可获得的雾参数，不能把“能画进 Iris framebuffer”误认为“已经经过 Shaderpack 的全部光照流程”。

BlockOfSky 对 `beginHand`、`beginTranslucents`、`finalizeLevelRendering` 的注入只作为阶段研究起点。必须对照本项目实际使用的 Iris 1.11.2 源码确认准确时机，不能照抄方法名和注入位置。

### B. Ryan's Rendering Kit：GPU 绘制实现参考

- [ryansrenderingkit](https://github.com/hotpad100c/ryansrenderingkit)
- [`RyansRenderingKitRenderTypes.java`](https://github.com/hotpad100c/ryansrenderingkit/blob/MultiVersion/src/main/java/ml/mypals/ryansrenderingkit/render/renderTypes/RyansRenderingKitRenderTypes.java)
- [`PipelineBufferedDrawer.java`](https://github.com/hotpad100c/ryansrenderingkit/blob/MultiVersion/src/main/java/ml/mypals/ryansrenderingkit/era/pipeline/PipelineBufferedDrawer.java)

重点借鉴：
- 自定义 RenderPipeline 的构建、拓扑、Blend、DepthStencil 配置。
- Vertex Buffer / Index Buffer 的生命周期管理。
- RenderPass 绘制、DynamicTransforms 和相机矩阵处理。
- 不写深度、关闭 Cull、透明混合等管线状态的配置方式。

该仓库的 MIT License 允许按许可要求复用代码；若直接复制，保留版权和许可证声明。

### C. Selective Rendering：实体提交和顶点处理参考

- [selective-rendering](https://github.com/hotpad100c/selective-rendering)
- [架构文档](https://github.com/hotpad100c/selective-rendering/blob/main/docs/architecture.md)

重点研究：
- `TranslucentSubmitForwarder`
- `SelectiveSubmitNodeCollector`
- `AlphaVertexConsumer`
- 方块实体/实体提交路径的转发和顶点颜色处理。

该仓库使用 CC BY-NC 4.0。**本任务只参考其架构和思路，不直接复制其代码到 Mcoo 项目。**

---

## 4. 总体技术架构

```text
Minecraft DisplayRenderer
        │
        ├── Extract 阶段
        │     ├── BeamCandidate
        │     └── BloomCandidate
        │
        └── Submit 阶段
              ├── Iris 未启用：保持现有 Mcoo 渲染路径
              │
              └── Iris Shaderpack 启用
                    │
                    ▼
              Iris Integration Layer
                    │
                    ├── 识别当前 Iris Pipeline
                    ├── 获取当前帧可用 Color / Depth 资源
                    ├── 识别 Shadow Pass
                    └── 在合适阶段执行自定义 RenderPass
                          │
                          ├── Beam Pass
                          │     └── SearchlightCone 几何 + BeamOcclusion
                          │
                          └── Bloom Pass
                                ├── Emission Mask
                                ├── Downsample
                                ├── Multi-scale Blur
                                └── Depth-aware Composite
```

建议在 `client/src/main/java/dev/mcoo/lights/client/iris/` 下建立独立实现：

- `IrisCompat`：Iris 状态检测和公共入口。
- `IrisPipelineAccess`：当前 Pipeline、Color/Depth 资源访问。
- `IrisStageHooks`：Iris 阶段注入与调用调度。
- `IrisBeamRenderer`：光束 GPU Pass。
- `IrisBloomRenderer`：Bloom 总调度。
- `EmissionMaskRenderer`：发光对象遮罩绘制。
- `BloomBlurPass`：降采样和多级模糊。
- `BloomCompositePass`：深度感知合成。
- `IrisRenderTargets`：自有 GPU Texture / Buffer 的创建、复用、销毁。

Iris 相关 Mixin 放入独立的 Mixin 配置，并通过 Mixin Plugin / `@Pseudo` / `require = 0` 等方式确保 Iris 缺席时不会加载 Iris 类。不要让基础客户端模组硬依赖 Iris。

---

## 5. 功能一：Iris Searchlight Beam

### 5.1 复用现有数据

继续使用：
- `SearchlightCone.extract()` 得到灯罩位置、方向、开关状态。
- Display Transformation 局部 `-Z` 作为光束方向。
- 现有射程、张角、亮度参数。
- `BeamOcclusion` 的扇区长度、玻璃交界面和玻璃染色。
- 现有光束分段数配置。

### 5.2 Iris 开启时的渲染方式

不要再把自定义 `mcoo_lights:pipeline/searchlight_beam` 直接通过普通 SubmitNodeCollector 提交给 Iris，让 Iris 尝试寻找 Shaderpack Override。

改为：

1. Display Submit 阶段只收集本帧 `BeamCandidate`。
2. 在确认后的 Iris 主场景阶段，构建/更新光束顶点数据。
3. 使用模组自己的 RenderPipeline 和 RenderPass 绘制到 Iris 当前有效的场景目标。
4. 绑定当前场景 Depth，使用 Minecraft 26.2 的 Reverse-Z 规则。
5. 跳过 Shadow Pass，避免光束被错误写入阴影贴图。
6. 不在每帧重复创建 GPU Buffer；缓存并在参数变化时更新。

### 5.3 光束 Shader 目标

- 中心亮、边缘柔和衰减。
- 沿光束轴向逐渐衰减。
- 支持现有玻璃染色结果。
- 读取场景深度，避免光束穿过不透明遮挡物。
- 尽可能使用当前 Iris 阶段可获得的场景雾色/雾参数。
- 使用与当前场景目标匹配的颜色空间和 HDR 范围。

**第一阶段不要求完整体积散射 Ray Marching。** 先把几何光束、深度、颜色和雾化衰减做好。不能为了“看起来像体积光”而引入大量额外采样。

### 5.4 不允许的实现

- 不把 `RenderTypes.lightning()` 或 `dragonRays()` 当作最终通用方案。
- 不依赖 Photon 的 `gbuffers_lightning`。
- 不依赖 Complementary 对 `entity_translucent_emissive` 的特殊 Bloom 行为。
- 不为 Iteration T / RP 编写专用 Shaderpack 文件补丁。

---

## 6. 功能二：Block Display Emission Mask + Bloom

### 6.1 对象范围

第一阶段只处理 `Display.BlockDisplay` / `BlockDisplayEntityRenderState`。

不是所有 BlockEntity。后续如需支持箱子、信标等真正的 BlockEntity，再增加独立候选适配器。

### 6.2 亮度来源

读取 `BlockDisplayEntityRenderState.brightnessOverride()`，通过 `Brightness.unpack()` 解析：

- `block()`：方块光照分量。
- `sky()`：天空光照分量。
- 未设置亮度覆盖（负值）默认不进入 Bloom 候选。

建议初始映射：

```text
L = max(blockBrightness, skyBrightness) / 15.0
intensity = strength * pow(max(0, (L - threshold) / (1 - threshold)), gamma)
```

其中：
- `threshold`：Bloom 起始阈值，可配置。
- `strength`：总强度。
- `gamma`：亮度响应曲线。
- `L`：0–1 的亮度归一化值。

不要把 `brightnessOverride` 简化成“15 才发光”。不同亮度必须产生可见的强度差异。`block` 和 `sky` 两个分量应保留，默认可以使用较高者，也可为后续配置分别保留控制入口。

### 6.3 Emission Mask

为符合条件的 Block Display 生成独立遮罩：

- 遮罩颜色尽可能继承原 Block Display 的方块模型材质/纹理颜色。
- 强度由 brightness 映射决定。
- 保留对象实际模型轮廓，不允许用整个 Display 包围盒代替模型轮廓。
- 使用对象真实 Transformation。
- 使用场景深度进行遮挡测试。
- 原对象正常渲染，不因 Bloom 而改变原始材质、Alpha 或亮度。

实现前先检查 26.2 `DisplayRenderer` 的实际 Extract/Submit 结构，选择可复用原始模型几何的路径。优先复用原始 BlockState/BakedModel 的几何提交；不要为了生成 Mask 而手写一套只适用于立方体的几何。

### 6.4 Blur 与 Composite

推荐使用低分辨率多级模糊：

```text
Emission Mask
      │
      ▼
Downsample (1/2 或 1/4)
      │
      ▼
Kawase / Gaussian Blur
      │
      ├── 小半径：紧贴发光体的柔光
      ├── 中半径：常规 Bloom
      └── 大半径：弱扩散光晕
      │
      ▼
Depth-aware Composite
      │
      ▼
Iris 当前场景颜色目标
```

要求：
- 使用 Ping-Pong Texture，避免读写同一纹理。
- Blur 半径和强度可配置。
- 根据实际 GPU 格式选择 HDR/浮点目标；不能默认所有 Shaderpack 都使用同一种 Color Attachment 格式。
- 合成时避免过曝、色带和明显方框边缘。
- 深度感知处理，避免光晕从墙后泄漏到前景。
- 没有 Bloom 候选时跳过 Mask/Blur/Composite，避免空场景额外消耗 GPU。

### 6.5 默认配置项

先提供配置文件，不要求第一阶段制作复杂 GUI：

| 配置 | 建议初始值 | 说明 |
|---|---:|---|
| `bloom.enabled` | `true` | 总开关 |
| `bloom.minBrightness` | `8` | 最低亮度阈值，范围 0–15 |
| `bloom.strength` | `1.0` | 总强度 |
| `bloom.radius` | `1.0` | 模糊半径倍率 |
| `bloom.gamma` | `1.5` | 亮度响应曲线 |
| `bloom.resolutionScale` | `0.5` | Mask/Blur 分辨率比例 |
| `beam.enabled` | `true` | Iris 光束 Pass 开关 |

以上是可调初始值，不应写死在 Shader 中。

---

## 7. Iris 接入要求

1. 以当前目标版本 Iris 1.11.2 的源码为准，检查 `IrisRenderingPipeline`、RenderTargets、Sampler、Shadow Pass 和阶段调用。
2. 建立一个独立的 `IrisStageHooks`，不要让 `SearchlightCone` 或 `BloomRenderer` 直接散落 Mixin 注入。
3. 通过 Iris API 判断 Shaderpack 是否启用；需要内部资源时，将 Accessor/Mixin 限制在 Iris 适配包。
4. 在合适阶段执行：
   - Beam Pass：不透明场景已经有深度、透明物体尚未覆盖之前，优先验证该阶段。
   - Bloom Composite：在 Shaderpack 最终色调映射/最终输出之前，优先验证该阶段。
5. **不要默认 `colortex0` 永远是当前主颜色目标。** 检查当前 Iris Pipeline 的 RenderTarget/Attachment 使用方式，选择实际可读写的目标；无法确认时，先做 RenderTarget 探针和日志，不要盲写。
6. 自定义 Pipeline 需要正确登记/编译，并确认 Iris Override 是否被绕过。对照 BlockOfSky 的 `compiledAsIs()`，但必须验证其在 Iris 1.11.2 的实际行为。
7. 所有 Pass 必须正确处理 Resize、Shaderpack Reload、世界切换和客户端退出时的 GPU 资源释放。
8. 不要在 Shadow Pass 绘制主场景光束或 Bloom。

---

## 8. 开发环境与沙箱运行 Minecraft

### 8.1 版本基线

当前仓库 `client/` 是独立 Gradle 子项目，目标 Minecraft 26.2。已知构建配置：

- Minecraft：`26.2`
- Fabric Loader：`0.19.3`
- Java Toolchain：`25`
- Fabric Loom：`1.19.4`
- Java 编译目标：`release 21`
- Iris 测试版本：`1.11.2+mc26.2`
- Sodium 测试版本：`0.9.1+mc26.2`

不要为了开发方便升级 Minecraft、Loader、Loom 或 Java 版本。需要 Iris 内部 API 时，以 1.11.2 的源码和实际运行环境为准。

### 8.2 在仓库内运行独立测试客户端

Windows PowerShell：

```powershell
cd <仓库路径>\client

java -version
.\gradlew.bat --version

.\gradlew.bat clean build
.\gradlew.bat runClient
```

Linux：

```bash
cd <repo-path>/client

java -version
./gradlew --version

./gradlew clean build
./gradlew runClient
```

要求：

- Gradle 使用 JDK 25。
- `runClient` 使用独立运行目录（建议明确设置为 `client/run`），不要直接覆盖用户日常 `.minecraft`。
- 首次启动允许 Loom 下载 Minecraft、Libraries 和 Assets。
- Iris/Sodium 作为开发运行时依赖加入 `modLocalRuntime` / 对应 Loom Runtime 配置；不要把 Iris 设为基础模组的强制依赖。
- 将本机 Shaderpack ZIP 放入 `client/run/shaderpacks/`，在游戏内通过 Iris 视频设置选择。
- 如使用本机已有 Iris/Sodium JAR，先检查版本与目标 MC 26.2 一致，再通过 Gradle 参数或本地运行配置加载。

此前记录的本机测试实例路径为：

```text
E:\RSEGordon\MC\.minecraft\versions\26.2-Fabric 0.19.3\
```

其 `mods` 目录可作为 Iris/Sodium 版本核对来源，但**开发验证优先使用 `client/run` 隔离目录**。不要未经确认就把构建产物覆盖到日常实例。

### 8.3 Shaderpack 测试

至少验证：

1. Iris 未启用 Shaderpack（原有非 Iris 路径）。
2. Complementary Reimagined。
3. Photon。
4. Iteration T。
5. Iteration RP。

测试时使用同一测试世界、同一位置、同一组灯具和 Block Display，避免因场景变化误判。

### 8.4 截图方法

优先使用 Minecraft 原生截图：

1. 进入测试世界并等待场景渲染稳定。
2. 选择对应 Shaderpack。
3. 调整到固定机位。
4. 按 `F2`。
5. 等待游戏提示截图已保存。
6. 从 `client/run/screenshots/` 取出 PNG。

建议截图命名：

```text
screenshots/
  00_no_shader_baseline.png
  01_complementary_beam_bloom.png
  02_photon_beam_bloom.png
  03_iteration_t_beam_bloom.png
  04_iteration_rp_beam_bloom.png
  10_brightness_04.png
  11_brightness_08.png
  12_brightness_10.png
  13_brightness_12.png
  14_brightness_15.png
  20_occlusion_wall.png
  21_occlusion_glass.png
  22_occlusion_tinted_glass.png
```

如需自动化截图，可以通过桌面自动化向 Minecraft 窗口发送 `F2`，但必须确认截图文件实际生成。不能用渲染示意图、合成图或编辑过的图片冒充游戏实测截图。

### 8.5 沙箱没有图形桌面时

`runClient` 需要可用的图形环境和 OpenGL Context。若当前 Codex/CI 沙箱没有桌面会话、GPU 或可用 OpenGL：

- 仍然执行 `.\gradlew.bat clean build` / `./gradlew build`。
- 尝试运行 `runClient`，记录真实错误。
- 不得把“编译成功”写成“游戏内渲染通过”。
- 不得伪造截图。
- 将视觉验证标记为 `BLOCKED: no graphical/OpenGL session`，并提供 `latest.log` / Crash Report。
- 后续在有桌面和 GPU 的本机测试实例中完成 F2 截图。

日志位置：

```text
client/run/logs/latest.log
client/run/crash-reports/
```

如果 `runClient` 实际使用了其他 `runDir`，以 Gradle 配置中的目录为准。

---

## 9. 验收标准

### 9.1 光束

- Iris 关闭时，原有 Mcoo 光束表现不退化。
- Iris 开启时，Complementary、Photon、Iteration T、Iteration RP 均能看到光束。
- 日志中不出现 `Missing program mcoo_lights:pipeline/searchlight_beam in override list`。
- 光束方向、射程、张角、玻璃染色和遮挡结果与无光影模式一致。
- 光束不穿过不透明墙体，不参与 Shadow Pass。
- 光束边缘柔和，亮度和颜色与当前场景协调。

### 9.2 Block Display Bloom

- `brightnessOverride` 不同的 Display 产生不同 Bloom 强度。
- 原对象的原始颜色和材质不被改写。
- Bloom 轮廓跟随真实 Block Display 模型，而不是整个实体包围盒。
- 对象被不透明墙体完全遮挡时，不应在墙后留下可见 Bloom。
- 玻璃附近的光晕过渡自然，不出现明显方框、黑边或严重漏光。
- 没有发光候选时不运行不必要的 Blur Pass。

### 9.3 兼容与稳定性

- Iris 不存在时，游戏正常启动，原有功能正常。
- Iris Shaderpack 开关、切换和 Reload 后不崩溃。
- 世界切换、窗口尺寸变化、退出游戏时无 GPU 资源泄漏。
- 不修改服务器数据包，不改变客户端/服务端协议。
- 所有五种测试环境都有真实截图或明确的阻塞说明。

---

## 10. 推荐开发顺序

### Phase 0 — 现状基线
- 阅读现有代码与 Iris 1.11.2 源码。
- 在 `client/run` 成功启动现有客户端。
- 保存无光影和四种光影的基线截图。
- 确认当前 `IrisCompat` 的回退行为。

### Phase 1 — Iris 自定义 Pass 验证
- 建立独立 Iris Mixin 配置和 `IrisStageHooks`。
- 获取当前 Pipeline、Color/Depth 资源。
- 绘制一个可识别的测试几何体/色块。
- 在四种 Shaderpack 下确认 Pass 的时机、深度和颜色目标正确。
- 这一阶段未通过，不要开始堆叠 Beam/Bloom 业务代码。

### Phase 2 — Searchlight Beam
- 将现有 BeamCandidate 接入 Iris Pass。
- 复用 SearchlightCone 几何和 BeamOcclusion。
- 验证 Reverse-Z、深度遮挡、玻璃染色、雾色和 HDR 合成。

### Phase 3 — Display Bloom
- 从 Display Extract 阶段收集亮度与 Transformation。
- 生成真实模型轮廓的 Emission Mask。
- 实现 Downsample、Multi-scale Blur、Depth-aware Composite。
- 验证 brightness 4/8/10/12/15 的强度差异。

### Phase 4 — 稳定性和交付
- 完成五种环境截图。
- 检查 Shaderpack Reload、Resize、World Unload 和无 Iris 启动。
- 完成性能检查、日志清理和 README 更新。

---

## 11. 最终交付物

1. 修改后的 `client/` 源码。
2. 可成功构建的客户端 JAR。
3. Iris 适配层、Beam Pass、Bloom Pass 的实现说明。
4. `client/run/logs/latest.log` 或关键测试日志。
5. 五种渲染环境的实际游戏截图。
6. brightness 梯度和遮挡测试截图。
7. 未通过项目的明确原因，不得把未实测项目标为通过。

**执行原则：先证明 Iris 自定义 Pass 能在多个 Shaderpack 下稳定运行，再实现光束和 Bloom。不要先写一大套 Shader，最后才发现 Pass 根本没有进入正确的 Iris 渲染阶段。**
