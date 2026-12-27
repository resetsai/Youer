package com.mohistmc.youer.chunk;

/**
 * Scratch space for a single NoiseBasedAquifer. Coordinates are decoded only
 * when the sampling cell changes. Vanilla visits 2 x 3 x 2 candidate centres.
 */
public final class AquiferSearch {
    private final long[] centres = new long[12];
    private final int[] coordinates = new int[36];
    private final int[] ranked = new int[3];

    public void set(int index, long position, int x, int y, int z) {
        centres[index] = position;
        int offset = index * 3;
        coordinates[offset] = x;
        coordinates[offset + 1] = y;
        coordinates[offset + 2] = z;
    }

    public void locate(int x, int y, int z) {
        int first = Integer.MAX_VALUE;
        int second = Integer.MAX_VALUE;
        int third = Integer.MAX_VALUE;
        final int[] points = coordinates;
        for (int i = 0, offset = 0; i < 12; ++i, offset += 3) {
            int dx = points[offset] - x;
            int dy = points[offset + 1] - y;
            int dz = points[offset + 2] - z;
            // Each horizontal offset is at most 20. Even the full 12-bit
            // packed block Y range leaves room for four tie-breaking bits.
            // Smaller keys win. Vanilla selects the later centre on a tie.
            int key = ((dx * dx + dy * dy + dz * dz) << 4) | (15 - i);
            int next = Math.max(first, key);
            first = Math.min(first, key);
            third = Math.min(third, Math.max(second, next));
            second = Math.min(second, next);
        }
        ranked[0] = first;
        ranked[1] = second;
        ranked[2] = third;
    }

    public int distance(int rank) {
        return ranked[rank] >>> 4;
    }

    public long centre(int rank) {
        return centres[15 - (ranked[rank] & 15)];
    }
}
