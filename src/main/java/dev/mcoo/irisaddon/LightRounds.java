package dev.mcoo.irisaddon;

import java.util.Arrays;

/** Stable counting sort by rank within each screen tile. Input is nearest first. */
final class LightRounds {
    private final int[] tileCounts;
    private int[] ranks = new int[0], offsets = new int[0], order = new int[0];
    private int size, rounds;

    LightRounds(int tiles) {
        tileCounts = new int[tiles];
    }

    void begin(int count) {
        Arrays.fill(tileCounts, 0);
        if (count > ranks.length) {
            int capacity = count + count / 2;
            ranks = new int[capacity];
            offsets = new int[capacity];
            order = new int[capacity];
        } else {
            Arrays.fill(offsets, 0, rounds, 0);
        }
        size = rounds = 0;
    }

    void add(int tile) {
        int rank = tileCounts[tile]++;
        ranks[size++] = rank;
        offsets[rank]++;
        rounds = Math.max(rounds, rank + 1);
    }

    void finish() {
        int offset = 0;
        for (int r = 0; r < rounds; r++) {
            int count = offsets[r];
            offsets[r] = offset;
            offset += count;
        }
        for (int i = 0; i < size; i++) order[offsets[ranks[i]]++] = i;
    }

    int index(int i) { return order[i]; }
}
