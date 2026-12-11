# Phase 0 — Iris 1.11.2 / Minecraft 26.2 精确 API 探查报告

> 本文件所有签名均为 **javap 实测**结果（JDK 25.0.1，`javap -p / -c / -v`），
> 不依赖记忆、不参考其他 Minecraft 版本的 API。
> 探查对象是**本机实际运行的那两个 JAR**，与 `client/run` 基线启动验证用的是同一份。

## 0. 探查样本与环境

| 项 | 值 |
|---|---|
| 探查时间 | 2026-12-12 |
| JDK | `C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon`（OpenJDK 25.0.1，Microsoft build） |
| Gradle | 9.9.3（wrapper，`client/gradlew.bat`） |
| Minecraft | 26.2（Loom 合并 jar）<br>`C:\Users\RSEGordon\.gradle\caches\fabric-loom\26.2\minecraft-merged.jar`<br>37,399,549 bytes / SHA256 `BF4B2CF3E71B9E471375F748111BC16B9AEB765A11EF52BD4B5E54290D98CD5B` |
| Iris | `mods\[基础] iris-fabric-1.11.2+mc26.2.jar`（注意：**不是**任务书里写的 `[前置]` 前缀）<br>2,820,763 bytes / SHA256 `DF0E2CCDDAEA17B191EDA32B21C979E131BC9D4EF4F831113B50B461FC4A3804` |
| Sodium | `sodium-fabric-0.9.1+mc26.2.jar` |
| Fabric API | `fabric-api-0.160.0+26.2` |
| 混淆 | 无（26.x 不再混淆；`javap` 直接读到 `net.irisshaders.*` / `com.mojang.blaze3d.*` 明文名） |

Iris JAR 共 1,148 个条目。下文签名若标注「（私有）」表示需要 Mixin `@Accessor` / `@Invoker`。

---

## 1. 结论摘要（先看这 10 条）

1. **Iris 1.11.2 的 `Iris` / `PipelineManager` / `WorldRenderingPipeline` / `IrisPipelines` / `ShaderKey` /
   `ShaderMap` / `ExtendedShader` / `IrisProgram` / `MixinShaderManager_Overrides` 上都没有
   `compiledAsIs()` / `runAsIs()`**。这两个名字是 BlockOfSky 自己的封装；
   1.11.2 里等价的「绕过 Shaderpack Override」开关是
   **`net.irisshaders.iris.vertices.ImmediateState.bypass`（`public static boolean`）**。
2. Iris 对自定义 `RenderPipeline` 的 Override 发生在 **`ShaderManager#getOrCompilePipeline`**
   被 `net.irisshaders.iris.mixin.MixinShaderManager_Overrides#redirectIrisProgram` 重定向时：
   查表 `IrisPipelines.getPipeline(...)`，**查到 → 用 shaderpack 的 program 顶替**；
   **查不到 → 记 `missingShaders` 并打日志（`minecraft:` 命名空间是 `fatal`，其他是 `error`）**，
   然后**放行原版编译**（不 setReturnValue）。
3. 因此现有日志里那句 `Missing program mcoo_lights:pipeline/searchlight_beam in override list`
   **不是崩溃点，而是「Iris 放弃接管、回落到自建 program」的信号**；要消掉它必须让
   `getPipeline()` 有返回值（用官方 API 接管），或在首次编译时置 `ImmediateState.bypass = true`。
4. 官方「接管」入口是 **`IrisApi#assignPipeline(RenderPipeline, IrisProgram)`**（API revision = 3），
   内部链路：`ProgramId.fromAPI(IrisProgram)` → `ShaderKey.findBestMatch(RenderPipeline, ProgramId)`
   → `IrisPipelines.assignPipeline(RenderPipeline, ShaderKey)`。
   `IrisProgram` 只有 21 个原版程序枚举值（`BASIC`、`TEXTURED`、`BEACON_BEAM`、`LINES`…），
   **没有「自定义着色器」这一项** —— 用官方 API 只能借用 shaderpack 已有程序，不能塞自己的 GLSL。
5. **Iris 的渲染阶段方法**：`beginLevelRendering()` → `renderShadows(...)` → `setPhase(...)` 若干 →
   `beginHand()` → `beginTranslucents()` → `finalizeLevelRendering()` → `finalizeGameRendering()`。
   其中 `beginHand()` 和 `beginTranslucents()` 在 1.11.2 里是**同一个注入点里前后脚调用**
   （`FeatureRenderDispatcher$PreparedFrame#executeTranslucent`）。
6. **`IrisRenderingPipeline.renderTargets` 是 private 且没有 getter**，只能走 Accessor；
   拿到 `RenderTargets` 后，深度纹理是 `GpuTexture`（可直接建 `GpuTextureView`），
   但颜色纹理 `RenderTarget#getMainTexture()` 只给 **GL 纹理 id（int）**，
   两者不是同一套对象模型 —— **这是 Phase 1 最大的落地难点，必须用「探针 + 日志」先确认目标**。
7. **MC 26.2 的 `BlockDisplayEntityRenderState` 上没有 `brightnessOverride()`**（任务书 6.2 的描述对 26.2 不成立）。
   亮度在 **`DisplayEntityRenderState.renderState.brightnessOverride()`**（`Display.RenderState` 记录）；
   渲染状态自己的光照字段是 `EntityRenderState.lightCoords`（int）。
   方块模型在 `BlockDisplayEntityRenderState.blockModel`（`BlockModelRenderState`）。
8. `DisplayRenderer` 的亮度提取是 **`private static int getBrightnessOverride(Display)`**；
   每帧方块状态走 `Display.BlockDisplay#blockRenderState()`（返回 record，含 `blockState()`）。
9. MC 26.2 主颜色/深度不再有 `Minecraft#getMainRenderTarget()`（javap 确认不存在）。
   场景目标改为 **`RenderSystem.outputColorTextureOverride` / `outputDepthTextureOverride`**
   （`public static GpuTextureView`）与 **`LevelTargetBundle.main/translucent/...`（`ResourceHandle<RenderTarget>`）**。
10. 26.2 是 **Reverse-Z** 的：Iris 专门有 `UndoReverseZOne/Two/Three/Four/Five` 五个 Mixin
    在 shaderpack 侧把深度反向还原；自建 Pass 若直接用 `RenderSystem` 的投影矩阵，必须按 26.2 的
    Reverse-Z 约定写深度比较，不能沿用 1.20 时代的 `LEQUAL/LESS` 直觉。

---

## 2.（a）Iris 管线对象与渲染阶段

### 2.1 入口

```java
// net.irisshaders.iris.Iris
public static net.irisshaders.iris.pipeline.PipelineManager getPipelineManager();
public static boolean isPackInUseQuick();
public static java.util.Optional<net.irisshaders.iris.shaderpack.ShaderPack> getCurrentPack();
public static java.lang.String getCurrentPackName();
public static void reload() throws java.io.IOException;
public static void loadShaderpack();
public static net.irisshaders.iris.config.IrisConfig getIrisConfig();
```

```java
// net.irisshaders.iris.pipeline.PipelineManager
public WorldRenderingPipeline preparePipeline(NamespacedId);
public WorldRenderingPipeline getPipelineNullable();          // 可能 null
public java.util.Optional<WorldRenderingPipeline> getPipeline();
public int getVersionCounterForSodiumShaderReload();
public void destroyPipeline();
```

