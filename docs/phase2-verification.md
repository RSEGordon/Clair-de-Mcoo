# Phase 2C 验收报告：单层真体积光锥（3 处数学修复 + 色温 / Beer-Lambert 质感）

- 日期：2026-12-12
- 客户端版本：`26.12.22+mc26.2`（`client/VERSION`）
- 环境：Minecraft 26.2 / Fabric Loader 0.19.3 / Iris 1.11.2 / Sodium 0.9.1 /
  Fabric API 0.160.0 / JDK 25 / NVIDIA RTX 4070 / 854×480（原生 F2）
- 截图条件：`-Dmcoo.iris.probe=false`（未传 `-Pmcoo_probe`），F1 隐藏 HUD；
  4 款光影：Complementary Unbound r5.10.1、Photon v1.3b、Iteration T 3.2.0、Iteration RP Alpha 0.8.9

---

## 1. 结论

Phase 2C 把 Iris 下的探照灯光束收敛为**单层真体积光锥**，并修完了上一轮目视验收定位的
3 个数学/视觉问题：

1. `intersectCone()` 的射线距离上限由错误的 `coneLen` 改为 `INF`，短射程灯从远处看不再整条消失；
2. `tCut` 按 `axisDot` 正负分别夹紧 `tExit` / `tEnter`，迎面回望时不再出现半屏灰块伪影；
3. 5 点积分加入局部截面通量归一化 `spreadNorm`，灯口细颈亮、远端平滑弥散，
   不再“下面暗、上面一团亮云”倒挂。

质感上：白光束改用**暖白灯芯 → 冷雾白外缘**的自然色温；最终颜色走
**Beer-Lambert 透射上限** `(1 - exp(-radiance)) * 0.68`，最亮也只吃掉 68% 背光，
石砖纹理、玻璃格线、夜空星星始终清晰透出；穿过红/蓝染色玻璃时保持玻璃色相。

4 款光影实机日志均 `glError=0`、无真实 `Missing program`、`depthtex1` 可用、
Shadow Pass 由 `onAfterFinalPass` + `skipShadowPass()` 双重保护跳过。

---

## 2. 单层真体积光锥算法

### 2.1 几何

- 静态**单位圆锥**网格：顶点 `(0,0,0)`，底面 `z=1`、半径 `1`；
  32 段侧面 + 32 段远端封盖，共 `32×6 = 192` 个顶点，初始化时上传一次 VAO/VBO，
  **零每帧顶点重建**。
- 每盏灯只改 5 个 uniform：`uApex`、`uSideScaled`、`uSide2Scaled`、`uAxisScaled`、
  `uViewProj`，外加逐灯标量。
- 绘制时 `GL_CULL_FACE` + `glCullFace(GL_FRONT)`，**只画背面**。圆锥是凸的，
  相机在光束外或走进光束内部，每个被覆盖像素都恰好命中一个背面三角形：
  没有三层叠壳，也就没有“洋葱圈”和层间多边形缝隙。

### 2.2 片元：闭式求交 + 5 点解析积分

对每个像素：

1. 用 `depthtex1`（不透明深度）反投影出真实场景欧氏距离 `tScene`（不是 z 差近似，
   广角 FOV 也精确）；
2. 闭式射线-单叶圆锥求交得到 `[tEnter, tExit]`，并夹到 `[0, tScene]`；
3. 在区间中点取一次扇区 `cut`，只截断整条光程（不逐采样点判决，避免墙沿被量化成 5 圈洋葱环）；
4. 在 `[tEnter, tExit]` 上取 5 个解析采样点，累加 `tint × radial × axialFalloff × depthSoft × dt × spreadNorm`；
5. Screen Blend：`GL_ONE, GL_ONE_MINUS_SRC_COLOR`，片元输出 `vec4(outColor, 0.0)`，RGB 写掩码 `0x7`。

### 2.3 逐扇区遮挡 / 玻璃染色查表

每帧每盏灯把 `BeamOcclusion.Sector` 写进一张 **128×4 RGBA32F** 纹理
（`glTexSubImage2D`，约 8 KB/灯）：

```text
y=0 : (cut, crossing0, crossing1, crossing2)      无交界面填 1e6
y=1 : (color0.rgb, 1)                             玻璃前（纯白）
y=2 : (color1.rgb, 1)                             穿过第 1 层玻璃后的染色
y=3 : (color2.rgb, 1)                             穿过第 2 层玻璃后的染色
```

扇区编号与 `SearchlightCone.radials()` 完全一致：`side = axis × up`、
`side2 = axis × side`；片元用 `atan(dot(perp,uSide2), dot(perp,uSide))` 反算扇区号，
再用整数 `texelFetch` 命中同一扇区，边界零偏移。

---

## 3. 3 处关键数学修正

### 3.1 Bug #1：`s1` 初始化错误（射线距离上限）

**旧代码**：`float s1 = coneLen;` 把射线参数 `t` 的上限误写成圆锥轴长。
相机距短射程灯（如 `range=25`）超过 25 格时，`tExit` 被错误压到 25 以内，
整条光束直接消失。

**修正**：

