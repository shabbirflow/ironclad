package io.github.shabbirflow.ironclad.sstable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * IN ONE LINE: a small bitmap that answers "is this key in this file?" with
 * "definitely not" or "maybe", so a lookup can skip a file without reading it.
 *
 * Invariant, and the only reason this is safe to put in a database: a key that
 * was added ALWAYS answers "maybe". False positives are possible, false negatives
 * are impossible — because bits are only ever set, never cleared. A false positive
 * costs one wasted block read and still returns the correct answer; a false
 * negative would skip a file that holds the key and resurrect deleted data.
 *
 * Add a key: derive k bit positions from it, set them all. Test a key: derive the
 * same k positions; any one of them still zero proves the key was never added.
 */
public final class BloomFilter {

    /**
     * Bits of filter per key. Theory: m/n = 10 with the matching k gives a false
     * positive rate near 1%. A million keys therefore cost 1.25 MB of RAM, against
     * a file that may be gigabytes.
     */
    public static final int BITS_PER_ENTRY = 10;

    /**
     * k, the number of bit positions per key. Optimal k is (m/n) * ln2 = 10 *
     * 0.693 = 6.93, so 7. Too few and keys collide; too many and the filter fills
     * up with ones and says "maybe" to everything.
     */
    public static final int HASH_COUNT = 7;

    /** A filter for an empty file still needs one word to exist. */
    private static final int MIN_BITS = 64;

    /** Sanity ceiling, so a corrupt header cannot ask for a gigabyte allocation. */
    private static final long MAX_BITS = 1L << 30;

    /** bitCount(4) + hashCount(1), before the words and the trailing checksum. */
    private static final int HEADER_BYTES = 5;

    /** The bitmap. Bit b lives in bit (b % 64) of words[b / 64]. */
    private final long[] words;

    private final int bitCount;
    private final int hashCount;

    private BloomFilter(long[] words, int bitCount, int hashCount) {
        this.words = words;
        this.bitCount = bitCount;
        this.hashCount = hashCount;
    }

    /**
     * One 64-bit hash of a key: CRC32C over the bytes, then splitmix64's finalizer
     * to spread those 32 bits across 64.
     *
     * CRC32C is one CPU instruction and is already in this project for checksums,
     * but it is a checksum: it detects changes well and spreads bits badly, and it
     * only produces 32 of them. The three lines below are the published splitmix64
     * finalizer — multiply by a large odd constant, xor with a shifted copy,
     * repeat — which is a pure bit-spreader. You do not need to know why these
     * particular constants work; what matters is that each one makes every output
     * bit depend on every input bit.
     *
     * What this replaced, and why, because the mistake is instructive. The first
     * version ran CRC32C twice: once over the key, once over SALT followed by the
     * key, and packed the two results into a long. CRC is linear, so prepending
     * fixed bytes leaves the key-dependent part of the result unchanged — which
     * made (high XOR low) a CONSTANT for any given key length. Measured: exactly
     * one distinct value across 20,000 random keys at every length tried. Double
     * hashing then used the same 32 bits twice. The cost was a false positive rate
     * of 1.4% instead of 0.82% on fixed-width keys, and 33% when the bit count
     * happened to land on a power of two. The test that was supposed to catch this
     * measured 0.625% and passed, because every key in it was variable-length
     * text, the one family where differing key LENGTHS accidentally decorrelate
     * the halves. A rate better than theory was the clue, and it was missed.
     *
     * Known limits, both recorded in docs/deferred.md with triggers:
     * the hash still carries only CRC32C's 32 bits of entropy, so distinct keys
     * start colliding around the 32-bit birthday bound (measured: 481 collisions
     * per 2 million random keys, which is about 0.02% of absolute FPR and does not
     * matter below roughly 10 million keys in one file); and CRC32C is linear over
     * GF(2), so collisions can be CONSTRUCTED rather than searched for. XORing the
     * five bytes f1 76 ec 05 01 into any key leaves this hash unchanged — verified
     * at 20000/20000 for every CRC-based variant tried. That makes the filter
     * defeatable by anyone who chooses keys deliberately, which no salt or mixer
     * can fix; only a different hash family would.
     *
     * None of it can produce a false negative. Bits are only ever set, so a key
     * that was added still answers "maybe" however badly the hash behaves. Every
     * weakness above costs wasted disk reads, never a wrong answer.
     */
    public static long hash64(byte[] key) {
        CRC32C crc = new CRC32C();
        crc.update(key, 0, key.length);

        long z = crc.getValue() + 0x9E3779B97F4A7C15L;   // golden-ratio odd constant
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;      // spread high bits down, mix
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;      // again, different shift
        return z ^ (z >>> 31);                           // final avalanche
    }

    /**
     * Builds a filter sized for exactly this many keys, from hashes computed
     * earlier.
     *
     * Hashes rather than keys because the writer streams entries to disk and does
     * not keep them: it hashes each key as it goes and keeps 8 bytes per entry,
     * which is what LevelDB and RocksDB do too. The size cannot be chosen until
     * the last key has arrived, and a bloom filter cannot be resized afterwards.
     */
    public static BloomFilter of(long[] hashes, int count) {
        long bits = Math.max(MIN_BITS, (long) count * BITS_PER_ENTRY);
        bits = (bits + 63) / 64 * 64;           // whole words only
        if (bits > MAX_BITS) {
            throw new IllegalArgumentException("a filter for " + count + " keys would need "
                    + bits + " bits, above the " + MAX_BITS + " ceiling");
        }

        BloomFilter filter = new BloomFilter(new long[(int) (bits / 64)], (int) bits, HASH_COUNT);
        for (int i = 0; i < count; i++) {
            filter.addHash(hashes[i]);
        }
        return filter;
    }

