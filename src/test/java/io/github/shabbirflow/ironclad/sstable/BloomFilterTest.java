package io.github.shabbirflow.ironclad.sstable;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.zip.CRC32C;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * IN ONE LINE: proves the filter never lies in the dangerous direction, and
 * measures how often it lies in the harmless one.
 *
 * The second half matters because CRC32C is a checksum, not an avalanche hash.
 * Rather than asserting in a comment that its bit distribution is good enough, the
 * rate is measured here. If it were bad, this file would say so out loud.
 */
class BloomFilterTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static BloomFilter filterOver(String prefix, int count) {
        long[] hashes = new long[count];
        for (int i = 0; i < count; i++) {
            hashes[i] = BloomFilter.hash64(b(prefix + i));
        }
        return BloomFilter.of(hashes, count);
    }

    /**
     * Catches: THE unforgivable bug. A key that was added must always answer
     * "maybe". A single false negative would let the engine skip a file that holds
     * the key, and if that key is a tombstone, the deleted value comes back.
     */
    @Test
    void everyAddedKeyIsAlwaysFound() {
        BloomFilter filter = filterOver("key", 10_000);

        for (int i = 0; i < 10_000; i++) {
            assertThat(filter.mightContain(b("key" + i))).as("key" + i).isTrue();
        }
    }

    /**
     * Catches: a hash that distributes badly enough to make the filter useless.
     * The theoretical rate at 10 bits and 7 hashes is about 0.8%; the assertion
     * allows 3% so a slightly weaker hash is reported rather than tolerated
     * silently, but a broken one still fails.
     */
    @Test
    void theMeasuredFalsePositiveRateIsAcceptable() {
        int count = 100_000;
        BloomFilter filter = filterOver("present-", count);

        int falsePositives = 0;
        for (int i = 0; i < count; i++) {
            if (filter.mightContain(b("absent-" + i))) {
                falsePositives++;
            }
        }
        double rate = (double) falsePositives / count;

        System.out.printf("bloom filter: %d keys, %d bits, %d hashes, measured false positive rate %.3f%%%n",
                count, filter.bitCount(), filter.hashCount(), rate * 100);

        // 1%, not 3%. The old threshold was loose enough to pass a hash measuring
        // 1.4% on binary keys and 33% at a power-of-two bit count. At n = 100,000 a
        // correct filter sits at 0.82% with a standard deviation of 0.03 points, so
        // 1% is six deviations out: tight enough to bite, loose enough not to flap.
        assertThat(rate).isLessThan(0.01);
    }

    /**
     * Catches: a second family of keys the hash happens to handle badly. Numeric
     * suffixes are the easy case; keys differing in one middle byte are where a
     * weak hash clusters.
     */
    @Test
    void theRateHoldsForKeysThatDifferInOneByte() {
        int count = 20_000;
        long[] hashes = new long[count];
        for (int i = 0; i < count; i++) {
            hashes[i] = BloomFilter.hash64(b("user:" + (char) ('a' + i % 26) + ":" + i));
        }
        BloomFilter filter = BloomFilter.of(hashes, count);

        int falsePositives = 0;
        for (int i = 0; i < count; i++) {
            if (filter.mightContain(b("item:" + (char) ('a' + i % 26) + ":" + i))) {
                falsePositives++;
            }
        }

        // Looser than the 100k tests: at n = 20,000 the standard deviation is
        // 0.06 points, so a 1% bar would flap.
        assertThat((double) falsePositives / count).isLessThan(0.015);
    }

    /**
     * THE REGRESSION TEST for the bug that shipped and was caught by an adversarial
     * review rather than by this file.
     *
     * The original hash ran CRC32C twice, once over SALT||key. CRC is linear, so
     * prepending fixed bytes left the key-dependent part unchanged and made
     * (high XOR low) a constant per key length: one distinct value across 20,000
     * keys. Double hashing was using the same 32 bits twice.
     *
     * This tests the MECHANISM, not a rate. Every false-positive test in this file
     * passed with the broken hash; this one fails instantly, because the defect is
     * visible in the hash itself long before it surfaces as a percentage.
     */
    @Test
    void theTwoHalvesOfTheHashAreIndependent() {
        for (int length : new int[] {1, 4, 8, 16, 40, 1024}) {
            Set<Integer> distinct = new HashSet<>();
            Random random = new Random(7);
            byte[] key = new byte[length];
            for (int i = 0; i < 2_000; i++) {
                random.nextBytes(key);
                long hash = BloomFilter.hash64(key);
                distinct.add((int) hash ^ (int) (hash >>> 32));
            }
            // A one-byte key has only 256 possible values, so cap the expectation.
            int possible = length == 1 ? 256 : 2_000;
            assertThat(distinct).as("key length " + length)
                    .hasSizeGreaterThan((int) (possible * 0.9));
        }
    }

    /**
     * Catches: a hash that only behaves on variable-length text. Fixed-width binary
     * keys — ids, timestamps, composite keys — are the normal case in a real store,
     * and are where the old hash measured 1.4% against a 0.82% target.
     */
    @Test
    void theRateHoldsForFixedWidthBinaryKeys() {
        assertThat(binaryKeyRate(100_000)).isLessThan(0.01);
    }

    /**
     * Catches: the worst case found, and the one nobody chooses. bitCount is
     * ceil(10n/64)*64, and when that lands exactly on a power of two, floorMod keeps
     * only the low bits. With the old hash this measured 33% on these very keys — a
     * filter answering "maybe" a third of the time, which is worse than no filter,
     * because you pay the hash AND the disk read.
     *
     * n = 104,852 gives exactly 1,048,576 bits = 2^20; 104,851 does not. Nothing
     * chooses n: it is however many entries a memtable flush happens to hold.
     */
    @Test
    void theRateHoldsWhenTheBitCountLandsOnAPowerOfTwo() {
        int n = 104_852;
        assertThat(filterOver("k", n).bitCount()).isEqualTo(1 << 20);   // really is the cliff

        long[] hashes = new long[n];
        for (int i = 0; i < n; i++) {
            hashes[i] = BloomFilter.hash64(eightBytes(i));
        }
        BloomFilter filter = BloomFilter.of(hashes, n);

        // Ten DISJOINT ranges of absent keys, asserting the worst of them, because
        // with the old hash the error was not a rate at all: probing 104,852
        // consecutive keys measured 0.76% while probing 200,000 measured 33%. The
        // bit positions depended on the low bits of the key, so each numeric range
        // behaved completely differently and any single range was unrepresentative.
        // A filter whose error rate depends on WHICH keys you ask about is not a
        // filter with a rate, so the test has to look at several and take the worst.
        double worst = 0;
        for (int range = 0; range < 10; range++) {
            long base = (1L << 40) + (long) range * 20_000;
            int falsePositives = 0;
            for (int i = 0; i < 20_000; i++) {
                if (filter.mightContain(eightBytes(base + i))) {
                    falsePositives++;
                }
            }
            worst = Math.max(worst, falsePositives / 20_000.0);
        }

        // 1.5%, not 1%: each range is only 20,000 probes, so the deviation is
        // 0.06 points. The failure this guards against is 6% to 33%, not 1.1%.
        assertThat(worst).isLessThan(0.015);
    }

    /** Eight-byte big-endian keys: the shape of an id, a timestamp, a counter. */
    private static double binaryKeyRate(int n) {
        long[] hashes = new long[n];
        for (int i = 0; i < n; i++) {
            hashes[i] = BloomFilter.hash64(eightBytes(i));
        }
        BloomFilter filter = BloomFilter.of(hashes, n);

        int falsePositives = 0;
        for (int i = 0; i < n; i++) {
            if (filter.mightContain(eightBytes(i + (1L << 40)))) {
                falsePositives++;
            }
        }
        return (double) falsePositives / n;
    }

    private static byte[] eightBytes(long value) {
        byte[] key = new byte[8];
        for (int i = 0; i < 8; i++) {
            key[i] = (byte) (value >>> (8 * (7 - i)));
        }
        return key;
    }

    /**
     * Catches: sizing that ignores the key count, which would blow the rate out.
     * Not an exact figure: the bit count is rounded up to a whole 64-bit word, so
     * 1,000 keys ask for 10,000 bits and get 10,048.
     */
    @Test
    void theFilterIsSizedFromTheKeyCount() {
        for (int keys : new int[] {1_000, 10_000}) {
            int bits = filterOver("k", keys).bitCount();
            int wanted = keys * BloomFilter.BITS_PER_ENTRY;

            assertThat(bits % 64).as("whole words only").isZero();
            assertThat(bits).isBetween(wanted, wanted + 63);
        }
    }

    /**
     * Catches: an empty file's filter saying "maybe" to everything, which would
     * leave the engine reading empty tables forever.
     */
    @Test
    void anEmptyFilterRejectsEverything() {
        BloomFilter filter = BloomFilter.of(new long[0], 0);

        assertThat(filter.bitCount()).isEqualTo(64);        // one word still exists
        assertThat(filter.mightContain(b("anything"))).isFalse();
        assertThat(filter.mightContain(b(""))).isFalse();
    }

    /** Catches: a filter that does not survive the trip through the file. */
    @Test
    void serialisingAndParsingGivesTheSameAnswers() throws IOException {
        BloomFilter original = filterOver("key", 5_000);

        BloomFilter parsed = BloomFilter.parse(original.toBytes(), "test");

        assertThat(parsed.bitCount()).isEqualTo(original.bitCount());
        assertThat(parsed.hashCount()).isEqualTo(original.hashCount());
        for (int i = 0; i < 5_000; i++) {
            assertThat(parsed.mightContain(b("key" + i))).isTrue();
        }
        // And the same answers on absent keys, not merely on present ones: a
        // filter that lost its bits would still pass the loop above if it were
        // all ones.
        for (int i = 0; i < 5_000; i++) {
            byte[] absent = b("nope" + i);
            assertThat(parsed.mightContain(absent)).isEqualTo(original.mightContain(absent));
        }
    }

    /** Catches: a flipped bit in the filter going unnoticed and quietly hiding keys. */
    @Test
    void aFlippedByteBreaksTheChecksum() {
        ByteBuffer bytes = filterOver("key", 1_000).toBytes();
        bytes.put(20, (byte) (bytes.get(20) ^ 0x01));

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> BloomFilter.parse(bytes, "damaged"))
                .withMessageContaining("checksum");
    }

    /**
     * Catches: a corrupt header becoming a wild allocation instead of an error.
     *
     * Hand-built with a VALID checksum and only the geometry wrong, so the bounds
     * check is what has to catch it. Flipping a byte in a real filter would be
     * caught by the CRC first and would prove nothing about the bounds check.
     */
    @Test
    void anImpossibleHeaderIsRefused() {
        ByteBuffer bytes = ByteBuffer.allocate(5 + Long.BYTES + SsTableFormat.CHECKSUM_BYTES);
        bytes.putInt(999_999);                 // claims 999999 bits
        bytes.put((byte) 7);
        bytes.putLong(0L);                     // but carries one word, so 64 of them
        CRC32C crc = new CRC32C();
        crc.update(bytes.slice(0, bytes.position()));
        bytes.putInt((int) crc.getValue());

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> BloomFilter.parse(bytes.flip(), "bogus"))
                .withMessageContaining("bits");
    }
}
