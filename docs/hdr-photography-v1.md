# Clair HDR 摄影 API v1

最低版本：Clair de Mcoo **3.2.0**，Minecraft Java 26.2 / Fabric。此接口供客户端使用，需开启 Iris 光影。实现采用独立浮点纹理，摄影端不需要访问 Clair 内部渲染类、替换 Clair 的 GLSL 或重新绘制光束。

## 接口与生命周期

入口 `dev.mcoo.irisaddon.ClairHdrApi`，可用运行版 JAR 作为 `compileOnly`，不要打包进摄影模组。缺少 Clair 或版本较早时，应继续保存原始底图。把类型引用隔离到单独的适配类中，先在客户端初始化阶段探测：

```java
static boolean supportsClairHdr() {
    try {
        Class<?> api = Class.forName("dev.mcoo.irisaddon.ClairHdrApi");
        return Integer.valueOf(1).equals(api.getMethod("version").invoke(null));
    } catch (ReflectiveOperationException | LinkageError absent) {
        return false;
    }
}
```

| 方法 | 约定 |
| --- | --- |
| `static int version()` | 当前为 `1`。用方法查询，以免编译期内联。 |
| `static boolean registerHdrListener(Listener listener)` | 常驻注册一次；同一监听器重复注册返回 `false`。 |
| `static boolean unregisterHdrListener(Listener listener)` | 传入原监听器；成功移除返回 `true`。已选中的本帧回调仍可能执行。 |
| `Listener.wantsCapture(int width, int height)` → `boolean` | 渲染线程同步查询。只在本帧已有匹配尺寸的 HDR 底图时返回 `true`。不要在此方法改动 GL 状态。 |
| `Listener.onLightTexture(int texture, int width, int height)` → `void` | 成功时对每个选中监听器调用一次，提供本次主画面全部光束的合计增量。 |

时序：Iris 色调映射前摄影端取得本帧底图 → `renderFinalPass` 后 Clair 查询快门 → 每盏灯在遮挡图复用前按原几何和采样器重绘增量 → 次级光线深度感知上采样 → 同步回调 → Iris `finalizeLevelRendering` 返回时摄影端可保存 PNG 和 EXR。

- 纹理为 `GL_TEXTURE_2D`，第 0 级 `GL_RGBA32F`，尺寸等于此时的主渲染目标。RGB 非负、黑色为零，A 不使用。读取时左下原点，与 `glGetTexImage` 的底图对齐。不要预先翻转其中一层。
- 纹理为只读借用，同一轮各监听器共享。回调返回前完成读取或复制到自己的资源；禁止跨帧保存 ID、改纹理参数、删除或异步读取。恢复自己改动的 GL 状态，包括 PBO 和像素打包参数。Clair 恢复自身绘制状态，监听器异常不会中断其他监听器或正常画面。
- 所有监听器都拒绝时不创建目标、不重绘、不回读。Clair 自身始终不做 GPU 回读。无贡献时可收到全黑层。光影关闭、重载中无有效渲染、分配或绘制失败等情况可能没有回调。请在本帧结束、取消或超时时清除待合成底图，不要留给下一帧。光影重载、窗口尺寸变化后无需重新注册。

## 接入 One Mcoo in Time

[完整 Java 示例](examples/ClairPhotoBridge.java) 与摄影端的 `float[]` 交错 RGB 布局一致。确认接口存在后再加载适配类，复用一个实例。以下三处均在渲染线程执行：

```java
// 1. 仅 EXR 快门帧，Capture.beforeToneMap 取得底图后
bridge.arm(hdr, w, h);
// 2. 回调已在 Capture.finish 之前就地加到 hdr。finish 的 finally 和取消路径都调用：
bridge.disarm();
// 3. 摄影端退出或停用时
bridge.close();
```

不要同时启用旧的光束重放或 PNG 差分补光。PNG 仍读取正常主画面。若底图与主画面尺寸不符，示例会跳过；有动态分辨率需求时由摄影端显式做空间对齐和重采样。

## 数值口径与边界

以相对光照单位输出，推荐先用 `EXR.rgb = base.rgb + gain * light.rgb`，`gain = 1`。曝光和显示变换放在合成之后。主光束输出 `radiance × beamOpacity`，镜面分支再乘原镜面权重；主光斑为压缩前 `reflected × 0.85`。次级光束与光斑共用正常路径的四点深度感知上采样，输出 `radiance × uMaxOpacity + 未压缩的 litDelta × 0.85`。按 RGB 加法累积，无场景底色、指数压缩、Screen Blend、显示限幅或输出 Gamma，允许超过 1。

这不是物理标定的绝对亮度。光束仍采用 Clair 的强度、雾色和介质权重；光斑材质响应依赖 Final Pass 后的场景色副本，镜面依赖兼容光影的材质数据及 PBR/倒影开关。不同光影的预曝光可能需要不同 `gain`。v1 不含 Bloom、星芒、载具点光源、尾焰或展示实体局部照明。

## 同帧验证

![同帧 PNG、HDR 底图、独立光照层与合成 EXR](evidence/hdr-v1/same-frame.png)

使用 One Mcoo in Time 0.1.0-alpha.2 的隔离测试副本接入监听器，Minecraft 26.2、Iris 1.11.2、Complementary Unbound r5.10.1 + Euphoria Patches 1.11.6。夜间探照灯穿过玻璃，白色分支和绿色透射光均出现在独立光照层及合成 EXR。下排预览降低 1.5 EV，显示变换仅用于制作预览图。

1. 在同一次快门分别保存原始 RGB 底图、借用纹理读出的增量及合成后的 FLOAT EXR。以 float32 逐通道验证 `max(abs(exr - (base + light)))`，四组均为 0。增量全部有限且非负，854×480 与 960×540 的峰值分别为 2.144929、2.148259。
2. 控制组覆盖未注册、已注册但只拍 PNG、注销后拍摄；四次请求合计四次交付。重复注册返回 `false`。分别在查询和交付时主动抛出异常，正常监听器仍收到图层。
3. 从 854×480 切换至 960×540 后拍摄，再重载 Iris 光影拍摄。尺寸匹配，读取时 `glGetError()` 均为 0。
