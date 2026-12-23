package dev.mcoo.irisaddon;

import java.io.IOException;
import java.nio.file.Files;
import dev.mcoo.irisaddon.ClairHdrApiV2.Kind;
import dev.mcoo.irisaddon.IrisPointLightCollector.PointLight;
import dev.mcoo.irisaddon.graphics.ShaderSource;

final class CompatibilityChecks {
    static void run() throws IOException {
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
                    """);
            IrisAddonConfig.read(file);
            if (!IrisAddonConfig.headlightSteering() || IrisAddonConfig.headlightSteeringAngle() != 6.5f)
                throw new AssertionError("steering settings not loaded");
            if (IrisAddonConfig.headlightIntensity() != 1.8f || IrisAddonConfig.headlightSpread() != 1.4f)
                throw new AssertionError("headlight settings not loaded");
            IrisAddonConfig.setHeadlightSteeringAngle(42f);
            if (IrisAddonConfig.headlightSteeringAngle() != 20f) throw new AssertionError("excess swivel");
            IrisAddonConfig.setHeadlightSteeringAngle(-1f);
            if (IrisAddonConfig.headlightSteeringAngle() != 0f) throw new AssertionError("negative swivel");
            if (IrisAddonConfig.underglowSpread() != .42f || IrisAddonConfig.underglowIntensity() != 0f)
                throw new AssertionError("underglow settings not applied");
            if (IrisAddonConfig.fireworkHaloEnabled() || !IrisAddonConfig.fireworkStarsEnabled()
                    || IrisAddonConfig.flymeTireTracksEnabled() || IrisAddonConfig.beamOcclusionGpu()
                    || IrisAddonConfig.beamIntensity() != 1 || IrisAddonConfig.bloomRadius() != 8) {
                throw new AssertionError("legacy migration or numeric fallback changed");
            }
            Files.writeString(file, "");
            IrisAddonConfig.read(file);
            if (IrisAddonConfig.headlightSteering() || IrisAddonConfig.headlightSteeringAngle() != 8f
                    || IrisAddonConfig.underglowIntensity() != 1.50f
                    || IrisAddonConfig.headlightIntensity() != 1f
                    || IrisAddonConfig.headlightSpread() != 1f)
                throw new AssertionError("steering defaults not restored for legacy config");
            if (IrisAddonConfig.underglowSpread() != .65f || IrisAddonConfig.underglowIntensity() != 1.50f)
                throw new AssertionError("underglow defaults not restored for legacy config");
            if (!IrisAddonConfig.fireworkHaloEnabled() || !IrisAddonConfig.flymeTireTracksEnabled()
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
