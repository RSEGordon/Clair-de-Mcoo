# Clair HDR 摄影 API v2

最低版本 **Clair de Mcoo 3.3.0**，Minecraft Java 26.2 / Fabric，客户端开启 Iris 光影。入口 `dev.mcoo.irisaddon.ClairHdrApiV2`。旧入口 `ClairHdrApi.version()` 仍为 `1`，原有消费者不需要重编译。

## 可选接入

运行 JAR 用作 `compileOnly`，不打包 Clair。把对 v2 类型的引用放到单独适配类中，先在客户端探测。能力位 `1 | 2 | 4 | 8` 分别代表场景、Bloom、星芒、光源数据；只检查实际需要的位。

```java
static boolean supportsV2(int required) {
    try {
        var api = Class.forName("dev.mcoo.irisaddon.ClairHdrApiV2");
        int bits = (int) api.getMethod("capabilities").invoke(null);
        return (int) api.getMethod("version").invoke(null) == 2 && (bits & required) == required;
    } catch (ReflectiveOperationException | LinkageError absent) {
        return false;
    }
}
```

推荐按 v2 → [v1](hdr-photography-v1.md) → 仅 Iris 底图选择一条路径。**v2 SCENE 已经包含完整 v1，不能同时加上 v1、屏幕差分或旧光束重放。**

```java
import static dev.mcoo.irisaddon.ClairHdrApiV2.*;

// 以下放在可选适配类内。pendingExr、preview 由摄影端管理。
final Listener camera = new Listener() {
    public Request request(int w, int h) {
        if (pendingExr) return new Request(SCENE | BLOOM | STARS | SOURCES, new Lens(5, 1.2f, 1f));
        return preview ? new Request(SOURCES, null) : null;
    }
    public void onFrame(Frame f) {
        if (f.scene() != 0) addOnce(f.scene());
        if (f.bloom() != 0) addOnce(f.bloom());
        if (f.stars() != 0) addOnce(f.stars());
        if (f.visibility() != 0) previewLights(f.sources(), f.visibility());
    }
};
// 初始化时 register(camera)，退出或停用时 unregister(camera)。
```

`addOnce`、`previewLights` 为摄影端逻辑。参见 [可编译 Java 示例](examples/ClairPhotoBridgeV2.java)：`new ClairPhotoBridgeV2(null)` 注册，`beforeToneMap` 读到底图后 `bridge.arm(hdr, w, h, true, true, new Lens(5, 1.2f, 1f))`，`finish` 的 `finally`、取消和超时时 `bridge.disarm()`，关闭时 `bridge.close()`。若已接入 v1，请同时移除临时修改 Clair 全局配置的代码。只拍 PNG 且不需要取景数据时无需 arm。

## 时序、纹理与合成

- `register` / `unregister` 返回注册表是否改变，同一监听器重复注册无效。按本轮快照查询，监听器异常分别隔离。所有查询、交付均在渲染线程的 `afterFinalPass` 内。`request(w,h)` 在主光束前，v1 在光束后，v2 的 `onFrame` 在 Bloom 后、Iris `finalizeLevelRendering` 返回前。一次订阅只交付一次，不要跨帧保留快门状态。
- `null` 或 `layers=0` 表示跳过。未订阅不增加捕获绘制，Clair 不做光照或可见度 GPU 回读。相同请求复用本帧目标，不同镜头独立生成星芒。每张完整光照层显存约为 `宽 × 高 × 16` 字节；实时取景推荐只请求 `SOURCES`。
- 三张图均为主画面尺寸的只读 `GL_TEXTURE_2D`，level 0、`RGBA32F`、左下原点。RGB 非负，黑色为零，忽略 Alpha。纹理 ID `0` 表示未请求或不可用；成功但无贡献时是黑色。缺失、取消、重载或尺寸不匹配时丢弃本帧增量，不沿用旧纹理。纹理在 `onFrame` 返回前消费或复制，不能修改、删除或异步持有。自行恢复改变的 GL 状态，尤其是纹理绑定、PBO、像素打包、FBO 和混合状态。
- `SCENE`：主光束、镜面权重、折射/反射、光斑、载具灯面、点光源与世界灯光晕，以及正常启用的 BlockDisplay 局部照明。展示实体原模型已经在 Iris 底图内，不再叠模型。没有尾焰、烟尘和尾迹。
- `BLOOM`：原生灯面、展示实体和已开启光晕的激光共用的 HDR 发光遮罩经模糊后的三级加权结果，保留 0.74 增益，在显示压缩前取值。与场景点光源自身的光斑分开。关闭屏幕展示实体光晕后，摄影请求仍会采集灯面。激光是否写入遮罩由 `bloom.laserHaloEnabled` 控制。
- `STARS`：仅光圈衍射，不含光源核心。`Lens(blades, intensity, length)` 分别接受 3–16、0–16、0.4–2，奇数叶片产生双倍芒数。`null` 使用 Clair 的叶片、强度和长度。省略 `STARS` 或 `BLOOM` 即关闭相应摄影层，不影响游戏画面、全局设置或磁盘。请求层可以独立于游戏效果开关；灯光采集仍遵守亮度、尺寸、距离和分类阈值。
- `EXR = base + sceneGain × scene + bloomGain × bloom + starGain × stars`，各增益建议从 1 开始。各层在线性加法域累积，不含底图、Screen Blend、输出 Gamma、显示限幅或额外预曝光。不保证绝对物理标定：光斑、展示实体局部照明仍借用显示空间的表面颜色，灯光保留原始颜色、材质及美术增益。按光影包的底图预曝光校准增益，最后统一做曝光和色调映射。

