package dev.mcoo.irisaddon;

/** Bounded min-heap. Reuse the weakest light's slot without allocating rejected sparks. */
final class SparkBudget {
    private final float[] scores;
    private final int[] heap;
    private int size;

    SparkBudget(int capacity) {
        scores = new float[capacity];
        heap = new int[capacity];
    }

    void clear() { size = 0; }

    int select(int id, float intensity, float age) {
        // Trail children start at half life. Keep the bright heads of later
        // explosions, with a stable per-particle tie break for simultaneous bursts.
        float tie = ((id * 0x9e3779b9) >>> 16) / 65536f;
        float score = (age < .5f ? 1f : 0f) + intensity * (.75f + .25f * tie);
        if (size < heap.length) {
            int slot = size++, i = slot;
            scores[slot] = score;
            while (i > 0) {
                int parent = (i - 1) >>> 1;
                if (scores[heap[parent]] <= score) break;
                heap[i] = heap[parent];
                i = parent;
            }
            heap[i] = slot;
            return slot;
        }
        int slot = heap[0];
        if (score <= scores[slot]) return -1;
        scores[slot] = score;
        int i = 0;
        while (2 * i + 1 < size) {
            int child = 2 * i + 1;
            if (child + 1 < size && scores[heap[child + 1]] < scores[heap[child]]) child++;
            if (scores[heap[child]] >= score) break;
            heap[i] = heap[child];
            i = child;
        }
        heap[i] = slot;
        return slot;
    }
}
