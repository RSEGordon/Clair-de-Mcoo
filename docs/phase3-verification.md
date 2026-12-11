# Phase 3 验收报告：Iris Block Display 多级 HDR Bloom（Emission Mask → 3 级模糊 → Screen Composite）

- 日期：2026-12-12
- 客户端版本：`26.12.23+mc26.2`（`client/VERSION`）
- 环境：Minecraft 26.2 / Fabric Loader 0.19.3 / Iris 1.11.2 / Sodium 0.9.1 /
  Fabric API 0.160.0 / JDK 25 / NVIDIA RTX 4070 / 854×480（原生 F2）
- 截图条件：`-Dmcoo.iris.probe=false`（未传 `-Pmcoo_probe`），F1 隐藏 HUD；
  4 款光影：Complementary Unbound r5.10.1、Photon v1.3b、Iteration T 3.2.0、Iteration RP Alpha 0.8.9

---

## 1. 结论

Phase 3 在 Iris 光影链路里补齐了 **Block Display 的 HDR 光晕（Bloom）**，与 Phase 2 的
探照灯真体积光锥叠在同一帧、互不抢占：

1. **真实模型几何，不用包围盒**：从 26.2 `BlockModelRenderState` 读取真实
   `BlockStateModelPart` / `BakedQuad`（Sodium 0.9.1 FRAPI 下改读 `MeshView`），
   保留真实顶点、UV、tint、`transformation`，栅栏 / 灯笼 / 火把 / 楼梯 / 末地烛等
   非立方体轮廓逐像素跟随；玻璃后自然透光，不透明墙后 0% 漏光。
2. **Emission Mask → 3 级 HDR Ping-Pong Blur → Screen Composite**：半分辨率
   RGBA16F Mask + `depthtex1` 软遮挡，3 级可分离 9-tap Gaussian（L0/L1/L2 = 全/半/四分之一），
   权重 `0.32 / 0.40 / 0.28`、软肩 `(1 - exp(-hdr)) * 0.74`，Screen Blend 写回 Iris
   当前场景的最终颜色目标；软肩上限保证背景至少保留 26% 自身颜色，不糊成死白。
3. **零侵入、零空转**：不采样、不改写原 Block Display 材质；没有发光候选时整帧
   跳过 Mask/Blur/Composite，零额外 GPU 调用；没有 Iris 时独立 Mixin 配置整体不应用，
   不产生 `ClassNotFoundException` / `NoClassDefFoundError`。
4. **验收**：12 张原生 F2 截图（`00~04`、`10~14`、`20~21`）全部通过；4 款光影
   零真实 `Missing program`、零 `glError`、Shadow Pass 跳过；K 键切光影、维度切换、
   窗口 Resize、空场景跳过、无 Iris 启动均实测通过。

---

## 2. 数据流与架构

```text
Display.BlockDisplay（每帧 extract）
  └─ brightnessOverride ──► IrisBloomCollector.intensityFor()      连续亮度曲线
        │
        ▼  final pass 之后（onAfterFinalPass）
BlockDisplayRenderer#submitInner HEAD（BlockDisplaySubmitMixin）
  └─ BlockModelRenderState：真实 modelParts / BakedQuad
     或 Sodium FRAPI mesh：MeshView / QuadView（反射）
     × PoseStack（实体位置/朝向/Display transformation）
     × BlockModelRenderState.transformation
        │  顶点流：pos(3) + uv(2) + tint(3) + intensity(1)
        ▼
EmissionMaskRenderer   → RGBA16F Mask（0.5×，depthtex1 遮挡，hdrGain=5.0）
        ▼
BloomBlurPass          → L0 / L1 / L2（可分离 9-tap，Ping-Pong）
        ▼
BloomCompositePass     → mainRenderTarget 颜色纹理（Screen Blend，软肩 0.74）
```

### 2.1 MC 26.2 真实模型几何提取

