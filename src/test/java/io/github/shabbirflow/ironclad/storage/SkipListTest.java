package io.github.shabbirflow.ironclad.storage;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * IN ONE LINE: proves the skip list behaves exactly like a TreeMap, including
 * for randomly generated operation sequences.
 *
 * TreeMap is the oracle, not the rival: it is a known-correct sorted map, so any
 * disagreement is a bug in our structure. Performance comparison is a separate
 * job, done with JMH against ConcurrentSkipListMap.
 */
class SkipListTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** Catches: a stored key that cannot be found again. The simplest thing that could break. */
    @Test
    void storesAndFindsAValue() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("k"), b("v"));

        assertThat(s(list.get(b("k")))).isEqualTo("v");
        assertThat(list.size()).isEqualTo(1);
    }

    /** Catches: a missing key returning something, or throwing. */
    @Test
    void missingKeyIsNull() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("a"), b("1"));

        assertThat(list.get(b("zzz"))).isNull();
        assertThat(list.get(b(""))).isNull();
    }

    /** Catches: a second put inserting a duplicate node instead of replacing the value. */
    @Test
    void secondPutOverwritesTheValueAndDoesNotGrow() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("k"), b("old"));
        list.put(b("k"), b("new"));

        assertThat(s(list.get(b("k")))).isEqualTo("new");
        assertThat(list.size()).isEqualTo(1);
    }

    /** Catches: iteration in insertion order instead of key order, which would break every flush. */
    @Test
    void iteratesInKeyOrderWhateverTheInsertionOrder() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        for (String key : List.of("queen", "ace", "jack", "king", "ten")) {
            list.put(b(key), b(key.substring(0, 1)));
        }

        List<String> keys = new ArrayList<>();
        list.forEach(entry -> keys.add(s(entry.key())));

        assertThat(keys).containsExactly("ace", "jack", "king", "queen", "ten");
    }

    /**
     * Catches: signed byte comparison. Java's byte is signed, so 0x80 is -128 and
     * a naive compare sorts it before 0x01. On disk, keys must be in unsigned byte
     * order, and getting this wrong corrupts every SSTable we ever write.
     */
    @Test
    void ordersBytesAsUnsignedValues() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        byte[] low = {0x01};
        byte[] high = {(byte) 0x80};      // 128 unsigned, -128 signed
        list.put(high, b("high"));
        list.put(low, b("low"));

        List<byte[]> keys = new ArrayList<>();
        list.forEach(entry -> keys.add(entry.key()));

        assertThat(keys.get(0)).isEqualTo(low);
        assertThat(keys.get(1)).isEqualTo(high);
    }

    /**
     * Catches: anything the small tests miss. Thousands of random puts and gets
     * against the oracle, with a fixed seed so a failure is reproducible.
     */
    @Test
    void agreesWithTreeMapOnRandomOperations() {
        Random random = new Random(20261005L);
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned, new Random(7L));
        TreeMap<String, String> oracle = new TreeMap<>();

        for (int i = 0; i < 20_000; i++) {
            String key = "k" + random.nextInt(500);
            if (random.nextInt(3) == 0) {
                byte[] actual = list.get(b(key));
                String expected = oracle.get(key);
                assertThat(actual == null ? null : s(actual)).isEqualTo(expected);
            } else {
                String value = "v" + i;
                list.put(b(key), b(value));
                oracle.put(key, value);
            }
        }

        assertThat(list.size()).isEqualTo(oracle.size());

        List<String> ours = new ArrayList<>();
        list.forEach(entry -> ours.add(s(entry.key()) + "=" + s(entry.value())));
        List<String> theirs = oracle.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .toList();

        assertThat(ours).isEqualTo(theirs);
    }

    /** Catches: keys sharing a prefix colliding, or a wrong length comparison. */
    @Test
    void shorterKeySortsBeforeItsOwnPrefixExtension() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        for (String key : List.of("user", "user:1", "user:10", "user:2", "us")) {
            list.put(b(key), b("x"));
        }

        List<String> keys = new ArrayList<>();
        list.forEach(entry -> keys.add(s(entry.key())));

        assertThat(keys).containsExactly("us", "user", "user:1", "user:10", "user:2");
    }

    /** Sanity check on the oracle comparison itself: both agree on byte ordering. */
    @Test
    void matchesTreeMapOrderingForByteArrayKeys() {
        TreeMap<byte[], String> oracle = new TreeMap<>(Arrays::compareUnsigned);
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        for (int i = 0; i < 200; i++) {
            byte[] key = {(byte) (i * 37 % 256)};
            oracle.put(key, "v" + i);
            list.put(key, b("v" + i));
        }

        List<String> ours = new ArrayList<>();
        list.forEach(entry -> ours.add(s(entry.key())));
        List<String> theirs = oracle.keySet().stream().map(SkipListTest::s).toList();

        assertThat(ours).isEqualTo(theirs);
        assertThat(oracle.entrySet().stream().map(Map.Entry::getValue).toList()).hasSize(oracle.size());
    }

    /** Catches: a plain for-each loop missing entries, or visiting them out of order. */
    @Test
    void worksInAPlainForEachLoop() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        for (String key : List.of("delta", "alpha", "charlie", "bravo")) {
            list.put(b(key), b(key.toUpperCase()));
        }

        List<String> seen = new ArrayList<>();
        for (SkipList.Entry<byte[], byte[]> entry : list) {          // no lambda in sight
            seen.add(s(entry.key()) + "=" + s(entry.value()));
        }

        assertThat(seen).containsExactly("alpha=ALPHA", "bravo=BRAVO", "charlie=CHARLIE", "delta=DELTA");
    }

    /** Catches: an iterator that runs off the end quietly instead of saying so. */
    @Test
    void iteratorOnAnEmptyListHasNothing() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);

        assertThat(list.iterator().hasNext()).isFalse();
        assertThatExceptionOfType(NoSuchElementException.class)
                .isThrownBy(() -> list.iterator().next());
    }

    /** Catches: a delete that leaves the key findable, or breaks the lane-0 chain. */
    @Test
    void removeUnlinksTheKey() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        for (String key : List.of("a", "b", "c")) {
            list.put(b(key), b(key));
        }

        assertThat(list.remove(b("b"))).isNotNull();
        assertThat(list.get(b("b"))).isNull();
        assertThat(list.size()).isEqualTo(2);

        List<String> keys = new ArrayList<>();
        list.forEach(entry -> keys.add(s(entry.key())));
        assertThat(keys).containsExactly("a", "c");
    }

    /** Catches: removing something absent reporting success, or corrupting the list. */
    @Test
    void removingAMissingKeyChangesNothing() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("a"), b("1"));

        assertThat(list.remove(b("nope"))).isNull();
        assertThat(list.size()).isEqualTo(1);
        assertThat(s(list.get(b("a")))).isEqualTo("1");
    }

    /** Catches: a removed node's tower left dangling, so the key cannot be re-inserted. */
    @Test
    void keyCanBeReinsertedAfterRemoval() {
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned, new Random(99L));
        for (int i = 0; i < 200; i++) {
            list.put(b("k" + i), b("v" + i));
        }

        for (int i = 0; i < 200; i += 2) {
            assertThat(list.remove(b("k" + i))).isNotNull();
        }
        for (int i = 0; i < 200; i += 2) {
            list.put(b("k" + i), b("again" + i));
        }

        assertThat(list.size()).isEqualTo(200);
        assertThat(s(list.get(b("k0")))).isEqualTo("again0");
        assertThat(s(list.get(b("k1")))).isEqualTo("v1");
    }

    /**
     * Catches: anything the small tests miss, now with deletes in the mix. The
     * seeds make any failure replayable.
     */
    @Test
    void agreesWithTreeMapOnRandomPutsGetsAndRemoves() {
        Random ops = new Random(31337L);
        SkipList<byte[], byte[]> list = new SkipList<>(Arrays::compareUnsigned, new Random(11L));
        TreeMap<String, String> oracle = new TreeMap<>();

        for (int i = 0; i < 30_000; i++) {
            String key = "k" + ops.nextInt(300);
            switch (ops.nextInt(4)) {
                case 0 -> {
                    byte[] actual = list.get(b(key));
                    assertThat(actual == null ? null : s(actual)).isEqualTo(oracle.get(key));
                }
                case 1 -> assertThat(list.remove(b(key)) != null).isEqualTo(oracle.remove(key) != null);
                default -> {
                    String value = "v" + i;
                    list.put(b(key), b(value));
                    oracle.put(key, value);
                }
            }
        }

        assertThat(list.size()).isEqualTo(oracle.size());

        List<String> ours = new ArrayList<>();
        list.forEach(entry -> ours.add(s(entry.key()) + "=" + s(entry.value())));
        assertThat(ours).isEqualTo(oracle.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .toList());
    }

    /** Catches: a seek stopping one entry early or late, or inventing an entry past the end. */
    @Test
    void seekLandsOnTheFirstEntryAtOrAfterTheTarget() {
        SkipList<byte[], String> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("apple"), "1");
        list.put(b("cherry"), "2");

        assertThat(list.seek(b("apple")).value()).isEqualTo("1");       // exact
        assertThat(list.seek(b("banana")).value()).isEqualTo("2");      // between two keys: the next one
        assertThat(list.seek(b("zzz"))).isNull();                       // past everything
    }

    // ---- milestone 1.8: starting a walk in the middle ----

    /** Catches: a start key that exists being skipped over. */
    @Test
    void iteratorFromAnExactKeyStartsOnThatKey() {
        SkipList<byte[], String> list = new SkipList<>(Arrays::compareUnsigned);
        for (int i = 0; i < 1000; i++) {
            list.put(b(String.format("key%05d", i)), "v" + i);
        }

        Iterator<SkipList.Entry<byte[], String>> it = list.iterator(b("key00500"));

        assertThat(it.hasNext()).isTrue();
        assertThat(s(it.next().key())).isEqualTo("key00500");
    }

    /**
     * Catches: landing on the key BELOW the start instead of the first at or above
     * it. A scan from "m" must never hand back something before "m".
     */
    @Test
    void iteratorFromAMissingKeyStartsOnTheNextKeyAbove() {
        SkipList<byte[], String> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("apple"), "1");
        list.put(b("cherry"), "2");
        list.put(b("date"), "3");

        Iterator<SkipList.Entry<byte[], String>> it = list.iterator(b("banana"));

        assertThat(s(it.next().key())).isEqualTo("cherry");
    }

    /** Catches: walking off the end returning entries, or throwing instead of ending. */
    @Test
    void iteratorFromAboveEveryKeyIsEmpty() {
        SkipList<byte[], String> list = new SkipList<>(Arrays::compareUnsigned);
        list.put(b("apple"), "1");
        list.put(b("cherry"), "2");

        assertThat(list.iterator(b("zzz")).hasNext()).isFalse();
    }

    /**
     * Catches: the null case diverging from the no-argument walk. Compaction uses
     * iterator(), scans use iterator(from); both must be the same machinery or only
     * one of them stays tested.
     */
    @Test
    void iteratorFromNullWalksEverythingJustLikeTheNoArgumentIterator() {
        SkipList<byte[], String> list = new SkipList<>(Arrays::compareUnsigned);
        for (int i = 0; i < 500; i++) {
            list.put(b(String.format("key%05d", i)), "v" + i);
        }

        List<String> viaNull = new ArrayList<>();
        Iterator<SkipList.Entry<byte[], String>> it = list.iterator(null);
        while (it.hasNext()) {
            viaNull.add(s(it.next().key()));
        }

        List<String> viaNoArgument = new ArrayList<>();
        for (SkipList.Entry<byte[], String> entry : list) {
            viaNoArgument.add(s(entry.key()));
        }

        assertThat(viaNull).isEqualTo(viaNoArgument).hasSize(500);
    }

    /**
     * Catches: anything the hand-written cases above miss. The express lanes make
     * the descent easy to get subtly wrong -- dropping a lane one node too early or
     * late only shows up for particular key/height combinations, and the heights
     * are random. TreeMap.tailMap is the known-correct answer for every probe.
     *
     * 1000 keys guarantees several lanes exist, so the descent is genuinely
     * exercised rather than degenerating to a linked-list walk.
     */
    @Test
    void iteratorFromAgreesWithTreeMapTailMapForEveryProbe() {
        SkipList<byte[], String> list = new SkipList<>(Arrays::compareUnsigned);
        TreeMap<String, String> oracle = new TreeMap<>();
        Random random = new Random(1808);

        for (int i = 0; i < 1000; i++) {
            // Step of 10 leaves holes, so probes can land between real keys.
            String key = String.format("key%06d", i * 10);
            list.put(b(key), "v" + i);
            oracle.put(key, "v" + i);
        }

        for (int probe = 0; probe < 200; probe++) {
            // Deliberately includes keys that are not in the list.
            String from = String.format("key%06d", random.nextInt(10_200));

            List<String> actual = new ArrayList<>();
            Iterator<SkipList.Entry<byte[], String>> it = list.iterator(b(from));
            while (it.hasNext()) {
                actual.add(s(it.next().key()));
            }

            assertThat(actual)
                    .as("walk from %s", from)
                    .isEqualTo(new ArrayList<>(oracle.tailMap(from, true).keySet()));
        }
    }
}
