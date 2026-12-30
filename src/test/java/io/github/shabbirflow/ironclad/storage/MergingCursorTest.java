package io.github.shabbirflow.ironclad.storage;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: proves the merge yields every version of every key once, newest version
 * first -- tombstones included -- and agrees with a plain sort on random inputs.
 *
 * The sources are fakes built from strings, not real files. That is the point of
 * EntryCursor: the merge cannot tell a fake from an SSTable, so it is tested here in
 * microseconds, and the SSTable cursor is tested on its own in SsTableReaderTest.
 */
class MergingCursorTest {

    // ---- helpers: a tiny in-memory source ----

    /** One entry of a fake source. A null value means a tombstone. */
    private record E(String key, long version, String value) {
        VersionedKey versioned() {
            return new VersionedKey(key.getBytes(StandardCharsets.UTF_8), version);
        }

        @Override public String toString() {
            return key + "@" + version + "=" + (value == null ? "TOMB" : value);
        }
    }

    private static E put(String key, long version, String value) {
        return new E(key, version, value);
    }

    private static E delete(String key, long version) {
        return new E(key, version, null);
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
                if (entries[i - 1].versioned().compareTo(entries[i].versioned()) >= 0) {
                    throw new IllegalArgumentException("not strictly ascending at " + entries[i]);
                }
            }
            this.entries = List.of(entries);
        }

        @Override public boolean hasEntry() { return position < entries.size(); }
        @Override public VersionedKey key() { return entries.get(position).versioned(); }
        @Override public byte[] value() {
            String v = entries.get(position).value();
            return v == null ? null : v.getBytes(StandardCharsets.UTF_8);
        }
        @Override public boolean isTombstone() { return entries.get(position).value() == null; }
        @Override public void advance() { position++; }
    }

    private static MergingCursor merge(FakeSource... sources) throws IOException {
        return new MergingCursor(List.of(sources));
    }

    /** Drives a cursor to the end, rendering each entry as "key@version=value" or "key@version=TOMB". */
    private static List<String> drain(EntryCursor cursor) throws IOException {
        List<String> out = new ArrayList<>();
        while (cursor.hasEntry()) {
            out.add(cursor.key() + "="
                    + (cursor.isTombstone() ? "TOMB" : new String(cursor.value(), StandardCharsets.UTF_8)));
            cursor.advance();
        }
        return out;
    }

    // ---- the procedure ----

    /** Catches: the basic procedure being wrong. Our Alice and Bob table, split over two files. */
    @Test
    void mergesSourcesIntoOneStreamOfEveryVersionNewestFirst() throws IOException {
        FakeSource newer = new FakeSource(delete("alice", 5), put("alice", 3, "70"), put("bob", 4, "80"));
        FakeSource older = new FakeSource(put("alice", 2, "100"), put("bob", 1, "50"));

        assertThat(drain(merge(newer, older)))
                .containsExactly("alice@5=TOMB", "alice@3=70", "alice@2=100", "bob@4=80", "bob@1=50");
    }

    /**
     * Catches: the winner still being picked by position. The version number decides, so
     * handing the sources over in the wrong order must not change a thing.
     */
    @Test
    void theOrderOfTheSourcesDoesNotMatter() throws IOException {
        E[] newer = {put("dog", 9, "new"), put("eel", 8, "e")};
        E[] older = {put("ant", 1, "a"), put("dog", 2, "old")};

        assertThat(drain(merge(new FakeSource(newer), new FakeSource(older))))
                .isEqualTo(drain(merge(new FakeSource(older), new FakeSource(newer))))
                .containsExactly("ant@1=a", "dog@9=new", "dog@2=old", "eel@8=e");
    }

    /** Catches: a tombstone swallowed by the merge. The caller must see it to hide what is below it. */
    @Test
    void aTombstoneIsSurfacedNotSkipped() throws IOException {
        assertThat(drain(merge(new FakeSource(delete("dog", 2)), new FakeSource(put("dog", 1, "1")))))
                .containsExactly("dog@2=TOMB", "dog@1=1");
    }

    /**
     * Catches: moving on only the source that won. After a crash two files can hold the
     * same entry; the copy would come out a second time and the SSTable writer refuses it.
     */
    @Test
    void anEntryHeldByTwoSourcesComesOutOnce() throws IOException {
        FakeSource merged = new FakeSource(put("k", 3, "c"), put("k", 1, "a"));
        FakeSource leftover = new FakeSource(put("k", 3, "c"), put("m", 4, "x"));

        assertThat(drain(merge(leftover, merged))).containsExactly("k@3=c", "k@1=a", "m@4=x");
    }

    /** Catches: an empty source crashing the merge, or zero sources not reporting exhaustion. */
    @Test
    void emptySourcesAreHarmlessAndNoSourcesMeansNoEntries() throws IOException {
        assertThat(drain(merge(new FakeSource(), new FakeSource(put("a", 1, "1")), new FakeSource())))
                .containsExactly("a@1=1");
        assertThat(merge().hasEntry()).isFalse();
    }

    /**
     * Catches: anything the hand-picked cases miss. Deals numbered writes out to random
     * sources, some of them to two at once, then computes the answer the slow obvious way:
     * put every write in one list and sort it.
     */
    @Test
    void agreesWithSortingEverythingInOneList() throws IOException {
        Random random = new Random(18);
        Comparator<E> order = Comparator.comparing(E::key)
                .thenComparing(E::version, Comparator.reverseOrder());

        for (int round = 0; round < 200; round++) {
            List<List<E>> sources = new ArrayList<>();
            for (int i = 0; i <= random.nextInt(6); i++) {
                sources.add(new ArrayList<>());
            }
            List<E> everything = new ArrayList<>();
            int writes = random.nextInt(120);
            for (long version = 1; version <= writes; version++) {
                String key = "k" + random.nextInt(12);                   // few keys, so many versions of each
                E write = random.nextInt(4) == 0 ? delete(key, version) : put(key, version, "v" + version);
                everything.add(write);
                Collections.shuffle(sources, random);
                sources.get(0).add(write);
                if (sources.size() > 1 && random.nextInt(5) == 0) {
                    sources.get(1).add(write);                           // a copy, as a crash can leave
                }
            }
            everything.sort(order);

            List<FakeSource> cursors = new ArrayList<>();
            for (List<E> source : sources) {
                source.sort(order);
                cursors.add(new FakeSource(source.toArray(new E[0])));
            }
            assertThat(drain(new MergingCursor(cursors))).as("round %d", round)
                    .isEqualTo(everything.stream().map(E::toString).toList());
        }
    }
}
