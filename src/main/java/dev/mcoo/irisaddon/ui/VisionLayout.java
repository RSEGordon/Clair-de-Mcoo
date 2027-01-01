package dev.mcoo.irisaddon.ui;

/** All distances are HiOre scene units, independent of the user's Minecraft GUI scale. */
record VisionLayout(float width, float height, float edge, float rail, float inspector, float gap) {
    static final float RADIUS = 24;
    static final float BUTTON = 24;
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

    float sideHeight() { return height - 2 * edge; }
    float rightX() { return width - edge - inspector; }
    float centerWidth() { return rightX() - rail - edge - 2 * gap; }
    float centerX() { return edge + rail + gap + centerWidth() / 2; }
    float floatingHeight() { return sideHeight() - 2 * (DOCK + gap); }
    // Slot zero belongs to the inspector. Keep the first tool beside it.
    float windowHeight(int slot) { return slot == 0 ? sideHeight() : floatingHeight() - 12; }
    float windowX(int slot) {
        if (slot == 0) return rightX();
        float start = rightX() - gap - inspector;
        float room = centerWidth() - inspector;
        float step = room >= 72 ? -Math.min(32, (float)Math.floor(room / 6)) : 20;
        return start + ((slot - 1) % 7) * step;
    }
    float windowY(int slot) {
        return slot == 0 ? edge : edge + DOCK + gap + ((slot-1) % 4)*4;
    }
    float sampleSize() { return Math.min(centerWidth(), floatingHeight()); }
}