**没有 `onSetShaderPack(...)` 方法**。Shaderpack 切换的唯一可靠信号是
`Iris.reload()`（或 `PipelineManager.destroyPipeline()` + `preparePipeline()`），
外加 `getVersionCounterForSodiumShaderReload()` 的版本号变化。
`MixinMinecraft_PipelineManagement` 只做「换维度就 destroy + prepare」。

### 2.2 `WorldRenderingPipeline`（接口，43 行，完整方法表）

```java
public interface net.irisshaders.iris.pipeline.WorldRenderingPipeline {
  void beginLevelRendering();
  void renderShadows(net.irisshaders.iris.mixin.LevelRendererAccessor, net.minecraft.client.Camera,
                     net.minecraft.client.renderer.state.level.CameraRenderState);
  void addDebugText(net.minecraft.client.gui.components.debug.DebugScreenDisplayer);
  java.util.OptionalInt getForcedShadowRenderDistanceChunksForDisplay();
  it.unimi.dsi.fastutil.objects.Object2ObjectMap<
      net.irisshaders.iris.helpers.Tri<java.lang.String, net.irisshaders.iris.gl.texture.TextureType,
      net.irisshaders.iris.shaderpack.texture.TextureStage>, java.lang.String> getTextureMap();
  net.irisshaders.iris.pipeline.WorldRenderingPhase getPhase();
  void setPhase(net.irisshaders.iris.pipeline.WorldRenderingPhase);
  void setOverridePhase(net.irisshaders.iris.pipeline.WorldRenderingPhase);
  int getCurrentNormalTexture();
  int getCurrentSpecularTexture();
  void onSetAlbedoTex(com.mojang.blaze3d.textures.GpuTextureView);
  void beginHand();
  void beginTranslucents();
  void finalizeLevelRendering();
  void finalizeGameRendering();
  void destroy();
  net.irisshaders.iris.uniforms.FrameUpdateNotifier getFrameUpdateNotifier();
  boolean shouldDisableVanillaEntityShadows();
  boolean shouldDisableDirectionalShading();
  boolean shouldDisableFrustumCulling();
  boolean shouldDisableOcclusionCulling();
  net.irisshaders.iris.shaderpack.properties.CloudSetting getCloudSetting();
  boolean shouldRenderUnderwaterOverlay();
  boolean shouldRenderVignette();
  boolean shouldRenderSun();
  boolean shouldRenderWeather();
  boolean shouldRenderWeatherParticles();
  boolean shouldRenderMoon();
  boolean shouldRenderStars();
  boolean shouldRenderSkyDisc();
  boolean shouldWriteRainAndSnowToDepthBuffer();
  net.irisshaders.iris.shaderpack.properties.ParticleRenderingSettings getParticleRenderingSettings();
  boolean allowConcurrentCompute();
  boolean hasFeature(net.irisshaders.iris.features.FeatureFlags);
  float getSunPathRotation();
  net.irisshaders.iris.compat.dh.DHCompat getDHCompat();
  void setIsMainBound(boolean);
  void onBeginClear();
  boolean supportsEndFlash();
  int getAlbedoTex();
}
```

`WorldRenderingPhase` 枚举值（顺序即语义）：
`NONE, SKY, SUNSET, CUSTOM_SKY, SUN, MOON, STARS, VOID, TERRAIN_SOLID, TERRAIN_CUTOUT_MIPPED,
TERRAIN_CUTOUT, ENTITIES, BLOCK_ENTITIES, DESTROY, OUTLINE, DEBUG, HAND_SOLID, TERRAIN_TRANSLUCENT,
TRIPWIRE, PARTICLES, CLOUDS, RAIN_SNOW, WORLD_BORDER, HAND_TRANSLUCENT`，
另有 `static WorldRenderingPhase fromTerrainRenderType(ChunkSectionLayerGroup)`。

### 2.3 `IrisRenderingPipeline`（唯一真正的 shaderpack 管线）

```java
public class net.irisshaders.iris.pipeline.IrisRenderingPipeline
        implements WorldRenderingPipeline, ShaderRenderingPipeline {
  // 与目标/阶段相关的私有字段（javap -p 实测）
  private final RenderTargets renderTargets;          // ← 无 getter
  private final ShaderMap shaderMap;
  private final ShadowRenderer shadowRenderer;
  private final ShadowRenderTargets shadowRenderTargets;
  private WorldRenderingPhase overridePhase;
  private WorldRenderingPhase phase;
  private GlFramebuffer defaultFB, defaultFBAlt, defaultFBShadow;
  private boolean destroyed, isRenderingWorld, isMainBound, shouldBindPBR;
  public  boolean isBeforeTranslucent;                // ← 公开字段，可直接读

  public IrisRenderingPipeline(ProgramSet);

  public WorldRenderingPhase getPhase();
  public void setPhase(WorldRenderingPhase);
  public void setOverridePhase(WorldRenderingPhase);
  public void beginLevelRendering();
  public void renderShadows(LevelRendererAccessor, Camera, CameraRenderState);
  public void beginHand();
  public void beginTranslucents();
  public void finalizeLevelRendering();
  public void finalizeGameRendering();
  public void destroy();

  public boolean shouldOverrideShaders();
  public ShaderMap getShaderMap();
  public void bindDefault();
  public void bindDefaultShadow();
  public boolean hasShadowRenderTargets();
  public boolean skipAllRendering();

  public ImmutableSet<Integer> getFlippedBeforeShadow();
  public ImmutableSet<Integer> getFlippedAfterPrepare();
  public ImmutableSet<Integer> getFlippedAfterTranslucent();

  public GlFramebuffer createDHFramebuffer(ProgramSource, boolean);
  public GlFramebuffer createDHFramebufferShadow(ProgramSource);
  public int getAlbedoTex();
  public void onSetAlbedoTex(GpuTextureView);
  public int getCurrentNormalTexture();
  public int getCurrentSpecularTexture();
  public void onBeginClear();
  public void setIsMainBound(boolean);
  public CustomUniforms getCustomUniforms();
  public FrameUpdateNotifier getFrameUpdateNotifier();
}
```

另有 `VanillaRenderingPipeline implements WorldRenderingPipeline`（**没开光影时**的管线，
所有方法基本是空实现），所以 `getPipelineNullable() instanceof IrisRenderingPipeline` 是
「shaderpack 是否真正接管」的判据（`IrisApi#isShaderPackInUse()` 内部也是这么判的）。

### 2.4 调用顺序（实测：注解 + 字节码）

来源：`net.irisshaders.iris.mixin.MixinLevelRenderer`（`javap -v` 解出的 `@Inject/@WrapOperation`
target 与 `javap -c` 的 `invokeinterface WorldRenderingPipeline.*`）。

