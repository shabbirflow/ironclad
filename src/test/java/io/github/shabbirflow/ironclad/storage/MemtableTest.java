package io.github.shabbirflow.ironclad.storage;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IN ONE LINE: proves that every version is kept, that a delete is stored rather than
 * erased, and that the byte total the flush threshold depends on tracks reality.
 *
 * The skip list's own tests cover ordering and lookup. These cover only what the
 * memtable adds on top: the meaning of a delete, and the accounting.
 */
class MemtableTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private static VersionedKey at(String key, long version) {
        return new VersionedKey(b(key), version);
    }

    /** What a read as of this version finds: the value, "TOMB" for a delete, null for "not here". */
    private static String read(Memtable memtable, String key, long asOf) {
        return switch (memtable.get(b(key), asOf)) {
            case null -> null;
            case StoredValue.Value value -> s(value.bytes());
            case StoredValue.Tombstone ignored -> "TOMB";
        };
    }

    /** Catches: nothing working at all. */
    @Test
    void storesAndReturnsAValue() {
        Memtable memtable = new Memtable();
        memtable.put(at("k", 1), b("v"));

        assertThat(read(memtable, "k", VersionedKey.LATEST)).isEqualTo("v");
    }

    /** Catches: a second write replacing the first, which would destroy what older readers still need. */
    @Test
    void aSecondVersionIsKeptBesideTheFirst() {
        Memtable memtable = new Memtable();
        memtable.put(at("alice", 2), b("100"));
        memtable.put(at("alice", 3), b("70"));

        assertThat(memtable.size()).isEqualTo(2);
        assertThat(read(memtable, "alice", 2)).isEqualTo("100");      // the past has not changed
        assertThat(read(memtable, "alice", 3)).isEqualTo("70");
    }

    /** Catches: a read seeing the future, or answering with a neighbouring key's value. */
    @Test
    void aReadSeesTheNewestVersionNotAboveItsOwn() {
        Memtable memtable = new Memtable();
        memtable.put(at("bob", 1), b("50"));
        memtable.put(at("alice", 2), b("100"));
        memtable.put(at("alice", 3), b("70"));
        memtable.put(at("bob", 4), b("80"));
        memtable.delete(at("alice", 5));

        assertThat(read(memtable, "alice", 5)).isEqualTo("TOMB");
        assertThat(read(memtable, "alice", 4)).isEqualTo("70");       // the delete at 5 has not happened yet
        assertThat(read(memtable, "alice", 1)).isNull();              // lands on bob @4, which is not alice
        assertThat(read(memtable, "bob", 3)).isEqualTo("50");
        assertThat(read(memtable, "bob", 0)).isNull();                // runs off the end
    }

    /** Catches: key lengths, prefixes and version orders the hand-written table did not think of. */
    @Test
    void agreesWithASimpleModelAtEveryVersion() {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        String[] keys = {"", "a", "aa", "ab", "a\0", "a\0b", "b"};    // prefixes of each other on purpose
        Memtable memtable = new Memtable(new Random(seed));
        // The model: per key, version -> value. floorEntry(v) is "the highest version not above v".
        Map<String, TreeMap<Long, String>> model = new HashMap<>();

        for (long version = 1; version <= 2_000; version++) {
            String key = keys[random.nextInt(keys.length)];
            boolean delete = random.nextInt(4) == 0;
            if (delete) {
                memtable.delete(at(key, version));
            } else {
                memtable.put(at(key, version), b("v" + version));
            }
            model.computeIfAbsent(key, k -> new TreeMap<>()).put(version, delete ? "TOMB" : "v" + version);
        }

        for (String key : keys) {
            for (long asOf = 0; asOf <= 2_001; asOf++) {
                Map.Entry<Long, String> expected = model.getOrDefault(key, new TreeMap<>()).floorEntry(asOf);
                assertThat(read(memtable, key, asOf)).as("seed %d, key '%s' as of %d", seed, key, asOf)
                        .isEqualTo(expected == null ? null : expected.getValue());
            }
        }
    }

    /** Catches: a key nobody wrote reporting anything other than "never heard of it". */
    @Test
    void anUnwrittenKeyIsNull() {
        Memtable memtable = new Memtable();
        memtable.put(at("a", 1), b("1"));

        assertThat(memtable.get(b("zzz"), VersionedKey.LATEST)).isNull();
    }

    /**
     * Catches: THE bug. A delete that physically removes the key leaves the
     * memtable silent about it, the engine falls through to an older SSTable that
     * still holds the value, and the deleted key comes back. The memtable must say
     * "deleted", which is a different answer from saying nothing.
     */
    @Test
    void aDeleteStoresATombstoneRatherThanErasingTheKey() {
        Memtable memtable = new Memtable();
        memtable.put(at("k", 1), b("v"));

        memtable.delete(at("k", 2));

        assertThat(memtable.get(b("k"), 2)).isEqualTo(StoredValue.TOMBSTONE);   // not null: "deleted"
        assertThat(memtable.size()).isEqualTo(2);                               // a tombstone is an entry
        assertThat(read(memtable, "k", 1)).isEqualTo("v");                      // before the delete it was there
    }

    /**
     * Catches: a delete being skipped because the key is not in RAM. The value may
     * be sitting in a file on disk, which this node has every right not to have
     * loaded, so the tombstone has to be recorded regardless.
     */
    @Test
    void deletingAKeyThatWasNeverHereStillRecordsATombstone() {
        Memtable memtable = new Memtable();

        memtable.delete(at("stranger", 1));

        assertThat(memtable.get(b("stranger"), 1)).isEqualTo(StoredValue.TOMBSTONE);
        assertThat(memtable.size()).isEqualTo(1);
    }

    /** Catches: a tombstone being dropped from iteration, so a flush would lose it. */
    @Test
    void iterationIsOrderedAndIncludesTombstones() {
        Memtable memtable = new Memtable();
        memtable.put(at("pear", 1), b("P"));
        memtable.delete(at("apple", 2));
        memtable.put(at("fig", 3), b("F"));
        memtable.put(at("pear", 4), b("P2"));

        List<String> seen = new ArrayList<>();
        for (SkipList.Entry<VersionedKey, StoredValue> entry : memtable) {
            seen.add(entry.key() + (entry.value() instanceof StoredValue.Value ? "=value" : "=gone"));
        }

        assertThat(seen).containsExactly("apple@2=gone", "fig@3=value", "pear@4=value", "pear@1=value");
    }

    /** Catches: byte accounting drifting, which would make flush timing a lottery. */
    @Test
    void aNewKeyCostsItsKeyValueAndOverhead() {
        Memtable memtable = new Memtable();
        assertThat(memtable.sizeInBytes()).isZero();

        memtable.put(at("key", 1), b("value"));      // 3 + 5 bytes of payload

        assertThat(memtable.sizeInBytes()).isEqualTo(3 + 5 + Memtable.ENTRY_OVERHEAD_BYTES);
    }

    /** Catches: a second version counted as free, so a hot key fills the heap without ever flushing. */
    @Test
    void aSecondVersionIsChargedAsAWholeEntry() {
        Memtable memtable = new Memtable();
        memtable.put(at("key", 1), b("value"));
        memtable.put(at("key", 2), b("value"));

        assertThat(memtable.sizeInBytes()).isEqualTo(2 * (3 + 5 + Memtable.ENTRY_OVERHEAD_BYTES));
    }

    /** Catches: two writes given one number, the second wiping out the first without an error. */
    @Test
    void theSameVersionTwiceIsRefusedAndTheFirstWriteSurvives() {
        Memtable memtable = new Memtable();
        memtable.put(at("key", 1), b("first"));
        long afterFirst = memtable.sizeInBytes();

        assertThatThrownBy(() -> memtable.put(at("key", 1), b("second")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("key@1");
        assertThatThrownBy(() -> memtable.delete(at("key", 1)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(memtable.get(b("key"), 1)).isInstanceOfSatisfying(StoredValue.Value.class,
                value -> assertThat(value.bytes()).isEqualTo(b("first")));
        assertThat(memtable.sizeInBytes()).isEqualTo(afterFirst);
    }

    /** Catches: deletes counted as free, so a workload of nothing but deletes would never flush. */
    @Test
    void aTombstoneIsChargedForItsKeyAndOverhead() {
        Memtable memtable = new Memtable();
        memtable.delete(at("key", 1));

        assertThat(memtable.sizeInBytes()).isEqualTo(3 + Memtable.ENTRY_OVERHEAD_BYTES);
    }

    /** Catches: isEmpty disagreeing with size, which would skip or force a flush wrongly. */
    @Test
    void isEmptyOnlyBeforeAnythingIsWritten() {
        Memtable memtable = new Memtable();
        assertThat(memtable.isEmpty()).isTrue();

        memtable.delete(at("k", 1));      // a delete alone is still something to flush

        assertThat(memtable.isEmpty()).isFalse();
    }

    // ---- milestone 1.8: the memtable as a merge source ----

    /** Drives a cursor to the end, rendering each entry as "key@version=value" or "...=TOMB". */
    private static List<String> drain(EntryCursor cursor) throws IOException {
        List<String> out = new ArrayList<>();
        while (cursor.hasEntry()) {
            out.add(cursor.key() + "=" + (cursor.isTombstone() ? "TOMB" : s(cursor.value())));
            cursor.advance();
        }
        return out;
    }

    /**
     * Catches: the start key being ignored, and -- the one that matters -- the
     * adapter dropping tombstones. The memtable must REPORT a delete, so the merge
     * can let it beat the older value still sitting in a file.
     */
    @Test
    void aCursorStartsAtTheGivenKeyAndReportsTombstones() throws IOException {
        Memtable memtable = new Memtable();
        memtable.put(at("apple", 1), b("1"));
        memtable.put(at("banana", 2), b("2"));
        memtable.put(at("date", 3), b("4"));
        memtable.delete(at("cherry", 4));
        memtable.put(at("banana", 5), b("22"));

        assertThat(drain(memtable.cursor(b("b"))))
                .containsExactly("banana@5=22", "banana@2=2", "cherry@4=TOMB", "date@3=4");
    }

    /**
     * Catches: the Iterator-shaped bug. An adapter whose key() called next() on the
     * underlying iterator would move forward on every look, and the merge looks at
     * each source's key up to four times per round before advancing it.
     */
    @Test
    void aCursorCanBeReadRepeatedlyBeforeItAdvances() throws IOException {
        Memtable memtable = new Memtable();
        memtable.put(at("a", 1), b("1"));
        memtable.put(at("b", 2), b("2"));

        EntryCursor cursor = memtable.cursor(null);
        assertThat(cursor.key()).isEqualTo(at("a", 1));
        assertThat(cursor.key()).isEqualTo(at("a", 1));      // looking again does not move it
        assertThat(s(cursor.value())).isEqualTo("1");
        assertThat(s(cursor.value())).isEqualTo("1");
        assertThat(cursor.isTombstone()).isFalse();

        cursor.advance();                                     // only this moves it
        assertThat(cursor.key()).isEqualTo(at("b", 2));
    }

    /** Catches: an empty memtable, or a start past every key, reporting an entry. */
    @Test
    void aCursorWithNothingToShowHasNoEntry() throws IOException {
        Memtable memtable = new Memtable();
        assertThat(memtable.cursor(null).hasEntry()).isFalse();

        memtable.put(at("apple", 1), b("1"));
        assertThat(memtable.cursor(b("zzz")).hasEntry()).isFalse();
    }
}