26.2 的 Block Display 仍走
`DisplayRenderer#submit → BlockDisplayRenderer#submitInner → BlockModelRenderState#submit`。
真正的几何在 `BlockModelRenderState` 的私有字段里：`modelParts`（`BlockStateModelPart` 列表）、
`transformation`、以及 Sodium FRAPI 运行期使用的 `mesh`。本模组**只读**这三个字段：

- `BlockModelRenderStateAccessor` 用 `@Accessor` 打开 `modelParts` / `transformation`；
  运行期再用反射兜底读取同名字段与 `mesh`（防止 Accessor 被其它 Mixin 替换时拿不到）。
- 注入点选在 `BlockDisplayRenderer#submitInner` **HEAD**：此时 `PoseStack` 已含实体位置、
  朝向与 Display transformation，但还没乘 `BlockModelRenderState.transformation`
  （原版在 `submitModel` 内部才乘）；本模组按原版顺序补乘，顶点与屏幕原模型逐像素对齐。
  若注入 `DisplayRenderer#submit` TAIL，PoseStack 已经 pop，拿不到正确矩阵。
- **两条几何路径**：
  - 无 Sodium / 未走 FRAPI：遍历 `modelParts`，按 `Direction`（含 `null` 无朝向面）取
    `BakedQuad`，读 4 个 local position、4 个 packed UV、`tintIndex`、`tintLayers`；
  - Sodium 0.9.1 FRAPI：`BlockModelRenderState.mesh` 是 `MutableMeshImpl`，
    `modelParts` 被置空；通过反射读 `MeshView` 的 `QuadView`（位置/UV/tintIndex），
    再乘 submit 阶段 PoseStack。
- 每个顶点写 9 个 float（pos 3 + uv 2 + tint 3 + intensity 1），按帧登记；
  同一 `renderState` 每帧只登记一次（`IdentityHashMap`），避免 Iris 多 pass 重复叠光。
- 只有 `specialRenderer`、没有静态 quad 的模型（箱子/床等）自然得到 0 个三角形并被跳过；
  原 Block Display 的提交路径、材质、颜色、alpha、亮度 100% 不变。

### 2.2 连续亮度响应

`Display.RenderState#brightnessOverride()` 打包 `block` / `sky` 两路光照：

```text
effective = max(block, sky)
effective < bloom.minBrightness            → 0（不进入候选）
L         = effective / 15
threshold = max(0, (minBrightness - 0.5) / 15)
norm      = clamp((L - threshold) / (1 - threshold), 0, 1)
intensity = bloom.strength * pow(norm, bloom.gamma)
```

`threshold` 减 0.5 让 `effective == minBrightness` 时仍有非零的柔和光晕；默认
`minBrightness=8` 下亮度 4 的灯罩不产生光晕（见 `10_brightness_04.png`）。
候选只在「Iris 光影开启 + 非 Shadow Pass + `bloom.enabled` + 强度 > 0」时收集。

### 2.3 Emission Mask（`EmissionMaskRenderer`）

- 分辨率 = 当前画面 × `bloom.resolutionScale`（默认 0.5；854×480 → **427×240**），
  颜色 **RGBA16F**，另带 **DEPTH_COMPONENT24** 本地深度，按需分配；
- 片元采样**真实方块图集**：`tex.rgb * tint * intensity * hdrGain(5.0)`；
  `tex.a < 0.1` 直接 discard，保留栅栏/灯笼/火把/自定义模型的镂空轮廓；
- 遮挡采样 Iris `depthtex1`（不透明深度，兜底 `depthtex0`），用逆投影把场景深度与
  当前片元都反投影成视图空间线性距离：

  ```glsl
  if (fragLinearZ > sceneLinearZ + 0.10) discard;   // 0.10 格容差
  ```

  被不透明墙完全挡住的像素 100% 丢弃；发光体自身不会半分辨率 Z-fighting；
  玻璃后的发光体因只采样不透明深度而自然透出；兼容 reverse-Z；
- 同时开启硬件深度测试与深度写，避免同一模型前后表面在半分辨率下重复叠加。