| # | 阶段 | 触发点（MC 26.2） | Iris 调用 |
|---|---|---|---|
| 1 | 帧开始 | `LevelRenderer#render(GraphicsResourceAllocator, DeltaTracker, boolean, CameraRenderState, Matrix4fc, GpuBufferSlice, Vector4f, boolean, …)` 的 `HEAD` | 新建 framegraph pass `iris_setup` |
| 2 | 级别渲染开始 | `lambda$addAlwaysOnTopPass$0` 里的 `CommandEncoder#clearDepthTexture(GpuTexture, double)`（`WrapOperation`） | `pipeline.beginLevelRendering()` 然后 `pipeline.setPhase(...)` |
| 3 | 阴影 | `render` 中 `Matrix4fStack#popMatrix()` 之后；或 `LevelRenderer#addMainPass` 调用点 | `pipeline.renderShadows(LevelRendererAccessor, Camera, CameraRenderState)`（先判 `Iris.isPackInUseQuick()`） |
| 4 | 主 pass 阶段切换 | `ChunkSectionsToRender#renderGroup(ChunkSectionLayerGroup, GpuSampler)` 的 `WrapOperation` | `setPhase(WorldRenderingPhase.fromTerrainRenderType(group))` |
| 5 | 天空/云/雨/世界边界/调试 | `addSkyPass` / `addCloudsPass` / `addWeatherPass` 的 lambda `HEAD`/`RETURN` | `setPhase(SKY/CLOUDS/RAIN_SNOW/WORLD_BORDER/DEBUG/NONE)` |
| 6 | 手 + 半透明 | `FeatureRenderDispatcher$PreparedFrame#executeTranslucent()`（`require = 1`） | **先 `beginHand()`（偏移 4），再 `beginTranslucents()`（偏移 69）** |
| 7 | 级别收尾 | `ChunkSectionsToRender#renderGroup(...)` 的 `WrapWithCondition`（`iris$endLevelRender`） | `HandRenderer.INSTANCE.renderTranslucent(...)` → `pipeline.finalizeLevelRendering()` → `pipeline = null` |
| 8 | 游戏收尾 | 由 GameRenderer 侧颜色空间路径处理 | `finalizeGameRendering()`（**调用点未在本轮 javap 中定位，Phase 1 需确认**） |

**实践结论（Phase 1 用）**

- 「不透明场景已有深度、透明物尚未覆盖」的最佳注入点 =
  **`executeTranslucent()` 之前**，即 Iris 调 `beginHand()` 的那一瞬间；
  也可以直接 Mixin `IrisRenderingPipeline#beginTranslucents()` 的 `HEAD`，
  这样不依赖 MC 内部方法名，但顺序上比 `beginHand()` 晚一点点。
- **光束必须在 `renderShadows(...)` 期间主动跳过**：靠 `IrisApi#isRenderingShadowPass()`
  或 `ShadowRenderingState.areShadowsCurrentlyBeingRendered()`（后者是 API 的真实实现）。
- `finalizeLevelRendering()` 之后 Iris 就把 `pipeline` 置空，**不要在那里再取管线对象**。

---

## 3.（b）RenderTargets / RenderTarget / GlFramebuffer / GpuTexture

### 3.1 访问路径

```text
Iris.getPipelineManager().getPipelineNullable()      // WorldRenderingPipeline
  └─ instanceof IrisRenderingPipeline
       └─ (private final RenderTargets renderTargets)   ← 必须 @Accessor
            ├─ getDepthTexture()                : GpuTexture
            ├─ getDepthTextureNoTranslucents()  : GpuTexture
            ├─ getDepthTextureNoHand()          : GpuTexture
            ├─ get(int)                         : RenderTarget
            └─ createFramebufferWritingToMain(int[]) : GlFramebuffer
```

**`IrisRenderingPipeline` 没有 `getRenderTargets()`**，只有上面那批 `createFramebuffer*`
和 `bindDefault()`。所以 Iris 适配包必须自带一个 `@Mixin(IrisRenderingPipeline.class)`
的 `@Accessor("renderTargets")` 接口（本项目的 `iris` 包内实现，`require = 0`）。

### 3.2 `net.irisshaders.iris.targets.RenderTargets`

```java
public RenderTargets(int width, int height, GpuTexture depthTexture, int depthTextureId,
                     DepthBufferFormat depthFormat,
                     Map<Integer, PackRenderTargetDirectives.RenderTargetSettings> settings,
                     PackDirectives packDirectives);
public void destroy();
public int getRenderTargetCount();
public RenderTarget get(int index);
public RenderTarget getOrCreate(int index);
public GpuTexture getDepthTexture();                 // 当前帧深度（GpuTexture）
public GpuTexture getDepthTextureNoTranslucents();   // 半透明之前的深度副本
public GpuTexture getDepthTextureNoHand();           // 手之前的深度副本
public boolean resizeIfNeeded(int, GpuTexture, int, int, DepthBufferFormat, PackDirectives);
public void copyPreTranslucentDepth();
public void copyPreHandDepth();
public boolean isFullClearRequired();
public void onFullClear();
public GlFramebuffer createFramebufferWritingToMain(int[] buffers);
public GlFramebuffer createFramebufferWritingToAlt(int[] buffers);
public GlFramebuffer createClearFramebuffer(boolean, int[] buffers);
public GlFramebuffer createDHFramebuffer(ImmutableSet<Integer>, int[]);
public GlFramebuffer createGbufferFramebuffer(ImmutableSet<Integer>, int[]);
public GlFramebuffer createColorFramebufferWithDepth(ImmutableSet<Integer>, int[]);
public GlFramebuffer createColorFramebuffer(ImmutableSet<Integer>, int[]);
public void destroyFramebuffer(GlFramebuffer);
public int getCurrentWidth();
public int getCurrentHeight();
public void createIfUnsure(int);
```

### 3.3 `net.irisshaders.iris.targets.RenderTarget`（单个 colortex）

```java
public static RenderTarget.Builder builder();
public InternalTextureFormat getInternalFormat();   // ← 区分 shaderpack 缓冲格式的入口
public int getMainTexture();                        // GL 纹理 id（int），不是 GpuTexture
public int getAltTexture();                         // GL 纹理 id（int）
public int getWidth();
public int getHeight();
public void destroy();
public GlSampler getAltSampler();
public GlSampler getMainSampler();
public void turnOnMips(boolean);
public void turnOffMips(boolean);
```

### 3.4 `net.irisshaders.iris.gl.framebuffer.GlFramebuffer`（Iris 自己的 FBO 封装，纯 GL）

```java
public void addDepthAttachment(com.mojang.blaze3d.textures.GpuTexture);
public void addDepthAttachmentBypass(int glTextureId);
public void addColorAttachment(int attachmentIndex, int glTextureId);
public void noDrawBuffers();
public void drawBuffers(int[]);
public void readBuffer(int);
public int getColorAttachment(int);
public boolean hasDepthAttachment();
public void bind();            // 直接 glBindFramebuffer
public void bindAsReadBuffer();
public void bindAsDrawBuffer();
public int getStatus();
public int getId();
```

### 3.5 深度的两种口径

| 口径 | 类型 | 来源 |
|---|---|---|
| Iris 场景深度 | `GpuTexture` | `RenderTargets#getDepthTexture()` |
| 半透明前深度 | `GpuTexture` | `getDepthTextureNoTranslucents()` |
| 手前深度 | `GpuTexture` | `getDepthTextureNoHand()` |
| 原版深度附件 | `GpuTexture` / `GpuTextureView` | `com.mojang.blaze3d.pipeline.RenderTarget#getDepthTexture()/getDepthTextureView()` |
| 阴影深度 | `GpuTexture` | `ShadowRenderTargets#getDepthTexture()` |

### 3.6 当前「主颜色目标」的三条路（按可信度排序）

1. **`com.mojang.blaze3d.systems.RenderSystem`**（javap 实测的两个公开静态字段）：
   ```java
   public static com.mojang.blaze3d.textures.GpuTextureView outputColorTextureOverride;
   public static com.mojang.blaze3d.textures.GpuTextureView outputDepthTextureOverride;
   ```
   这是 MC 26.2 给「把当前 pass 输出改到别处」准备的官方槽位，**类型正好是
   `GpuTextureView`，可直接喂 `RenderPassDescriptor#withColorAttachment`**。
   ⚠️ 本轮 javap **没有**在 `com.mojang.blaze3d.systems.CommandEncoder` /
   `com.mojang.blaze3d.opengl.GlCommandEncoder` / `GlDevice` / `GlRenderPass` / `GameRenderer` /
   `PostChain` 中发现读取这两个字段的指令 —— **谁消费它们仍是未验证项**，
   Phase 1 必须打日志确认（见 §7）。

