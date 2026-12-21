package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.sstable.Lookup;
import io.github.shabbirflow.ironclad.sstable.SsTableReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: merges real files and checks that every read still answers the
 * same, that space is actually reclaimed, and that a tombstone is never dropped
 * while something older could still contradict it.
 *
 * Most tests open the engine with autoCompact off, so the file layout can be built
 * deliberately and compaction run at a known moment.
 */
class CompactionTest {

    @TempDir
    Path directory;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    /** A huge flush threshold, so only explicit flush() calls create files. */
    private Engine openManual() throws IOException {
        return Engine.open(directory, Long.MAX_VALUE, false);
    }

    private List<Path> tableFiles() throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".sst"))
                    .sorted()
                    .toList();
        }
    }

    /** Writes `count` keys with the given prefix, then flushes them into one file. */
    private static void flushKeys(Engine engine, String prefix, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            engine.put(b(prefix + i), b("value-of-" + prefix + i));
        }
        engine.flush();
    }

    /** Catches: the simplest break — four files not becoming one. */
    @Test
    void fourSimilarFilesBecomeOne() throws IOException {
        try (Engine engine = openManual()) {
            for (int file = 0; file < 4; file++) {
                flushKeys(engine, "file" + file + "-key", 200);
            }
            assertThat(engine.tableCount()).isEqualTo(4);

            assertThat(engine.compact()).isPresent();

            assertThat(engine.tableCount()).isEqualTo(1);
            assertThat(tableFiles()).hasSize(1);
            // And every key survived the trip.
            for (int file = 0; file < 4; file++) {
                for (int i = 0; i < 200; i++) {
                    String key = "file" + file + "-key" + i;
                    assertThat(s(engine.get(b(key)))).as(key).isEqualTo("value-of-" + key);
                }
            }
        }
    }

    /** Catches: an older version winning after a merge, which loses writes. */
    @Test
    void theNewestVersionOfAKeySurvivesTheMerge() throws IOException {
        try (Engine engine = openManual()) {
            for (int round = 0; round < 4; round++) {
                for (int i = 0; i < 100; i++) {
                    engine.put(b("key" + i), b("round" + round));
                }
                engine.flush();
            }

            engine.compact();

            assertThat(engine.tableCount()).isEqualTo(1);
            for (int i = 0; i < 100; i++) {
                assertThat(s(engine.get(b("key" + i)))).isEqualTo("round3");
            }
        }
    }

    /**
     * Catches: compaction not actually reclaiming anything. A key written four
     * times occupies four entries across four files; afterwards it must occupy one.
     */
    @Test
    void repeatedWritesCollapseToOneEntry() throws IOException {
        long bytesBefore;
        try (Engine engine = openManual()) {
            for (int round = 0; round < 4; round++) {
                for (int i = 0; i < 100; i++) {
                    engine.put(b("key" + i), b("round" + round));
                }
                engine.flush();
            }
            bytesBefore = totalTableBytes();

            engine.compact();
        }

        try (SsTableReader merged = SsTableReader.open(tableFiles().get(0))) {
            assertThat(merged.entryCount()).isEqualTo(100);      // not 400
        }
        assertThat(totalTableBytes()).isLessThan(bytesBefore / 2);
    }

    /**
     * THE GATE TEST. A tombstone may only be dropped when the merge includes the
     * oldest file, because only then is there nothing older left to contradict it.
     *
     * Here the run does NOT include the oldest file, so the tombstone must be
     * written into the merged file. If it were dropped, the value sitting in the
     * untouched oldest file would be uncovered and the key would come back.
     *
     * Catches: dropping tombstones unconditionally, which is the single most
     * tempting mistake in this milestone.
     */
    @Test
    void aTombstoneIsKeptWhenAnOlderFileIsNotPartOfTheMerge() throws IOException {
        try (Engine engine = openManual()) {
            // The oldest file holds the value, and is deliberately a different size
            // so the policy leaves it out of the run.
            flushKeys(engine, "padding-", 600);
            engine.put(b("victim"), b("still-here"));
            engine.flush();

            // Four similar files above it, one of which deletes the key.
            for (int file = 0; file < 4; file++) {
                for (int i = 0; i < 100; i++) {
                    engine.put(b("file" + file + "-key" + i), b("v"));
                }
                if (file == 2) {
                    engine.delete(b("victim"));
                }
                engine.flush();
            }

            int before = engine.tableCount();
            assertThat(engine.compact()).isPresent();
            assertThat(engine.tableCount()).isLessThan(before);

            // The key must still read as absent.
            assertThat(engine.get(b("victim"))).isNull();
        }

        // And the proof: some file still carries the tombstone. If compaction had
        // dropped it, nothing would contradict the old value any more.
        boolean tombstoneSomewhere = false;
        for (Path table : tableFiles()) {
            try (SsTableReader reader = SsTableReader.open(table)) {
                if (reader.get(b("victim")) instanceof Lookup.Deleted) {
                    tombstoneSomewhere = true;
                }
            }
        }
        assertThat(tombstoneSomewhere).as("the tombstone must survive").isTrue();

        // Reopening must still report it absent, which is the behaviour that breaks
        // first if the tombstone were lost.
        try (Engine engine = openManual()) {
            assertThat(engine.get(b("victim"))).isNull();
        }
    }

    /**
     * Catches: tombstones never being dropped, so deletes never free space. The
     * mirror of the test above: when the run DOES include the oldest file, nothing
     * older exists and the tombstone can finally go.
     */
    @Test
    void aTombstoneIsDroppedWhenTheMergeIncludesTheOldestFile() throws IOException {
        try (Engine engine = openManual()) {
            // Both the value and the tombstone must land INSIDE the run that gets
            // merged. A first version of this test put the delete in a fifth, much
            // smaller file, which the policy then left out of the run — so the
            // tombstone was correctly kept and the test failed. The engine was
            // right; the test had built the wrong situation.
            for (int file = 0; file < 4; file++) {
                for (int i = 0; i < 100; i++) {
                    engine.put(b("file" + file + "-key" + i), b("v"));
                }
                if (file == 0) {
                    engine.put(b("victim"), b("doomed"));
                }
                if (file == 3) {
                    engine.delete(b("victim"));
                }
                engine.flush();
            }

            assertThat(engine.compact()).isPresent();

            assertThat(engine.tableCount()).isEqualTo(1);
            assertThat(engine.get(b("victim"))).isNull();
        }

        // Nothing anywhere mentions the key any more: no value, and no tombstone.
        for (Path table : tableFiles()) {
            try (SsTableReader reader = SsTableReader.open(table)) {
                assertThat(reader.get(b("victim"))).isEqualTo(Lookup.NOT_IN_THIS_FILE);
            }
        }
    }

    /**
     * THE OTHER CORRECTNESS TEST: the merged file takes its oldest input's place in
     * the age ordering, so a newer file outside the run must still win.
     *
     * Catches: naming the output after the newest input, which would make a merged
     * file containing old data shadow genuinely newer files and silently return
     * stale values.
     */
    @Test
    void aNewerFileOutsideTheRunStillWins() throws IOException {
        try (Engine engine = openManual()) {
            // Eight similar files; the policy will merge the oldest four.
            for (int file = 0; file < 8; file++) {
                for (int i = 0; i < 100; i++) {
                    engine.put(b("file" + file + "-key" + i), b("v"));
                }
                // The same key written in an old file and again in a new one.
                engine.put(b("contested"), b("from-file-" + file));
                engine.flush();
            }
            assertThat(engine.tableCount()).isEqualTo(8);

            engine.compact();

            assertThat(engine.tableCount()).isEqualTo(5);           // four became one
            // File 7 is newer than every file in the run, so its value must win.
            assertThat(s(engine.get(b("contested")))).isEqualTo("from-file-7");
        }

        try (Engine engine = openManual()) {
            assertThat(s(engine.get(b("contested")))).isEqualTo("from-file-7");
        }
    }

    /** Catches: compaction running when the policy says there is nothing to do. */
    @Test
    void compactingWithTooFewFilesDoesNothing() throws IOException {
        try (Engine engine = openManual()) {
            flushKeys(engine, "key", 100);
            flushKeys(engine, "other", 100);

            assertThat(engine.compact()).isEmpty();
            assertThat(engine.tableCount()).isEqualTo(2);
        }
    }

    /** Catches: a flush never triggering compaction, so it only ever runs by hand. */
    @Test
    void aFlushTriggersCompactionOnItsOwn() throws IOException {
        try (Engine engine = Engine.open(directory, Long.MAX_VALUE)) {    // autoCompact on
            for (int file = 0; file < 4; file++) {
                flushKeys(engine, "file" + file + "-key", 200);
            }

            assertThat(engine.tableCount()).isEqualTo(1);
            assertThat(s(engine.get(b("file0-key7")))).isEqualTo("value-of-file0-key7");
        }
    }

    /**
     * Catches: anything the small tests miss. A random workload with deletes,
     * flushed and compacted repeatedly, against a HashMap oracle — reads must give
     * the same answers before and after every merge.
     */
    @Test
    void readsAreUnchangedByCompaction() throws IOException {
        Map<String, String> oracle = new HashMap<>();
        Random ops = new Random(20260102L);

        try (Engine engine = Engine.open(directory, Long.MAX_VALUE)) {
            for (int round = 0; round < 12; round++) {
                for (int i = 0; i < 300; i++) {
                    String key = "k" + ops.nextInt(500);
                    if (ops.nextInt(4) == 0) {
                        engine.delete(b(key));
                        oracle.remove(key);
                    } else {
                        String value = "v" + round + "-" + i;
                        engine.put(b(key), b(value));
                        oracle.put(key, value);
                    }
                }
                engine.flush();

                for (int candidate = 0; candidate < 500; candidate++) {
                    String key = "k" + candidate;
                    assertThat(s(engine.get(b(key)))).as("round " + round + ", " + key)
                            .isEqualTo(oracle.get(key));
                }
            }
        }

        // And after a restart, with whatever files compaction has left behind.
        try (Engine engine = Engine.open(directory, Long.MAX_VALUE)) {
            for (int candidate = 0; candidate < 500; candidate++) {
                String key = "k" + candidate;
                assertThat(s(engine.get(b(key)))).as("after restart, " + key)
                        .isEqualTo(oracle.get(key));
            }
        }
    }

    /** Catches: a dead compaction's temp file being opened as a real table. */
    @Test
    void anAbandonedCompactionTempFileIsSweptOnOpen() throws IOException {
        try (Engine engine = openManual()) {
            flushKeys(engine, "key", 100);
        }
        Path corpse = tableFiles().get(0).resolveSibling(
                tableFiles().get(0).getFileName() + ".tmp");
        Files.write(corpse, new byte[] {1, 2, 3});

        try (Engine engine = openManual()) {
            assertThat(engine.tableCount()).isEqualTo(1);
            assertThat(s(engine.get(b("key7")))).isEqualTo("value-of-key7");
        }

        assertThat(Files.exists(corpse)).isFalse();
    }

    private long totalTableBytes() throws IOException {
        long total = 0;
        for (Path table : tableFiles()) {
            total += Files.size(table);
        }
        return total;
    }

    /** Catches: a cursor that skips or repeats entries at a block boundary. */
    @Test
    void aCursorWalksEveryEntryInOrder() throws IOException {
        try (Engine engine = openManual()) {
            for (int i = 0; i < 2_000; i++) {
                engine.put(b(String.format("key%05d", i)), b("value-" + i));
            }
            engine.delete(b("zzz-gone"));
            engine.flush();
        }

        List<String> seen = new ArrayList<>();
        try (SsTableReader reader = SsTableReader.open(tableFiles().get(0))) {
            assertThat(reader.blockCount()).isGreaterThan(1);        // crosses blocks
            SsTableReader.Cursor cursor = reader.cursor();
            while (cursor.hasEntry()) {
                seen.add(s(cursor.key()) + (cursor.isTombstone() ? "=gone" : "=" + s(cursor.value())));
                cursor.advance();
            }
        }

        assertThat(seen).hasSize(2_001);
        assertThat(seen.get(0)).isEqualTo("key00000=value-0");
        assertThat(seen.get(1_999)).isEqualTo("key01999=value-1999");
        assertThat(seen.get(2_000)).isEqualTo("zzz-gone=gone");
    }
}
