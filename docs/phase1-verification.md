# Phase 1 验收报告：`onAfterFinalPass → mainRenderTarget` + Shader 深度采样

- 日期：2026-12-12
- 客户端版本：`26.12.22+mc26.2`
- 环境：Minecraft 26.2 / Fabric Loader 0.19.3 / Iris 1.11.2 / Sodium 0.9.1 / Fabric API 0.160.0 / JDK 25 / NVIDIA RTX 4070 / 854×480
- 探针开关：`-Dmcoo.iris.probe=true`（**默认 false**，仅 `-Pmcoo_probe=true` 时由 `build.gradle` 注入）

---

## 1. 结论

Phase 1 的统一架构已经用 4 款光影 + 无光影基线实机验证通过：

1. **屏幕空间合成 Pass** 与 **3D 深度测试 Pass** 统一放在  
   `FinalPassRenderer.renderFinalPass()` 之后、HUD/GUI 之前（`onAfterFinalPass`）。
2. 两者输出目标统一为  
   `Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture()`  
   （即 `IrisRenderTargets#screenFramebuffer()`，FBO 只挂颜色附件）。
3. 3D 探针的深度遮挡改由 fragment shader 采样 Iris `depthtex1`  
   （`RenderTargets#getDepthTextureNoTranslucents()`）完成；为空或实测全天空时退回 `depthtex0`  
   （`RenderTargets#getDepthTexture()`）。
4. 删除 `IrisRenderTargets` 里为绕过 `colortex0` ping-pong 而写的 `sceneFramebuffer`  
   （`main + alt` 双写）逻辑。
5. `beginTranslucents RETURN` 钩子保留为空/日志点，Phase 1 不再在这里绘制。

**4 款光影全部满足：**

- 3D 条纹板在天空 + 森林前清晰可见；
- 右半部分被右侧石墙按 `depthtex1` 精确遮挡（不是 FBO 硬件深度）；
- 右上角 48×48 青色白边指示块清晰锐利、颜色正确、零错位、零被擦除；
- `glError=0`、零 `Missing program`、Shadow Pass 保护生效；
- Iteration T 的天空/云 composite **不再擦除** 3D 探针。

---

## 2. 为什么必须离开 `colortex0` / `beginTranslucents`

上一轮（已目视确认）的失败模式：

- `03_iteration_t_probe.png` 中 3D 条纹板只在森林像素前显示，**天空背景区域被 Iteration T 的 composite 天空/云 Pass 完全覆盖擦除**；
- 剩余像素还会被后续光照/色调映射错误调制；
- Iteration RP 的路径追踪/合成链同样会覆写 `colortex0`；
- 而探照灯光束经常射向天空，**绝不能**被天空 composite 擦掉。

本轮日志进一步给出了“写 `colortex0` 必然不可靠”的硬证据：

| 光影 | `colortex0` 格式 | 半透明后 flip 集合 | final pass 是否读 alt |
|---|---|---|---|
| Complementary | `R11F_G11F_B10F` (main=712, alt=713) | `[0, 4, 5]` | **true** |
| Photon | `R11F_G11F_B10F` (main=712, alt=713) | `[0, 6, 4, 14, 12, 8, 9, 11, 10]` | **true** |
| Iteration T | `RGBA8` (main=712, alt=713) | `[6, 4, 7]` | false |
| Iteration RP | `RGBA8` (main=721, alt=722) | `[2, 9, 1]` | **true** |

Complementary / Photon / Iteration RP 的 final pass 在 flip 之后读的是 **alt**；如果没有“同时写 main+alt”的补丁，写 main 的探针会被 final 忽略；而即使双写，Iteration T/RP 的 composite 天空、体积云、路径追踪仍会在半透明之后继续覆写。

**`FinalPassRenderer.renderFinalPass()` 完成后**：

- 完整 3D 世界画面（地形 + 天空 + 云 + 水 + 玻璃 + 色调映射）必然已经在 `mainRenderTarget().getColorTexture()` 中；
- HUD / 聊天栏 / 准星还没开始绘制；
- Iris 的 `depthtex1`（`Depth / Opaque`）仍然完好（本轮实测 70%+ 像素非天空）；
- 与 Shaderpack 内部用哪个 `colortex`、怎么 ping-pong `main/alt` 完全无关。