2. **`IrisRenderingPipeline.renderTargets` + `RenderTarget#getMainTexture()`**：
   拿到的是 **GL 纹理 id**，只能配 `GlFramebuffer#addColorAttachment(int,int)` 用，
   不能直接当 `GpuTextureView`。→ 只适合「用 Iris 的 FBO + 裸 GL 绘制」这条路。

3. **`net.minecraft.client.renderer.LevelTargetBundle`**（26.2 新的 framegraph 目标包）：
   ```java
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> main;
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> translucent;
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> itemEntity;
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> particles;
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> weather;
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> clouds;
   public com.mojang.blaze3d.resource.ResourceHandle<RenderTarget> entityOutline;
   public ResourceHandle<RenderTarget> get(Identifier);
   ```
   在 `LevelRenderer` 的 Mixin 里 `@Shadow` 这个字段即可拿到本帧的 main/translucent 目标。

> **明确纠正一个常见误解**：`Minecraft#getMainRenderTarget()` 在 MC 26.2 **不存在**
> （`javap net.minecraft.client.Minecraft` 里没有任何返回 `RenderTarget` 的方法）。

### 3.7 不同 shaderpack 的主颜色格式怎么区分

`RenderTarget#getInternalFormat()` 返回 `net.irisshaders.iris.gl.texture.InternalTextureFormat`（枚举，76 行），
它来自 shaderpack 的 `PackRenderTargetDirectives$RenderTargetSettings`。
所以：

- **不要在代码里写死 `RGBA8` / `RGBA16F`**；
- 需要建自身中间目标（Bloom 的 mask/blur）时，从
  `packDirectives.getRenderTargetSettings()` / `RenderTarget#getInternalFormat()` 读；
- 自己的离屏目标推荐固定 `GpuFormat.RGBA16_FLOAT`（HDR 安全），
  最后**按目标格式做一次转换/裁剪**，或直接叠加不写入 alpha。

---

## 4.（c）Shaderpack Override 与「绕过 Override」

### 4.1 Override 的精确实现（字节码级）

`net.irisshaders.iris.mixin.MixinShaderManager_Overrides`：

```java
private java.util.Set<com.mojang.blaze3d.pipeline.RenderPipeline> missingShaders;
private void redirectIrisProgram(com.mojang.blaze3d.pipeline.RenderPipeline,
                                 org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<
                                     com.mojang.blaze3d.opengl.GlRenderPipeline>);
private static com.mojang.blaze3d.opengl.GlProgram override(IrisRenderingPipeline, RenderPipeline);
```

`redirectIrisProgram` 的逻辑（逐条对应字节码偏移）：

1. `pipeline == CompositeRenderer.COMPOSITE_PIPELINE` → **直接 return（不接管）**；
2. `pipeline == RenderPipelines.ANIMATE_SPRITE_BLIT` 或 `ANIMATE_SPRITE_INTERPOLATE` → **直接 return**；
3. `Iris.getPipelineManager().getPipelineNullable()` 不是 `IrisRenderingPipeline` → return；
4. `!irisPipeline.shouldOverrideShaders()` → return；
5. **`ImmediateState.bypass == true` → return（不接管、不记日志）** ← 这就是「绕过」开关；
6. `glProgram = override(irisPipeline, pipeline)`：
   `shaderKey = IrisPipelines.getPipeline(irisPipeline, pipeline)`；
   `shaderKey == null ? null : irisPipeline.getShaderMap().getShader(shaderKey)`；
7. `glProgram != null` → `cir.setReturnValue(new GlRenderPipeline(pipeline, glProgram))`（**用 shaderpack 的程序**）；
8. `glProgram == null` → `missingShaders.add(pipeline)`，然后：
   - `pipeline.getLocation().getNamespace().equals("minecraft")` → `Iris.logger.fatal("…", Throwable)`
   - 否则 → `Iris.logger.error("…", Throwable)`
   **注意：这里没有 `setReturnValue`，所以原版编译流程继续，管线仍然可用。**

→ 我们现有的 `mcoo_lights:pipeline/searchlight_beam` 命中的就是第 8 条的非 `minecraft` 分支：
**每次首次编译打一条 error，功能不受影响**（画面问题来自自建管线本身不被 shaderpack 认识，
而不是「没有 program」）。

### 4.2 官方「接管」API（让 Iris 用 shaderpack 的程序画我们的管线）

```java
// net.irisshaders.iris.api.v0.IrisApi  (API revision = 3)
public static IrisApi getInstance();
public abstract int getMinorApiRevision();
public abstract boolean isShaderPackInUse();
public abstract boolean isRenderingShadowPass();
public abstract java.lang.Object openMainIrisScreenObj(java.lang.Object);
public abstract java.lang.String getMainScreenLanguageKey();
public abstract IrisApiConfig getConfig();
public abstract IrisTextVertexSink createTextVertexSink(int, java.util.function.IntFunction<java.nio.ByteBuffer>);
public abstract float getSunPathRotation();
public abstract void assignPipeline(com.mojang.blaze3d.pipeline.RenderPipeline,
                                    net.irisshaders.iris.api.v0.IrisProgram);
```

实现（`IrisApiV0Impl#assignPipeline`，字节码实测）：

```java
IrisPipelines.assignPipeline(pipeline, ShaderKey.findBestMatch(pipeline, ProgramId.fromAPI(program)));
```

`IrisProgram` 枚举（21 个，**全部是原版程序 id**）：

```
BASIC, TEXTURED, TERRAIN, TERRAIN_SOLID, TERRAIN_CUTOUT, TRANSLUCENT,
SKY_BASIC, SKY_TEXTURED, ARMOR_GLINT, ENTITIES, ENTITIES_TRANSLUCENT,
CLOUDS, BLOCK, BLOCK_TRANSLUCENT, HAND, HAND_TRANSLUCENT,
PARTICLES, PARTICLES_TRANSLUCENT, EMISSIVE_ENTITIES, BEACON_BEAM, LINES
```

配套类：

```java
// net.irisshaders.iris.pipeline.IrisPipelines
public static ShaderKey getPipeline(IrisRenderingPipeline, RenderPipeline);
public static void assignPipeline(RenderPipeline, ShaderKey);
public static void copyPipeline(RenderPipeline, RenderPipeline);

// net.irisshaders.iris.pipeline.programs.ShaderKey
public static ShaderKey findBestMatch(RenderPipeline, ProgramId);
public static final ShaderKey BASIC;            // 以及 TEXTURED/TERRAIN_*/ENTITIES_*/…
private ShaderKey(ProgramId, AlphaTest, VertexFormat, FogMode, LightingModel, Patch);

// net.irisshaders.iris.pipeline.programs.ShaderMap
public com.mojang.blaze3d.opengl.GlProgram getShader(ShaderKey);

// net.irisshaders.iris.pipeline.programs.ExtendedShader
public class ExtendedShader extends com.mojang.blaze3d.opengl.GlProgram
                            implements net.irisshaders.iris.pipeline.programs.IrisProgram { … }

// net.irisshaders.iris.pipeline.programs.IrisProgram（内部接口）
void iris$setupState(java.util.HashMap<java.lang.String,
                     com.mojang.blaze3d.opengl.GlRenderPass$TextureViewAndSampler>,
                     com.mojang.blaze3d.textures.GpuTextureView);
void iris$clearState();
int iris$getBlockIndex(int, java.lang.CharSequence);
boolean iris$isSetUp();
```

