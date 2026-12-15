package dev.mcoo.irisaddon;

import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;
import org.slf4j.LoggerFactory;

/** Delayed timestamp pairs. Never wait for a busy GPU or nest an Iris timer query. */
final class PassTimings {
    private static final boolean ENABLED = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private static final String[] LABELS = {"grid","wheelPrep","beams","trails","smokeDust","lamps","stars","points","bloom"};
    private static final int N = LABELS.length + 1;
    private static final int[][] ids = new int[8][N];
    private static final long[] gpu = new long[N], cpu = new long[N];
    private static final boolean[] pending = new boolean[8];
    private static int slot, count;
    private static long previous, start;
    private static boolean active;

    static void startFrame() {
        if (!ENABLED) return;
        slot = (slot + 1) % ids.length;
        int[] q = ids[slot];
        if (pending[slot]) {
            if (GL15.glGetQueryObjecti(q[N-1], GL15.GL_QUERY_RESULT_AVAILABLE) == 0) return;
            long last = GL33.glGetQueryObjecti64(q[0], GL15.GL_QUERY_RESULT);
            for (int i = 1; i < N; i++) {
                long now = GL33.glGetQueryObjecti64(q[i], GL15.GL_QUERY_RESULT);
                gpu[i] += now - last;
                last = now;
            }
            count++;
            pending[slot] = false;
        }
        if (q[0] == 0) for (int i = 0; i < N; i++) q[i] = GL15.glGenQueries();
        previous = System.nanoTime();
        if (start == 0) start = previous;
        if (previous - start >= 2_000_000_000L && count > 0) {
            StringBuilder line = new StringBuilder("[PASSES] CPU/GPU us");
            for (int i = 1; i < N; i++) {
                line.append(' ').append(LABELS[i-1]).append('=').append(cpu[i]/frames/1000)
                        .append('/').append(gpu[i]/count/1000);
                cpu[i] = gpu[i] = 0;
            }
            LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID).info(line.toString());
            frames = count = 0;
            start = previous = System.nanoTime();
        }
        active = true;
        GL33.glQueryCounter(q[0], GL33.GL_TIMESTAMP);
    }

    private static int frames;
    static void mark(int i) {
        if (!active) return;
        GL33.glQueryCounter(ids[slot][i], GL33.GL_TIMESTAMP);
        long now = System.nanoTime();
        cpu[i] += now - previous;
        previous = now;
        if (i == N - 1) {
            pending[slot] = true;
            frames++;
            active = false;
        }
    }

    static void destroy() {
        for (int[] q : ids) for (int i = 0; i < N; i++) {
            if (q[i] > 0) GL15.glDeleteQueries(q[i]);
            q[i] = 0;
        }
        java.util.Arrays.fill(pending,false);
        java.util.Arrays.fill(cpu,0);
        java.util.Arrays.fill(gpu,0);
        active = false;
        frames = count = 0;
        start = 0;
    }
}
