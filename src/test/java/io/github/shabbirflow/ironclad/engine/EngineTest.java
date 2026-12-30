package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.sstable.Lookup;
import io.github.shabbirflow.ironclad.sstable.SsTableReader;
import io.github.shabbirflow.ironclad.wal.RecoveryResult;
import io.github.shabbirflow.ironclad.storage.VersionedKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: drives the whole database through real files — writes, deletes,
 * flushes, and restarts that stand in for crashes.
 *
 * The gate test of this milestone is deletedKeysStayDeletedWhileOlderFilesStillHoldThem:
 * it proves the value is physically still on disk and still unreachable. Every
 * other test here exists to keep that one honest.
 */
class EngineTest {

    @TempDir
    Path directory;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private Path log() {
        return directory.resolve("wal.log");
    }

    private Path table(int number) {
        return directory.resolve(String.format("sstable-%06d.sst", number));
    }

    /** Catches: nothing working at all. */
    @Test
    void storesAndReadsBackAValue() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("user:42"), b("shabbir"));

            assertThat(s(engine.get(b("user:42")))).isEqualTo("shabbir");
            assertThat(engine.get(b("user:43"))).isNull();
        }
    }

    /** Catches: a delete that does not hide the value while both are still in RAM. */
    @Test
    void aDeleteHidesTheValueInTheMemtable() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("k"), b("v"));
            engine.delete(b("k"));

            assertThat(engine.get(b("k"))).isNull();
        }
    }

    /** Catches: an older file answering for a key a newer file has overwritten. */
    @Test
    void theNewestFileWins() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("k"), b("one"));
            engine.flush();
            engine.put(b("k"), b("two"));
            engine.flush();

            assertThat(engine.tableCount()).isEqualTo(2);
            assertThat(s(engine.get(b("k")))).isEqualTo("two");
        }
    }

    /**
     * THE GATE TEST. A delete has to beat a value that is already frozen into an
     * immutable file. The old file is not edited and not deleted — the proof here
     * is that the value is still readable straight out of it while the engine
     * correctly reports the key as absent.
     *
     * Catches: Lookup.Deleted being treated as "keep searching", a tombstone
     * dropped during flush, or the read path searching oldest-first.
     */
    @Test
    void deletedKeysStayDeletedWhileOlderFilesStillHoldThem() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("k"), b("v"));
            engine.flush();                 // sstable-000001 now holds k=v

            engine.delete(b("k"));
            engine.flush();                 // sstable-000002 holds a tombstone for k

            assertThat(engine.get(b("k"))).isNull();
        }

        // The value is still physically on the disk, in the older file, untouched.
        try (SsTableReader older = SsTableReader.open(table(1))) {
            assertThat(older.get(b("k"), VersionedKey.LATEST)).isInstanceOf(Lookup.Found.class);
            assertThat(s(((Lookup.Found) older.get(b("k"), VersionedKey.LATEST)).value())).isEqualTo("v");
        }
        // And the newer file is the one that overrules it.
        try (SsTableReader newer = SsTableReader.open(table(2))) {
            assertThat(newer.get(b("k"), VersionedKey.LATEST)).isInstanceOf(Lookup.Deleted.class);
        }
    }

    /**
     * Catches: close() flushing. It must not: the log is the safety net, and a
     * clean shutdown has to take the same recovery path a kill -9 does, or that
     * path is only ever run by accidents.
     */
    @Test
    void closingWithoutFlushingLeavesTheDataInTheLog() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("k"), b("v"));
        }

        assertThat(Files.exists(log())).isTrue();
        assertThat(Files.exists(table(1))).isFalse();       // nothing was flushed

        try (Engine engine = Engine.open(directory)) {
            assertThat(engine.recovery().recordsApplied()).isEqualTo(1);
            assertThat(s(engine.get(b("k")))).isEqualTo("v");
        }
    }

    /**
     * Catches: the resurrection bug coming in through recovery instead of through
     * reads. The value is in a file; the delete is only in the log. If replay
     * removes the key from the memtable rather than storing a tombstone, the next
     * read falls through to the file and the key is alive again.
     */
    @Test
    void aDeleteThatOnlyReachedTheLogSurvivesARestart() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("k"), b("v"));
            engine.flush();                 // k=v is now in a file
            engine.delete(b("k"));          // the delete is only in the log
        }

        try (Engine engine = Engine.open(directory)) {
            assertThat(engine.recovery().recordsApplied()).isEqualTo(1);
            assertThat(engine.get(b("k"))).isNull();
        }
    }

    /** Catches: a flush that forgets to drop the log, so recovery replays stale records forever. */
    @Test
    void aFlushTrimsTheLog() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("k"), b("v"));
            assertThat(Files.size(log())).isPositive();

            engine.flush();

            assertThat(Files.size(log())).isZero();
            assertThat(engine.memtableBytes()).isZero();
            assertThat(Files.exists(table(1))).isTrue();
        }
    }

    /**
     * Catches: the one crash window the ordering is designed around. The table is
     * published and fsynced, the log was not yet deleted. Replaying records that
     * are already in the file must change no answer — overlap is idempotent.
     */
    @Test
    void aCrashBetweenPublishingAndTrimmingReplaysWithoutHarm() throws IOException {
        byte[] logAtCrashTime;
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("a"), b("1"));
            engine.delete(b("b"));
            logAtCrashTime = Files.readAllBytes(log());
            engine.flush();
        }

        // Undo exactly the one step a crash could have skipped.
        Files.write(log(), logAtCrashTime);

        try (Engine engine = Engine.open(directory)) {
            assertThat(engine.recovery().recordsApplied()).isEqualTo(2);
            assertThat(s(engine.get(b("a")))).isEqualTo("1");
            assertThat(engine.get(b("b"))).isNull();
            assertThat(engine.tableCount()).isEqualTo(1);
        }
    }

    /** Catches: a half-written table from a crashed flush being opened as if it were real. */
    @Test
    void anAbandonedTemporaryFileIsSweptAwayOnOpen() throws IOException {
        Path corpse = directory.resolve("sstable-000001.sst.tmp");
        Files.write(corpse, new byte[] {1, 2, 3});

        try (Engine engine = Engine.open(directory)) {
            assertThat(engine.tableCount()).isZero();
            engine.put(b("k"), b("v"));
            engine.flush();
        }

        assertThat(Files.exists(corpse)).isFalse();
        assertThat(Files.exists(table(1))).isTrue();        // the number was never consumed
    }

    /** Catches: the threshold never firing, so the memtable grows until the heap dies. */
    @Test
    void passingTheThresholdFlushesWithoutBeingAsked() throws IOException {
        try (Engine engine = Engine.open(directory, 300)) {        // ~2 entries' worth
            engine.put(b("a"), b("1"));
            engine.put(b("b"), b("2"));
            engine.put(b("c"), b("3"));

            assertThat(engine.tableCount()).isEqualTo(1);
            assertThat(s(engine.get(b("a")))).isEqualTo("1");      // answered from the file
            assertThat(s(engine.get(b("c")))).isEqualTo("3");
        }
    }

    /** Catches: flushing an empty memtable and leaving a pointless file behind. */
    @Test
    void flushingNothingWritesNothing() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            assertThat(engine.flush()).isEmpty();

            assertThat(Files.exists(table(1))).isFalse();
        }
    }

    /** Catches: table numbering restarting after a reopen and overwriting a live file. */
    @Test
    void tableNumberingContinuesAcrossRestarts() throws IOException {
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("a"), b("1"));
            engine.flush();
        }
        try (Engine engine = Engine.open(directory)) {
            engine.put(b("b"), b("2"));
            engine.flush();

            assertThat(engine.tableCount()).isEqualTo(2);
        }

        assertThat(Files.exists(table(1))).isTrue();
        assertThat(Files.exists(table(2))).isTrue();
        assertThat(Files.exists(table(3))).isFalse();
    }

    /** Catches: a first start on an empty directory being treated as an error. */
    @Test
    void openingAFreshDirectoryIsNotAnError() throws IOException {
        Path fresh = directory.resolve("brand-new");

        try (Engine engine = Engine.open(fresh)) {
            assertThat(engine.recovery().stopReason()).isEqualTo(RecoveryResult.StopReason.NO_LOG);
            assertThat(engine.tableCount()).isZero();
            assertThat(engine.get(b("anything"))).isNull();
        }

        assertThat(Files.isDirectory(fresh)).isTrue();
    }

    /**
     * Catches: anything the small tests miss. Enough keys to cross the threshold
     * several times, so reads land in the memtable and in several files, with a
     * plain HashMap as the oracle.
     */
    @Test
    void agreesWithAHashMapAcrossSeveralFlushes() throws IOException {
        java.util.Map<String, String> oracle = new java.util.HashMap<>();
        java.util.Random ops = new java.util.Random(4242L);

        try (Engine engine = Engine.open(directory, 4_000)) {
            for (int i = 0; i < 3_000; i++) {
                String key = "k" + ops.nextInt(400);
                if (ops.nextInt(4) == 0) {
                    engine.delete(b(key));
                    oracle.remove(key);
                } else {
                    String value = "v" + i;
                    engine.put(b(key), b(value));
                    oracle.put(key, value);
                }
            }

            assertThat(engine.tableCount()).isGreaterThan(1);       // really did span files
            for (int candidate = 0; candidate < 400; candidate++) {
                String key = "k" + candidate;
                assertThat(s(engine.get(b(key)))).as(key).isEqualTo(oracle.get(key));
            }
        }
    }

    /**
     * THE GATE TEST for 1.6, at the level that matters: the engine, with many
     * files. Before bloom filters an absent key cost one block read per file, so
     * 500 misses across 8 files meant 4,000 reads. Now it should be near zero.
     *
     * Catches: filters not reaching the engine's read path at all, since every
     * other test here would still pass without them.
     */
    @Test
    void absentKeysCostAlmostNoReadsEvenWithManyFiles() throws IOException {
        // autoCompact off: this test is about one filter per file, so it needs the
        // eight files to still be there. With compaction on they merge into two and
        // the test measures something else entirely.
        try (Engine engine = Engine.open(directory, Engine.DEFAULT_FLUSH_THRESHOLD_BYTES, false)) {
            for (int file = 0; file < 8; file++) {
                for (int i = 0; i < 200; i++) {
                    engine.put(b("key-" + file + "-" + i), b("v"));
                }
                engine.flush();
            }
            assertThat(engine.tableCount()).isEqualTo(8);

            // The absent keys must sort ABOVE every file's range. A key that sorts
            // BELOW it is rejected by the index's bounds check for free, with or
            // without a filter -- the first version of this test used "absent-N",
            // which sorts before "key-...", so it passed even with the filter
            // removed entirely. A key above the range makes every file read its
            // last block, which is the real worst case: 8 reads per miss.
            long readsBefore = engine.blockReads();
            for (int i = 0; i < 500; i++) {
                assertThat(engine.get(b("zzz-" + i))).isNull();
            }
            long readsForMisses = engine.blockReads() - readsBefore;

            // Without filters this is 8 * 500 = 4000.
            assertThat(readsForMisses).isLessThan(100);

            // And present keys still cost the usual one read each.
            long before = engine.blockReads();
            assertThat(s(engine.get(b("key-0-5")))).isEqualTo("v");
            assertThat(engine.blockReads() - before).isEqualTo(1);
        }
    }

    /** Catches: a restart losing whatever the last flush plus the live log held together. */
    @Test
    void everythingSurvivesARestartHalfwayThroughTheWriteLoad() throws IOException {
        try (Engine engine = Engine.open(directory, 500)) {
            for (int i = 0; i < 40; i++) {
                engine.put(b("k" + i), b("v" + i));
            }
            engine.delete(b("k7"));
        }

        try (Engine engine = Engine.open(directory, 500)) {
            for (int i = 0; i < 40; i++) {
                if (i == 7) {
                    assertThat(engine.get(b("k7"))).isNull();
                } else {
                    assertThat(s(engine.get(b("k" + i)))).isEqualTo("v" + i);
                }
            }
        }
    }
}
