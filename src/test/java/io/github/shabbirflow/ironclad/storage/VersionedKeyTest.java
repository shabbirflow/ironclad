package io.github.shabbirflow.ironclad.storage;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IN ONE LINE: proves the one sorting rule everything else will rely on -- user key
 * first, then newest version first -- for keys of any length.
 */
class VersionedKeyTest {

    private static VersionedKey at(String key, long version) {
        return new VersionedKey(key.getBytes(StandardCharsets.UTF_8), version);
    }

    /** Catches the two versions being compared the wrong way round: reads would return the oldest value. */
    @Test
    void aNewerVersionOfTheSameKeySortsFirst() {
        assertThat(at("alice", 5)).isLessThan(at("alice", 3));
        assertThat(at("alice", 3)).isGreaterThan(at("alice", 5));
    }

    /** Catches the version leaking into the key comparison, which would make a scan from `a` miss `ab`. */
    @Test
    void aShortKeySortsBeforeALongerKeyThatStartsWithItAtAnyVersion() {
        long[] versions = {0, 1, 97, 98, 255, VersionedKey.LATEST};
        for (long shortVersion : versions) {
            for (long longVersion : versions) {
                assertThat(at("a", shortVersion)).isLessThan(at("ab", longVersion));
            }
        }
    }

    /** Catches a signed comparison: Java reads byte 0x80 as -128 and would put it before 0x7F. */
    @Test
    void keyBytesCompareAsUnsigned() {
        VersionedKey low = new VersionedKey(new byte[]{0x7F}, 1);
        VersionedKey high = new VersionedKey(new byte[]{(byte) 0x80}, 1);
        assertThat(low).isLessThan(high);
    }

    /** Catches a record's default equals, which asks "same array object?" instead of "same bytes?". */
    @Test
    void equalityLooksAtTheBytesNotTheArrayObject() {
        assertThat(at("alice", 3)).isEqualTo(at("alice", 3)).hasSameHashCodeAs(at("alice", 3));
        assertThat(at("alice", 3)).isNotEqualTo(at("alice", 4));
        assertThat(at("alice", 3)).isNotEqualTo(at("bob", 3));
    }

    /** Catches the size being computed differently from what is written, which corrupts whatever follows. */
    @Test
    void bytesRoundTripAndTakeExactlyTheSizeTheyClaim() {
        for (String key : List.of("", "a", "a\0b", "x".repeat(300))) {
            VersionedKey original = at(key, 1L << 40);
            ByteBuffer buffer = ByteBuffer.allocate(original.encodedLength());   // no room to spare
            original.writeTo(buffer);

            assertThat(buffer.hasRemaining()).isFalse();
            assertThat(VersionedKey.readFrom(buffer.flip())).isEqualTo(original);
        }
    }

    /** Catches a damaged length being believed, which would read past the end or allocate gigabytes. */
    @Test
    void aKeyLengthThatDoesNotFitIsRefused() {
        ByteBuffer buffer = ByteBuffer.allocate(20).put((byte) 100);              // claims 100 bytes of key
        assertThatThrownBy(() -> VersionedKey.readFrom(buffer.rewind()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Catches a bad version getting in, where it would sort after every real one and never be found. */
    @Test
    void aNegativeVersionIsRefused() {
        assertThatThrownBy(() -> at("alice", -1)).isInstanceOf(IllegalArgumentException.class);
    }

    /** Catches the read rule not following from the order: "first entry at or after key@R" must be the answer. */
    @Test
    void seekingToAVersionLandsOnTheNewestOneNotAboveIt() {
        // TreeSet is the JDK's sorted set. Its ceiling(x) means "first entry at or after x": our seek.
        TreeSet<VersionedKey> stored = new TreeSet<>(List.of(
                at("bob", 1), at("alice", 2), at("alice", 3), at("bob", 4), at("alice", 5)));

        assertThat(stored.ceiling(at("bob", 2))).isEqualTo(at("bob", 1));       // bob @4 is too new
        assertThat(stored.ceiling(at("alice", 4))).isEqualTo(at("alice", 3));   // alice @5 is too new
        assertThat(stored.ceiling(at("alice", VersionedKey.LATEST))).isEqualTo(at("alice", 5));
        assertThat(stored.ceiling(at("alice", 1))).isEqualTo(at("bob", 4));     // the trap: another key
        assertThat(at("alice", 1).hasSameUserKey(at("bob", 4))).isFalse();      // and how we notice it
        assertThat(at("alice", 4).hasSameUserKey(at("alice", 3))).isTrue();
        assertThat(stored.ceiling(at("bob", 0))).isNull();                      // ran off the end
    }

    /** Catches any length or byte pattern the hand-picked cases above did not think of. */
    @Test
    void randomKeysSortTheSameWayAsASimpleModel() {
        long seed = System.nanoTime();
        Random random = new Random(seed);

        // Few distinct bytes and short lengths, so equal keys and shared prefixes happen constantly.
        byte[] alphabet = {0x00, 0x01, 0x61, 0x7F, (byte) 0x80, (byte) 0xFF};
        List<VersionedKey> actual = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            byte[] key = new byte[random.nextInt(5)];                  // length 0 to 4: empty is legal
            for (int b = 0; b < key.length; b++) {
                key[b] = alphabet[random.nextInt(alphabet.length)];
            }
            actual.add(new VersionedKey(key, random.nextInt(300)));
        }

        // The model never touches compareTo: it sorts keys as hex text, then versions downwards.
        List<VersionedKey> expected = new ArrayList<>(actual);
        expected.sort(Comparator
                .comparing((VersionedKey k) -> HexFormat.of().formatHex(k.userKey()))
                .thenComparing(VersionedKey::version, Comparator.reverseOrder()));

        actual.sort(null);                                             // null means "use compareTo"
        assertThat(actual).as("seed %d", seed).isEqualTo(expected);
    }
}
