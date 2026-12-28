package com.mohistmc.youer.chunk;

/**
 * Scratch space for a single NoiseBasedAquifer. Coordinates are decoded only
 * when the sampling cell changes. Vanilla visits 2 x 3 x 2 candidate centres.
 */
public final class AquiferSearch {
    private final long[] centres = new long[12];
    private final int[] coordinates = new int[36];
    private final int[] ranked = new int[3];

    private int gridX, gridY, gridZ;

    @FunctionalInterface
    public interface Source {
        void sample(AquiferSearch into, int index, int x, int y, int z);
    }

    /**
     * A 16-block chunk intersects at most two horizontal cells per axis.
     * Keep all four active across the short rows within a noise cell.
     * Coordinates are checked in full for partial chunks and nested queries.
     */
    public static final class Cells {
        private final AquiferSearch[] active = new AquiferSearch[4];
        private final Source source;

        public Cells(Source source) {
            this.source = source;
        }

        public AquiferSearch get(int x, int y, int z) {
            int slot = (x & 1) | ((z & 1) << 1);
            AquiferSearch cell = active[slot];
            if (cell != null && x == cell.gridX && y == cell.gridY && z == cell.gridZ) return cell;

            // Do not publish a partially sampled cell on re-entry or failure.
            active[slot] = null;
            if (cell == null) cell = new AquiferSearch();
            int next = 0;
            for (int cx = x; cx <= x + 1; ++cx) {
                for (int cy = y - 1; cy <= y + 1; ++cy) {
                    for (int cz = z; cz <= z + 1; ++cz) {
                        source.sample(cell, next++, cx, cy, cz);
                    }
                }
            }
            cell.gridX = x;
            cell.gridY = y;
            cell.gridZ = z;
            active[slot] = cell;
            return cell;
        }
    }

    public void set(int index, long position, int x, int y, int z) {
        centres[index] = position;
        int offset = index * 3;
        coordinates[offset] = x;
        coordinates[offset + 1] = y;
        coordinates[offset + 2] = z;
    }

    private static int key(int[] points, int index, int x, int y, int z) {
        int offset = index * 3;
        int dx = points[offset] - x;
        int dy = points[offset + 1] - y;
        int dz = points[offset + 2] - z;
        // The entire packed Y range still leaves room for four tie-breaking
        // bits. Smaller keys win, with later centres winning equal distances.
        return ((dx * dx + dy * dy + dz * dz) << 4) | (15 - index);
    }

    public void locate(int x, int y, int z) {
        int first = Integer.MAX_VALUE;
        int second = Integer.MAX_VALUE;
        int third = Integer.MAX_VALUE;
        final int[] points = coordinates;
        for (int i = 0; i < 12; i += 4) {
            // Form two sorted pairs, then discard their largest element.
            // Distance calculations and pair comparisons are independent.
            int a = key(points, i, x, y, z);
            int b = key(points, i + 1, x, y, z);
            int c = key(points, i + 2, x, y, z);
            int d = key(points, i + 3, x, y, z);
            int ab = Math.min(a, b), cd = Math.min(c, d);
            int low = Math.min(ab, cd);
            int middleA = Math.max(ab, cd);
            int middleB = Math.min(Math.max(a, b), Math.max(c, d));
            int mid = Math.min(middleA, middleB);
            int high = Math.max(middleA, middleB);

            // Merge just the first three keys of the two sorted triples.
            int other = Math.max(first, low);
            int smallerSecond = Math.min(second, mid);
            int largerSecond = Math.max(second, mid);
            first = Math.min(first, low);
            second = Math.min(other, smallerSecond);
            third = Math.min(Math.min(third, high), Math.min(largerSecond, Math.max(other, smallerSecond)));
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
