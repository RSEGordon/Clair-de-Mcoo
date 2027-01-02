# Clair de Mcoo

[简体中文](README.md) · **English**

Clair de Mcoo adds lighting and lens effects to Iris shaders on **Minecraft Java 26.2**. Shine a light through stained glass to cast color on a wall. In Flashback, widen an area light to soften the shadow of a window frame.

[**Latest version**](https://github.com/RSEGordon/Clair-de-Mcoo/releases/tag/v6.0.15) · [Settings guide](docs/settings.en.md) · [Release notes](https://github.com/RSEGordon/Clair-de-Mcoo/releases) · [Report an issue](https://github.com/RSEGordon/Clair-de-Mcoo/issues)

![Prism dispersion, replay lighting and laser reflection](docs/images/clair-6.jpg)

**[6.0.15 release notes (Chinese)](docs/release-6.0.15.md)** · Overlapping Vision windows keep their frosted transparency. About shows the Sillage logo alongside Clair when both mods are loaded.

**[6.0.14 release notes (Chinese)](docs/release-6.0.14.md)** · In Flashback, light from a spotlight hitting a wall at an angle now spreads along the projected ray direction, reducing curved bands in bright areas.

**[6.0.13 release notes (Chinese)](docs/release-6.0.13.md)** · Vision combines presets and actions in a full-width toolbar. Minimized windows now have a dedicated row at the bottom.

**[6.0.12 release notes (Chinese)](docs/release-6.0.12.md)** · Fixes pointer alignment in Vision on newer HiOre versions. Clicking the down arrow minimizes the window again, and the frosted glass blurs only the scenery behind each panel.

**[6.0.11 release notes (Chinese)](docs/release-6.0.11.md)** · The new Vision glass theme lets you adjust lights in the live world with multiple floating settings windows. A soft fade indicates more settings above or below.

**[6.0.10 release notes (Chinese)](docs/release-6.0.10.md)** · HiOre now shows matching circular icons. With Sillage 1.1.1 installed, its card opens the flight effects page directly.

**[6.0.9 release notes (Chinese)](docs/release-6.0.9.md)** · Smoother shadows for players and held items, improved edge shading under bright lamps, and a more portable vehicle halo shader.

**[6.0.8 release notes (Chinese)](docs/release-6.0.8.md)** · Adjust beam and surface brightness independently in Clair and in Flashback when Clair renders Vector3 lights. Held items now cast shadows that follow third-person poses and respect texture transparency.

**[6.0.7 release notes (Chinese)](docs/release-6.0.7.md)** · On HiOre 2.0, open the mod hub directly from the Clair panel using the new button below the mod switcher.

**[6.0.6 release notes (Chinese)](docs/release-6.0.6.md)** · Fixes a second, displaced spyglass appearing with third-person player animations and beam occlusion. The visible item and its shadow now follow the same pose through the lift and hold.

**[6.0.4 release notes (Chinese)](docs/release-6.0.4.md)** · Transparent pixels in the outer skin layer no longer cast shadows. Tested with both the near 3D mesh and the distant flat overlay in 3D Skin Layers. Fixtures fall back to CPU occlusion when the GPU cannot generate a shadow map.

**[6.0.3 release notes (Chinese)](docs/release-6.0.3.md)** · Downward area lights cast moving shafts through water. The renderer handles a final fisheye pass and a packed depth viewport on recognized Iris pipelines. A separate fixture shader keeps the editor water solver out of ordinary lamp draws.

**[6.0.2 release notes (Chinese)](docs/release-6.0.2.md)** · Prism exits show fewer isolated streaks. Small rotations of an area light no longer cause an abrupt change in brightness through glass. Stationary fixtures reuse valid occlusion maps, including lights behind the camera that illuminate the shot.

## Upgrading from 5.x

**For driving or flying, install [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/releases/latest) alongside Clair.** Starting with 6.0, the add-on supplies vehicle lights, tire smoke, jet exhaust and contrails. Both JARs use the same panel and existing settings. For lighting and photography alone, download Clair.

## Installation

Use **Java 25 or later**, **Fabric Loader 0.19.2 or later**, and builds of Iris and Sodium for Minecraft 26.2. Install Clair on the client only. The server needs no changes.

1. Download the JAR ending in `+mc26.2.jar` from the [latest release](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest).
2. Quit Minecraft and put the JAR in your instance’s `mods/` folder. When upgrading, remove older Clair builds, including test builds. Keep your settings and your original Mcoo Lights and FlyMe files.
3. Start Minecraft and enable a shader pack in Iris. Clair automatically stops applying its effects when you turn shaders off. You can use the pack as shipped.

## Choose your effects

- **[Night scenes](docs/evidence/v4.0.3/distance.png) and [fireworks](docs/evidence/v4.0.2/fireworks.jpg)** work with the base setup. Lights fade with distance, and bloom follows the shape of block displays. Firework bloom and starbursts have separate switches. Voxy adds support for distant terrain.
- **[Searchlights](docs/evidence/v4.0.1/glass.jpg) · Mcoo Lights**. Clair follows the lens size and aim of [small, standard and large moving-head lamps](docs/images/beam-lamps.jpg). Stained glass tints the beam and the spot it casts. Blocks and entities cast shadows, and the illuminated surface retains its texture.
- **[Driving and flight](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) · Clair de Mcoo: Sillage**. Add Fly Me to the Mcoo and a compatible vehicle pack for steering headlights, taillight trails, smoke and contrails.

**Shader compatibility.** The S15 night drive was tested with Iris 1.11.2, Sodium 0.9.1, Complementary Unbound r5.10.1 and Euphoria Patches 1.11.6. See the [shader pack comparisons](docs/evidence/v4.0.0/packs.jpg) for earlier tests. PBR beam reflections require a shader pack that exposes surface normals and reflectivity.

## Lasers and photography

![In-game laser paths from left to right — mirror reflection, refraction through glass and total internal reflection](docs/images/laser-optics.jpg)

With Mcoo Lights Client 26.12.30 and the [26.46.0 data pack](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases/tag/v26.46.0), aim a laser through glass at an angle. Watch the beam bend at each face. To see it bounce inside the glass, start inside and aim almost parallel to the surface. [Tune the core, halo and reflection limit](docs/settings.en.md#lasers).

For camera mods, [HDR API v2](docs/hdr-photography-v2.md) provides linear light layers for the scene, bloom and diffraction, plus light sources and visibility. The camera handles exposure and Log encoding.

## Lighting a Flashback replay

Open **Window → Clair 光线追踪** and enable **接管 Vector3 灯光渲染**. Animate point, area and spot lights on the Vector3 timeline. Clair handles shadows, reflections, refraction and approximate indirect light when enabled. This integration is opt-in and supports Flashback 0.43.6 with Vector3 1.4.1+mc26.2.r2 or 1.5.0+mc26.2.r1.

## Adjust the look

With HiOre 2.0, press **H** and choose **Clair de Mcoo** in the mod hub. Select a category on the left and scroll the settings on the right. At the top right, the grid opens the mod hub and **×** saves and closes the settings panel. The **×** on a floating window closes only that window.

Clair follows the hub theme by default. Click 主题 at the top right until you reach **Vision** to [adjust lighting in your world](docs/images/vision-6.0.13.png). Panels move against the pointer and a soft highlight follows it along their edges. Only the glass blurs the view beneath it. The sample lamp appears only when you open settings from the title screen.

**Click the name to switch pages or ↗ to open a tool window.** The frosted highlight on the left tracks the main panel on the right. Hover over another category and click ↗ to [edit two pages side by side](docs/images/windows-6.0.13.png). You can open several tools at once. Click ↗ again to bring an existing window forward.

Click a category’s name to move its window into the main panel. You can also use 移回主面板 on the window or double-click its title. Use the down arrow to minimize and the round icon at the bottom to restore. The × button closes only that tool and keeps its edits.

The Vision toolbar combines the preset selector, theme, reset, save as custom, Done, mod hub and exit controls. Both panels sit below it. Minimized windows appear along the bottom. Double-click the main panel title to reset window positions. Vision persists across sessions and preset changes. Select another theme to follow HiOre the next time you open the panel.

![Clair 6.0 settings without vehicle effects](docs/images/panel-6.jpg)

The interface uses Chinese labels. Under **体积光束**, adjust **边缘柔化** to soften the edge of a beam and **中心聚光** to shape its core. To keep firework bloom without diffraction, disable fireworks under **镜头星芒** and leave them enabled under **镜头光晕**.

With [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) installed, **场景** contains **飞行特效** (flight) and **地面特效** (ground). Both pages use Clair’s presets and theme.

With earlier HiOre builds (26.52.57+), use the **☰** menu of a compatible mod. You can assign **Open Clair de Mcoo Panel** under **Options → Controls → Key Binds**. Without HiOre, edit `config/clair_de_mcoo.properties`. Clair retains settings belonging to absent add-ons. [Settings and troubleshooting](docs/settings.en.md)

<details>
<summary><strong>Developers · Building from source and integrating the HDR API</strong></summary>

Use JDK 25 and the Gradle Wrapper. Point `-PmodsDir` at a folder with Iris, HiOre and Mcoo Lights Client for 26.2. Add Flashback 0.43.6 and Vector3 to build the replay integration and run `editorShaderTest`. The base project builds without FlyMe or Sillage.

```powershell
.\gradlew.bat build "-PmodsDir=C:/mods"
```

Gradle reads the version from [VERSION](VERSION) and writes the JARs to `build/libs/`. If either replay dependency is missing or you pass `-PwithoutEditor`, the filename and mod version include `-noeditor`. This build omits the replay integration. The `-sources.jar` archive is for development only.

[Rendering pipeline (Chinese)](docs/render-pipeline.md) · [HDR photography API v2 (Chinese)](docs/hdr-photography-v2.md) · [Java example](docs/examples/ClairPhotoBridgeV2.java) · [Legacy v1 API (Chinese)](docs/hdr-photography-v1.md)

</details>

[GPL-3.0-only](LICENSE) · RSEGordon