**结论：官方 API 只能「借用 shaderpack 里已有的程序」（如 `BEACON_BEAM`），
不能注册自己的 GLSL。** 想要自己的光束 shader，只有两条路：
① 自建 `RenderPipeline` + 自建 program（必须处理 Override 日志与状态）；
② 自己写裸 GL / `GlFramebuffer` 绘制。

### 4.3 「等价于 compiledAsIs / runAsIs」的精确写法

**1.11.2 的上述公开/内部类里不存在 `compiledAsIs()` / `runAsIs()`**（`jar tf` 全量类清单 +
相关类 `javap -p` 均未见此符号）。
BlockOfSky 的那两个方法名是其自身封装，落到 Iris 内部就是：

```java
// 首次让 MC 编译「我们自己的」RenderPipeline 时，临时关掉 Iris 的接管/报错
boolean prev = net.irisshaders.iris.vertices.ImmediateState.bypass;
net.irisshaders.iris.vertices.ImmediateState.bypass = true;
try {
    // 触发 pipeline 编译：RenderSystem.getDevice().precompilePipeline(pipeline);
    // 或者直接发起一次 draw
} finally {
    net.irisshaders.iris.vertices.ImmediateState.bypass = prev;
}
```

`ImmediateState` 的精确签名：

```java
public class net.irisshaders.iris.vertices.ImmediateState {
  public static final java.lang.ThreadLocal<java.lang.Boolean> skipExtension;
  public static boolean isRenderingLevel;
  public static boolean usingTessellation;
  public static boolean renderWithExtendedVertexFormat;
  public static boolean bypass;                 // ← 绕过 Override 的开关
  public static boolean temporarilyIgnorePass;
  public static boolean safeToMultiply;
  public static boolean isRenderingBEs;
}
```

注意：`ShaderManager` 侧对编译结果有缓存，**只有在「该 RenderPipeline 第一次编译」时**
置 `bypass` 才有效；已经编译过的管线再置 `bypass` 不会重新编译。

---

## 5.（d）MC 26.2 `DisplayRenderer` / `BlockDisplay`

### 5.1 类层次与精确签名

```java
public abstract class net.minecraft.client.renderer.entity.DisplayRenderer<
        T extends net.minecraft.world.entity.Display, S,
        ST extends net.minecraft.client.renderer.entity.state.DisplayEntityRenderState>
        extends EntityRenderer<T, ST> {

  public static final net.minecraft.client.renderer.block.model.BlockDisplayContext BLOCK_DISPLAY_CONTEXT;
  protected final net.minecraft.client.renderer.block.BlockModelResolver blockModelResolver;

  protected DisplayRenderer(EntityRendererProvider.Context);

  public void submit(ST, com.mojang.blaze3d.vertex.PoseStack,
                     net.minecraft.client.renderer.SubmitNodeCollector,
                     net.minecraft.client.renderer.state.level.CameraRenderState);
  protected abstract void submitInner(ST, PoseStack, SubmitNodeCollector, int packedLight, float partialTick);

  public void extractRenderState(T, ST, float partialTick);

  private static int getBrightnessOverride(net.minecraft.world.entity.Display);   // ← 私有
  protected int getSkyLightLevel(T, BlockPos);
  protected int getBlockLightLevel(T, BlockPos);
  protected float getShadowRadius(ST);
  protected float getShadowStrength(ST);
  protected boolean affectedByCulling(T);
  protected net.minecraft.world.phys.AABB getBoundingBoxForCulling(T);
  private static org.joml.Quaternionf calculateOrientation(Display.RenderState, ST, Quaternionf);
  private static float transformYRot(float);
  private static float transformXRot(float);
}
```

```java
public class DisplayRenderer$BlockDisplayRenderer
        extends DisplayRenderer<Display.BlockDisplay,
                                Display.BlockDisplay.BlockRenderState,
                                BlockDisplayEntityRenderState> {
  protected BlockDisplayRenderer(EntityRendererProvider.Context);
  public BlockDisplayEntityRenderState createRenderState();
  public void extractRenderState(Display.BlockDisplay, BlockDisplayEntityRenderState, float);
  public void submitInner(BlockDisplayEntityRenderState, PoseStack, SubmitNodeCollector, int, float);
}
```

### 5.2 渲染状态（26.2 的真实字段布局）

```java
public class net.minecraft.client.renderer.entity.state.EntityRenderState {
  public EntityType<?> entityType;
  public double x, y, z;
  public float ageInTicks, boundingBoxWidth, boundingBoxHeight, eyeHeight;
  public double distanceToCameraSq;
  public boolean isInvisible, isDiscrete, displayFireAnimation;
  public int lightCoords;               // ← 26.2 的光照字段（不是 brightnessOverride）
  public int outlineColor;
  public Vec3 passengerOffset;
  public Component nameTag, scoreText;
  public Vec3 nameTagAttachment;
  public List<EntityRenderState.LeashState> leashStates;
  public float shadowRadius;
  public final List<EntityRenderState.ShadowPiece> shadowPieces;
  public boolean appearsGlowing();
}

public abstract class net.minecraft.client.renderer.entity.state.DisplayEntityRenderState
        extends EntityRenderState {
  public Display.RenderState renderState;   // ← 亮度/变换/发光色都在这里
  public float interpolationProgress;
  public float entityYRot, entityXRot, cameraYRot, cameraXRot;
  public abstract boolean hasSubState();
}

public class net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState
        extends DisplayEntityRenderState {
  public final net.minecraft.client.renderer.block.BlockModelRenderState blockModel;   // ← 模型几何
  public boolean hasSubState();
}
```

**任务书 6.2 的写法在 26.2 上是错的**：`BlockDisplayEntityRenderState` **没有** `brightnessOverride()`。
正确读法：

```java
Display.BlockDisplay.BlockRenderState blockRs = blockDisplay.blockRenderState(); // 每帧
BlockState state = blockRs.blockState();

int packed = entityRenderState.renderState.brightnessOverride();  // 负值 = 未设置
if (packed >= 0) {
    net.minecraft.util.Brightness b = net.minecraft.util.Brightness.unpack(packed);
    int block = b.block();   // 0..15
    int sky   = b.sky();     // 0..15
    int use   = Math.max(block, sky);
}
```

```java
public final class net.minecraft.util.Brightness extends Record {
  public Brightness(int block, int sky);
  public int pack();
  public static Brightness unpack(int packed);
  public int block();
  public int sky();
  public static final Brightness FULL_BRIGHT;
}

public final class net.minecraft.world.entity.Display$RenderState extends Record {
  public Display.GenericInterpolator<com.mojang.math.Transformation> transformation();
  public Display.BillboardConstraints billboardConstraints();
  public int brightnessOverride();
  public Display.FloatInterpolator shadowRadius();
  public Display.FloatInterpolator shadowStrength();
  public int glowColorOverride();
}

public final class net.minecraft.world.entity.Display$BlockDisplay$BlockRenderState extends Record {
  public net.minecraft.world.level.block.state.BlockState blockState();
}

public class net.minecraft.world.entity.Display$BlockDisplay extends Display {
  public Display.BlockDisplay.BlockRenderState blockRenderState();   // ← 每帧，铁律三指定入口
  protected void updateRenderSubState(boolean, float);
}
```

### 5.3 Emission Mask 可复用的几何入口

