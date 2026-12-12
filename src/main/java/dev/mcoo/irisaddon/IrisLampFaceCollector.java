package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;

/**
 * 本帧飞机灯罩自发光面的顶点流（**无 flymetothemcoo 依赖**）。
 *
 * <p>{@code VehicleLightRenderer$LightPass#renderLampFaces} 会读取
 * {@code BBFaceContainer} 里每个 4 顶点 {@code BBFace}（真实灯罩三角面，绝不用包围盒），
 * 乘 {@code poseMatrix} 得到相机相对坐标。原版把这些面写进 {@code DeferredRenderBuffer}
 * （shaderpack 不认识的自建延迟缓冲）；本模组接管后：</p>
 * <ul>
 *   <li>{@link IrisLampFaceRenderer} 在 final pass 之后按 {@code depthtex0} 做深度贴合，
 *       把灯罩表面本身画亮（光影下不再是黑块）；</li>
 *   <li>同一份顶点流喂给 {@link EmissionMaskRenderer} 的“无贴图纯色发光面”路径，
 *       让机翼灯罩/驾驶室发光面带上 HDR Bloom。</li>
 * </ul>
 *
 * <p>顶点格式：位置(3) + 颜色(3)，颜色已经乘过 {@code clamp(brightness, 0, 1)}，与官方一致。</p>
 */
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