因此这是 4 款光影（以及后续任意新包）统一、100% 光影包无关的写入点。

---

## 3. 实现要点

### 3.1 `IrisRenderTargets`

只保留：

- `scratch`：模组自有 `RGBA16_FLOAT + depth` 离屏目标（Phase 2/3 复用）；
- `screenFramebuffer`：**只借用** `mainRenderTarget` 颜色纹理的 FBO，`drawBuffers=[0]`，`readBuffer(0)`，**不挂 Iris 深度附件**。

每帧校验颜色纹理 GL id / 尺寸；窗口 resize 或主目标重建时自动重建 FBO。`destroy()` 只删 FBO，绝不释放 MC 的颜色纹理。

### 3.2 `IrisProbePass#render3d`

- 绑定 `screenFramebuffer()`，`viewport = mainRenderTarget` 尺寸；
- 把 Iris `depthtex1` 的底层 GL 纹理 id 绑到 `GL_TEXTURE0`：
  - 先 `_bindTexture(0)` 再 `_bindTexture(depthId)`，绕过 `GlStateManager` 的绑定缓存；
  - `GL_NEAREST` + `GL_CLAMP_TO_EDGE`，`GL_TEXTURE_COMPARE_MODE=GL_NONE`；
  - 画完后 `_bindTexture(0)`，恢复 `GL_TEXTURE0`；
- `uSceneDepth / uResolution / uReverseZ` 三个 uniform；
- **硬件深度测试关闭、深度写关闭**，由 shader 精确比较完成遮挡；
- 标准 `SRC_ALPHA / ONE_MINUS_SRC_ALPHA` 混合，RGB 写掩码（`0x7`）不破坏场景 alpha；
- fragment shader：

```glsl
vec2 screenUv = gl_FragCoord.xy / uResolution;
float sceneDepth = texture(uSceneDepth, screenUv).r;
float fragDepth = gl_FragCoord.z;
if (uReverseZ != 0) {
    if (fragDepth < sceneDepth) discard;   // Reverse-Z: 近=1, 远=0
} else {
    if (fragDepth > sceneDepth) discard;   // Standard-Z: 近=0, 远=1
}
```

- 每个深度纹理做一次 GPU 回读（`glGetTexImage`），确认不是全天空；回读延迟到**第 120 帧**（世界加载完成），避免把加载界面的空深度误判为“全天空”。若 `depthtex1` 回读全为天空值，下一帧起自动退回 `depthtex0`。

### 3.3 `IrisStageHooks` / Mixin

- `onAfterFinalPass`：`render3d(...)` → `renderScreenOverlay(...)`，两者都写 `mainRenderTarget`；
- `onAfterDeferredBeforeTranslucents`：只 `synchronize` + 打一条日志，**不再绘制**；
- 删除 `onBeforeFinalPass` 及对应 Mixin 注入；
- 保留了阴影 pass 双重判据（`IrisApi#isRenderingShadowPass` + `ShadowRenderingState`）的严格跳过。

---

## 4. 五环境实测日志表

所有数据来自 `.probe/logs/*.log`（探针 `-Pmcoo_probe=true`）。深度回读均为第 120 帧、`depthtex1`：