```java
public class net.minecraft.client.renderer.block.BlockModelRenderState {
  public static final int[] EMPTY_TINTS;
  public int blockLightCoords;                       // 公开字段

  public void clear();
  public it.unimi.dsi.fastutil.ints.IntList tintLayers();
  public <T> void setupSpecialModel(SpecialModelRenderer<T>, org.joml.Matrix4fc);
  public java.util.List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart>
         setupModel(org.joml.Matrix4fc transformation, boolean);
  public void submit(com.mojang.blaze3d.vertex.PoseStack,
                     net.minecraft.client.renderer.SubmitNodeCollector,
                     int packedLight, int packedOverlay, int tintColor);   // (int,int,int) 三参
  public void submitOnlyOutline(PoseStack, SubmitNodeCollector, int, int, int);
  public void submitWithZOffset(PoseStack, SubmitNodeCollector, int, int, int);
  public boolean isEmpty();
}
```

⚠️ `modelParts` / `renderType` / `specialRenderer` / `transformation` / `tintLayers` 都是 **private**；
要在 Mask 阶段复用「真实模型轮廓」，最稳的路径是
**在原 `submitInner` 上下文里给 `SubmitNodeCollector` 套一层转发**（选择性渲染那套思路），
而不是自己去 `setupModel()` 重新拼几何（会丢掉 special renderer / tint / 随机源）。
`BlockModelRenderState#setupModel` 是 public，可作为「需要自己重建」时的兜底，
但必须自己处理 `BlockDisplayContext`（`DisplayRenderer.BLOCK_DISPLAY_CONTEXT`）。

---

## 6.（e）MC 26.2 Blaze3D 创建 / 绑定 / 绘制 / 释放

### 6.1 管线

```java
public class com.mojang.blaze3d.pipeline.RenderPipeline {
  protected RenderPipeline(net.minecraft.resources.Identifier location,
                           Identifier vertexShader, Identifier fragmentShader,
                           net.minecraft.client.renderer.ShaderDefines shaderDefines,
                           java.util.List<BindGroupLayout> bindGroupLayouts,
                           ColorTargetState[] colorTargetStates,
                           DepthStencilState depthStencilState,
                           com.mojang.blaze3d.platform.PolygonMode polygonMode,
                           boolean cull, VertexFormat[] vertexFormatPerBuffer,
                           PrimitiveTopology primitiveTopology, int sortKey);
  public static RenderPipeline.Builder builder(RenderPipeline.Snippet... snippets);
  public Identifier getLocation();
  public Identifier getVertexShader() / getFragmentShader();
  public ShaderDefines getShaderDefines();
  public java.util.List<BindGroupLayout> getBindGroupLayouts();
  public ColorTargetState getColorTargetState();  // 及 getColorTargetStates()
  public DepthStencilState getDepthStencilState();
  public PolygonMode getPolygonMode();
  public boolean isCull();
  public VertexFormat getVertexFormatBinding(int);
  public PrimitiveTopology getPrimitiveTopology();
  public boolean wantsDepthTexture();
  public int getSortKey();
}

public class RenderPipeline.Builder {
  Builder withLocation(String | Identifier);
  Builder withVertexShader(String | Identifier);
  Builder withFragmentShader(String | Identifier);
  Builder withShaderDefine(String[, int|float]);
  Builder withBindGroupLayout(BindGroupLayout);
  Builder withPolygonMode(PolygonMode);
  Builder withCull(boolean);
  Builder withColorTargetState(int index, ColorTargetState);   // 及单参重载
  Builder withUnusedColorTargetState(int index);
  Builder withDepthStencilState(DepthStencilState | java.util.Optional<DepthStencilState>);
  Builder withVertexBinding(int, VertexFormat);
  Builder withPrimitiveTopology(PrimitiveTopology);
  RenderPipeline.Snippet buildSnippet();
  RenderPipeline build();
}
```

### 6.2 资源创建（`GpuDevice`，`RenderSystem.getDevice()`）

```java
public GpuTexture createTexture(java.util.function.Supplier<String> label, int usage,
                                com.mojang.blaze3d.GpuFormat format,
                                int width, int height, int depthOrLayers, int mipLevels);
public GpuTexture createTexture(String label, int usage, GpuFormat, int, int, int, int);
public GpuTextureView createTextureView(GpuTexture);
public GpuTextureView createTextureView(GpuTexture, int baseMipLevel, int mipLevels);
public GpuSampler createSampler(com.mojang.blaze3d.textures.AddressMode u,
                                AddressMode v,
                                com.mojang.blaze3d.textures.FilterMode min,
                                FilterMode mag, int maxAnisotropy,
                                java.util.OptionalDouble maxLod);
public GpuBuffer createBuffer(Supplier<String> label, int usage, long size);
public GpuBuffer createBuffer(Supplier<String> label, int usage, java.nio.ByteBuffer data);
public CommandEncoder createCommandEncoder();
public CompiledRenderPipeline precompilePipeline(RenderPipeline);
public CompiledRenderPipeline precompilePipeline(RenderPipeline, com.mojang.blaze3d.shaders.ShaderSource);
public void clearPipelineCache();
```

`GpuTexture` / `GpuBuffer` 的 usage 常量：

```java
GpuTexture.USAGE_COPY_DST | USAGE_COPY_SRC | USAGE_TEXTURE_BINDING | USAGE_RENDER_ATTACHMENT | USAGE_CUBEMAP_COMPATIBLE
GpuBuffer.USAGE_MAP_READ | USAGE_MAP_WRITE | USAGE_HINT_CLIENT_STORAGE | USAGE_COPY_DST | USAGE_COPY_SRC
        | USAGE_VERTEX | USAGE_INDEX | USAGE_UNIFORM | USAGE_UNIFORM_TEXEL_BUFFER | USAGE_INDIRECT_PARAMETERS
```

HDR 相关格式（`com.mojang.blaze3d.GpuFormat` 实测存在）：
`R16_FLOAT, RG16_FLOAT, RGB16_FLOAT, RGBA16_FLOAT, R32_FLOAT, RG32_FLOAT, RGB32_FLOAT,
RGBA32_FLOAT, RG11B10_FLOAT`；深度：`D32_FLOAT, D32_FLOAT_S8_UINT`。

### 6.3 RenderPass

```java
// 三种便捷重载 + 完整描述符
public RenderPass createRenderPass(java.util.function.Supplier<String> label,
                                   GpuTextureView colorAttachment,
                                   java.util.Optional<org.joml.Vector4fc> clearColor);
public RenderPass createRenderPass(Supplier<String>, GpuTextureView color, Optional<Vector4fc>,
                                   GpuTextureView depth, java.util.OptionalDouble clearDepth);
public RenderPass createRenderPass(Supplier<String>, GpuTextureView color, Optional<Vector4fc>,
                                   GpuTextureView depth, OptionalDouble,
                                   RenderPass.RenderArea area);
public RenderPass createRenderPass(RenderPassDescriptor descriptor);

// RenderPassDescriptor
public static RenderPassDescriptor create(Supplier<String> label);
public RenderPassDescriptor withColorAttachment(GpuTextureView);
public RenderPassDescriptor withColorAttachment(GpuTextureView, Optional<Vector4fc> clearColor);
public RenderPassDescriptor withUnusedColorAttachment();
public RenderPassDescriptor withDepthAttachment(GpuTextureView);
public RenderPassDescriptor withDepthAttachment(GpuTextureView, OptionalDouble clearDepth);
public RenderPassDescriptor withRenderArea(RenderPass.RenderArea);
```

