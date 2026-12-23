package io.github.shabbirflow.ironclad.storage;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: proves that a delete is stored rather than erased, and that the
 * byte total the flush threshold depends on actually tracks reality.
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

    private static String valueOf(Memtable memtable, String key) {
        StoredValue stored = memtable.get(b(key));
        return stored instanceof StoredValue.Value value ? s(value.bytes()) : null;
    }

    /** Catches: nothing working at all. */
    @Test
    void storesAndReturnsAValue() {
        Memtable memtable = new Memtable();
        memtable.put(b("k"), b("v"));

        assertThat(valueOf(memtable, "k")).isEqualTo("v");
    }

    /** Catches: a key nobody wrote reporting anything other than "never heard of it". */
    @Test
    void anUnwrittenKeyIsNull() {
        Memtable memtable = new Memtable();
        memtable.put(b("a"), b("1"));

        assertThat(memtable.get(b("zzz"))).isNull();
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
        memtable.put(b("k"), b("v"));

        memtable.delete(b("k"));

        assertThat(memtable.get(b("k"))).isEqualTo(StoredValue.TOMBSTONE);
        assertThat(memtable.get(b("k"))).isNotNull();       // the distinction that matters
        assertThat(memtable.size()).isEqualTo(1);           // a tombstone is an entry
    }

    /**
     * Catches: a delete being skipped because the key is not in RAM. The value may
     * be sitting in a file on disk, which this node has every right not to have
     * loaded, so the tombstone has to be recorded regardless.
     */
    @Test
    void deletingAKeyThatWasNeverHereStillRecordsATombstone() {
        Memtable memtable = new Memtable();

        memtable.delete(b("stranger"));

        assertThat(memtable.get(b("stranger"))).isEqualTo(StoredValue.TOMBSTONE);
        assertThat(memtable.size()).isEqualTo(1);
    }

    /** Catches: a tombstone being dropped from iteration, so a flush would lose it. */
    @Test
    void iterationIsOrderedAndIncludesTombstones() {
        Memtable memtable = new Memtable();
        memtable.put(b("pear"), b("P"));
        memtable.delete(b("apple"));
        memtable.put(b("fig"), b("F"));

        List<String> seen = new ArrayList<>();
        for (SkipList.Entry<StoredValue> entry : memtable) {
            seen.add(s(entry.key()) + (entry.value() instanceof StoredValue.Value ? "=value" : "=gone"));
        }

        assertThat(seen).containsExactly("apple=gone", "fig=value", "pear=value");
    }

    /** Catches: byte accounting drifting, which would make flush timing a lottery. */
    @Test
    void aNewKeyCostsItsKeyValueAndOverhead() {
        Memtable memtable = new Memtable();
        assertThat(memtable.sizeInBytes()).isZero();

        memtable.put(b("key"), b("value"));          // 3 + 5 bytes of payload

        assertThat(memtable.sizeInBytes()).isEqualTo(3 + 5 + Memtable.ENTRY_OVERHEAD_BYTES);
    }

    /**
     * Catches: an overwrite charging for a whole second entry. Fifty thousand
     * updates of one key would then look like fifty thousand keys and flush a
     * file holding one.
     */
    @Test
    void overwritingAKeyOnlyMovesTheTotalByTheDifferenceInValues() {
        Memtable memtable = new Memtable();
        memtable.put(b("key"), b("short"));
        long afterFirst = memtable.sizeInBytes();

        memtable.put(b("key"), b("much-longer"));

        assertThat(memtable.sizeInBytes()).isEqualTo(afterFirst + "much-longer".length() - "short".length());
        assertThat(memtable.size()).isEqualTo(1);
    }

    /** Catches: a tombstone still being charged for the value it replaced. */
    @Test
    void deletingAnExistingKeyGivesBackTheValueBytesButNotTheEntry() {
        Memtable memtable = new Memtable();
        memtable.put(b("key"), b("value"));

        memtable.delete(b("key"));

        // The key, the node and the tower are all still there; only the five bytes
        // of value went away.
        assertThat(memtable.sizeInBytes()).isEqualTo(3 + Memtable.ENTRY_OVERHEAD_BYTES);
    }

    /** Catches: isEmpty disagreeing with size, which would skip or force a flush wrongly. */
    @Test
    void isEmptyOnlyBeforeAnythingIsWritten() {
        Memtable memtable = new Memtable();
        assertThat(memtable.isEmpty()).isTrue();

        memtable.delete(b("k"));          // a delete alone is still something to flush

        assertThat(memtable.isEmpty()).isFalse();
    }

    // ---- milestone 1.8: the memtable as a merge source ----

    /** Drives a cursor to the end, rendering each entry as "key=value" or "key=TOMB". */
    private static List<String> drain(EntryCursor cursor) throws IOException {
        List<String> out = new ArrayList<>();
        while (cursor.hasEntry()) {
            out.add(s(cursor.key()) + "=" + (cursor.isTombstone() ? "TOMB" : s(cursor.value())));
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
        memtable.put(b("apple"), b("1"));
        memtable.put(b("banana"), b("2"));
        memtable.put(b("cherry"), b("3"));
        memtable.put(b("date"), b("4"));
        memtable.delete(b("cherry"));

        assertThat(drain(memtable.cursor(b("b")))).containsExactly("banana=2", "cherry=TOMB", "date=4");
    }

    /**
     * Catches: the Iterator-shaped bug. An adapter whose key() called next() on the
     * underlying iterator would move forward on every look, and the merge looks at
     * each source's key up to four times per round before advancing it.
     */
    @Test
    void aCursorCanBeReadRepeatedlyBeforeItAdvances() throws IOException {
        Memtable memtable = new Memtable();
        memtable.put(b("a"), b("1"));
        memtable.put(b("b"), b("2"));

        EntryCursor cursor = memtable.cursor(null);
        assertThat(s(cursor.key())).isEqualTo("a");
        assertThat(s(cursor.key())).isEqualTo("a");          // looking again does not move it
        assertThat(s(cursor.value())).isEqualTo("1");
        assertThat(s(cursor.value())).isEqualTo("1");
        assertThat(cursor.isTombstone()).isFalse();

        cursor.advance();                                     // only this moves it
        assertThat(s(cursor.key())).isEqualTo("b");
    }

    /** Catches: an empty memtable, or a start past every key, reporting an entry. */
    @Test
    void aCursorWithNothingToShowHasNoEntry() throws IOException {
        Memtable memtable = new Memtable();
        assertThat(memtable.cursor(null).hasEntry()).isFalse();

        memtable.put(b("apple"), b("1"));
        assertThat(memtable.cursor(b("zzz")).hasEntry()).isFalse();
    }
}
