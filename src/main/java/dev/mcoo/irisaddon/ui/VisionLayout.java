package dev.mcoo.irisaddon.ui;

/** All distances are HiOre scene units, independent of the user's Minecraft GUI scale. */
record VisionLayout(float width, float height, float edge, float rail, float inspector, float gap) {
    static final float RADIUS = 24;
    static final float BUTTON = 24, SHELF = 28;
    static final float INSET = RADIUS - BUTTON / 2;
    static final float DOCK = 40;

    // The arrow is centred on the end cap, including compact and fractional-height rows.
    static float arrowX(float right, float height) { return right - height/2; }
    static float arrowWidth(float height) { return Math.max(20, height/2 + 10); }

    static VisionLayout fit(float width, float height) {
        float edge = Math.clamp(Math.round((height - 300) * .075f), 6, 24);
        // Tall windows still need room for all six choices across the top.
        edge = Math.min(edge, Math.max(6, (width - 600) / 2));
        float gap = Math.clamp(Math.round(width / 75), 8, 18);
        float rail = width < 720 ? 128 : 144;
        float inspector = Math.clamp(Math.round(width * .34f), 254, 344);
        // Keep whole-pixel text at 720p. Share the available width between the two forms.
        float usable = width - rail - 2*gap;
        edge = Math.min(edge, Math.max(6, (float)Math.floor(usable/2 - inspector)));
        inspector = Math.min(inspector, (float)Math.floor(usable/2 - edge));
        return new VisionLayout(width, height, edge, rail, inspector, gap);
    }

    float barWidth() { return width - 2 * edge; }
    float sideY() { return edge + DOCK + gap; }
    float sideHeight() { return shelfY() - gap - sideY(); }
    float shelfY() { return height - edge - SHELF; }
    float rightX() { return width - edge - inspector; }
    float centerWidth() { return rightX() - rail - edge - 2 * gap; }
    float centerX() { return edge + rail + gap + centerWidth() / 2; }
    float floatingHeight() { return sideHeight() - 12; }
    // Slot zero belongs to the inspector. Keep the first tool beside it.
    float windowHeight(int slot) { return slot == 0 ? sideHeight() : floatingHeight(); }
    float windowX(int slot) {
        if (slot == 0) return rightX();
        float start = rightX() - gap - inspector;
        float room = centerWidth() - inspector;
        float step = room >= 72 ? -Math.min(32, (float)Math.floor(room / 6)) : 20;
        return start + ((slot - 1) % 7) * step;
    }
    float windowY(int slot) {
        return sideY() + (slot == 0 ? 0 : ((slot-1) % 4)*4);
    }
    record Toolbar(float gap, float label, float presets, float status, float theme, float reset,
                   float save, float done) {}

    Toolbar toolbar(float inset, float actions) {
        float w = barWidth();
        boolean compact = w < 678;
        float gap = w >= 836 ? 8 : 4;
        float label = compact ? 0 : 54;
        float theme = compact ? 42 : 92;
        float reset = compact ? 56 : 66;
        float save = compact ? 66 : 80;
        float done = compact ? 44 : 56;
        float free = w - 2*inset - label - theme - reset - save - done - actions - gap*(compact ? 6 : 7);
        float presets = Math.min(560, free >= 390 ? Math.round(free*.78f) : free - 6);
        return new Toolbar(gap, label, presets, free-presets, theme, reset, save, done);
    }

    float sampleSize() { return Math.min(centerWidth(), floatingHeight()); }
}
