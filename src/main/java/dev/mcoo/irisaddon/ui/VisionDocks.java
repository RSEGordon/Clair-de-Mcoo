package dev.mcoo.irisaddon.ui;

import dev.hiore.components.ComponentContext;
import dev.hiore.components.OreWidget;

import java.util.ArrayList;
import java.util.List;

/** Both permanent toolbars follow the same inspector reflow clock. */
final class VisionDocks {
    interface Reflow { void fit(float width); }
    private record Bar(OreWidget widget, float left, float rest, Reflow reflow) {}

    private final ComponentContext context;
    private final VisionMotion stage;
    private final VisionLayout layout;
    private final List<Bar> bars = new ArrayList<>(2);
    private float extension, start, goal, progress = 1;

    VisionDocks(ComponentContext context, VisionMotion stage, VisionLayout layout) {
        this.context = context;
        this.stage = stage;
        this.layout = layout;
    }

    void mount(OreWidget bar, VisionDynamics.Role role, Reflow reflow) {
        float rest = bar.style().width();
        float left = Math.round(layout.centerX() - rest/2);
        float top = role == VisionDynamics.Role.TOP ? layout.edge()
                : layout.height() - layout.edge() - VisionLayout.DOCK;
        bars.add(new Bar(bar, left, rest, reflow));
        reflow.fit(rest);
        stage.place(bar, left, top, role);
    }

    void update(float seconds) {
        var main = stage.mainWindow();
        float target = main == null || main.minimized ? 1 : 0;
        if (target != goal) {
            start = extension;
            goal = target;
            progress = 0;
        }
        float duration = .23f + .19f*Math.abs(goal-start);
        progress = context.theme().reducedMotion() ? 1 : Math.min(1, progress + Math.max(0,seconds)/duration);
        extension = progress == 1 ? goal : start + (goal-start)*VisionSpring.bounded(progress, VisionSpring.BAR_RECOIL);
        for (var bar : bars) {
            // Parallax is transient. Allow for the user's drag, without feeding the animated
            // bounds back into the next frame or moving the original left anchor.
            float room = layout.width() - layout.edge() - bar.left - stage.dockOffset(bar.widget);
            float span = Math.max(0, room-bar.rest);
            // Limit the flex, not individual frames of the curve, on wide monitors.
            float amount = span * VisionSpring.BAR_RECOIL > VisionSpring.MAX_BAR_RECOIL
                    ? start + (goal-start)*VisionSpring.bounded(progress, VisionSpring.MAX_BAR_RECOIL/span)
                    : extension;
            float width = bar.rest + Math.round(span * amount);
            if (width == bar.widget.style().width()) continue;
            bar.widget.style().width(width);
            bar.reflow.fit(width);
            bar.widget.markDirty();
        }
    }
}