### 2.4 3 级 HDR Ping-Pong Blur（`BloomBlurPass`）

| 级别 | 尺寸（854×480 / scale=0.5） | 半径倍率 | 作用 |
|---|---|---:|---|
| L0 | 427×240（= Mask） | 1.0 | 紧贴发光体的柔光 |
| L1 | 213×120（1/2） | 1.35 | 常规 Bloom |
| L2 | 106×60（1/4） | 1.75 | 宽幅柔和扩散 |

- 每级 **H → PONG、V → PING** 两张 RGBA16F 做 Ping-Pong，绝不同时读写同一纹理；
- 可分离 **9-tap Gaussian**，`sigma = 2.0`，权重
  `0.204164 / 0.180174 / 0.123832 / 0.066282 / 0.027630`（对称归一化，和 = 1）；
- `GL_LINEAR + GL_CLAMP_TO_EDGE`，偏移 =
  `texelSize * direction * bloom.radius * levelMultiplier`；
- 下一级从上一级 PING 继续降采样，能量平滑衰减，无方形/十字星伪影、无黑边。

### 2.5 Screen Composite（`BloomCompositePass`）

```glsl
vec3 bloom    = L0 * 0.32 + L1 * 0.40 + L2 * 0.28;
vec3 outColor = (1.0 - exp(-bloom)) * 0.74;      // 软肩上限 SOFT_SHOULDER = 0.74
```

- 混合 **Screen**：`GL_ONE, GL_ONE_MINUS_SRC_COLOR`，RGB 掩码 `0x7`（保留场景 alpha）；
- 目标为 Iris 当前场景的 `mainRenderTarget` 颜色纹理
  （`gameRenderer.mainRenderTarget().getColorTexture()`），`glCheckFramebufferStatus` 校验完整；
- 数学上 `outColor < 0.74`，背景至少保留 26% 自身颜色；纯黑 Bloom 等价于“不添加任何光”，
  因此不会出现方框边；
- L0 权重刻意压低到 0.32、软肩压到 0.74：紧贴方块表面的叠加更克制，原材质纹理与颜色
  细节保留，多出的能量分给 L1/L2（0.40 / 0.28），外围光晕更柔润。

### 2.6 空场景零开销

`IrisBloomCollector.candidates()` 为空时，`IrisBloomRenderer#render` 在**初始化/分配任何
GPU 资源之前**直接 return；Mask/Blur/Composite 全部零 GPU 调用，并打印一次
`Bloom Pass 已跳过：本帧无 Block Display 候选（Mask/Blur/Composite 全部零 GPU 调用）`。
FBO / 程序 / VAO 只在第一帧有候选时按需创建。

### 2.7 `IrisAddonConfig` 参数

配置文件：`config/mcoo_lights_iris.properties`（缺省自动生成；文件 mtime 变化后 1 秒内热重载，
无需重启游戏）。纯客户端、零 Iris 依赖，Iris 缺席时也可安全加载。

| 配置键 | 默认 | 范围 | 说明 |
|---|---:|---|---|
| `beam.enabled` | `true` | 布尔 | Iris 光影下自建光束 Pass 总开关 |
| `bloom.enabled` | `true` | 布尔 | Block Display Bloom 总开关 |
| `bloom.minBrightness` | `8` | 0–15 | 进入 Bloom 的最低亮度（亮度 4 的灯罩默认无光晕） |
| `bloom.strength` | `1.0` | 0–8 | 总强度倍率（乘在亮度曲线上） |
| `bloom.radius` | `1.0` | 0–8 | 模糊半径倍率，L0/L1/L2 同比缩放 |
| `bloom.gamma` | `1.5` | 0.1–8 | 亮度响应曲线指数（越大越集中在中高亮） |
| `bloom.resolutionScale` | `0.5` | 0.125–1.0 | Mask/Blur 相对画面分辨率 |

---

## 3. 12 张正式截图

