# Clair de Mcoo

[简体中文](README.md) · **English**

Clair de Mcoo adds lighting and vehicle effects to **Minecraft Java 26.2** with Iris shaders. Shine a searchlight through stained glass to cast color on a wall, steer your headlights into a bend, or draw a trail of colored smoke above the clouds.

[**Download the latest release**](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest) · [Settings guide](docs/settings.en.md) · [Release notes](https://github.com/RSEGordon/Clair-de-Mcoo/releases) · [Report an issue](https://github.com/RSEGordon/Clair-de-Mcoo/issues)

![In-game views of light splitting through a prism, an S15 leaving two curved taillight trails, and red display smoke above the clouds](docs/images/clair.jpg)

## Installation

Use **Java 25 or later**, **Fabric Loader 0.19.2 or later**, and builds of Iris and Sodium for Minecraft 26.2. Install Clair on the client only. The server needs no changes.

1. Download the JAR ending in `+mc26.2.jar` from [Releases](https://github.com/RSEGordon/Clair-de-Mcoo/releases/latest).
2. Quit Minecraft and put the JAR in your instance’s `mods/` folder. When upgrading, remove older Clair builds, including test builds. Keep your settings and your original Mcoo Lights and FlyMe files.
3. Start Minecraft and enable a shader pack in Iris. Clair automatically stops applying its effects when you turn shaders off. You can use the pack as shipped.

## Choose your effects

- **[Night scenes](docs/evidence/v4.0.3/distance.png) and [fireworks](docs/evidence/v4.0.2/fireworks.jpg)** work with the base setup. Lights fade with distance, and bloom follows the shape of block displays. Firework bloom and starbursts have separate switches. Voxy adds support for distant terrain.
- **[Searchlights](docs/evidence/v4.0.1/glass.jpg) · Mcoo Lights**. Clair follows the lens size and aim of [small, standard and large moving-head lamps](docs/images/beam-lamps.jpg). Stained glass tints the beam and the spot it casts. Blocks and entities cast shadows, and the illuminated surface retains its texture.
- **[Driving](docs/images/driving.jpg) · Fly Me to the Mcoo (FlyMe) + car pack**. See the beams through the windshield while the hood still blocks your view of the road directly ahead. Taillight trails and tire marks trace separate curves through a turn.
- **[Flying](docs/evidence/v180-contrail/02_high_alt_volumetric_sunset.png) · FlyMe + aircraft pack**. Look for landing lights, navigation lights, exhaust flames and contrails. Colored airshow smoke requires a FlyMe build with the smoke API.

**Shader compatibility.** The S15 night drive was tested with Iris 1.11.2, Sodium 0.9.1, Complementary Unbound r5.10.1 and Euphoria Patches 1.11.6. See the [shader pack comparisons](docs/evidence/v4.0.0/packs.jpg) for earlier tests. PBR beam reflections require a shader pack that exposes surface normals and reflectivity.

## Lasers and photography

![In-game laser paths from left to right — mirror reflection, refraction through glass and total internal reflection](docs/images/laser-optics.jpg)

With Mcoo Lights Client 26.12.30 and the [26.46.0 data pack](https://github.com/RSDPolarbear/Mcoo-Lights-Addition/releases/tag/v26.46.0), aim a laser through glass at an angle. Watch the beam bend at each face. To see it bounce inside the glass, start inside and aim almost parallel to the surface. [Tune the core, halo and reflection limit](docs/settings.en.md#lasers).

For camera mods, [HDR API v2](docs/hdr-photography-v2.md) provides linear light layers for the scene, bloom and diffraction, plus light sources and visibility. The camera handles exposure and Log encoding.

## Lighting a Flashback replay

Open **Window → Clair 光线追踪** and enable **接管 Vector3 灯光渲染**. Animate point, area and spot lights on the Vector3 timeline. Clair handles shadows, reflections, refraction and approximate indirect light when enabled. This integration is opt-in and supports Flashback 0.43.6 with Vector3 1.4.1+mc26.2.r2 or 1.5.0+mc26.2.r1.

## Adjust the look

Install **HiOre 26.52.57 or later** for live controls. Open the **☰** menu in Mcoo Lights or FlyMe and select **Clair de Mcoo**. You can also assign a shortcut under **Options → Controls → Key Binds → Open Clair de Mcoo Panel**. The shortcut is unbound by default.

The panel uses Chinese labels. Here are the controls you’ll need most often.

| If you want to… | Try this |
| --- | --- |
| See farther into a bend | Under Ground → Headlights (地面 → 大灯), increase beam spread (张角) or enable steering headlights (大灯随动). Brightness (亮度) is a separate control. |
| Keep the underglow close to the car | Pick a color in FlyMe’s appearance settings, then reduce underglow spread (车底灯范围) under Ground (地面). |
| Soften bright fireworks | Turn off firework starbursts (烟花星芒) under Starbursts (星芒). Leave firework bloom (烟花光晕) enabled under Bloom (光晕). |
| Improve frame rate at night | Save your settings with 存为自定义, then try the Med preset or reduce the bloom resolution under 光晕 → 分辨率比例. |

Without HiOre, edit `config/clair_de_mcoo.properties` after the first launch. Clair reloads changes automatically. [See the settings guide and troubleshooting tips →](docs/settings.en.md)

<details>
<summary><strong>Developers · Building from source and integrating the HDR API</strong></summary>

Use JDK 25 and the included Gradle Wrapper. Compiling the full source tree requires the Minecraft 26.2 JARs for Iris, Mcoo Lights, FlyMe and HiOre. If the [build script](build.gradle) cannot find them, pass their paths explicitly.

```powershell
.\gradlew.bat build "-Piris_jar=C:/mods/iris.jar" "-Pmcoo_lights_jar=C:/mods/mcoo-lights.jar" "-Pflymetothemcoo_jar=C:/mods/flyme.jar" "-Phiore_jar=C:/mods/hiore.jar"
```

Gradle reads the version from [VERSION](VERSION) and writes the JARs to `build/libs/`. The `-sources.jar` archive is for development only.

[Rendering pipeline (Chinese)](docs/render-pipeline.md) · [HDR photography API v2 (Chinese)](docs/hdr-photography-v2.md) · [Java example](docs/examples/ClairPhotoBridgeV2.java) · [Legacy v1 API (Chinese)](docs/hdr-photography-v1.md)

</details>

[GPL-3.0-only](LICENSE) · RSEGordon
