package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;

/** Camera-relative emissive triangles (position + RGB) shared by extensions and bloom. */
public final class IrisLampFaceCollector {
    public static final int FLOATS_PER_VERTEX = 6;

    private static float[] mesh = new float[1024 * FLOATS_PER_VERTEX];
    private static int meshFloatCount;
    private static volatile boolean stageReady;
    private static int frame;
    private static int quadCount;
    private static final List<String> NAMES = new ArrayList<>();

    private IrisLampFaceCollector() {
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    public static boolean stageReady() {
        return stageReady;
    }

    public static void beginFrame() {
        meshFloatCount = 0;
        quadCount = 0;
        NAMES.clear();
        frame++;
    }

    public static float[] mesh() {
        return mesh;
    }

    public static int meshFloatCount() {
        return meshFloatCount;
    }

    /** Replay the currently bound emitter mesh into the optional linear scene capture. */
    public static void drawPhoto(int photoUniform, int vertices) {
        var scene = HdrPhotoFrame.scene();
        if (scene != null) scene.draw(photoUniform, 1, vertices);
    }

    public static int vertexCount() {
        return meshFloatCount / FLOATS_PER_VERTEX;
    }

    public static boolean hasGeometry() {
        return meshFloatCount > 0;
    }

    public static int frame() {
        return frame;
    }

    public static int quadCount() {
        return quadCount;
    }

    public static List<String> names() {
        return NAMES;
    }

    public static void clear() {
        meshFloatCount = 0;
        quadCount = 0;
        NAMES.clear();
    }

    /** 登记一个三角形顶点（相机相对坐标 + 0..1 颜色）。 */
    public static void addVertex(float x, float y, float z, float r, float g, float b) {
        ensureCapacity(meshFloatCount + FLOATS_PER_VERTEX);
        int i = meshFloatCount;
        mesh[i] = x;
        mesh[i + 1] = y;
        mesh[i + 2] = z;
        mesh[i + 3] = r;
        mesh[i + 4] = g;
        mesh[i + 5] = b;
        meshFloatCount += FLOATS_PER_VERTEX;
    }

    public static void countQuad(String name) {
        quadCount++;
        if (name != null && NAMES.size() < 64 && !NAMES.contains(name)) {
            NAMES.add(name);
        }
    }

    private static void ensureCapacity(int needed) {
        if (needed <= mesh.length) {
            return;
        }
        int newLength = mesh.length;
        while (newLength < needed) {
            newLength *= 2;
        }
        float[] grown = new float[newLength];
        System.arraycopy(mesh, 0, grown, 0, meshFloatCount);
        mesh = grown;
    }
}