目录：`docs/evidence/phase3/`，全部 854×480、原生 F2、HUD 隐藏、`-Dmcoo.iris.probe=false`。
`00~04` 与 `01_complementary_beam_bloom.png` **同一机位**（`cam_beam`），
场景含探照灯光束与 5 个非立方体/灯罩发光体（末地烛、灯笼、楼梯、红石块/海晶灯等）。

| # | 文件 | 场景 | 自查结论 |
|---|---|---|---|
| 00 | `00_no_shader_baseline.png` | 无光影基线（`enableShaders=false`） | 原 Mcoo 回退光束正常，无 Iris 光束、无 Bloom 误绘；灯罩保持原材质 |
| 01 | `01_complementary_beam_bloom.png` | Complementary 主场景 | 光束 + 5 个发光体 Bloom，轮廓跟随模型，无方框边 |
| 02 | `02_photon_beam_bloom.png` | Photon v1.3b | 光束与 Bloom 均正常，零崩溃，无 HUD 遮挡 |
| 03 | `03_iteration_t_beam_bloom.png` | Iteration T 3.2.0 | 云层/天空 composite 后光束与 Bloom 仍保留，无死白 |
| 04 | `04_iteration_rp_beam_bloom.png` | Iteration RP Alpha 0.8.9 | 路径追踪链下 Bloom 正常，无 GL 错误 |
| 10 | `10_brightness_04.png` | 亮度 4 单灯 3× | 最低档，光晕最克制，方块轮廓与纹理清晰 |
| 11 | `11_brightness_08.png` | 亮度 8 单灯 3× | 刚好到达默认阈值，柔和光晕 |
| 12 | `12_brightness_10.png` | 亮度 10 单灯 3× | 光晕增强，仍保留海晶灯格纹 |
| 13 | `13_brightness_12.png` | 亮度 12 单灯 3× | 更亮，边缘扩散自然 |
| 14 | `14_brightness_15.png` | 亮度 15 单灯 3× | 最高档最亮，不糊死白、轮廓仍可辨 |
| 20 | `20_bloom_wall_occlusion.png` | 不透明石墙遮挡 | 墙前辉光正常，墙后零漏光，无半屏灰块/方框边 |
| 21 | `21_bloom_silhouette_glass.png` | 染色玻璃剪影 | 红/蓝玻璃后仍透光且保持玻璃色相，玻璃格线清晰 |

> `00/02/03/04` 为本轮补拍并逐张目视确认（零崩溃、零 HUD、光束 + 5 个发光体均正常）；
> `01/10~14/20/21` 为上一轮已由项目负责人逐张验收 10/10 的正式图，本轮未重拍。
> 旧的 3 张预检图 `preview_comp_*.png` 已删除。

SHA-256：

```text
00_no_shader_baseline.png               9D8D5BFD7E78C249F2783CC55B4D379C684E5046B195135C17F649F57AAC89CA
01_complementary_beam_bloom.png         9024F33E5F494FA08D529B7E3F4279B23C780C5E21B54E74521936B8D1DF0E5A
02_photon_beam_bloom.png                7D6049E7549D28019DD48869B71244FE6F6AF2212C89F1FA41C03829DCD2B449
03_iteration_t_beam_bloom.png           0DFD020D403714D9F1A213B30F6972DB8FA1BDF365826D4E0D1C2DF609C1A4B0
04_iteration_rp_beam_bloom.png          27CAC7AB70EBF88D2D93EB344FEFCC8875314E77E5EF23115D9E13177758BB76
10_brightness_04.png                    1D2D30CF5F9297FCC752A873B70F9210132D7BDDE7936C0AB30AF927A02BC3E2
11_brightness_08.png                    9B0FD12DE0097D943879E68861E278D2424727264B1151B88510E077F9C4AD8C
12_brightness_10.png                    EADE91D8099DB0CA86560F7F0BA8335DEC1BDD50A93B6788CD4C8B2CA2C472DB
13_brightness_12.png                    3D4F5F352D0DBBB5DE11D4024F37528A1312231CCCE144202A2AF455E55E5F6C
14_brightness_15.png                    EE264BFA6A12665521964EFB4F08981C1CBB1C7F83ED6DE5F4E1E334E1415056
20_bloom_wall_occlusion.png             195C5215120BE502CEF86048733495AF75B98202C37E23C2DED611D3B3457D35
21_bloom_silhouette_glass.png           ED54F69C94407528B71F8C9E3C27C07D60362A6420FCEFDFE11280EDA2D0D825
```

