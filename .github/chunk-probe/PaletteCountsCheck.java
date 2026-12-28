import com.mohistmc.youer.chunk.PaletteCounts;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/** Compare unpacking one cell at a time with the optimized packed-section counter. */
public final class PaletteCountsCheck {
    private static volatile int sink;

    private static int[] reference(long[] words, int bits, int size) {
        int[] counts = new int[1 << bits];
        int perWord = 64 / bits;
        for (int i = 0; i < size; ++i) {
            ++counts[(int)(words[i / perWord] >>> (bits * (i % perWord))) & (counts.length - 1)];
        }
        return counts;
    }

    private static int[] previous(long[] words, int bits, int size) {
        int[] counts = new int[1 << bits];
        for (long word : words) {
            int entries = Math.min(size, 64 / bits);
            size -= entries;
            while (word != 0L && entries > 0) {
                ++counts[(int)word & (counts.length - 1)];
                word >>>= bits;
                --entries;
            }
            counts[0] += entries;
        }
        return counts;
    }

    private static void verify(Random random) {
        int fixtures = 0;
        for (int size : new int[]{64, 4096}) {
            for (int bits = 1; bits <= 8; ++bits) {
                int perWord = 64 / bits;
                long[] words = new long[(size + perWord - 1) / perWord];
                for (int j = 0; j < 256; ++j) {
                    for (int n = 0; n < words.length; ++n) {
                        words[n] = switch (j & 7) {
                            case 0 -> 0;
                            case 1 -> j % 16 * 0x1111111111111111L;
                            case 2 -> random.nextLong() & 0x3333333333333333L;
                            case 3 -> -1;
                            case 4 -> 1L << random.nextInt(64);
                            default -> random.nextLong();
                        };
                    }
                    var expected = reference(words, bits, size);
                    var actual = PaletteCounts.count(words, bits, size);
                    if (!Arrays.equals(expected, actual)) throw new AssertionError(size + "/" + bits + "/" + j);
                    ++fixtures;
                }
            }
        }
        System.out.println("PALETTE all counts match, including nonzero unused bits: " + fixtures);
    }

    private static int orderedReference(long[] words, int size) {
        int next = 0;
        for (int i = 0; i < 4096; ++i) {
            int id = (int)(words[i >>> 4] >>> (4 * (i & 15))) & 15;
            if (id >= size || id > next) return 0;
            if (id == next) ++next;
        }
        return next;
    }

    private static int previousPrefix(long[] words, int size) {
        if ((words[0] & 15L) != 0L) return 0;
        int prefix = 1;
        long check = -1L;
        for (long word : words) {
            if ((word & check) == 0L) continue;
            for (; word != 0L; word >>>= 4) {
                int id = (int)word & 15;
                if (id < prefix) continue;
                if (id != prefix || id >= size) return 0;
                if (++prefix == 16) return prefix;
                check = (16L - Integer.highestOneBit(prefix)) * 0x1111111111111111L;
            }
        }
        return prefix;
    }

    private static double timePrefix(long[][] data, boolean fast) {
        long start = System.nanoTime();
        int sum = 0;
        for (int i = 0; i < 8192; ++i) {
            long[] words = data[i & (data.length - 1)];
            sum += fast ? PaletteCounts.orderedFour(words, 16) : previousPrefix(words, 16);
        }
        sink = sum;
        return (System.nanoTime() - start) / 8192.0;
    }

    private static void verifyPrefix(Random random) {
        long[][] data = new long[128][256];
        int valid = 0;
        for (int fixture = 0; fixture < 8192; ++fixture) {
            long[] words = data[fixture & 127];
            Arrays.fill(words, 0L);
            int size = 1 + (fixture & 15);
            int prefix = 0;
            for (int i = 0; i < 4096; ++i) {
                int value = i == 0 || (prefix < size && random.nextInt(128) == 0)
                        ? prefix++ : random.nextInt(prefix);
                words[i >>> 4] |= (long)value << (4 * (i & 15));
            }
            if (fixture < 8064 && (fixture & 16) != 0) {
                int corrupt = switch ((fixture >> 5) & 3) {
                    case 0 -> 0;
                    case 1 -> 4095;
                    default -> random.nextInt(4096);
                };
                words[corrupt >>> 4] |= 15L << (4 * (corrupt & 15));
            }
            int expected = orderedReference(words, size);
            if (expected != PaletteCounts.orderedFour(words, size) || expected != previousPrefix(words, size)) {
                throw new AssertionError("Prefix mismatch " + fixture + " size " + size + " expected " + expected);
            }
            if (expected != 0) ++valid;
        }
        if (valid < 4000 || valid > 5000) throw new AssertionError("Missing prefix coverage " + valid);
        double[] previous = new double[9], packed = new double[9];
        for (int trial = -6; trial < 9; ++trial) {
            boolean reverse = (trial & 1) != 0;
            double first = timePrefix(data, reverse);
            int output = sink;
            double second = timePrefix(data, !reverse);
            if (sink != output) throw new AssertionError("Mismatched first-use order");
            if (trial >= 0) {
                previous[trial] = reverse ? second : first;
                packed[trial] = reverse ? first : second;
            }
        }
        Arrays.sort(previous);
        Arrays.sort(packed);
        System.out.printf(Locale.ROOT, "PALETTE order valid=%d/8192 median_ns previous=%.1f packed=%.1f%n",
                valid, previous[4], packed[4]);
    }

    private static double measure(long[][] data, boolean fast) {
        long start = System.nanoTime();
        int sum = 0;
        for (int i = 0; i < 8192; ++i) {
            long[] words = data[i & (data.length - 1)];
            int[] counts = fast ? PaletteCounts.count(words, 4, 4096) : previous(words, 4, 4096);
            sum += Arrays.hashCode(counts);
        }
        sink = sum;
        return (System.nanoTime() - start) / 8192.0;
    }

    public static void main(String[] args) {
        var random = new Random(417109L);
        verify(random);
        verifyPrefix(new Random(7323L));
        for (int mode = 0; mode < 4; ++mode) {
            long[][] data = new long[128][256];
            for (long[] words : data) {
                for (int j = 0; j < words.length; ++j) {
                    long randomWord = random.nextLong();
                    words[j] = switch (mode) {
                        case 0 -> 0;
                        case 1 -> randomWord & 0x3333333333333333L;
                        case 2 -> j % 4 == 0 ? randomWord : (randomWord & 15L) * 0x1111111111111111L;
                        default -> randomWord;
                    };
                }
            }
            double[] first = new double[9], second = new double[9];
            for (int trial = -6; trial < 9; ++trial) {
                boolean reverse = (trial & 1) != 0;
                double a = measure(data, reverse);
                int output = sink;
                double b = measure(data, !reverse);
                if (sink != output) throw new AssertionError("Mismatched timed result");
                if (trial >= 0) {
                    first[trial] = reverse ? b : a;
                    second[trial] = reverse ? a : b;
                }
            }
            Arrays.sort(first);
            Arrays.sort(second);
            System.out.printf(Locale.ROOT, "PALETTE mode=%d median_ns previous=%.1f packed=%.1f%n", mode, first[4], second[4]);
        }
    }
}