| 环境 | 光影包 | colortex0 | 半透明后 flips / final 读 alt | depth 纹理 (scene / noTranslucents / noHand) | 深度约定 | depthtex1 回读 min..max / 非天空 | glError | Missing program | shadowPassNow | 3D 探针目标 |
|---|---|---|---|---|---|---|---|---|---|---|
| 无光影基线 | 关闭 | — | — | — | — | — | — | 0 | — | 不绘制（无 `IrisRenderingPipeline`） |
| Complementary | `ComplementaryUnbound_r5.10.1.zip` | `R11F_G11F_B10F` | `[0,4,5]` / **true** | `9 / 714 / 715`, `D32_FLOAT`, 854×480 | `STANDARD_Z` (m22=-1.0000978, m23=-1.0) | `0.96790713..1.0` / **70.87%** | 0 | 0 | false | mainRT gl=8 RGBA8, FBO 215 `COMPLETE` |
| Photon | `photon_v1.3b.zip` | `R11F_G11F_B10F` | `[8]`→`[0,6,4,14,12,8,9,11,10]` / **true** | `9 / 714 / 715`, `D32_FLOAT`, 854×480 | `STANDARD_Z` | `0.9679041..1.0` / **70.85%** | 0 | 0 | false | mainRT gl=8 RGBA8, FBO 241 `COMPLETE` |
| Iteration T | `iterationT 3.2.0.zip` | `RGBA8` | `[6,4,7]` / false | `9 / 714 / 715`, `D32_FLOAT`, 854×480 | `STANDARD_Z` | `0.96790254..1.0` / **70.75%** | 0 | 0 | false | mainRT gl=8 RGBA8, FBO 229 `COMPLETE` |
| Iteration RP | `iterationRP Alpha 0.8.9.zip` | `RGBA8` | `[2,9,1]` / **true** | `9 / 723 / 724`, `D32_FLOAT`, 854×480 | `STANDARD_Z` | `0.96789855..1.0` / **70.81%** | 0 | 0 | false | mainRT gl=8 RGBA8, FBO 242 `COMPLETE` |

补充确认：

- 四款光影的 `mainRenderTarget` 均为 `854×480 8[gl=8, fmt=RGBA8_UNORM]`；
- `screenFramebuffer` 状态均为 `36053 (FRAMEBUFFER_COMPLETE)`；
- `defaultFB` / `defaultFBAlt` 均 `FRAMEBUFFER_COMPLETE`；
- `outputColorOverride=null`、`outputDepthOverride=null`（afterFinalPass 时刻）；
- 探针阶段 `glError=0`；
- `Missing program` 实际计数为 **0**（日志里唯一包含该词的句子是“不再产生 Missing program 日志”）；
- `shadowPassNow=false (IrisApi=false, ShadowRenderingState=false)`；探针钩子在任何阴影 pass 中都会被双重判据跳过。

> 说明：MC 26.2 已把 `doWeatherCycle` / `doDaylightCycle` 改名为  
> `advance_weather` / `advance_time`；本轮测试固定晴天中午使用的是新名字。  
> Photon 在 `/weather clear` 后需要较长时间让湿度/云/曝光过渡完成；本轮 Photon 截图等待了 25 秒，画面恢复为晴天中午。

---

## 5. 截图清单（`docs/evidence/phase1/`）

| 文件 | 大小 | SHA-256 | 目视确认 |
|---|---:|---|---|
| `00_no_shader_probe.png` | 391,842 | `9639D450ECA6C5B582207B34DC472709D293B496F58B66B21D0BCD3622F8C80D` | 无光影基线：画面正常，无 3D 探针、无右上角指示块误绘 |
| `01_complementary_probe.png` | 883,073 | `DAC8257E30D40E0191744D7F2E273928E49AF5A8EDA512A64B4046B714443C37` | 晴天中午；3D 板左半在天空/森林前清晰，右半被石墙按深度精确切掉；右上角青色块锐利 |
| `02_photon_probe.png` | 982,488 | `12B88746491EF1F0D83F5940269E33C6A746F7ABA316B5C799D1FF57134720A1` | 晴天中午（等待 25 秒后）；同上，右半被石墙遮挡；指示块锐利 |
| `03_iteration_t_probe.png` | 754,980 | `C19C292C0F2090733E976D8B196984F141D41F8F6DFFE05D8A827DF2A0B9F1C6` | **重点通过**：天空/云背景不再擦除 3D 板；右半被石墙遮挡；指示块锐利 |
| `04_iteration_rp_probe.png` | 763,632 | `58356B5E6F829D6484ED0F7534850ADC70F71DD99A7F1D42CB927477988E43A2` | 路径追踪下 3D 板可见、右半被石墙遮挡；指示块锐利 |

截图机位（仅用于本次 Phase 1 证据，通过临时测试钩子设置，交付前已删除）：

- 保存 `新的世界 (4)`，天气 clear、时间 noon、`advance_weather/advance_time=false`；
- 相机 yaw `+8°`、pitch `0°`；
- 3D 板 2×2，位于相机前方 **8 格**、抬高 **1.5 格**，因此右半落入右侧石墙后方，左半跨天空 + 森林；
- F1 隐藏 HUD 后只按一次 F2，未出现 `Saved screenshot as...` 文本。

