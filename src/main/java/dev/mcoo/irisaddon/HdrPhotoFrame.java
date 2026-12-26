package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.mcoo.irisaddon.ClairHdrApiV2.*;

/** Shared per-frame exports. Each distinct lens gets a separate diffraction pass. */
final class HdrPhotoFrame {
    private record Subscription(Listener listener, Request request, Lens lens) {}
    private static HdrPhotoFrame current;
    private final int width, height;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final List<HdrLightCapture> targets = new ArrayList<>();
    final Map<Lens, HdrLightCapture> stars = new LinkedHashMap<>();
    private HdrLightCapture scene, bloom;
    HdrLightCapture visibility;
    final List<Source> sources = new ArrayList<>();
    boolean wantsSources;
    private boolean afterLights;
    static boolean deferred() { return current != null && current.afterLights; }

    // A detached view or interrupted render may skip the normal screen pass.
    // Never deliver textures from an abandoned frame to a later camera sample.
    static void discard() {
        var previous = current;
        current = null;
        if (previous != null) previous.release();
    }

    private HdrPhotoFrame(int w, int h) { width = w; height = h; }
    static HdrPhotoFrame current() { return current; }
    static HdrLightCapture scene() { return current == null ? null : current.scene; }
    static HdrLightCapture bloom() { return current == null ? null : current.bloom; }
    static boolean needsPoints() { return current != null && (current.wantsSources || !current.stars.isEmpty()); }

    private HdrLightCapture target(int w, int h) {
        var target = new HdrLightCapture(w, h);
        targets.add(target);
        target.allocate();
        return target;
    }

    static void begin(int w, int h) {
        discard();
        if (w <= 0 || h <= 0 || listeners.isEmpty()) return;
        HdrPhotoFrame frame = null;
        for (Listener listener : listeners) {
            try {
                Request request = listener.request(w, h);
                if (request == null || request.layers() == 0) continue;
                Lens lens = request.lens();
                if (request.wants(STARS) && lens == null) {
                    lens = new Lens(IrisAddonConfig.starburstApertureBlades(), IrisAddonConfig.starburstIntensity(),
                            IrisAddonConfig.starburstLength());
                }
                if (frame == null) frame = new HdrPhotoFrame(w,h);
                frame.subscriptions.add(new Subscription(listener, request, lens));
            } catch (Throwable error) { HdrLightCapture.report(error); }
        }
        if (frame == null) return;
        try {
            frame.afterLights = EditorOptics.editorInstalled && frame.subscriptions.stream()
                    .allMatch(s -> s.listener().afterEditorLights());
            frame.prepare();
            current = frame;
        } catch (Throwable error) {
            frame.release();
            HdrLightCapture.report(error);
        }
    }

    private void prepare() {
        for (Subscription sub : subscriptions) {
            if (sub.request.wants(SCENE) && scene == null) scene = target(width, height);
            if (sub.request.wants(BLOOM) && bloom == null) bloom = target(width, height);
            if (sub.request.wants(STARS)) stars.computeIfAbsent(sub.lens, ignored -> target(width, height));
            wantsSources |= sub.request.wants(SOURCES);
        }
    }

    HdrLightCapture visibilityTarget() {
        visibility = target(sources.size(), 1);
        return visibility;
    }

    private static int id(HdrLightCapture target) { return target == null ? 0 : target.texture(); }

    static void finish() {
        var f = current;
        current = null;
        if (f == null) return;
        try {
            List<Source> sources = List.copyOf(f.sources);
            for (Subscription sub : f.subscriptions) {
                Request r = sub.request;
                try {
                    sub.listener.onFrame(new Frame(f.width, f.height,
                            r.wants(SCENE) ? id(f.scene) : 0, r.wants(BLOOM) ? id(f.bloom) : 0,
                            r.wants(STARS) ? id(f.stars.get(sub.lens)) : 0,
                            r.wants(SOURCES) ? sources : List.of(), r.wants(SOURCES) ? id(f.visibility) : 0));
                } catch (Throwable error) { HdrLightCapture.report(error); }
            }
        } finally { f.release(); }
    }

    private void release() { for (var t : targets) t.release(); }
}
