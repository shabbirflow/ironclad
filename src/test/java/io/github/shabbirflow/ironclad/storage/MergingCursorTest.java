package io.github.shabbirflow.ironclad.storage;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: proves the merge yields every key once, in order, with the newest
 * version -- tombstones included -- and agrees with a TreeMap on random inputs.
 *
 * The sources are fakes built from strings, not real files. That is the point of
 * EntryCursor: the merge cannot tell a fake from an SSTable, so it is tested here in
 * microseconds, and the SSTable cursor is tested on its own in SsTableReaderTest.
 */
class MergingCursorTest {

    // ---- helpers: a tiny in-memory source ----

    /** One entry of a fake source. A null value means a tombstone. */
    private record E(String key, String value) {}

    private static E put(String key, String value) {
        return new E(key, value);
    }

    private static E delete(String key) {
        return new E(key, null);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * A sorted in-memory source. Refuses unsorted input on construction, so a typo
     * in a test's fixture fails loudly instead of making a test pass for the wrong
     * reason -- this project has had five of those.
     */
    private static final class FakeSource implements EntryCursor {
        private final List<E> entries;
        private int position;                      // index of the current entry

        FakeSource(E... entries) {
            for (int i = 1; i < entries.length; i++) {
                if (entries[i - 1].key().compareTo(entries[i].key()) >= 0) {
                    throw new IllegalArgumentException("not strictly ascending at " + entries[i].key());
                }
            }
            this.entries = List.of(entries);
        }

        @Override public boolean hasEntry() { return position < entries.size(); }
        @Override public byte[] key() { return b(entries.get(position).key()); }
        @Override public byte[] value() {
            String v = entries.get(position).value();
            return v == null ? null : b(v);
        }
        @Override public boolean isTombstone() { return entries.get(position).value() == null; }
        @Override public void advance() { position++; }
    }

    private static MergingCursor merge(FakeSource... newestFirst) throws IOException {
        return new MergingCursor(List.of(newestFirst));
    }

    /** Drives a cursor to the end, rendering each entry as "key=value" or "key=TOMB". */
    private static List<String> drain(EntryCursor cursor) throws IOException {
        List<String> out = new ArrayList<>();
        while (cursor.hasEntry()) {
            out.add(s(cursor.key()) + "=" + (cursor.isTombstone() ? "TOMB" : s(cursor.value())));
            cursor.advance();
        }
        return out;
    }

    // ---- the procedure ----

    /** Catches: the basic procedure being wrong. Four sources with overlaps and a delete. */
    @Test
    void mergesTheFourListsIntoOneAscendingStreamWithTheNewestVersions() throws IOException {
        FakeSource alice = new FakeSource(put("cat", "9"), delete("dog"));                     // newest
        FakeSource bob   = new FakeSource(put("ant", "2"), put("cat", "4"));
        FakeSource carol = new FakeSource(put("bee", "7"), put("dog", "1"));
        FakeSource dave  = new FakeSource(put("ant", "1"), put("bee", "3"), put("eel", "5"));  // oldest

        assertThat(drain(merge(alice, bob, carol, dave)))
                .containsExactly("ant=2", "bee=7", "cat=9", "dog=TOMB", "eel=5");
    }

    /**
     * Catches: "the winner is sources[0]" instead of "the first source HOLDING the
     * key". The newest source here does not have the key at all.
     */
    @Test
    void theWinnerIsTheNewestSourceThatHoldsTheKeyNotSimplyTheNewestSource() throws IOException {
        FakeSource newest = new FakeSource(put("zebra", "z"));
        FakeSource middle = new FakeSource(put("key", "middle"));
        FakeSource oldest = new FakeSource(put("key", "oldest"));

        assertThat(drain(merge(newest, middle, oldest))).containsExactly("key=middle", "zebra=z");
    }

    /**
     * Catches: the resurrection bug. A merge that skipped tombstones instead of
     * letting them win would surface the older dog=1. The tombstone must come OUT of
     * the merge, so the caller can decide: compaction may write it, a scan hides it.
     */
    @Test
    void aTombstoneWinsItsKeyAndIsSurfacedNotSkipped() throws IOException {
        FakeSource newer = new FakeSource(delete("dog"));
        FakeSource older = new FakeSource(put("dog", "1"));

        assertThat(drain(merge(newer, older))).containsExactly("dog=TOMB");
    }

    /** Catches: a tombstone outranking a NEWER value. Delete-then-reinsert must read the reinsert. */
    @Test
    void aNewerValueBeatsAnOlderTombstone() throws IOException {
        FakeSource newer = new FakeSource(put("dog", "2"));
        FakeSource older = new FakeSource(delete("dog"));

        assertThat(drain(merge(newer, older))).containsExactly("dog=2");
    }

    /**
     * Catches: advancing only the winner. The losers would still sit on the key, win
     * the next round with their older values, and the key would come out three times.
     */
    @Test
    void aKeyHeldByEverySourceComesOutExactlyOnce() throws IOException {
        FakeSource a = new FakeSource(put("k", "3"), put("m", "x"));
        FakeSource b = new FakeSource(put("k", "2"));
        FakeSource c = new FakeSource(put("k", "1"));

        assertThat(drain(merge(a, b, c))).containsExactly("k=3", "m=x");
    }

    /** Catches: an empty source crashing the merge, or zero sources not reporting exhaustion. */
    @Test
    void emptySourcesAreHarmlessAndNoSourcesMeansNoEntries() throws IOException {
        assertThat(drain(merge(new FakeSource(), new FakeSource(put("a", "1")), new FakeSource())))
                .containsExactly("a=1");
        assertThat(merge().hasEntry()).isFalse();
    }

    /**
     * Catches: anything the hand-picked cases miss. Builds random sources over a small
     * key space (so keys overlap a lot), then computes the answer the slow obvious way:
     * replay every source oldest to newest into a TreeMap, so newer writes overwrite
     * older ones. The merge must agree on every key, value and tombstone.
     */
    @Test
    void agreesWithReplayingEverySourceOldestToNewestIntoATreeMap() throws IOException {
        Random random = new Random(18);
        for (int round = 0; round < 200; round++) {
            int sourceCount = 1 + random.nextInt(6);
            List<List<E>> newestFirst = new ArrayList<>();
            for (int source = 0; source < sourceCount; source++) {
                TreeMap<String, E> one = new TreeMap<>();     // sorted, one entry per key
                int count = random.nextInt(30);
                for (int i = 0; i < count; i++) {
                    String key = String.format("k%03d", random.nextInt(60));
                    one.put(key, random.nextInt(4) == 0 ? delete(key) : put(key, "s" + source + "i" + i));
                }
                newestFirst.add(new ArrayList<>(one.values()));
            }

            TreeMap<String, String> expected = new TreeMap<>();
            for (int source = sourceCount - 1; source >= 0; source--) {   // oldest first
                for (E e : newestFirst.get(source)) {
                    expected.put(e.key(), e.value() == null ? "TOMB" : e.value());
                }
            }
            List<String> expectedLines = new ArrayList<>();
            expected.forEach((k, v) -> expectedLines.add(k + "=" + v));

            List<FakeSource> sources = new ArrayList<>();
            for (List<E> one : newestFirst) {
                sources.add(new FakeSource(one.toArray(new E[0])));
            }

            assertThat(drain(new MergingCursor(sources))).as("round %d", round).isEqualTo(expectedLines);
        }
    }
}