## 仅光源数据

`Frame.sources()` 是只读候选列表，`visibility()` 是 `N × 1` 的 RGBA32F 纹理，N 为列表长度。第 i 项可见度用 `texelFetch(visibilityTex, ivec2(i, 0), 0).r` 读取，范围 0–1。没有候选时返回空列表和纹理 0。不要把列表索引当跨帧 ID，也不要对已遮挡处理的三张图再次乘可见度。

- `Source.kind()` + `id()` 在当前世界内标识灯位。`WORLD` 取方块坐标，`DISPLAY` 取实体 ID，`VEHICLE` 取载具实体和模型局部灯位。重绑、模型替换和切换世界后应清空跟踪。对应游戏端已采集的点光源，并非全世界灯具枚举。
- 从 3.3.2 起，烟花闪光与火花增强使用 `FIREWORK`。ID 仅在该粒子存活期间使用，取景器应允许未知类型。柔光进入 `SCENE`，衍射进入 `STARS`，原版火花本体仍在底图。世界方块放大到能分辨灯面时，点光效果平滑退出，`SOURCES` 仍提供原始灯位和投影半径。
- `u/v` 为屏幕归一化中心，左下原点；`depthBlocks` 为正向视空间深度（格），不是到相机的欧氏距离。`radiusPixels` 是发光体投影半径，不含衍射扩展。`red/green/blue` 为方向及亮度加权后的相对 RGB，尚未乘遮挡和镜头响应。
- 遮挡沿用点灯的中心与圆盘采样。完全被挡的点可返回 0，提前剔除的灯也可能不在列表。玻璃检查需要可用的不透明深度和体素材质；无法验证材质时保守使用完整深度。

## 验证记录

![同机位 PNG、三张浮点图层和同帧双镜头对照](evidence/hdr-v2/layers.png)

在 One Mcoo in Time 的隔离副本中测试。Minecraft 26.2、Iris 1.11.2、Complementary Unbound r5.10.1 + Euphoria Patches 1.11.6。图中上方两个橙色灯为测试注入的载具点灯和灯面，下方包括真实的 BlockDisplay、原版灯笼和末地烛。浮点层仅为展示做了色调映射。

- 在 854×480 固定机位下，分别单订阅场景、Bloom、星芒，与同机位全订阅时的对应 FLOAT EXR 对比，三项最大绝对差均为 0。同一帧另一个订阅者使用 5 叶光圈，得到 10 芒，6 叶订阅者仍为 6 芒。
- 改为 960×540，加载完成后及重载光影后，三盏展示灯的可见度均为：石墙后 0、无遮挡 1、玻璃后 1。7 个光源 ID 在改尺寸和重载前后保持一致。全局 Bloom 和星芒为关闭时，单独请求仍有导出，两开关保持关闭。
- 空场景三个图层峰值均为 0。仅请求光源时，三张全尺寸纹理均未交付。测试还覆盖 v1 同帧订阅、重复注册、注销、请求与交付异常隔离。

![FlyMe Silvia S15 实车灯光分层](evidence/hdr-v2/s15.png)

另使用 FlyMe 26.67.134 和 Silvia S15 1.0.7 在夜间固定追车视角测试。开灯后两颗尾灯有独立 ID，重载光影前后两者的 ID 未变。960×540 下场景光、Bloom 和星芒的通道峰值分别为 5.764、0.322、0.665；同帧 v1 光束峰值为 0.827。预览采用同一裁切区域。

## 5.0.1 的回放灯光时序

`Listener.afterEditorLights()` 默认返回 `false`，继续在 Iris 最终阶段交付。仅当安装了支持的 Vector3 适配、所有本帧订阅者都返回 `true` 时，Clair 才把交付推迟到 Vector3 本帧灯光绘制完成时。使用该选项的摄影端也要在灯光完成后运行镜头计算。纹理仍仅在 `onFrame` 回调期间有效。中断的帧不会在下一帧补发。

## 5.1.0 的回放光束

开启接管时，三类回放灯直接在 Clair 的体积光程序里绘制。线性场景层在当前灯的遮挡数据被下一盏灯覆盖前累加，辉光沿用原生光晕合成。延后交付的监听器仍然在 Vector3 灯光阶段结束时收到一次回调。成功接管后跳过 Vector3 灯光绘制及其纹理叠加。仅在使用 Vector3 原生灯光时读取它的表面光和体积光缓冲。
