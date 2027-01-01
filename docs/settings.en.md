# Clair de Mcoo settings

[Back to the README](../README.en.md) · [简体中文](settings.md)

Clair creates `config/clair_de_mcoo.properties` in your instance on first launch. Close the panel before editing the file. Clair checks for changes about once a second. The tables list common settings for a fresh configuration. Presets and existing files can override them. A multiplier of `1.0` means 100%.

## Panel appearance

With HiOre 2.0, `ui.theme=hiore` follows the hub by default and `ui.theme=vision` enables Vision. The 主题 button is at the top right in regular themes and on the lower toolbar in Vision. This preference applies only to the shared panel for Clair and its add-ons.

**Adjust lighting in the world.** Vision preserves your camera angle and blurs the view only beneath the glass. A soft highlight follows the pointer along panel edges. The curved projection affects the panels. They move faster against the pointer near the edges of the screen and hold still while you drag a slider. When you open settings from the title screen, a sample lamp illustrates beams, reflection, lasers, bloom and starbursts.

**Window motion.** Panels appear in sequence when you open Vision. A tool window settles with a slight bounce as it opens or docks. Press Esc or click 完成 to save and close. If the HiOre theme requests reduced motion, windows move directly to their final positions.

**Navigate.** Click a category name to switch the main panel on the right. The frosted highlight follows that panel. You can also focus a category with Tab and press Enter.

**Open a tool window.** Hover over a category and click ↗ at the right edge or press Shift + Enter. Several tools can stay open at once. A blue dot indicates an open tool and a ring indicates a minimized one. Click ↗ again to bring the same tool forward or restore it. The ↗ button on the main panel pops out its current page and returns to the last available page. If you have not visited another page yet, click any category name to reopen the main panel.

**Dock a tool.** Click the category name, use 移回主面板 on the tool window or double-click its title. The page keeps its settings and scroll position within the available range. If the entire page fits, it scrolls to the top. Other tools stay in place.

**Scroll through settings.** A soft fade at either edge signals more settings in that direction. At the top or bottom, the first or last row is fully visible.

**Arrange windows.** Drag a title or the top edge of a toolbar. Use the down arrow to minimize the inspector or a tool window. The round icons follow your view. Hover to see the name and click to restore the window. The navigation rail and both toolbars stay available. The × button closes only that tool. All windows share one configuration. Double-click the main panel title or the upper rim of a toolbar to reset positions. The layout lasts until you leave the panel.

**Toolbar sizing.** When you minimize the main panel or pop out its last page, [both toolbars extend to the right](images/panel-expanded.jpg). The buttons and their click targets widen together. Text and icons keep their size. If the previous page fills the main panel, the bars keep their original widths.

The preset and action toolbars stay above the settings windows. Even with all category windows closed, you can still change themes, reset settings, save a custom preset or click 完成 on the lower toolbar.

## Beams and surfaces

| Key | Default | Effect |
| --- | --- | --- |
| `beam.enabled` | `true` | Volumetric beams |
| `beam.intensity` | `1.0` | Volumetric beam brightness, 0–3.0. Set to 0 to keep only surface lighting |
| `beam.edgeSharpness` | `0.72` | Edge sharpness, 0.30–0.92 |
| `beam.maxOpacity` | `0.68` | Maximum opacity, 0.20–0.90 |
| `beam.occlusionMode` | `gpu` | Occlusion backend, gpu or cpu |
| `beam.gridSize` | `64` | Occlusion grid size, 16, 32, 64 or 128. In GPU mode these select 128, 256, 512 or 1024 pixels per side for the entity shadow map |
| `beam.entityOcclusionEnabled` | `true` | Entity occlusion. Keep enabled for driving. |
| `beam.surfaceLightEnabled` | `true` | Surface illumination |
| `beam.surfaceLightIntensity` | `1.0` | Brightness on walls, floors and entities, 0–3.0. Set to 0 to keep only the volumetric beam |
| `beam.refractionEnabled` | `true` | Refraction through water and glass |
| `beam.opticalRays` | `144` | Base ray count for reflections and refractions, 64, 144 or 256 |
| `optics.pbr` | `true` | LabPBR material decoding |
| `optics.beamMirror` | `true` | PBR beam reflections on supported packs |

