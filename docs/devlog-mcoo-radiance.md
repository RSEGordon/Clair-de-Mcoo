# 六天、51 个着色器、三万行代码：从零手搓 Minecraft 26.2 + Iris 光影渲染增强引擎「Mcoo Radiance」全记录

> **项目地址**：[RSEGordon/Mcoo-Radiance](https://github.com/RSEGordon/Mcoo-Radiance)  
> **技术栈**：Minecraft 26.2 · Fabric 0.19.3 · Iris 1.11.2 / 1.11.4+ · Sodium 0.9.1 · OpenGL 3.3 Core  
> **规模统计**：2026 年 12 月 12 日 – 12 月 17 日 · 59 次提交 · 82 个 Java 文件 · 32,681 行代码 · 51 个 GLSL 330 着色器 · 发布至 `v2.3.9`

---

## 0. 缘起：为什么非要「不改光影包、不改官方 JAR」硬搓一套渲染管线？

故事的起点很朴素：在 **Minecraft 26.2** 里装上 **Iris 光影**（Complementary Unbound、Photon、Iteration T / RP）之后，很多本来在原版里非常酷炫的视觉效果，一开光影就集体「阵亡」了：

- `mcoo-lights-client` 的探照灯体积光束被光影的 composite 或路径追踪链直接抹掉，甚至刷满屏 `Missing program`；
- 机场跑道上几千个 `BlockDisplay` 边灯、PAPI 灯、指示灯牌在光影下失去了原本通透的 HDR 辉光；
- `flymetothemcoo` 里的协和超音速客机、日蚀 500 喷气机、云雀特技机、野马跑车——着陆灯光束、航行灯、尾迹云、加力尾焰、烧胎浓烟、高速尾灯流光，在光影下要么半月形硬裁切，要么压根不兼容。

如果为了兼容，要求玩家「魔改光影包」或者「替换魔改版主模组 JAR」，体验会极其割裂。所以我们一开始就立下了四条死规矩：

1. **零光影包修改**：不写任何针对特定光影的 `gbuffers_*` 补丁，一套代码通吃 Complementary / Photon / Iteration T / RP；
2. **零官方 JAR 修改**：官方 `mcoo-lights-client` 和 `flymetothemcoo` 原样放进 `mods/`，一字不改；
3. **零硬依赖**：Iris、Mcoo Lights、Fly Me to the Mcoo、HiOre 全部通过条件 `IMixinConfigPlugin` + 反射桥接软接入，缺谁都不崩；
4. **仅在开启 Iris 光影时接管**：关闭光影的瞬间 100% 休眠，原模组行为逐字节保持原样。

听起来像给自己套了四副手铐跳舞。但也正是这四条限制，逼出了后面一路上最有趣的图形学设计和最刺激的踩坑故事。

---

## 1. 第一幕：找到那扇「唯一的后门」（Phase 0 → Phase 3）

### 为什么不能插在 `gbuffers_translucent` 或 `deferred`？

早期最大的教训就是：不同光影包的内部世界千差万别。Complementary 在 deferred 之后做天空和体积云，Iteration RP 跑完整路径追踪，Photon 有一套自己的 `colortex` ping-pong 顺序。你把光束画在中间某个阶段，轻则被雾和云覆盖，重则因为 `colortex` 翻转状态不对直接黑屏。

### 妙妙点子 ①：`FinalPassRenderer` 之后的统一合成口

反查 Iris 1.11.2 管线源码后，我们发现了一个所有光影包都绕不开的「黄金时刻」——**`FinalPassRenderer.renderFinalPass()` 刚刚结束、HUD/GUI 还没开始绘制之前**：

- 此时完整的 3D 世界画面（含光影天空、体积云、水面反射、ToneMapping）已经稳稳躺在 `gameRenderer.mainRenderTarget()` 里；
- Iris 的场景深度纹理 `depthtex1`（不透明深度）和 `depthtex0`（含半透明深度）仍然完好无损；
- Shadow Pass 可以干脆利落地一刀跳过，绝不污染阴影贴图。

从这一刻起，Mcoo Radiance 有了属于自己的「后处理+前向体积渲染小引擎」：所有体积光束、微体素阴影、光学折射、BlockDisplay HDR Bloom、尾迹云、加力尾焰、车辙印、烧胎烟、星芒，全都在这个统一出口里按物理先后顺序依次渲染。

### 单层封闭外包络光锥 & 真实轮廓 Bloom

- **告别「洋葱圈」光束**：传统做法是画 3 层嵌套空心圆锥，侧面看全是硬边和接缝。我们改用**单层封闭圆锥外包络 + `glCullFace(GL_FRONT)` 反转剔除只画背面**——片元着色器解析求解相机射线与圆锥的进出点 `[tEnter, tExit]`，再用 Beer-Lambert 透射公式积分。哪怕玩家直接走进探照灯柱子里面，背面依然完整覆盖屏幕，光束丝滑连续、绝不消失。
- **拒绝「方块包围盒」假光晕**：机场跑道上有大量末地烛、灯笼、红石灯、楼梯灯做的 `BlockDisplay`。我们没有偷懒画一个发光圆球，而是直接复用 MC 已经烘焙好的 `BakedQuad` + 真实方块贴图图集，先做 1:1 真实模型轮廓（支持 Alpha 镂空裁剪）的半分辨率 HDR `Emission Mask`，再跑 3 级 `RGBA16F` Ping-Pong 可分离高斯模糊 + Screen Blend 软肩合成，采样 `depthtex1` 做到 100% 不隔墙发光。

![Phase 3 体积光束与 Block Display 真实轮廓 Bloom](evidence/phase3/01_complementary_beam_bloom.png)

---

## 2. 第二幕：在纯 OpenGL 3.3 里手搓「光追 + 光纤 + 骨骼阴影」（v1.4 → v2.0）

光束画出来之后，很快遇到了灵魂拷问：**挡在光束前面的柱子、染色玻璃、楼梯、栅栏门、甚至走过去的玩家，能不能在光束和墙面上投出实时阴影和折射？**

### 妙妙点子 ②：纯 GPU 3D 环形体素滑窗 DDA（`GpuVoxelGrid`）

在 CPU 上给每盏灯打几千条 `level.clip()` 射线，稍微多放几盏灯帧率就崩了。我们干脆把玩家周围 `256 × 128 × 256` 格世界搬进了显卡里的一张 3D 纹理：

- **环形寻址（Toroidal Wrap）**：玩家移动时不需要整张纹理搬家，只按 `16×16×16` 区块段增量更新新进入视野的区块，每帧严格控制在 0.6ms 预算内；放墙、拆墙、摆玻璃，1 秒内阴影实时响应。
- **单帧全屏烘焙**：每盏灯渲染前，用一个全屏三角形片元着色器，对 `64×64`（4,096 条）乃至 `128×128`（16,384 条）圆盘射线并行跑 Amanatides & Woo 3D 网格 DDA，一张 `64×64` 遮挡图在 RTX 4070 上只耗时 ~0.2ms。
- **延迟光斑伪照亮**：同一张遮挡图顺手做一次屏幕空间延迟聚光灯——在绘制前把 `mainRenderTarget` 拷贝一份作为原场景纹理（绝不边读边写），用 `depthtex1` 反投影加硬件偏导 `dFdx / dFdy` 重建真实方块面法线，算 `N·L` 把墙面和地面真正「打亮」，柱子后面干净落出实时暗影，染色玻璃还能像原版信标一样多层混色投射出红蓝光斑！
- **小插曲（v1.5.2）**：染色玻璃投影边缘最初出现了明显的锯齿阶梯，一查是因为未命中射线的距离哨兵值写成了 `NO_CROSSING = 1e6`，跟普通距离双线性插值直接插炸了！改成**先解码后做 4×4 Cubic B-Spline 滤波**，墙面彩色光斑瞬间丝滑。

![GPU DDA 柱子实时阴影与染色玻璃投影](evidence/addon-r2a/03_surface_spot_stained_glass_comp.png)

### 妙妙点子 ③：16×16×16 微体素调色板——让火把、栏杆和活板门投出精细阴影（v1.11 → v1.12.4）

方块级 DDA 遇到楼梯、半砖、铁栏杆、栅栏门、伸出的活塞杆就露馅了——它们只占方块的一小部分。

为了不在显存里爆炸，我们在 `BlockModelVoxelizer` 里做了一套 **16-bit `GL_RG8` 4096 槽微体素调色板**：
- 首次遇到某个非完整方块状态时，直接读取 MC 烘焙后的 `BakedQuad`（含纹理透明通道裁剪！），把它精准体素化成一个 `16×16×16` 的微体素模板，打包存进一张共享微体素图集；
- 主 3D 网格纹理里只存 16-bit 槽位索引！当 GPU DDA 射线撞进一个微体素格子时，自动切入二级 `16×16×16` 步进；
- **特别踩坑**：打开的栅栏门和活板门一开始偶尔会被判成实心挡光，原因是单轴薄板在边界微偏移下被误填了。我们加了「2 轴围合判别」，让敞开的栅栏门通道与窗洞保持 100% 透光，同时连伸出的活塞推杆都能在墙上投出细长的真实杆影。

![火把、栅栏门与活板门的微体素精细阴影](evidence/v111-model-occlusion/01_block_model_shadows_torch_fencegate_trapdoor.png)

### 妙妙点子 ④：3D 骨骼实体光空间阴影图（`EntityModelShadowPass`）

方块的阴影精细了，但玩家、村民、载具走过光束时，用轴对齐包围盒（AABB）投出来的是一块方正的「黑砖头」。

于是我们在 `v1.11.0` 干了件大胆的事：对于进入光锥包围盒的实体，直接调用 MC 26.2 的 `EntityRenderDispatcher.extractEntity` + `submit`，传入我们自己写的轻量级 CPU `SubmitNodeCollector` 与 `CaptureConsumer`，**零反射地把实体当帧真实动画姿态下的所有三角面抓出来**，一次 `glDrawArrays` 光栅化到一张 `256×256` 的 `GL_R32F` 光空间深度图！玩家抬手、跑步、挥剑，探照灯光柱里的体积人影和墙面剪影全都是 60–120 FPS 丝滑同步的真实轮廓。

![玩家与生物真实 3D 模型轮廓剪影](evidence/v111-model-occlusion/02_entity_model_silhouette_shadow.png)

### 妙妙点子 ⑤：真·逐射线光学引擎与 12 次全内反射「玻璃光纤」（v1.10 → v2.0）

光束打到水面和玻璃上能不能真正折射、反射、色散？我们一路从解析近似升级成了 `DynamicOpticalRayPass`：
- **Vogel 螺旋自适应采样**（64 / 144 / 256 基础射线，宽光束自动自适应加密 up to 4×）；
- 每条射线在微体素表面计算真实法线，按**斯涅尔定律**折射入水（带水下体积散射增强和动态焦散）、按**菲涅尔公式**反射；
- 穿过玻璃棱镜自动分出**连续彩虹光谱色散**；
- 当光束以掠射角射入长条玻璃管时，甚至支持最高 **12 次全内反射（TIR）导光**——真的能在 Minecraft 里搭出一根会拐弯的玻璃光纤！
- 到了 `v2.0.0`，又进一步读取 LabPBR 资源包的法线/粗糙度贴图与 Complementary/Euphoria 的 `colortex4` 表面反射通道，让探照灯光束在湿润地面、金属块和抛光台阶上映射出真实的 PBR 倒影。

![玻璃棱镜彩虹色散与水下全内反射](evidence/v112-dynamic-rays/04_rainbow_prism_and_water_tir.png)

---

## 3. 第三幕：深度缓冲与显存的「暗黑宇宙」——一路踩过的五大硬核天坑

做图形学最刺激的部分，往往不是新功能写出来那一刻，而是画面突然出现离奇 Bug 时一层层剥洋葱的过程。这六天里，有五个坑印象极其深刻：

### 天坑 ①：Iris 1.11.2 Forward-Z vs Iris 1.11.4+ Reverse-Z，以及 SpongeMixin 的「反探测」

MC 26.2 原生启用了 Reverse-Z 与 `GL_ZERO_TO_ONE` 裁剪空间。Iris 1.11.2 用一组 `UndoReverseZOne..Five` Mixin 把它强行掰回了传统 Forward-Z；而 Iris 1.11.4+ 删掉了这组 Mixin，改用 GLSL Depth Transformer，保留了原生 Reverse-Z 深度缓冲，但暴露给光影的 `gbufferProjection` 却依然是 Forward-Z！

结果一升 Iris 1.11.4+，我们所有自绘 3D 几何体近半截全被裁得干干净净。

更阴间的是第一版探测代码写了 `Class.forName("net.irisshaders.iris.mixin.UndoReverseZFour")`——**SpongeMixin 严禁直接加载 `@Mixin` 类，直接拦截抛异常**，导致 Iris 1.11.2 被误判成了 Reverse-Z！

**解法**（`v1.6.1–v1.6.2`）：
1. 改用 `Iris.class.getClassLoader().getResource("net/irisshaders/iris/mixin/UndoReverseZFour.class") != null` 做纯字节码资源存在性探测，零副作用；
2. 渲染本模组全部 GL 3.3 Pass 前调用 `pushStandardClipControl()` 临时把 `ARBClipControl` 切回 `GL_NEGATIVE_ONE_TO_ONE`，`finally` 中无条件恢复，一套着色器完美兼容两个时代的 Iris。

### 天坑 ②：`depthtex0` vs `depthtex1` 的世纪拉锯战（一直打到 v2.3.9！）

这是整个项目跨度最长的一条暗线：

1. **第一回合（v1.4.2）**：玩家模型和 3D Skin Layers 走的是 `RenderTypes.entityTranslucent`，它们**只存在于 `depthtex0`，不存在于 `depthtex1`**。只用 `depthtex1` 时，探照灯会直接穿透第三人称玩家身体；但直接用 `depthtex0` 的话，玻璃和水又会把光束全挡死。当时我们想了个妙招：同时采样两个深度，当 `depthtex0` 比 `depthtex1` 更近时，去查 3D 体素网格——如果那个位置是玻璃/水就保持 `depthtex1`，如果是空气就说明是半透明实体（玩家），提升到 `depthtex0`！
2. **第二回合（v2.3.0）**：玩家潜进水里或者站在玻璃后面时，体素网格里那个位置是水/玻璃，上述规则失效，光束又穿透了水下玩家！于是我们新增了 **`BeamSceneDepth`**：把 `depthtex1` 拷进一张私有深度 FBO，再用 `EntityModelShadowPass` 把玩家和附近实体的真实 3D 模型直接光栅化叠进去，一劳永逸解决水下/玻璃后玩家遮挡。
3. **第三回合（v2.3.9，终极反转）**：螺旋桨飞机一开着陆灯启动，机翼前方突然出现**两个跟着螺旋桨疯狂旋转的深灰色实心大方块**，把跑道灯光切得粉碎！
   - 破案结果让人拍案叫绝：`flymetothemcoo` 的高速旋转螺旋桨模糊盘（`propeller_blur_ring`）是一张挂在 `RenderTypes.entityTranslucent` 上的正方形贴图面片（四角透明、中间是半透明圆环）。
   - 一方面，`EntityModelShadowPass.submitCustomGeometry` 抓载具模型塞进 `BeamSceneDepth` 时，没跳过半透明 `RenderType`，把整个无透明裁切的**正方形面片**当实心墙画进了深度图；
   - 另一方面，着色器里遗留的 `depthtex0` 提升逻辑又把模糊盘再抬了一遍！
   - **终极闭环**：在 `submitCustomGeometry` 中跳过 `sortOnUpload()` 及 `translucent / glow / beacon` 类半透明自定义几何体（而玩家走 `submitModel` 不受影响），并在 `BeamSceneDepth` 生效时通过 `uPromoteFullDepth = 0` 关闭盲目 `depthtex0` 提升。机身、机翼、实体桨叶与第三人称玩家全部精准挡光，着陆灯光束则丝滑穿透旋转桨盘与玻璃座舱！

### 天坑 ③：GTX 980 Ti + ImmediatelyFast 的 `nvoglv64.dll` 驱动级闪退（v2.3.0）

有用户反馈在 Potato 档切 CPU 2D 时，游戏直接连 Java 异常都不报，在 NVIDIA 驱动 `nvoglv64.dll` 里硬崩。

顺藤摸瓜排查 OpenGL 状态机，抓到了一个极其隐蔽的元凶：**`ImmediatelyFast`** 在渲染过程中会绑定 `GL_PIXEL_UNPACK_BUFFER`（PBO），而我们的纹理上传代码直接传了 Java `ByteBuffer` 给 `glTexImage2D`！在 PBO 仍处于绑定状态时，OpenGL 会把 `ByteBuffer` 的内存地址当成 PBO 偏移量去读，驱动当场越界崩溃。

**解法**：所有纹理上传前显式 `glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0)` 并重置 `GL_UNPACK_*` 对齐参数，同时把 Potato 档默认改为超轻量的 `GPU DDA 16×16`，彻底根治驱动闪退。

### 天坑 ④：体积光束暗部阴影里的「规则白点」（v2.3.2）

站在探照灯光束内部看向被遮挡的阴影区域时，阴影边缘会出现一排细密规则的白色噪点。根因是原先用 10 点 IGN 抖动步进积分，当步长跨过阴影跳变面或染色玻璃边界时，离散采样会产生高频采样误差。

我们在 `VolumetricBeamRenderer` 里把 10 点采样升级为 **10 段加权区间积分 + 边界 3 步有界二分**——只在相邻端点发生阴影、染色或接触面跳变时才在区间内二分定位精确边界，既干掉了白点，又没引入暴涨的采样数。

### 天坑 ⑤：机场 3,072 个 `BlockDisplay` 无损暴涨 4.4 倍帧率（v2.3.1）

机场跑道和航站楼场景一口气摆了 3,000+ 个 `BlockDisplay`（跑道灯、滑行道灯、机位标牌），一开光影帧率直接掉到 **52 FPS**——而且哪怕**背对整个机场**看空地，帧率竟然还是 **53 FPS**！

用户提了铁律：**绝对不做降画质 LOD，绝对不能丢视觉细节，背对机场时探照灯和车灯的光柱依然必须正常照出来**。

我们逐帧做 Profile 抓出四大真凶，打出一套纯无损组合拳：
1. **静态 `BlockModelRenderState` 模板缓存**（`BlockModelResolverMixin`）：几千个相同的跑道灯其实在每帧重复解析同一份方块模型！按 `BlockState` 缓存静态模板，零重复构建；
2. **默认 `noCulling` 的保守世界 AABB 视锥剔除**（`BlockDisplayCullingMixin`）：原版很多 `BlockDisplay` 没配裁剪框，导致背对机场时 3,000 个展示实体全都在傻傻提交！我们给它们算精确保守世界包围盒做视锥剔除，并**精准豁免探照灯实体**，保证背对探照灯时漫天光柱照样存在；
3. **`@Unique` 实体直挂缓存字段**（`BlockDisplayCacheMixin`）：消灭每帧几千次 `HashMap` 查找与反射（`IrisCompat` 也改零反射）；
4. **Iris 阴影 Pass 剪枝**：极小的自发光灯泡与远处微小灯壳对阴影图贡献为零，直接跳过阴影 Pass。

**3,072 个 `BlockDisplay` 实测结果**：
- 面对机场：**~52 FPS → ~107 FPS**（翻倍）
- 背对机场：**~53 FPS → ~235 FPS**（4.4 倍！）

---

## 4. 第四幕：天空与赛道的浪漫——尾迹云、协和尾焰、烧胎烟与车辙印

把光束和灯具的底层打牢之后，项目进入最过瘾的「电影级特效狂飙期」。

### 天空篇 ①：从「20Hz 烟花粒子」到「会穿云隐没的真 3D 体积尾迹云」（v1.6 → v1.8.3）

原版飞机尾迹是每秒 20 颗离散烟花粒子，一拉机动就像撒了一串爆米花。

1. **翼尖涡流丝带（v1.6）**：满帧率（60–144 FPS）追踪翼尖平滑坐标，按转弯向心过载（G-load）实时调制浓淡，用 FBM 涡旋噪声画出柔顺的翼尖气动凝结丝。
2. **真 3D 光线步进蓬松尾迹云（v1.7 → v1.8.3）**：
   - 自动读取当前 Iris 光影包的 `CLOUD_ALT1` 云层高度，云层之下只出短时机动翼尖凝结，飞到高空冷空气层才从发动机喷口拉出高空冰晶尾迹云；
   - 最初的圆柱体积步进看着像一根「大白香肠」。我们在 `v1.8.1` 引入**三尺度 3D 云噪声域扭曲（Domain-Warped Billow）**，让云团轮廓自由鼓包 + 凹谷雕琢 + 太阳方向自阴影 + Crow 不稳定性起伏，贴脸看也像光影自带体积云一样绵软蓬松；
   - `v1.8.3` 再补上**光影体积云层遮挡**：射线穿过光影云层区间时结合 `uSceneColor` 判别云朵与蓝天缝隙，让飞进云海的尾迹云自然隐没，穿出云隙又透出来。

![高空日落真 3D 体积尾迹云](evidence/v180-contrail/02_high_alt_volumetric_sunset.png)

### 天空篇 ②：开关尾迹云必崩的「隐藏地雷」（v2.3.3）

在测试协和客机时，只要在光影下把「尾迹云总开关」关掉，客户端立刻原地闪退：
```text
IllegalStateException: Missing elements in vertex:
  at BufferBuilder.endLastVertex(BufferBuilder.java:157)
  at WingWakeRenderer.vertex(WingWakeRenderer.java:135)
```

反查字节码发现这颗雷其实藏了很久：`flymetothemcoo` 原生 `WingWakeRenderer` 借用了原版 `RenderTypes.beaconBeam`，它在 MC 26.2 原版 `BLOCK` 格式里没法线，但开 Iris 光影后会被扩展成带 `Normal` 的 `TERRAIN` 格式——而 `WingWakeRenderer.vertex()` 漏写了 `setNormal()`！平时我们的尾迹云一直开着、盖住了它，一关开关它才第一次跑进 Iris 光影当场爆雷。

我们在不改官方 JAR 的前提下加了一个 60 行的 `WingWakeIrisMixin`：开接管或 Shadow Pass 时拦截 `submit`，关闭接管回退原生时在 `vertex()` 末尾自动补齐 `setOverlay(NO_OVERLAY)` 与 `setNormal(pose, 0, 1, 0)`，从此随便开关稳如泰山。

### 天空篇 ③：协和奥林匹斯 593 体积尾焰的 5 次迭代 + 官方 API 对接（v2.3.3 → v2.3.8）

为了让协和客机的 4 台奥林匹斯 593 发动机在光影下告别硬邦邦的多边形贴片，我们新增了纯 GPU 3D 体积光追尾焰 Pass（`IrisJetFlameRenderer`），一口气迭代了 5 个版本：

- **v2.3.3**：第一版上线，结果夜空里 3 通道一起饱和过曝成了纯白光柱；
- **v2.3.4 / v2.3.5**：改成保持 RGB 比例的统一能量映射 + 三段明暗分明的橙红马赫环 + 游戏时钟平滑点燃/收束（暂停时火焰自动定格），并在正后方视角限制光程避免叠曝；
- **v2.3.6**：对照用户给出的无粒子参考图彻底重塑——喷口根部留一小段暖白高温热芯，往后丝滑过渡到 7.2 米细长金橙→铜橙连续焰流，弱化马赫环，零粒子、零火星；
- **v2.3.8**：正式对接 `flymetothemcoo 26.57` 新增的官方 `FlyMeApi` / `EngineStatus` 引擎喷口 API！
  - `JET`（如日蚀 500）：只拿精确喷口世界坐标拉高空尾迹云，绝不喷火；
  - `AFTERBURNING_JET`（如协和及未来所有加力机）：常态干推力随油门呈较短柔和的橙红尾焰（50% 油门 ~1.3m，100% 油门 ~2.5m），开启加力模式平滑拉长至 7.2m 完整暖白热芯长焰，同时通过回调返回 `true` 让 `flymetothemcoo` 原生隐藏模型内置多边形替代焰面。
  - **险些踩中的数学坑**：反查 `ExhaustPort.snapshot` 字节码时发现它构造的 `(right, up, direction)` 是**左手正交系**！如果直接喂给背面光追单位盒，`GL_FRONT` 剔除会整个翻转。提前用 `up = normalize(axis × right)` 重建右手基，一次点亮！

### 赛道篇：从「烧胎白球」到「彩色扬尘、车辙印与高速尾灯流光」（v2.2.0 → v2.3.7）

当 `flymetothemcoo` 加入地面跑车后，我们给地面载具也配齐了一套光影特效：

- **真实车轮锁死**：纯世界坐标变换缓存的车型局部轮位，彻底脱离相机偏移，哪怕 CPU 满载掉帧，车辙印也绝不抖动错位；
- **3D 体积烧胎烟 & 16 色路面扬尘**：沙子、红沙、沙砾、16 色混凝土粉末、泥土、雪地自动按方块原色扬起柔和尘雾，且**烟雾和扬尘会被车灯、尾灯、探照灯与周围光源实时内部散射照亮**；
- **踩坑（v2.2.1）**：第一版烧胎烟在高浓度叠加下过曝成一团实心白球，通过保色 ToneMapping、合法预乘 Alpha 上限与烟雾内部自阴影，终于调出了翻滚绵密的立体质感；
- **高速尾灯流光（v2.3.0）**：车速 `>= 27 m/s` 时，从纯红尾灯/刹车灯（严格排除琥珀色转向灯，防止打转向灯时拉出黄色鬼影！）拉出 3× Catmull-Rom 弯道细分的 HDR 流光丝带；
- **轮式转向车辙印修复（v2.3.7）**：开启轮式转向原地转圈烧胎时，旧逻辑误判「车身速度接近 0」导致每秒往车身方向盖三次横刺短印，草地反复叠印还变成纯黑圆环。改成**按每个车轮接地点实际位移展开与判静止**、重复绕圈复用旧轮印，并为草地（浅褐绿）、木板（棕）、混凝土（深灰）、沙地与雪地分别定制压痕深浅。

### 镜头与 UI 篇：真实光学星芒 & 不掉笔画的 CJK 面板

- **镜头光圈星芒**：严格按真实摄影光学规则——偶数叶片出 $N$ 道芒、奇数叶片出 $2N$ 道芒（`4→4`、`5→10`、`6→6`、`7→14`、`8→8`、`9→18`）；配合 3 级 Masaki Kawase 屏幕空间连续指数拖尾，连 **Voxy 远景 LOD** 的城市与机场灯光都能自带柔和星芒，同时屏蔽飞机座舱小仪表灯防糊脸。
- **HiOre 面板 CJK 清晰度修复（v2.3.0）**：MC 中文点阵字库每个 GUI 像素对应 2 个纹素，非整数缩放一旦低于 `2×` 就会整笔整笔掉字。我们把 `IrisAddonPanelScreen` 改成强制整数 `guiScale` + 约 70% 屏高的紧凑比例，加上顶部常驻的 6 档性能预设条（`Potato / Low / Med / High / Ultra / 自定义 + 存为自定义`），调参像专业图形工具一样顺手。

![5 片光圈 10 道星芒实测](evidence/addon-r4/02_starburst_5blades_10spikes.png)

---

## 5. 幕后效率神器：用 Python + ModernGL 在 1 秒内离屏验着色器

在 Minecraft 里调着色器最痛苦的是什么？改两行 GLSL → 编译打包 → 启动客户端等 60 秒 → 进存档 → 召唤协和起飞看一眼……

后期我们在临时目录搭了一套**纯离屏 RTX 4070 GLSL 测试脚本**（Python + ModernGL）：直接从 `.java` 源码里正则抽出真正的 `VERTEX_SHADER` / `FRAGMENT_SHADER`，在 1 秒内把不同视角（0° / -36° / 60° / 90°）、不同油门/加力、白天/黑夜、Forward-Z / Reverse-Z 以及遮挡剔除全部跑一遍，并自动拼出新旧版本像素对比图！再加上 Gradle `microRayTest` 自动化回归检查微体素求交、LabPBR、尾迹气象和加力过渡包络，大大加速了后期 `v2.3.2 → v2.3.9` 的高速迭代。

---

## 6. 写在最后

回头看这短短六天的提交记录，从最初 `Phase 0` 连「光影的深度纹理到底是 Forward-Z 还是 Reverse-Z」都要打探针一点点试，到如今拥有：

- Shaderpack 无关的 Iris 渲染统一接入层；
- 256³ GPU 环形体素 + 16³ 微体素调色板 + 3D 骨骼实体阴影 + 12 跳光纤折射引擎；
- 3,000+ `BlockDisplay` 无损提速 4.4 倍的缓存与剔除体系；
- 飞机的真 3D 体积尾迹云、FlyMe API 驱动的常态/加力体积尾焰、透桨盘着陆灯；
- 汽车的轮锁车辙印、受光散射体积烧胎烟、16 色扬尘与高速尾灯流光。

最核心的体会其实就两句话：

1. **永远尊重字节码和实测数据**——无论是 SpongeMixin 的类加载禁区、ImmediatelyFast 遗留的 PBO、Iris 1.11.4 的 `GL_ZERO_TO_ONE`，还是 `ExhaustPort` 的左手坐标系与螺旋桨模糊盘的 `sortOnUpload()`，真正省时间的从来不是猜，而是直接用 `javap`、Profile 和离屏渲染把真相拍在桌面上。
2. **克制与物理感比堆亮度更重要**——把过曝的白柱子压回橙红渐变、把实心棉条般的尾迹云雕琢出空气通透感、把纯黑烧胎圆环还给草地应有的浅褐压痕，画面才会真正像电影，而不是「发光模组」。

感谢一路一起试飞、截崩溃日志、给参考图、甚至顺手给 `flymetothemcoo` 补出官方 `EngineStatus` API 的最佳拍档！下一站见 ✈️