    private void addHash(long hash) {
        for (int i = 0; i < hashCount; i++) {
            int bit = bitFor(hash, i);
            // Java masks a long shift distance to its low 6 bits, so `1L << bit`
            // is already `1L << (bit % 64)` and needs no masking of its own.
            words[bit >>> 6] |= 1L << bit;
        }
    }

    public boolean mightContain(byte[] key) {
        return mightContainHash(hash64(key));
    }

    /**
     * False means the key is definitely absent. True means maybe.
     *
     * Returns on the FIRST zero bit, which is why a miss is cheap: with a filter
     * that is mostly zeroes, most absent keys are rejected after one word read.
     */
    public boolean mightContainHash(long hash) {
        for (int i = 0; i < hashCount; i++) {
            int bit = bitFor(hash, i);
            if ((words[bit >>> 6] & (1L << bit)) == 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The i-th bit position for a hash, by double hashing: split the 64-bit hash
     * into two 32-bit halves and take h1 + i*h2. Kirsch and Mitzenmacher showed
     * this matches k independent hashes in practice, for the price of one.
     *
     * h2 is forced odd as a defensive habit: bitCount is a multiple of 64, and an
     * even h2 shares factors with the modulus, which in theory collapses the k
     * positions onto fewer distinct bits.
     *
     * Measured, after the hash was fixed: it makes NO difference. 0.75% to 0.87%
     * with and without, at 100k, 1M, and at a bit count pinned exactly on a power
     * of two. An earlier version of this comment claimed the filter "would
     * silently get worse" without it; a mutation test removed the `| 1` and
     * nothing failed, and the measurement then showed why — nothing should have.
     * The line stays because it is free and conventional, not because it is load
     * bearing. It is a tuning habit, not an invariant.
     */
    private int bitFor(long hash, int i) {
        int h1 = (int) hash;
        int h2 = (int) (hash >>> 32) | 1;
        long combined = h1 + (long) i * h2;
        return (int) Math.floorMod(combined, (long) bitCount);   // floorMod: never negative
    }

    public int bitCount() {
        return bitCount;
    }

    public int hashCount() {
        return hashCount;
    }

    /** How many bytes writeTo produces, so the writer can size its buffer. */
    public int serialisedBytes() {
        return HEADER_BYTES + words.length * Long.BYTES + SsTableFormat.CHECKSUM_BYTES;
    }

    /**
     * The filter as it appears in the file: its own dimensions, the bits, and a
     * checksum over all of it.
     *
     * The dimensions are stored rather than recomputed from the entry count. If a
     * later version changes BITS_PER_ENTRY or HASH_COUNT, files written by this
     * one still parse correctly, because they carry their own geometry.
     */
    public ByteBuffer toBytes() {
        ByteBuffer out = ByteBuffer.allocate(serialisedBytes());
        out.putInt(bitCount);
        out.put((byte) hashCount);
        for (long word : words) {
            out.putLong(word);
        }

        CRC32C crc = new CRC32C();
        crc.update(out.slice(0, out.position()));        // everything written so far
        out.putInt((int) crc.getValue());

        return out.flip();                              // flip: ready to be written
    }

    /**
     * Parses a filter block, checksum first.
     *
     * Bounds before belief, exactly as with the index: a corrupt bitCount would
     * otherwise become a wild allocation or an out-of-range array access on the
     * first query.
     */
    public static BloomFilter parse(ByteBuffer block, String what) throws IOException {
        int length = block.remaining();
        if (length < HEADER_BYTES + Long.BYTES + SsTableFormat.CHECKSUM_BYTES) {
            throw new IOException(what + " is too small to be a bloom filter: " + length + " bytes");
        }

        CRC32C crc = new CRC32C();
        crc.update(block.slice(0, length - SsTableFormat.CHECKSUM_BYTES));
        int expected = block.getInt(length - SsTableFormat.CHECKSUM_BYTES);
        if ((int) crc.getValue() != expected) {
            throw new IOException(what + " failed its checksum");
        }

        int bitCount = block.getInt();
        int hashCount = Byte.toUnsignedInt(block.get());
        int wordBytes = length - HEADER_BYTES - SsTableFormat.CHECKSUM_BYTES;

        if (bitCount <= 0 || bitCount % 64 != 0 || bitCount / 8 != wordBytes) {
            throw new IOException(what + " claims " + bitCount + " bits but carries "
                    + wordBytes + " bytes of them");
        }
        if (hashCount <= 0 || hashCount > 64) {
            throw new IOException(what + " claims an impossible hash count: " + hashCount);
        }

        long[] words = new long[wordBytes / Long.BYTES];
        for (int i = 0; i < words.length; i++) {
            words[i] = block.getLong();
        }
        return new BloomFilter(words, bitCount, hashCount);
    }
}