---

## 4. Phase 4 稳定性实测

稳定性会话（Complementary Unbound，`-Dmcoo.iris.probe=false`）日志：
`.probe/logs/phase3b-01j-stability3-final.log`；4 款光影日志：
`.probe/logs/phase3b-final-{00-baseline,02-photon,03-its,04-irp}-final.log`；
无 Iris：`.probe/logs/no_iris_final.log`；世界卸载补测：`.probe/logs/world-unload*-final.log`。

### 4.1 K 键关闭 → 开启光影（管线 destroy / 重建）

| 时间 | 日志 | 说明 |
|---|---|---|
| 05:38:18 | `Destroying pipeline minecraft:overworld` + `Shaders are disabled...` | K 关闭光影 |
| 05:38:18 | `Iris 管线 destroy：释放光束 Pass / Bloom Pass / 探针程序 / 自有离屏目标 / mainRenderTarget FBO` | 自建资源全部释放 |
| 05:38:27 | `Destroying pipeline` + `Using shaderpack: ComplementaryUnbound_r5.10.1.zip` | K 重新开启 |
| 05:38:35 | `Bloom Composite 已激活：target=mainRenderTarget(fbo=212, ...)` / `Iris Bloom Pass 已激活 ... glError=0` | 重建成功，FBO 21 → 212 |

关闭光影期间 Bloom 候选日志为 `Bloom 候选跳过：shadersActive=false`，不再取样；
重新开启后 Mask 427×240、3 级 Blur、Composite 全部重新编译/分配，**零 glError**。

### 4.2 维度切换

```text
05:38:42  Reloading pipeline on dimension change: minecraft:overworld => minecraft:the_nether
05:38:42  Destroying pipeline minecraft:overworld
05:38:56  Reloading pipeline on dimension change: minecraft:the_nether => minecraft:overworld
05:38:56  Destroying pipeline minecraft:the_nether
```

本次会话共 3 次 `Iris 管线 destroy`、4 次 `Destroying pipeline`；每次回到 overworld 后
Bloom 都能重新激活（05:39:05 `glError=0`），维度切换期间零 GL 错误、零崩溃。

### 4.3 窗口 Resize

| 时间 | `IrisRenderTargets` 日志 | Bloom 资源 |
|---|---|---|
| 05:39:08 | 最终画面 FBO `1582×853`，FRAMEBUFFER_COMPLETE | mask `791×427`，L0/L1/L2 = 791×427 / 395×213 / 197×106 |
| 05:39:14 | 最终画面 FBO `855×481`，FRAMEBUFFER_COMPLETE | mask `428×241`，L0/L1/L2 = 428×241 / 214×120 / 107×60 |

Resize 时按新画面尺寸销毁并重分配 Mask/Blur FBO，`glCheckFramebufferStatus` 均为
`36053 (FRAMEBUFFER_COMPLETE)`，**零 glError**。

### 4.4 空场景零 Blur 跳过

`cam_empty`（背对全部发光体）后：

```text
[05:39:24] [mcoo_lights] Bloom Pass 已跳过：本帧无 Block Display 候选（Mask/Blur/Composite 全部零 GPU 调用）
```

该标记在切到空场景后由 0 变 1，说明整帧在分配/绘制前就 return，零额外 GPU 开销。

### 4.5 4 款光影：零 Missing program / 零 glError / Shadow Pass 跳过

