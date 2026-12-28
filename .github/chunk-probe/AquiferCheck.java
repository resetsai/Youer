import com.mohistmc.youer.chunk.AquiferSearch;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/** Verify the three selected positions and their exact distances, including ties. */
public final class AquiferCheck {
    private final AquiferSearch search = new AquiferSearch();
    private final long[] points = new long[12];
    private final long[] selected = new long[3];
    private final int[] costs = new int[3];

    private void fill(Random random, int x, int y, int z, boolean tied) {
        for (int i = 0; i < 12; ++i) {
            int px = tied ? x : x + i / 6 * 16 + random.nextInt(10);
            int py = tied ? y : y + (i / 2 % 3 - 1) * 12 + random.nextInt(9);
            int pz = tied ? z : z + i % 2 * 16 + random.nextInt(10);
            long pos = ((px & 0x3ffffffL) << 38) | ((pz & 0x3ffffffL) << 12) | (py & 4095);
            // Give coincident candidates different labels to test the tie rule.
            points[i] = pos;
            search.set(i, tied ? i : pos, (int)(pos >> 38), (int)(pos << 52 >> 52), (int)(pos << 26 >> 38));
        }
    }

    private void reference(int x, int y, int z) {
        int a = Integer.MAX_VALUE, b = Integer.MAX_VALUE, c = Integer.MAX_VALUE;
        long first = 0, second = 0, third = 0;
        for (long pos : points) {
            int dx = (int)(pos >> 38) - x, dy = (int)(pos << 52 >> 52) - y, dz = (int)(pos << 26 >> 38) - z;
            int d = dx * dx + dy * dy + dz * dz;
            if (a >= d) {
                c = b; b = a; a = d;
                third = second; second = first; first = pos;
            } else if (b >= d) {
                c = b; b = d;
                third = second; second = pos;
            } else if (c >= d) {
                c = d; third = pos;
            }
        }
        costs[0] = a; costs[1] = b; costs[2] = c;
        selected[0] = first; selected[1] = second; selected[2] = third;
    }

    private void verify() {
        Random random = new Random(417109);
        for (int n = 0; n < 256; ++n) {
            int x = random.nextInt(-1874999, 1874999) * 16;
            int y = (n < 2 ? (n == 0 ? -170 : 169) : random.nextInt(-5, 27)) * 12;
            int z = random.nextInt(-1874999, 1874999) * 16;
            // Exercise the packed Y seam at both limits of the playable X/Z range.
            if (n < 2) {
                x = n == 0 ? -29_999_984 : 29_999_952;
                z = n == 0 ? 29_999_952 : -29_999_984;
            }
            fill(random, x, y, z, false);
            for (int i = 0; i < 3072; ++i) {
                int px = x + 5 + (i & 15), py = y - 1 + (i >>> 8), pz = z + 5 + (i >>> 4 & 15);
                reference(px, py, pz);
                search.locate(px, py, pz);
                for (int rank = 0; rank < 3; ++rank) {
                    if (selected[rank] != search.centre(rank) || costs[rank] != search.distance(rank)) {
                        throw new AssertionError("Wrong centre in cell " + n + " point " + i + " rank " + rank);
                    }
                }
            }
        }
        fill(random, 5, 42, -25, true);
        search.locate(5, 42, -25);
        for (int i = 0; i < 3; ++i) if (search.centre(i) != 11 - i) throw new AssertionError("Tie order");
        System.out.println("AQUIFER PASS points=786432 ranks=3 ties=12");
    }

    private static long candidate(int cx, int cy, int cz) {
        int hash = cx * 457 + cy * 1063 + cz * 4999;
        long x = 16L * cx + Math.floorMod(hash, 10);
        long y = 12L * cy + Math.floorMod(hash >>> 8, 9);
        long z = 16L * cz + Math.floorMod(hash >>> 16, 10);
        return (x & 0x3ffffffL) << 38 | (z & 0x3ffffffL) << 12 | (y & 4095L);
    }

    private static final class Trace implements AquiferSearch.Source {
        final AquiferSearch.Cells cells = new AquiferSearch.Cells(this);
        final java.util.Set<Long> visited = new java.util.LinkedHashSet<>();
        int count;
        boolean fail, nested;

        @Override public void sample(AquiferSearch into, int index, int x, int y, int z) {
            if (index == 6 && nested) {
                nested = false;
                cells.get(x + 1, y + 3, z);
            }
            if (index == 8 && fail) {
                fail = false;
                throw new IllegalStateException("test failure");
            }
            long pos = candidate(x, y, z);
            visited.add(pos);
            ++count;
            into.set(index, pos, (int)(pos >> 38), (int)(pos << 52 >> 52), (int)(pos << 26 >> 38));
        }
    }