## Lasers

For a sharper line, lower the halo strength before increasing the core. To narrow reflected beams without dimming the source, set spread to zero.

| Key | Default | Effect |
| --- | --- | --- |
| `beam.laserCoreIntensity` | 1.5 | Core brightness, 0.1–3 |
| `bloom.laserHaloEnabled` | true | Toggle the halo independently of display bloom |
| `laser.haloStrength` | 1 | Multiplier on global bloom strength, 0.1–3 |
| `laser.reflection` | `optics.reflection` | Mirror and Fresnel reflections |
| `laser.refraction` | `beam.refractionEnabled` | Bending and total internal reflection in glass or water |
| `laser.maxReflections` | 12 | 0–64 per path, including total internal reflection. Transmission costs no bounce. |
| `laser.spread` | 1 | Extra divergence after surface reflection, 0–3 |

Missing reflection and refraction keys inherit the corresponding beam settings on load. Explicit values are independent. Range, remaining energy and a 128-segment budget shared by all branches of each laser can end a path early.

## Bloom and starbursts

| Key | Default | Effect |
| --- | --- | --- |
| `bloom.enabled` | `true` | Block display bloom |
| `bloom.minBrightness` | `8` | Minimum brightness, 0–15 |
| `bloom.strength` | `1.0` | Bloom strength |
| `bloom.radius` | `1.0` | Bloom radius multiplier |
| `bloom.gamma` | `1.5` | Brightness response curve |
| `bloom.resolutionScale` | `0.5` | Bloom resolution scale. Panel choices are 0.25, 0.50, 0.75 and 1.00. |
| `bloom.worldBlockHaloEnabled` | `true` | World and Voxy block halos |
| `starburst.enabled` | `true` | Lens starbursts |
| `starburst.apertureBlades` | `6` | Aperture blades, 4–9. Five blades give ten spikes, six blades give six. |
| `starburst.intensity` | `0.85` | Spike intensity, 0.10–2.50 |
| `starburst.length` | `1.0` | Spike length multiplier, 0.40–2.00 |
| `starburst.worldBlocksEnabled` | `true` | World and Voxy block starbursts |
| `fireworks.haloEnabled` | `true` | Firework halos |
| `fireworks.starburstEnabled` | `true` | Firework starbursts |

## FlyMe cars and aircraft

Install [Clair de Mcoo: Sillage](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage) with Clair 6.x to enable the flight and ground pages. Starting with Clair 6.0.10 and Sillage 1.1.1, select the car icon in the HiOre mod hub to open the flight page directly. Both entries share the same settings file. Sillage reads the `flyme.*` keys. [Vehicle settings](https://github.com/RSEGordon/Clair-de-Mcoo-Sillage/blob/main/docs/settings.en.md)

## Troubleshooting

- **No effects at all.** Check that Iris has a shader pack active in the current world. Open About (关于模组) to check which integrations are available. HiOre is only needed for the panel.
- **No beam reflection.** Check both LabPBR decoding and PBR beam reflections under 光线追踪. The shader pack must provide normals and reflectivity. Try a compatible Complementary / Euphoria setup.
- **Frame drops around lights.** Change one setting at a time in the same scene. Try `bloom.resolutionScale=0.25` for busy night scenes or `beam.opticalRays=64` for scenes with many reflections and refractions.

[Report an issue](https://github.com/RSEGordon/Clair-de-Mcoo/issues) with your mod versions, shader pack, preset and a screenshot. For vehicle issues, include the vehicle pack and camera view.