| 光影 | Bloom 激活 | 候选 / 三角形 | 深度源 | `glError` | `Missing program` |
|---|---|---|---:|---|---|
| Complementary Unbound r5.10.1 | 是 | 6 / 324（`cam_beam` 场景） | `depthtex1(noTranslucents)` | 0 | 0 真实缺失 |
| Photon v1.3b | 是 | 6 / 324 | `depthtex1` | 0 | 0 |
| Iteration T 3.2.0 | 是 | 6 / 324 | `depthtex1` | 0 | 0 |
| Iteration RP Alpha 0.8.9 | 是 | 6 / 324 | `depthtex1` | 0 | 0 |

- 日志中唯一含 `Missing program` 的句子是信息行
  `Iris 已接管自建管线（BEACON_BEAM），不再产生 Missing program 日志`，不是错误；
- **Shadow Pass 跳过**：4 款包日志均出现
  `Bloom 候选跳过：shadersActive=true shadowPass=true`，阴影 pass 内不收集候选、
  不绘制 Mask/Blur/Composite；`onAfterFinalPass` 之外不触发 Bloom；
- 无 Iris 基线（`00`）：`Bloom 候选跳过：shadersActive=false`，整条 Bloom 链路不介入。

### 4.6 退出世界 / 客户端退出

- **维度切换**见 4.2（`setLevel` 路径，实测 destroy/重建）。
- 26.2 单人「保存并退出」走 `Minecraft.disconnectWithSavingScreen() → disconnect(...) → setLevel(null)`，
  不经过 `clearClientLevel`；`clearClientLevel` 由**服务端断连包**（`ClientPacketListener`）触发。
  单机主机既没有 `/stop` 命令（`Unknown or incomplete command`），也不能被 `/kick`
  （`Cannot kick server owner in LAN game`），因此本轮无法在单机主机上触发该专用日志。
- 同一组 `BEAM / BLOOM / PROBE / RENDER_TARGETS.destroy()` 在**客户端退出**路径
  （`Minecraft#close`）实测执行，4 次会话日志均有：

  ```text
  客户端退出：释放光束 Pass / Bloom Pass / 探针 GPU 资源并清空候选队列
  ```

  且全日志零 `glError`；`clearClientLevel` 钩子代码绑定正确（`ClientPacketListener` →
  `Minecraft#clearClientLevel(Screen)`），多人/被踢场景可复核，本轮未改任何 Java 源码。

### 4.7 无 Iris 兼容启动

临时移出 `client/run/mods/iris-fabric-1.11.2+mc26.2.jar`（保留 Sodium 0.9.1 + Fabric API 0.160.0），
`enableShaders=false` 启动到主菜单，日志：

```text
[iris-mixin] 未安装 Iris，跳过全部 Iris Mixin（无 ClassNotFoundException / NoClassDefFoundError）
Mcoo Lights Client 已加载：PAPI 客户端着色覆盖生效（服务端无需安装）；L = 客户端渲染面板
```

- 全日志无真实 `ClassNotFoundException` / `NoClassDefFoundError` / `Mixin apply failed`；
  唯一 `Caused by` 是无关的 Mojang 账户 HTTP 401；
- 模组正常加载，主菜单可见，Iris 附加模块配置照常读取（`beam.enabled=true, bloom.enabled=true`）；
- 验证后已**立刻**把 `iris-fabric-1.11.2+mc26.2.jar` 移回 `client/run/mods/`（当前 3 个 jar 齐全）。

---

## 5. 构建与提交

- 构建命令：
  `.\client\gradlew.bat -p client clean build --no-daemon --console=plain --no-watch-fs`
  （`GRADLE_USER_HOME` 指向仓库内 `.gradle-user`）
- 构建产物：`client/build/libs/mcoo-lights-client-26.12.23+mc26.2.jar`
- 提交范围：源码、`client/VERSION`、`client/README.md`、`client/build.gradle`、
  本报告、`docs/evidence/phase3/*.png`（12 张）；
  `client/run/`、`client/build/`、`.probe/` 均不提交；未执行 `git push`。
