package com.mohistmc.youer.chunk;

/** Frequencies of local IDs in non-straddling section and biome storage. */
public final class PaletteCounts {
    private static final long LOW = 0x1111111111111111L;

    private PaletteCounts() {}

    public static int[] count(long[] words, int bits, int size) {
        if (bits == 4 && size == 4096 && words.length == 256) return countBlocks(words);
        int[] counts = new int[1 << bits];
        int perWord = 64 / bits;
        int mask = counts.length - 1;
        for (long word : words) {
            int entries = Math.min(size, perWord);
            size -= entries;
            while (word != 0L && entries > 0) {
                ++counts[(int)word & mask];
                word >>>= bits;
                --entries;
            }
            counts[0] += entries;
        }
        return counts;
    }

    /**
     * Return the number of consecutive IDs in first-use order, or zero when
     * the palette requires remapping. The first entry must be ID zero.
     */
    public static int orderedFour(long[] words, int size) {
        if (words.length != 256 || size < 1 || size > 16 || (words[0] & 15L) != 0L) return 0;
        int prefix = 1;
        long check = -1L;
        long bias = LOW * 7;
        for (long word : words) {
            while ((word & check) != 0L) {
                // Add in the low three bits of each lane. The sum is at most
                // 15 and cannot carry into its neighbour. Its high bit marks
                // low >= (prefix & 7). The ID high bit supplies the other half.
                long low = (word & (LOW * 7)) + bias;
                long hits = (prefix < 8 ? word | low : word & low) & (LOW * 8);
                if (hits == 0L) break;
                int id = (int)(word >>> (Long.numberOfTrailingZeros(hits) - 3)) & 15;
                if (id != prefix || prefix >= size) return 0;
                if (++prefix == 16) return prefix;
                check = (16L - Integer.highestOneBit(prefix)) * LOW;
                bias = (8L - (prefix & 7)) * LOW;
            }
        }
        return prefix;
    }

    private static int[] countBlocks(long[] words) {
        int[] counts = new int[16];
        int common = 0, ones = 0, twos = 0, threes = 0;
        for (long word : words) {
            // A word with only IDs 0..3 can be counted as two independent
            // bit planes and their intersection, without sixteen increments.
            if ((word & (LOW * 12)) == 0L) {
                common += 16;
                if (word == 0L) continue;
                long lo = word & LOW;
                long hi = (word >>> 1) & LOW;
                ones += Long.bitCount(lo);
                twos += Long.bitCount(hi);
                threes += Long.bitCount(lo & hi);
                continue;
            }
            int id = (int)word & 15;
            if (word == id * LOW) {
                counts[id] += 16;
                continue;
            }
            for (int shift = 0; shift < 64; shift += 4) {
                ++counts[(int)(word >>> shift) & 15];
            }
        }
        counts[0] += common - ones - twos + threes;
        counts[1] += ones - threes;
        counts[2] += twos - threes;
        counts[3] += threes;
        return counts;
    }
}