```java
public class com.mojang.blaze3d.systems.RenderPass implements AutoCloseable {
  public static final int MAX_VERTEX_BUFFERS;
  public void pushDebugGroup(java.util.function.Supplier<String>);
  public void popDebugGroup();
  public void setPipeline(RenderPipeline);
  public void bindTexture(String samplerName, GpuTextureView, GpuSampler);
  public void setUniform(String name, GpuBuffer);
  public void setUniform(String name, GpuBufferSlice);
  public void enableScissor(int x, int y, int w, int h);
  public void disableScissor();
  public void setVertexBuffer(int slot, GpuBufferSlice);
  public void setIndexBuffer(GpuBuffer, com.mojang.blaze3d.IndexType);
  public void draw(int, int, int, int);                 // javap 未带参数名，按位置使用
  public void drawIndexed(int, int, int, int, int);     // 同上
  public void multiDrawIndexed(java.nio.IntBuffer, int, int, int);
  public void multiDrawIndexed(org.lwjgl.PointerBuffer, IntBuffer, IntBuffer, int);
  public void drawIndexedIndirect(GpuBufferSlice, int);
  public <T> void drawMultipleIndexed(java.util.Collection<RenderPass.Draw<T>>,
                                      GpuBuffer, IndexType, java.util.Collection<String>, T);
  public void drawIndirect(GpuBufferSlice, int);
  public void close();          // ← 必须 close（try-with-resources）
}
```

`RenderPass.Draw<T>`（record）：

```java
public Draw(int slot, GpuBuffer vertexBuffer, GpuBuffer indexBuffer, IndexType indexType,
            int firstIndex, int indexCount, int baseVertex,
            java.util.function.BiConsumer<T, RenderPass.UniformUploader> uniformUploaderConsumer);
```

### 6.4 状态对象

```java
public final class DepthStencilState extends Record {
  public DepthStencilState(com.mojang.blaze3d.platform.CompareOp depthTest, boolean writeDepth);
  public DepthStencilState(CompareOp, boolean, float depthBiasScaleFactor, float depthBiasConstant);
  public static final DepthStencilState DEFAULT;
}

public final class ColorTargetState extends Record {
  public ColorTargetState(java.util.Optional<BlendFunction> blendFunction, GpuFormat format, int writeMask);
  public ColorTargetState(BlendFunction blendFunction);
  public static final ColorTargetState DEFAULT;
  public static final int WRITE_RED/GREEN/BLUE/ALPHA/COLOR/ALL/NONE;
  public static final int MAX_COLOR_TARGETS;
}

public final class BlendFunction extends Record {
  public static final BlendFunction LIGHTNING, GLINT, OVERLAY, TRANSLUCENT,
                                     TRANSLUCENT_PREMULTIPLIED_ALPHA, ADDITIVE,
                                     ENTITY_OUTLINE_BLIT, INVERT;
}

public class BindGroupLayout {
  public static BindGroupLayout.Builder builder();
  public java.util.List<String> getSamplers();
  public java.util.List<BindGroupLayout.UniformDescription> getUniforms();
}
```

### 6.5 释放

- `GpuTexture#close()` / `GpuBuffer#close()` / `GpuTextureView#close()` / `GpuSampler#close()`；
- `RenderPass` 必须 `close()`（否则 framegraph 会报 pass 未结束）；
- `CommandEncoder#submit()` 在需要显式提交时调用（Iris 的 framegraph 会自己提交）；
- `GpuDevice#clearPipelineCache()` 只在 shaderpack 重载/资源重载时考虑。

### 6.6 Reverse-Z

Iris JAR 中存在 `net.irisshaders.iris.mixin.UndoReverseZOne/Two/Three/Four/Five`
（以及 `UndoReverseZThree$1`），说明 **MC 26.2 主场景使用 Reverse-Z**，
Iris 在 shaderpack 侧把深度反算回 0..1 的旧约定。
自建 Pass 的深度测试/写入必须按 26.2 的约定（近=1、远=0），
**不要照抄 1.20 时代的 `DepthStencilState(CompareOp.LEQUAL, false)` 直觉**；
Phase 1 需要用「深度可视化」实测确认比较方向（见 §7）。

---

## 7. 未验证项 / Phase 1 必须先做的事

| # | 未验证项 | 为什么要紧 | 建议验证方式 |
|---|---|---|---|
| 1 | `RenderSystem.outputColorTextureOverride` / `outputDepthTextureOverride` 的**读取方**没在 Blaze3D 编码器/GameRenderer/PostChain 里找到 | 决定「写进 Iris 主颜色」是走官方槽位还是走 `GlFramebuffer` | Mixin 打印这两个字段在 `beginTranslucents` / `finalizeLevelRendering` 时的值 + 与 `RenderTargets.get(0).getMainTexture()` 对比 |
| 2 | Iris `RenderTargets` 的 colortex0 是裸 GL 纹理，**不能**直接当 `GpuTextureView` | 决定自建 Pass 用 MC `RenderPass` 还是 Iris `GlFramebuffer` + 裸 GL | 先用 `GlFramebuffer#createFramebufferWritingToMain(new int[]{0})` 画一个纯色三角形，日志打 `getStatus()` |
| 3 | `finalizeGameRendering()` 的调用点未定位 | Bloom 合成要赶在色调映射前 | Mixin `IrisRenderingPipeline#finalizeGameRendering` 打日志即可确认时序 |
| 4 | Reverse-Z 下深度比较方向 | 光束/Bloom 遮挡会全错 | 画深度渐变条 + `CompareOp` 对比截图 |
| 5 | shadow pass 里 `renderShadows()` 与自定义 Pass 的重入 | 光束被写进阴影贴图会出鬼影 | `IrisApi#isRenderingShadowPass()` 断言 + 日志 |
| 6 | `ImmediateState.bypass` 在「管线已被编译过」后无效 | 决定必须在 init 阶段一次性 precompile | 用 `RenderSystem.getDevice().precompilePipeline(pipeline)` 在 `onInitializeClient` 里做一次性编译 |

---

## 8. 复现命令（任何人可重跑）