---

## 6. 无 Iris 兼容启动测试

步骤：

1. 把 `client/run/mods/iris-fabric-1.11.2+mc26.2.jar` 移到 `mods/` 之外（`.probe/iris-disabled.bin`）；
2. 保留 Sodium + Fabric API，使用 `-Pdev_mods=false` 启动到主菜单，探针开关仍为 `true`；
3. 测试结束后把 Iris jar 原样移回。

结果（`.probe/logs/no_iris.log`）：

- Fabric Loader：`Loading 50 mods`，列表只有 `fabric-api`、`mcoo_lights`、`sodium`，**没有 iris**；
- `[mcoo_lights] [iris-mixin] 未安装 Iris，跳过全部 Iris Mixin（无 ClassNotFoundException / NoClassDefFoundError）`；
- `[mcoo_lights] Mcoo Lights Client 已加载...`；
- `[Minecraft] Sound engine started`（到达主菜单）；
- 实际 `NoClassDefFoundError` / `ClassNotFoundException` / `Mixin apply failed` / `mcoo_lights ERROR` 均为 **0**  
  （日志中唯一匹配 `NoClassDefFoundError` 的文本就是上面这条“跳过”说明本身）；
- Iris jar 已恢复：`client/run/mods/iris-fabric-1.11.2+mc26.2.jar`。

结论：Iris 缺席时 `IrisMixinPlugin` 正确拒绝全部 Iris Mixin，模组正常加载到主菜单，零报错。

---

## 7. 构建验证

命令（JDK 25，`--no-watch-fs` 规避沙箱文件监视器退出噪音）：

```powershell
$env:JAVA_HOME = 'C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon'
& .\client\gradlew.bat -p client clean build --no-daemon --console=plain --no-watch-fs
```

结果：

- `BUILD SUCCESSFUL`（6 actionable tasks，`clean` 后全量执行）；
- 产物：
  - `client/build/libs/mcoo-lights-client-26.12.22+mc26.2.jar`（127,703 bytes）
  - `client/build/libs/mcoo-lights-client-26.12.22+mc26.2-sources.jar`（92,412 bytes）
- jar 内容审计：包含 `IrisProbePass` / `IrisRenderTargets` / `IrisStageHooks`，**不包含**临时测试类 `Phase1TestSetup` / `CameraPhase1Mixin`。

---

## 8. 清理与默认值

- 临时 Java 测试钩子 `Phase1TestSetup` 与 `CameraPhase1Mixin` 已删除；`MinecraftTickMixin` 与 `mcoo_lights.mixins.json` 已恢复为不含测试钩子的版本。
- `.probe/` 辅助脚本与日志已被 `.gitignore` 忽略，未提交；`client/run/`、`client/build/` 同样不提交。
- `-Dmcoo.iris.probe` **默认 false**：代码使用 `Boolean.getBoolean("mcoo.iris.probe")`，`build.gradle` 只有在显式传 `-Pmcoo_probe=true` 时才注入该属性。
- 所有 `java` / `javaw` 进程已退出（截图与无 Iris 测试均通过 `CloseMainWindow` 正常关闭）。
- Iris jar 已恢复原位；`client/run/mods` 只包含 Fabric API、Iris、Sodium。

---

## 9. Phase 2/3 复用建议

- 探照灯光束（Phase 2）：复用 `render3d` 的 “mainRenderTarget + `uSceneDepth`” 路径，几何换成锥体/光柱；深度遮挡直接采样 `depthtex1`，不再写 `colortex0`。
- Display Bloom（Phase 3）：复用 `renderScreenOverlay` 的屏幕空间 Pass，在 `onAfterFinalPass` 采样 `mainRenderTarget` 颜色纹理做亮度提取/模糊；需要深度感知时同样采样 `depthtex1`。
- 若某款光影的 `depthtex1` 实测全天空（当前 4 款均正常），自动退回 `depthtex0` 的兜底已经就绪。
- `IrisRenderTargets#scratch`（RGBA16F）可直接作为 Bloom 的中间 HDR 目标，resize/reload/卸载生命周期已跑通。