    private void compareCells(Trace trace, java.util.Set<Long> expected, int x, int y, int z) {
        int gx = Math.floorDiv(x - 5, 16), gy = Math.floorDiv(y + 1, 12), gz = Math.floorDiv(z - 5, 16);
        for (int i = 0; i < 12; ++i) {
            points[i] = candidate(gx + i / 6, gy - 1 + i / 2 % 3, gz + i % 2);
            if (expected != null) expected.add(points[i]);
        }
        reference(x, y, z);
        var actual = trace.cells.get(gx, gy, gz);
        actual.locate(x, y, z);
        for (int k = 0; k < 3; ++k) {
            if (selected[k] != actual.centre(k) || costs[k] != actual.distance(k)) {
                throw new AssertionError("Wrong cached centre at " + x + " " + y + " " + z);
            }
        }
    }

    private void verifyCells() {
        Trace trace = new Trace();
        var expected = new java.util.LinkedHashSet<Long>();
        int last = -1, changes = 0;
        for (int ix = -4; ix < 0; ++ix) for (int iz = 0; iz < 4; ++iz) {
            for (int y = 319; y >= -64; --y) for (int dx = 0; dx < 4; ++dx) for (int dz = 0; dz < 4; ++dz) {
                int x = ix * 4 + dx, z = iz * 4 + dz;
                int key = ((Math.floorDiv(y + 1, 12) + 10) << 2) | ((x - 5 >> 4) & 1) | (((z - 5 >> 4) & 1) << 1);
                if (key != last) ++changes;
                last = key;
                compareCells(trace, expected, x, y, z);
            }
        }
        if (!Arrays.equals(expected.toArray(), trace.visited.toArray()) || trace.count != 825 * 12 || changes != 14889) {
            throw new AssertionError("Unexpected fill order or count " + changes + " " + trace.count);
        }
        trace.nested = true;
        compareCells(trace, null, 29999972, -55, -29999972);
        trace.fail = true;
        try {
            compareCells(trace, null, 29999972, 220, -29999972);
            throw new AssertionError("Interrupted sample did not fail");
        } catch (IllegalStateException expectedFailure) {
            if (!"test failure".equals(expectedFailure.getMessage())) throw expectedFailure;
        }
        compareCells(trace, null, 29999972, -55, -29999972);
        compareCells(trace, null, 29999972, 220, -29999972);
        System.out.println("AQUIFER CELLS points=98304 previous=14889 cached=825 order=identical");
    }

    private static volatile long sink;
    private double timed(boolean optimized, int seed, int run) {
        long sum = 0;
        Random random = new Random(seed);
        long start = System.nanoTime();
        for (int n = 0; n < 512; ++n) {
            int x = n * 16, y = (n % 20 - 5) * 12, z = -n * 16;
            fill(random, x, y, z, false);
            for (int i = 0; i < 3072; ++i) {
                // The noise generator walks a short Z run before changing X. Also
                // measure full rows and scattered samples with little branch locality.
                int j = run == 0 ? (i * 1337 % 3072) : i;
                int px = x + 5 + (run == 4 ? (j >>> 2 & 15) : (j >>> 4 & 15));
                int pz = z + 5 + (run == 4 ? ((j & 3) | ((j >>> 4) & 12)) : (j & 15));
                int py = y - 1 + (j >>> 8);
                if (optimized) {
                    search.locate(px, py, pz);
                    sum += search.centre(0) + search.centre(1) + search.centre(2)
                            + search.distance(0) + search.distance(1) + search.distance(2);
                } else {
                    reference(px, py, pz);
                    sum += selected[0] + selected[1] + selected[2] + costs[0] + costs[1] + costs[2];
                }
            }
        }
        sink = sum;
        return (System.nanoTime() - start) / (512.0 * 3072);
    }

    public static void main(String[] args) {
        var check = new AquiferCheck();
        check.verify();
        check.verifyCells();
        for (int run : new int[]{4, 16, 0}) check.compare(run);
    }

    private void compare(int run) {
        double[] baseline = new double[9], optimized = new double[9];
        for (int i = -4; i < 9; ++i) {
            boolean reverse = (i & 1) != 0;
            double first = timed(reverse, i, run);
            long expected = sink;
            double second = timed(!reverse, i, run);
            if (sink != expected) throw new AssertionError("Different timed outputs");
            if (i >= 0) {
                baseline[i] = reverse ? second : first;
                optimized[i] = reverse ? first : second;
            }
        }
        Arrays.sort(baseline);
        Arrays.sort(optimized);
        System.out.printf(Locale.ROOT, "AQUIFER median_ns row=%d reference=%.2f optimized=%.2f%n", run, baseline[4], optimized[4]);
    }
}