```powershell
$env:JAVA_HOME = "C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon"
$javap = "$env:JAVA_HOME\bin\javap.exe"
$iris  = "E:\RSEGordon\MC\.minecraft\versions\26.2-Fabric 0.19.3\mods\[基础] iris-fabric-1.11.2+mc26.2.jar"
$mc    = "$env:USERPROFILE\.gradle\caches\fabric-loom\26.2\minecraft-merged.jar"

# 1) 类清单
& "$env:JAVA_HOME\bin\jar.exe" tf $iris | Select-String 'pipeline/|targets/|mixinterface/'

# 2) 签名
& $javap -p -cp $iris net.irisshaders.iris.pipeline.IrisRenderingPipeline
& $javap -p -cp $iris net.irisshaders.iris.pipeline.WorldRenderingPipeline
& $javap -p -cp $iris net.irisshaders.iris.targets.RenderTargets
& $javap -p -cp $iris net.irisshaders.iris.targets.RenderTarget
& $javap -p -cp $iris net.irisshaders.iris.gl.framebuffer.GlFramebuffer
& $javap -p -cp $iris net.irisshaders.iris.pipeline.IrisPipelines
& $javap -p -cp $iris net.irisshaders.iris.api.v0.IrisApi
& $javap -p -c -cp $iris net.irisshaders.iris.mixin.MixinShaderManager_Overrides
& $javap -p -cp $iris net.irisshaders.iris.vertices.ImmediateState

# 3) MC 侧
& $javap -p -cp $mc net.minecraft.client.renderer.entity.DisplayRenderer
& $javap -p -cp $mc 'net.minecraft.client.renderer.entity.DisplayRenderer$BlockDisplayRenderer'
& $javap -p -cp $mc net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState
& $javap -p -cp $mc net.minecraft.world.entity.Display`$RenderState
& $javap -p -cp $mc com.mojang.blaze3d.pipeline.RenderPipeline
& $javap -p -cp $mc com.mojang.blaze3d.systems.GpuDevice
& $javap -p -cp $mc com.mojang.blaze3d.systems.CommandEncoder
& $javap -p -cp $mc com.mojang.blaze3d.systems.RenderPass
```

> 注：本机 `mods` 目录里 Iris 的真实文件名前缀是 `[基础]`（任务书写的是 `[前置]`），
> `client/build.gradle` 已按「显式候选 + `*iris-fabric-*.jar` 通配」两种方式兼容。

---

## 9. 对既有实现的直接影响（Phase 1 待办清单）

1. `IrisCompat` 现在只做两件事（`isShaderPackInUse` / `isRenderingShadowPass`），
   要扩成 **`IrisPipelineAccess`**：`Iris.getPipelineManager().getPipelineNullable()` +
   `@Accessor` 拿 `renderTargets` + `getDepthTexture()`。
2. 现有 `SearchlightCone` 的 `SHADER_SAFE_TYPE`（`entityTranslucentEmissive` 回退）
   **可以保留为「Iris 不可用 / Pass 未就绪」的兜底**，但不再是主路径。
3. 自建 `mcoo_lights:pipeline/searchlight_beam` 在 Iris 下会持续打 error 日志；
   Phase 1 要么用 `IrisApi#assignPipeline(..., IrisProgram.BEACON_BEAM)` 接管，
   要么在 `onInitializeClient` 里 `ImmediateState.bypass = true` + `precompilePipeline(...)`
   **一次性**编译掉，之后正常绘制。
4. 新的 Iris Mixin 配置必须独立（`mcoo_lights.iris.mixins.json`），
   并配 `MixinConfigPlugin`（`shouldApplyMixin` 里判 `FabricLoader.isModLoaded("iris")`），
   **不能**把 Iris 写进 `fabric.mod.json` 的 `depends`。
5. Bloom 的 `brightnessOverride` 读取点确认是
   `BlockDisplayEntityRenderState.renderState.brightnessOverride()`，
   而不是 `BlockDisplayEntityRenderState` 本身。

---

## 10. 基线启动实测记录（Phase 0 验收证据）

### 10.1 启动方式

```powershell
$env:JAVA_HOME = "C:\Users\RSEGordon\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon"
cd <repo>\client
.\gradlew.bat runClient --no-daemon --console=plain
```

- Loom `runs.client.runDir = 'run'` → 运行目录 **`client/run`**（不碰日常 `.minecraft`）。
- Iris/Sodium/Fabric API 由 `stageDevMods` 复制成 ASCII 文件名进 `client/run/mods/`，
  由 Fabric Loader 目录扫描加载（不走 classpath，见 §10.4 的编码坑）。
- 进到标题界面、确认日志后**手动结束进程**（`Stop-Process`），所以 Gradle 侧 `runClient`
  回报非 0 退出码 —— 这是主动终止，不是崩溃。
- 日志：`client/run/logs/latest.log`（每轮已归档为 `latest-with-iris.log` /
  `latest-sodium-fabricapi.log` / `latest-sodium-only.log`）。

### 10.2 结果矩阵

| 轮次 | Iris 1.11.2 | Sodium 0.9.1 | Fabric API | 结果 |
|---|---|---|---|---|
| A（**Phase 0 基线**） | ✅ | ✅ | ✅ | **PASS**：`Mcoo Lights Client 已加载`，Iris 建管线，无 Mixin 失败、无 crash-report |
| B | ❌ | ✅ | ❌ | PASS（标题界面正常） |
| C | ❌ | ❌ | ❌ | **FAIL**：`Couldn't find source for VERTEX shader (mcoo_lights:core/searchlight_beam)` → `Failed to load required shader programs` → 崩溃 |
| D | ❌ | ❌ | ❌（classpath 里还有乱码条目） | FAIL：`RenderTypes.<clinit>` → `NoClassDefFoundError: net/irisshaders/iris/mixinterface/RenderTypeInterface` |

A 轮关键日志（原样摘录）：

```text
[Render thread/INFO] (mcoo_lights) Mcoo Lights Client 已加载：PAPI 客户端着色覆盖生效（服务端无需安装）；L = 客户端渲染面板
[Render thread/INFO] (mcoo_lights) 探照灯自建无雾管线已登记（mcoo_lights:core/searchlight_beam + MATRICES_PROJECTION）
[Render thread/INFO] (Iris) Shaders are disabled because no valid shaderpack is selected
[Render thread/INFO] (Iris) Creating pipeline for dimension minecraft:overworld
[Render thread/INFO] (Minecraft) Using graphics backend OpenGL, using drivers: 3.3.0 NVIDIA 621.47
[Render thread/INFO] (Sodium-GlSurface) OpenGL Renderer: NVIDIA GeForce RTX 4070/PCIe/SSE2
```

`Loading N mods` 中包含 `iris 1.11.2+mc26.2`、`sodium`、`mcoo_lights`、`fabric-api`，
**加载顺序与真实整合包一致**。

### 10.3 本轮暴露的两个既有风险（非本次改动引入）

1. **完全没有 Sodium 时会启动崩溃**（矩阵 C）。崩溃点是模组自己在 `onInitializeClient`
   就登记的自定义管线：MC 26.2 的 `ShaderManager.apply` 在资源重载时要求所有静态管线
   都能编译，找不到 `assets/mcoo_lights/shaders/core/searchlight_beam.{vsh,fsh}` 就整批失败。
   有 Sodium（无论 Iris 在不在）时不复现。**根因未定位**（怀疑与 Sodium 接管/推迟管线
   编译或资源初始化顺序有关），Phase 1 必须先查清，否则「Iris 不装也能玩」只在
   「装了 Sodium」时成立。
2. **Iris 可选性成立**：矩阵 B 证明没有 Iris 也能正常启动；
   `IrisCompat` 的反射兜底逻辑目前只做 `isShaderPackInUse` / `isRenderingShadowPass`，
   Phase 1 扩成 `IrisPipelineAccess` 时保持「Iris 缺席 → 全部反射返回 false」即可。

### 10.4 本机环境坑（只影响构建/启动方式，不影响仓库内容）

- 本会话的沙箱不允许写 `C:\Users\RSEGordon\.gradle`，Gradle 的 dist 锁与 Loom 缓存
  需要可写的 `GRADLE_USER_HOME`。本次做法：把 `wrapper`/`caches/modules-2`/
  `caches/fabric-loom`/`caches/jars-9`（约 2.3 GB）复制到临时目录后
  `set GRADLE_USER_HOME=<temp>` 再构建/启动。**仓库本身不含任何依赖该临时目录的配置。**
- 本机 jar 文件名带中文前缀（`[基础]` / `[钠]`），**不要**用 `runtimeOnly files(...)`
  直接把它们塞 classpath：Gradle→JVM 的参数会按 GBK 重编码成乱码路径，
  Loader 只报 “Class path entries reference missing files”，模块实际不加载
  （矩阵 D 就是这么来的）。`stageDevMods` 复制成 ASCII 文件名到 `run/mods` 是当前验证过的做法。
- 中文日志在 PowerShell 控制台会显示成乱码，但 **`latest.log` 文件本身是正确的 UTF-8**
  （已用字节级校验：UTF-8 解码包含「已加载」，GBK 解码不包含）。
