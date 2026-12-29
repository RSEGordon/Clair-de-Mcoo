# Clair de Mcoo 6.0.5

**Minecraft Java 26.2 · Fabric 客户端**

## 靠近灯阵、转动远灯时更流畅

以前即便选了 GPU 遮挡，远处的灯也可能反复切回 CPU 计算。灯头持续转动时，刚上传的遮挡数据还没来得及用，就要重新准备。灯越多、档位越高，卡顿越明显。

- 远灯现在也能用 GPU 计算遮挡。多盏灯共用同一区域的方块数据，小幅转向时可以继续用，阴影按灯头的实际朝向更新。
- 光线遇到整段空气可以直接跨过去，经过方块、染色玻璃和水面时仍逐格判断。各档位的遮挡图分辨率和体积光采样数保持不变。
- 只有整束光都在画外时才跳过直射绘制。身后的灯照进镜头时仍然可见，镜面反射和次级光路单独处理。
- CPU 兜底改为分批计算。静止的灯复用遮挡图，方块或实体变化时只重算受影响的射线。

## 测试与资源占用

在独立单人存档里，让两盏位于玩家身后 129 格的探照灯来回摆动。按 Potato 到 Ultra 切换档位，交换版本启动顺序测了两轮。五档的 P95 帧时间都比上一轮候选版 RC2 低。实际改善取决于灯具分布、光影和硬件。

远灯首次需要额外体素图集时会占用约 32 MiB 显存。等待上传、容量不足或 GPU 遮挡不可用时，仍会使用 CPU 兜底。

[五档测试数据与截图对比](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/docs/occlusion-performance-6.0.5-rc.3.md)

本次提供源码和更新说明。[构建方法](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/README.md)见项目首页的开发者部分。

[完整改动](https://github.com/RSEGordon/Clair-de-Mcoo/compare/v6.0.4...v6.0.5) · [English](https://github.com/RSEGordon/Clair-de-Mcoo/blob/v6.0.5/README.en.md)
