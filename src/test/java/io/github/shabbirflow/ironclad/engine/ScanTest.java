package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.storage.VersionedKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.NavigableMap;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * IN ONE LINE: proves a range scan returns exactly the live keys in [from, to),
 * across the memtable and every file, as they were at one version -- whatever is
 * written while it runs.
 */
class ScanTest {

    @TempDir
    Path directory;

    private static byte[] b(String s) {
        return s == null ? null : s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    /** A huge flush threshold and no auto-compaction: files appear only when a test says so. */
    private Engine openManual() throws IOException {
        return Engine.open(directory, Long.MAX_VALUE, false);
    }

    /** Runs a scan to the end, rendering each entry as "key=value". */
    private static List<String> drain(Scan scan) throws IOException {
        List<String> out = new ArrayList<>();
        while (scan.hasEntry()) {
            out.add(s(scan.key()) + "=" + s(scan.value()));
            scan.advance();
        }
        return out;
    }

    private static List<String> scan(Engine engine, String from, String to) throws IOException {
        return drain(engine.scan(b(from), b(to)));
    }

    private static void putAll(Engine engine, String... keys) throws IOException {
        for (String key : keys) {
            engine.put(b(key), b(key.toUpperCase()));
        }
    }

    // ---- the range ----

    /** Catches: a scan that only reads files and ignores keys still in RAM. */
    @Test
    void scansTheMemtableAloneWhenNothingHasBeenFlushed() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "cherry", "apple", "banana");       // written out of order
            assertThat(scan(engine, null, null)).containsExactly("apple=APPLE", "banana=BANANA", "cherry=CHERRY");
        }
    }

    /** Catches: an off-by-one at either end of the range. */
    @Test
    void fromIsInclusiveAndToIsExclusive() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b", "c", "d", "e");
            assertThat(scan(engine, "b", "d")).containsExactly("b=B", "c=C");
        }
    }

    /** Catches: null being treated as a real key instead of "no bound on this side". */
    @Test
    void aNullBoundMeansNoBoundOnThatSide() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b", "c", "d", "e");
            assertThat(scan(engine, null, "c")).containsExactly("a=A", "b=B");
            assertThat(scan(engine, "c", null)).containsExactly("c=C", "d=D", "e=E");
        }
    }

    /** Catches: an empty or backwards range returning something, or throwing. */
    @Test
    void anEmptyOrBackwardsRangeReturnsNothing() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b", "c", "d", "e");
            assertThat(scan(engine, "c", "c")).isEmpty();
            assertThat(scan(engine, "d", "b")).isEmpty();
        }
    }

    // ---- newest wins, deletes stay deleted ----

    /**
     * Catches: a source left out of the merge, or an older version handed out for a key
     * that has a newer one somewhere else.
     */
    @Test
    void theNewestVersionWinsAcrossTheMemtableAndEveryFile() throws IOException {
        try (Engine engine = openManual()) {
            engine.put(b("k"), b("1"));
            engine.put(b("j"), b("1"));
            engine.put(b("other"), b("x"));
            engine.flush();                                      // file 1: k=1, j=1, other=x
            engine.put(b("k"), b("2"));
            engine.put(b("j"), b("2"));
            engine.flush();                                      // file 2: k=2, j=2
            engine.put(b("k"), b("3"));                          // memtable: k=3

            assertThat(scan(engine, null, null)).containsExactly("j=2", "k=3", "other=x");
        }
    }

    /** Catches: the resurrection bug across RAM and disk -- a deleted key coming back from an older file. */
    @Test
    void aDeleteInTheMemtableHidesAValueInAnOlderFile() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "cat", "dog");
            engine.flush();
            engine.delete(b("dog"));                             // tombstone in RAM only

            assertThat(scan(engine, null, null)).containsExactly("cat=CAT");
        }
    }

    /** Catches: the same bug one layer down, with the tombstone already on disk in a newer file. */
    @Test
    void aDeleteThatWasFlushedStillHidesTheOlderValue() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "dog");
            engine.flush();                                      // older file: dog=DOG
            engine.delete(b("dog"));
            engine.flush();                                      // newer file: dog=TOMB

            assertThat(scan(engine, null, null)).isEmpty();
        }
    }

    /** Catches: a tombstone being treated as "end of scan" instead of "skip this one". */
    @Test
    void aRunOfDeletedKeysDoesNotEndTheScanEarly() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b", "c", "d", "e");
            engine.delete(b("b"));
            engine.delete(b("c"));
            engine.delete(b("d"));

            assertThat(scan(engine, null, null)).containsExactly("a=A", "e=E");
        }
    }

    // ---- cost ----

    /**
     * Catches: the two degradations that return the right answer and defeat the
     * point. A scan that does not seek walks from the first key of every file; a
     * scan that filters instead of stopping at `to` walks to the last. Either one
     * reads ~55 blocks here to return 3 keys.
     *
     * 400-byte values put ~9 entries in a 4 KB block, so 1,000 puts make ~110
     * blocks. (Every put fsyncs the log, so 20,000 small ones would cost ~10 s.)
     * The 3 keys plus the first key at or past `to` are 4 neighbours, which span at
     * most 2 blocks; 3 leaves room for nothing but a genuine regression.
     */
    @Test
    void aBoundedScanReadsOnlyTheBlocksItNeeds() throws IOException {
        String padding = "x".repeat(400);
        try (Engine engine = openManual()) {
            for (int i = 0; i < 1_000; i++) {
                engine.put(b(String.format("key%06d", i)), b(i + padding));
            }
            engine.flush();

            long before = engine.blockReads();
            List<String> result = scan(engine, "key000500", "key000503");

            assertThat(result).hasSize(3);
            assertThat(result.get(0)).startsWith("key000500=500x");
            assertThat(engine.blockReads() - before).isLessThanOrEqualTo(3);
        }
    }

    // ---- frozen while others write ----

    /**
     * Catches: the bank bug this milestone exists for. 30 moves from Alice to Bob while a
     * scan is adding up balances. It must see both accounts as they were when it began,
     * never one from before the transfer and one from after.
     *
     * Amy and Ann are there because a scan reads two entries ahead. With Bob right behind
     * Alice his old balance would already be in hand, and the test would prove nothing.
     */
    @Test
    void aScanSeesOneMomentWhileATransferHappensUnderIt() throws IOException {
        try (Engine engine = openManual()) {
            engine.put(b("alice"), b("100"));
            engine.put(b("amy"), b("0"));
            engine.put(b("ann"), b("0"));
            engine.put(b("bob"), b("50"));

            Scan scan = engine.scan(null, null);
            int total = Integer.parseInt(s(scan.value()));       // alice, read before the transfer
            engine.put(b("alice"), b("70"));
            engine.put(b("bob"), b("80"));
            for (scan.advance(); scan.hasEntry(); scan.advance()) {
                total += Integer.parseInt(s(scan.value()));      // ends with bob, read after it
            }

            assertThat(total).isEqualTo(150);                    // 180 would be money from nowhere
            assertThat(scan(engine, null, null)).containsExactly("alice=70", "amy=0", "ann=0", "bob=80");
        }
    }

    /** Catches: a new key, a delete, or a flush made during a scan leaking into what it returns. */
    @Test
    void putsDeletesAndAFlushDuringAScanChangeNothingItReturns() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b", "d", "f", "h");

            Scan scan = engine.scan(null, null);
            engine.put(b("e"), b("NEW"));                        // lands well ahead of the scan
            engine.delete(b("d"));                               // was alive when the scan began
            engine.put(b("f"), b("CHANGED"));
            engine.flush();                                      // swaps in a new memtable
            engine.put(b("h"), b("CHANGED"));

            assertThat(drain(scan)).containsExactly("a=A", "b=B", "d=D", "f=F", "h=H");
            assertThat(scan(engine, null, null)).containsExactly("a=A", "b=B", "e=NEW", "f=CHANGED", "h=CHANGED");
        }
    }

    /** Catches: "as of LATEST" taken literally, which would let in writes made after the scan began. */
    @Test
    void aScanAsOfLatestIsStillFrozen() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b", "c", "e");
            Scan scan = engine.scan(null, null, VersionedKey.LATEST);
            engine.put(b("d"), b("NEW"));                        // ahead of what the scan already holds

            assertThat(drain(scan)).containsExactly("a=A", "b=B", "c=C", "e=E");
        }
    }

    /**
     * Catches: a scan carrying on after its files were closed and deleted. This is the one
     * thing that still ends a scan, and starting again at the same version repeats it.
     */
    @Test
    void aCompactionDuringAScanMakesItsNextAdvanceFail() throws IOException {
        try (Engine engine = openManual()) {
            // Four similarly sized files, which the policy will merge.
            for (int file = 0; file < 4; file++) {
                for (int i = 0; i < 50; i++) {
                    engine.put(b("f" + file + "-" + i), b("v"));
                }
                engine.flush();
            }
            long version = engine.lastVersion();
            Scan duringCompaction = engine.scan(null, null, version);
            List<String> before = scan(engine, null, null);
            engine.put(b("later"), b("x"));
            assertThat(engine.compact()).isPresent();

            assertThatExceptionOfType(ConcurrentModificationException.class).isThrownBy(duringCompaction::advance);
            assertThat(drain(engine.scan(null, null, version))).isEqualTo(before).hasSize(200);
        }
    }

    /** Catches: the counter being bumped by a compaction that merged nothing. */
    @Test
    void aCompactionThatDoesNothingLeavesAnOpenScanWorking() throws IOException {
        try (Engine engine = openManual()) {
            putAll(engine, "a", "b");
            engine.flush();

            Scan scan = engine.scan(null, null);
            assertThat(engine.compact()).isEmpty();              // one file: nothing to merge

            assertThat(drain(scan)).containsExactly("a=A", "b=B");
        }
    }

    // ---- everything at once ----

    /**
     * Catches: anything the hand-picked cases miss. Random puts and deletes with a
     * small flush threshold and auto-compaction on, so files are created and merged
     * underneath the data as it goes. After every batch, random scans are checked
     * against a TreeMap's subMap -- the known-correct answer for a range.
     */
    @Test
    void agreesWithATreeMapUnderRandomWritesFlushesAndCompactions() throws IOException {
        Random random = new Random(1808);
        TreeMap<String, String> oracle = new TreeMap<>();

        try (Engine engine = Engine.open(directory, 2_048, true)) {
            for (int batch = 0; batch < 12; batch++) {
                for (int op = 0; op < 80; op++) {
                    String key = String.format("k%03d", random.nextInt(300));
                    if (random.nextInt(4) == 0) {
                        engine.delete(b(key));
                        oracle.remove(key);
                    } else {
                        String value = "b" + batch + "o" + op;
                        engine.put(b(key), b(value));
                        oracle.put(key, value);
                    }
                }

                for (int probe = 0; probe < 10; probe++) {
                    String from = random.nextInt(5) == 0 ? null : String.format("k%03d", random.nextInt(320));
                    String to = random.nextInt(5) == 0 ? null : String.format("k%03d", random.nextInt(320));

                    NavigableMap<String, String> expected;
                    if (from != null && to != null && from.compareTo(to) > 0) {
                        expected = new TreeMap<>();                  // backwards range: empty
                    } else if (from == null && to == null) {
                        expected = oracle;
                    } else if (from == null) {
                        expected = oracle.headMap(to, false);
                    } else if (to == null) {
                        expected = oracle.tailMap(from, true);
                    } else {
                        expected = oracle.subMap(from, true, to, false);
                    }
                    List<String> expectedLines = new ArrayList<>();
                    expected.forEach((k, v) -> expectedLines.add(k + "=" + v));

                    assertThat(scan(engine, from, to))
                            .as("batch %d, scan [%s, %s), %d files", batch, from, to, engine.tableCount())
                            .isEqualTo(expectedLines);
                }
            }
            assertThat(engine.tableCount()).as("the test must actually create files").isGreaterThan(1);
        }
    }
}