```glsl
float s0 = 0.0;
float s1 = INF;   // 射线距离上限是无穷，不是 coneLen
```

轴向平面的 `[0, coneLen]` 约束仍由 `ta/tb` 夹紧；`INF` 会在后面被 `tScene` 与
`renderLength` 正常收口。

### 3.2 Bug #2：`tCut` 在 `axisDot < 0` 时符号反了

**旧代码**：不管 `axisDot` 正负都做 `tExit = min(tExit, tCut)`。
从灯的前方/侧面迎面回望（`axisDot < 0`）时，cut 平面其实在相机后方，
应抬高 `tEnter` 而不是压低 `tExit`，否则出现半屏截断灰块（`04.12.34.png` 左侧巨型灰块）。

**修正**：

```glsl
if (axisDot > 1.0e-6) {
    float tCut = (midCut - uBeamStart - rayCov) / axisDot;
    tExit = min(tExit, tCut);
} else if (axisDot < -1.0e-6) {
    float tCut = (midCut - uBeamStart - rayCov) / axisDot;
    tEnter = max(tEnter, tCut);
} else if (rayCov > midCut - uBeamStart) {
    discard;
}
```

### 3.3 Bug #3：穿透光程随半径线性膨胀，灯口暗、远处亮

**原因**：射线穿过圆锥的弦长 `dt` 随局部半径 `maxR` 线性增大；不做归一化时，
远处宽截面的积分远大于灯口细颈，形成“下面暗、上面一团亮云”的倒挂。

**修正**（5 点积分循环内）：

```glsl
float spreadNorm = 1.0 / max(0.85, 0.55 + maxR * 0.55);
accum += tint * radial * axialFalloff * depthSoft * dt * spreadNorm;
```

`maxR` 很小时 `spreadNorm` 被 `0.85` 下限托住，灯口保持明亮聚束光芯；
`maxR` 增大后按局部截面通量弥散，远端平滑衰减。配合 `axialFalloff`
（`smoothstep(0,0.025,u) * pow(1-u,1.55)`）得到“灯口亮、远端淡”。

---

## 4. 色温与 Beer-Lambert 透射质感

### 4.1 自然色温（拒绝死纯白）

白光束（`tint` 饱和度低）在片元里按局部半径 `rNorm` 混色：

```glsl
vec3 warmWhite = vec3(1.0, 0.96, 0.87);   // 卤素/氙气暖白（灯芯）
vec3 rimWhite  = vec3(0.88, 0.93, 1.0);   // 柔和冷雾白（光锥外缘）
vec3 naturalWhite = mix(warmWhite, rimWhite, smoothstep(0.0, 1.0, rNorm));
tint = mix(naturalWhite, tint, smoothstep(0.08, 0.40, tintSat));
```

- 未染色白光：中心暖白，向外缘轻微过渡到冷雾白，不是 `#FFFFFF`；
- 穿过红/蓝染色玻璃（高饱和 `tint`）：`smoothstep(0.08, 0.40, tintSat)` 趋于 1，
  完全保留玻璃色相，不被暖白/冷白稀释。

### 4.2 Beer-Lambert 半透明透射上限

```glsl
vec3 outColor = (1.0 - exp(-radiance)) * 0.68;
```

- 数学上 `outColor < 0.68`，Screen Blend 下背景至少保留 32% 的自身颜色；
- 石砖纹理、玻璃格线、夜空星星不会被糊成死白；
- `INTENSITY = 0.55` 是在默认 `range=100 / angle=45° / brightness=100%` 下
  按“清晰有立体感、灯口亮芯自然、仍能透出背后方块”实机标定的值；
- `brightness=30%` 明显柔和偏暗，`150%` 明显更亮但仍保留透度（见 `23_params_*.png`）。

### 4.3 交叉光束

Screen Blend 天然处理两束光交叉：`src + dst*(1-src)`，交叉处自然提亮，
没有加色混合的发灰黑边，也不会过曝成纯白。

---

## 5. 三灯参数联动

测试场（仅在 `client/run/saves` 的本地测试存档，不提交）三盏并排探照灯，
同 75°（弧度 `1.309`）斜射夜空，三盏灯与相机均在画面内：

| 屏幕位置 | 射程 | 张角 | 亮度 | 预期 |
|---|---:|---:|---:|---|
| 左 | 25 | 15° | 30% | 短、细、暗，光束很快收束 |
| 中 | 80 | 45° | 100% | 中等长度/宽度，默认标定亮度 |
| 右 | 160 | 70° | 150% | 长、宽、最亮，明显铺满画面 |

三项参数分别走 `BeamConfigStore` 的服务端共享总线（0 尺寸交互箱 `CustomName`：
`mcoo_beam <range> <angle>` + `mcoo_beam_light <percent>`），
片元里射程进 `uRange`、张角进 `uTanHalf/uCosHalf`、亮度进 `uBrightness`，
三者互不耦合：改射程只改轴向长度，改张角只改锥面开口，改亮度只改整体强度。

---

## 6. 日志审计

