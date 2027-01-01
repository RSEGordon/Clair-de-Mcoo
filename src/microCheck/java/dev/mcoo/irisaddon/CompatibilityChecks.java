package dev.mcoo.irisaddon;

import java.io.IOException;
import java.nio.file.Files;
import dev.mcoo.irisaddon.ClairHdrApiV2.Kind;
import dev.mcoo.irisaddon.IrisPointLightCollector.PointLight;
import dev.mcoo.irisaddon.graphics.ShaderSource;

final class CompatibilityChecks {
    private static void shaderLayouts() {
        String terrain = """
                vec4 DownscaleProjectionCoord(vec4 pos) {
                    pos.xy = pos.xy*0.5+0.5; pos.xy *= 0.5;
                    pos.xy = pos.xy*2.0-1.0; return pos;
                }
                void FinalVertexTransformTAA(inout vec4 pos, out vec4 p) {
                    pos.xyz /= pos.w; pos = DownscaleProjectionCoord(pos);
                }
                void main(){FinalVertexTransformTAA(gl_Position, preDownscaleProjPos);}
                """;
        String lens = """
                vec2 fisheyeUV = (centeredCoord + shake - 0.5) * k;
                color.r = texture2D(colortex0, redUV).r;
                color.g = texture2D(colortex0, fisheyeUV).g;
                color.b = texture2D(colortex0, blueUV).b;
                """;
        if (ShaderLayout.detect("", "") != ShaderLayout.STANDARD
                || ShaderLayout.of(null) != ShaderLayout.STANDARD
                || ShaderLayout.of((ShaderLayout.Provider) () -> null) != ShaderLayout.STANDARD
                || !ShaderLayout.detect(terrain,lens).equals(new ShaderLayout(true,true))
                || !ShaderLayout.detect("",lens).equals(new ShaderLayout(true,false))
                || !ShaderLayout.detect(terrain,"").equals(new ShaderLayout(false,true)))
            throw new AssertionError("Iris screen / lens layout");
        for (String t : new String[]{"/*" + terrain + "*/", terrain.replace(" *= 0.5"," *= 0.25"),
                terrain.replace("pos = Downscale", "// pos = Downscale"), terrain.replace("gl_Position","unused")}) {
            if (ShaderLayout.detect(t,"").halfDepth()) throw new AssertionError("False packed depth");
        }
        for (String f : new String[]{"/*" + lens + "*/", lens.replace("colortex0","colortex3"),
                lens.replace("color.g","// color.g"), lens.replace("redUV","discarded")}) {
            if (ShaderLayout.detect("",f).finalLens()) throw new AssertionError("False lens input");
        }
        System.out.println("Iris screen, final lens and packed viewport checks passed");
    }

    private static void checkSmoothstepEdges() {
        // GLSL leaves smoothstep undefined if edge0 >= edge1.
        var literalEdges = java.util.regex.Pattern.compile(
                "\\bsmoothstep\\s*\\(\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*,");
        for (String name : new String[]{"lighting/point.fsh", "beam/volume.fsh", "beam/occlusion.fsh"}) {
            var match = literalEdges.matcher(ShaderSource.load(name));
            while (match.find()) {
                if (Float.parseFloat(match.group(1)) >= Float.parseFloat(match.group(2)))
                    throw new AssertionError("Unordered smoothstep edges in " + name + " " + match.group());
            }
        }
    }

