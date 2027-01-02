# Clair de Mcoo

[简体中文](README.md) · **English**

Client-side lighting and lens enhancement mod for **Minecraft Java 26.2 (Fabric + Iris)** — adding volumetric beams, laser optics, PBR reflections, and Flashback replay lighting. Built for night lighting, searchlights, and cinematic replays.

[Download latest (6.0.15)](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) · [Settings guide](docs/settings.en.md) · [References (Chinese)](REFERENCE.md) · [Report an issue](https://github.com/RSEGordon/Clair-de-Mcoo/issues)

![Prism dispersion, replay lighting and laser reflection](docs/images/clair-6.jpg)

## Quick start

| Item | Requirement |
| --- | --- |
| Runtime | Minecraft Java 26.2, Java 25+, Fabric Loader 0.19.2+ |
| Required | Iris and Sodium for 26.2 (client-side only; no server install needed) |
| Optional integrations | [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) (vehicle effects), HiOre 2.0 (settings panel), Mcoo Lights (searchlights & lasers), Flashback + Vector3 (replay lighting), [One Mcoo in Time](https://github.com/RSEGordon/One-Mcoo-in-Time) (HDR photography) |

1. Download the runtime JAR ending in `+mc26.2.jar` from the [latest release](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) (`-sources.jar` is for development only).
2. Quit Minecraft and place the JAR into your client instance's `mods/` folder. When upgrading, remove older Clair builds (including test builds) and keep your config, Mcoo Lights, and FlyMe files.
3. Launch Minecraft and enable any shader pack in Iris (no shader pack edits required; Clair automatically pauses when shaders are off).

> **Upgrading from 5.x**: Starting with 6.0, headlights, tire smoke, jet exhaust, and contrails moved to the add-on **[Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/releases/latest)**. Install both JARs together to keep vehicle effects (they share one panel and your existing config). For lighting and photography alone, Clair is all you need.

## Key effects

- **[Night scenes](docs/evidence/v4.0.3/distance.png) & [fireworks](docs/evidence/v4.0.2/fireworks.jpg) (base setup)**: World lights fade smoothly with distance, block displays emit contour-matched bloom, firework bloom and starbursts toggle independently, and Voxy distant chunks are supported.
- **[Searchlights](docs/evidence/v4.0.1/glass.jpg) (with Mcoo Lights)**: Follows the lens size and aim of [small, standard, and large moving-head lamps](docs/images/beam-lamps.jpg). Stained glass tints both the beam and projected spot; blocks and entities cast shadows while surfaces retain their textures.
- **[Driving & flight](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) (with Sillage & FlyMe)**: Steering headlights, taillight trails, tire smoke, jet exhaust, and contrails.

**Shader compatibility**: Tested with Iris 1.11.2, Sodium 0.9.1, Complementary Unbound r5.10.1, and Euphoria Patches 1.11.6 (see [earlier pack comparisons](docs/evidence/v4.0.0/packs.jpg)). PBR beam reflections require a shader pack that exposes surface normals and reflectivity.

## Lasers, photography & replay lighting

![In-game laser paths from left to right — mirror reflection, refraction through glass and total internal reflection](docs/images/laser-optics.jpg)

- **Laser optics**: With Mcoo Lights Client 26.12.30 and the [26.46.0 data pack](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases/tag/v26.46.0), lasers support mirror reflection, refraction through glass, and total internal reflection. [Tune core, halo, and reflection limit](docs/settings.en.md#lasers).
- **HDR photography API**: Camera mods can read linear scene light, bloom, diffraction layers, light sources, and visibility via [HDR API v2](docs/hdr-photography-v2.md), handling exposure and Log encoding on the camera side.
- **Flashback replay lighting**: Open **Window → Clair 光线追踪** and enable **接管 Vector3 灯光渲染** to animate point, area, and spot lights on the Vector3 timeline with Clair's shadows, reflections, refraction, and approximate indirect light (opt-in; supports Flashback 0.43.6 with Vector3 1.4.1+mc26.2.r2 or 1.5.0+mc26.2.r1).

## Panel & tuning

With HiOre 2.0, press **H** and open **Clair de Mcoo** in the mod hub (earlier HiOre 26.52.57+ uses the **☰** menu, or bind **Open Clair de Mcoo Panel** in Key Binds; without HiOre, edit `config/clair_de_mcoo.properties`).

![Clair 6.0 settings without vehicle effects](docs/images/panel-6.jpg)

- **Vision glass theme**: Click **主题** at the top right to switch to **Vision** and [adjust lighting against the live world](docs/images/vision-6.0.13.png); frosted blur applies only behind panels while the center view stays clear.
- **Floating tool windows**: Click a category name to switch pages, or click **↗** to pop out floating windows and [edit multiple pages side by side](docs/images/windows-6.0.13.png). Minimize to the bottom bar or double-click the main panel title to reset positions.

| Scenario | Where to adjust (UI uses Chinese labels) |
| --- | --- |
| Beam edges look too sharp | Raise **边缘柔化** and tune **中心聚光** under **体积光束** |
| Keep firework bloom without starbursts | Disable fireworks under **镜头星芒** and keep them on under **镜头光晕** |
| Low FPS in light-heavy night scenes | Click **存为自定义** to save, then try the **Med** preset or lower bloom resolution |
| Missing flight / ground effect pages | Install [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage); **飞行特效** and **地面特效** appear under **场景** |

See [Settings and troubleshooting](docs/settings.en.md) for all options.

## Recent updates

- **[6.0.15 (Chinese)](docs/release-6.0.15.md)** · Overlapping Vision windows keep frosted transparency; About shows the Sillage logo alongside Clair.
- **[6.0.14 (Chinese)](docs/release-6.0.14.md)** · Angled spotlights in Flashback stretch along the projected ray direction, reducing curved bands.
- **[6.0.13 (Chinese)](docs/release-6.0.13.md)** · Vision combines presets and actions into a top toolbar, with a dedicated bottom row for minimized windows.
- **[6.0.12 (Chinese)](docs/release-6.0.12.md)** · Fixes Vision pointer alignment and frosted blur on newer HiOre versions.
- **[6.0.11 (Chinese)](docs/release-6.0.11.md)** · Introduces the Vision glass theme and multi-window live editing.

<details>
<summary>Older 6.0.2 – 6.0.10 updates</summary>

- **[6.0.10](docs/release-6.0.10.md)** · Updated HiOre circular icons; Sillage 1.1.1 card opens Flight Effects directly.
- **[6.0.9](docs/release-6.0.9.md)** · Smoother player/item shadows, improved bright-lamp edge shading, and more portable vehicle halo shader.
- **[6.0.8](docs/release-6.0.8.md)** · Independent beam and spot brightness controls; transparent pixels on held items transmit light with third-person pose shadows.
- **[6.0.7](docs/release-6.0.7.md)** · Added direct HiOre 2.0 Mod Hub button in the bottom left.
- **[6.0.6](docs/release-6.0.6.md)** · Fixed displaced spyglass shadow in third-person animations.
- **[6.0.4](docs/release-6.0.4.md)** · Fixed transparent outer skin layer shadows (verified with 3D Skin Layers) and added CPU occlusion fallback.
- **[6.0.3](docs/release-6.0.3.md)** · Animated water light shafts for downward area lights, fisheye/packed-depth fixes, and separate fixture shader.
- **[6.0.2](docs/release-6.0.2.md)** · Cleaner prism dispersion, smoother area-light rotation behind glass, and occlusion map reuse for stationary fixtures.

</details>

<details>
<summary><strong>Development & building</strong></summary>

Use JDK 25 and the Gradle Wrapper. Point `-PmodsDir` at a folder containing Iris, HiOre, and Mcoo Lights Client for 26.2. Add Flashback 0.43.6 and Vector3 to include replay integration and run `editorShaderTest`. Base builds do not require FlyMe or Sillage.

```powershell
.\gradlew.bat build "-PmodsDir=C:/mods"
```

Version is read from [VERSION](VERSION) and artifacts are written to `build/libs/`. Missing replay dependencies or passing `-PwithoutEditor` produces a `-noeditor` build without replay takeover.

[Rendering pipeline (Chinese)](docs/render-pipeline.md) · [HDR API v2 (Chinese)](docs/hdr-photography-v2.md) · [Java example](docs/examples/ClairPhotoBridgeV2.java) · [Legacy v1 API (Chinese)](docs/hdr-photography-v1.md)

</details>

---

**Mcoo Series**: [One Mcoo in Time](https://github.com/RSEGordon/One-Mcoo-in-Time) · **Clair de Mcoo** · [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) · [Mcoo Like Jagger](https://github.com/RSEGordon/Mcoo-Like-Jagger)

[GPL-3.0-only](LICENSE) · RSEGordon