| 光影 | Beam Pass | `glError` | `Missing program` | 深度源 | 备注 |
|---|---|---|---|---|---|
| Complementary Unbound | candidates=10 / drawn=10 | 0 | 无真实缺失（仅一句“不再产生 Missing program 日志”） | `depthtex1(noTranslucents)` | 主场景 10 盏灯全绘制 |
| Photon v1.3b | 已激活 | 0 | 无 | `depthtex1` | 青色玻璃染色正常 |
| Iteration T 3.2.0 | 已激活 | 0 | 无 | `depthtex1` | 无天空 composite 擦除 |
| Iteration RP Alpha 0.8.9 | 已激活 | 0 | 无 | `depthtex1` | 路径追踪链下正常 |

- **Shadow Pass 跳过**：光束只在 `IrisStageHooks#onAfterFinalPass`（主管线 final pass 之后）
  调用；`skipShadowPass()` 再用 Iris API + ShadowRenderingState 双重判据兜底，
  阴影 pass 内直接 `clear()` 并 return，不产生任何光束 draw。
  probe 关闭时该保护不打印专用日志，但 4 款包日志中均无 shadow-pass 期间的光束 pass / GL 错误，
  final pass 的 Beam Pass 又均已激活，可反证阴影 pass 未绘制。
- **无 Iris 启动**：临时移出 `iris-*.jar`（保留 Sodium + Fabric API）启动到主菜单，
  `IrisMixinPlugin` 因类缺失拒绝全部 Iris Mixin，日志零 Mixin 报错，模组正常加载；
  验证后已把 `iris-*.jar` 移回 `client/run/mods`。

---

## 7. 9 张实机原生 F2 截图

目录：`docs/evidence/phase2/`，全部为 854×480、HUD 隐藏、`-Dmcoo.iris.probe=false`。

| # | 文件 | 场景 | 自查结论 |
|---|---|---|---|
| 0 | `00_no_shader_beam.png` | 无光影基线 | 原 Mcoo 光束不退化；无 Iris 体积光锥 |
| 1 | `01_complementary_beam.png` | Complementary 主场景 | 单层光锥、无洋葱圈；灯口亮、远端淡；透出石墙/星空 |
| 2 | `02_photon_beam.png` | Photon 主场景 | 光束与染色玻璃正常，无截断伪影 |
| 3 | `03_iteration_t_beam.png` | Iteration T 主场景 | 天空 composite 后光束仍保留，无死白 |
| 4 | `04_iteration_rp_beam.png` | Iteration RP 主场景 | 路径追踪链下光束正常，无 GL 错误 |
| 5 | `20_occlusion_wall.png` | 不透明石墙遮挡 | 墙面软交界截断，墙后零漏光，无半屏灰块 |
| 6 | `21_occlusion_glass.png` | 红/蓝染色玻璃 | 无洋葱圈，红/蓝染色通透，能看清玻璃格线与背后石砖 |
| 7 | `22_occlusion_tinted_glass.png` | 遮光玻璃 | 光束在遮光玻璃处截断，墙后零漏光 |
| 8 | `23_params_brightness_angle_range.png` | 三灯参数对比 | 左 25/15°/30%、中 80/45°/100%、右 160/70°/150% 一眼可辨 |

SHA256：

```text
00_no_shader_beam.png                  D0F838BD745950A43E08FA6C7E9A2E13EDCEE59695EF8169C9088B239A0D45B3
01_complementary_beam.png              33E856AB040E65F791A671DD18CFCB4F72E7031E1B94FA5BFCF305CD690D63FB
02_photon_beam.png                     2000F420B0327DF88AA316157FED48950417EF6FFF7300B2707245E60705DB12
03_iteration_t_beam.png                8EEE707445BDFDDF0CAA47FE9476445422166613DF0FC736363F4CB2F2A207F4
04_iteration_rp_beam.png               E1F6DCBE301750FBA297B5224399A03BE2AD7E0BDDCC23E2FB08A6EE197347F1
20_occlusion_wall.png                  FFAD3C82CCF6519FC0524FEEACF2F266A36837796727B1C0100E7747EB715135
21_occlusion_glass.png                 95F8D770281D423ACAD92973939CFE5CA67D837EAEB6DF1E5C3FDDAFF57AAF83
22_occlusion_tinted_glass.png          4FC9919930F2C2CE282C147B0A711969CE3CF926126FCDC7E94CB7A2ADAF05CD
23_params_brightness_angle_range.png   B4BF4315F06A3E2D9878B5FAE7E5209F3B20A69C379BBC6983FF251C4A17F187
```

---

## 8. 构建与提交

- 构建命令：
  `.\client\gradlew.bat -p client clean build --no-daemon --console=plain --no-watch-fs`
  （`GRADLE_USER_HOME` 指向仓库内 `.gradle-user`，避免沙箱外写）
- 构建产物：`client/build/libs/mcoo-lights-client-26.12.22+mc26.2.jar`
- 本地提交：`feat(phase2c): 单层真体积光锥 3 处数学修复 + 自然色温/Beer-Lambert 质感 + 9 图验收`
  （最终 hash 见本轮回复）
- 说明：截图仅提交 `docs/evidence/phase2/*.png`；`client/run/`、`client/build/`、`.probe/`
  均不提交；未执行 `git push`。