    static void run() throws IOException {
        shaderLayouts();
        checkSmoothstepEdges();
        float previous = WorldLightFalloff.gain(32);
        if (previous != 1f || WorldLightFalloff.gain(0) != 1f) throw new AssertionError("Nearby lamp gain");
        for (int d=33; d<=WorldLightFalloff.RANGE; d++) {
            float gain = WorldLightFalloff.gain(d);
            if (!(gain >= 0 && gain < previous && previous - gain < .01f))
                throw new AssertionError("Abrupt or increasing lamp gain at " + d);
            previous = gain;
        }
        if (previous != 0 || WorldLightFalloff.gain(740) < .1f) throw new AssertionError("Voxy lamp range");
        System.out.println("World light distance and Voxy fade checks passed");
        var budget = new SparkBudget(768);
        boolean[] replaced = new boolean[768];
        for (int i=0; i<768; i++) budget.select(i, .1f, .7f);
        for (int i=0; i<768; i++) {
            int slot = budget.select(1000+i, .3f, .2f);
            if (slot < 0 || replaced[slot]) throw new AssertionError("Trail displaced a fresh spark");
            replaced[slot] = true;
        }
        if (budget.select(0, .1f, .6f) >= 0) throw new AssertionError("Trail took a head slot");
        budget.clear();
        if (budget.select(1, .1f, .7f) != 0) throw new AssertionError("Spark budget leaked across frames");
        IrisPointLightCollector.beginFrame();
        var runway = PointLight.world(1, 0,0,0,.25f,1,1,1,1,1);
        var fire = PointLight.firework(2, 0,0,0,.24f,1,0,0,1,1);
        for (int i=0; i<IrisPointLightCollector.CAPACITY; i++) IrisPointLightCollector.add(runway);
        IrisPointLightCollector.appendFireworks(java.util.List.of(), java.util.List.of(fire));
        if (IrisPointLightCollector.remainingCapacity()!=0 || IrisPointLightCollector.candidates().getLast()!=fire)
            throw new AssertionError("Full airport displaced fireworks");
        IrisPointLightCollector.clear();
        System.out.println("Firework trail, burst and full-airport checks passed");
        for (String path : new String[]{"beam/volume.fsh", "optics/composite.fsh"}) {
            String source = ShaderSource.load(path);
            if (!source.startsWith("#version") || source.contains("#include")
                    || !source.contains("vec3 spotResponse(")) {
                throw new AssertionError("Missing shared spotlight response in " + path);
            }
        }
        var rounds = new LightRounds(1152);
        var random = new java.util.Random(400);
        for (int count : new int[]{2048, 7000, 1537, 2400, 1600}) {
            int[] counts = new int[1152], rank = new int[count];
            Integer[] expected = new Integer[count];
            rounds.begin(count);
            for (int i = 0; i < count; i++) {
                int tile = count == 2400 ? 0 : random.nextInt(1152);
                rank[i] = counts[tile]++;
                expected[i] = i;
                rounds.add(tile);
            }
            rounds.finish();
            java.util.Arrays.sort(expected, java.util.Comparator.comparingInt(i -> rank[i]));
            for (int i = 0; i < count; i++) if (rounds.index(i) != expected[i])
                throw new AssertionError("World/Voxy light priority changed at " + i);
        }
        var file = Files.createTempFile("clair-legacy", ".properties");
        try {
            Files.writeString(file, """
                    FIREWORKS.enabled = no
                    fireworks.starburstEnabled = 1
                    flyme.skidMarksEnabled = false
                    flyme.headlightSteering = true
                    flyme.headlightSteeringAngle = 6.5
                    flyme.headlightIntensity = 1.8
                    flyme.headlightSpread = 1.4
                    flyme.underglowSpread = 0.42
                    flyme.underglowIntensity = 0
                    beam.occlusionMode = CPU
                    beam.intensity = NaN
                    bloom.radius = 100
                    ui.theme = ViSiOn
                    """);
            IrisAddonConfig.read(file);
            if (IrisAddonConfig.fireworkHaloEnabled() || !IrisAddonConfig.fireworkStarsEnabled()
                    || IrisAddonConfig.beamOcclusionGpu()
                    || IrisAddonConfig.beamIntensity() != 1 || IrisAddonConfig.bloomRadius() != 8) {
                throw new AssertionError("legacy migration or numeric fallback changed");
            }
            // Saving without an optional module must not discard its settings.
            IrisAddonConfig.writeFile(file);
            var stored = dev.mcoo.irisaddon.config.ConfigValues.read(file);
            if (!"1.8".equals(stored.get("flyme.headlightIntensity"))
                    || !"false".equals(stored.get("flyme.skidMarksEnabled"))
                    || !"0".equals(stored.get("flyme.underglowIntensity"))) {
                throw new AssertionError("Uninstalled extension lost its settings");
            }
            IrisAddonConfig.applyPreset(IrisAddonConfig.Preset.LOW);
            IrisAddonConfig.writeFile(file);
            if (!"vision".equals(dev.mcoo.irisaddon.config.ConfigValues.read(file).get("ui.theme")))
                throw new AssertionError("Panel preference lost on preset switch");
            if (!stored.get("flyme.headlightSpread").equals(
                    dev.mcoo.irisaddon.config.ConfigValues.read(file).get("flyme.headlightSpread")))
                throw new AssertionError("Core preset clobbered extension data");
            Files.writeString(file, "");
            IrisAddonConfig.read(file);
            if (IrisAddonConfig.visionTheme() || !IrisAddonConfig.fireworkHaloEnabled()
                    || !IrisAddonConfig.beamOcclusionGpu()) throw new AssertionError("stale config after reload");
        } finally {
            Files.deleteIfExists(file);
        }

        long id = 0x1234567887654321L;
        var display = PointLight.display(id, 1, 2, 3, 4, 1, 0, 0, .7f);
        var world = PointLight.world(id, 1, 2, 3, 4, 1, 0, 0, .7f, 0);
        var spark = PointLight.firework(id, 1, 2, 3, 4, 1, 0, 0, .7f, .25f);
        var lamp = PointLight.vehicle(id, 1, 2, 3, 0, 0, 1, 4, 5, 1, 0, 0, .7f, 0, true);
        if (display.kind() != Kind.DISPLAY || !display.starburstOnly() || display.starburstWeight() != 1
                || world.kind() != Kind.WORLD || !world.applySizeThreshold() || world.starburstOnly()
                || spark.kind() != Kind.FIREWORK || spark.applySizeThreshold() || spark.starburstWeight() != .25f
                || lamp.kind() != Kind.VEHICLE || !lamp.areaLamp() || lamp.sourceId() != id) {
            throw new AssertionError("HDR source classification or light policy changed");
        }
        System.out.println("Legacy config and HDR source checks passed");
    }
}
