package io.github.shabbirflow.ironclad.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: proves the whole engine can be read as it was at any past version,
 * through flushes, compactions and restarts.
 */
class VersionedReadTest {

    @TempDir
    Path directory;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private Engine openManual() throws IOException {
        return Engine.open(directory, Long.MAX_VALUE, false);
    }

    /** Catches: a write destroying the version before it. The table from the lesson, on the real engine. */
    @Test
    void aReadAtAnOlderVersionReturnsTheOlderValue() throws IOException {
        try (Engine engine = openManual()) {
            engine.put(b("bob"), b("50"));            // 1
            engine.put(b("alice"), b("100"));         // 2
            engine.put(b("alice"), b("70"));          // 3
            engine.put(b("bob"), b("80"));            // 4
            engine.delete(b("alice"));                // 5
            assertThat(engine.lastVersion()).isEqualTo(5);

            assertThat(engine.get(b("alice"))).isNull();
            assertThat(s(engine.get(b("alice"), 4))).isEqualTo("70");
            assertThat(s(engine.get(b("alice"), 2))).isEqualTo("100");
            assertThat(engine.get(b("alice"), 1)).isNull();
            assertThat(s(engine.get(b("bob"), 3))).isEqualTo("50");
        }
    }

    /**
     * Catches: "only newer versions here" ending the search. The newer file holds alice @3
     * and her tombstone; a read as of 2 must go past it to the older file.
     */
    @Test
    void aReadGoesPastAFileThatHoldsOnlyNewerVersions() throws IOException {
        try (Engine engine = openManual()) {
            engine.put(b("bob"), b("50"));            // 1
            engine.put(b("alice"), b("100"));         // 2
            engine.flush();
            engine.put(b("alice"), b("70"));          // 3
            engine.put(b("bob"), b("80"));            // 4
            engine.delete(b("alice"));                // 5
            engine.flush();

            assertThat(s(engine.get(b("alice"), 2))).isEqualTo("100");
            assertThat(s(engine.get(b("bob"), 3))).isEqualTo("50");
            assertThat(engine.get(b("alice"), 5)).isNull();
        }
    }

    /**
     * Catches: numbering starting again after a restart. A flush has deleted the log, so
     * only the file knows which numbers are used. Start from 1 again and the new write
     * sorts as older than the old one: scans show the old value, and so do gets once merged.
     */
    @Test
    void numberingCarriesOnAfterARestartEvenWhenTheLogIsEmpty() throws IOException {
        try (Engine engine = openManual()) {
            engine.put(b("k"), b("one"));
            engine.put(b("k"), b("two"));
            engine.flush();
        }
        try (Engine engine = openManual()) {
            assertThat(engine.lastVersion()).isEqualTo(2);
            engine.put(b("k"), b("three"));
            assertThat(engine.lastVersion()).isEqualTo(3);
            engine.flush();                           // files, newest first: k@3, then k@2 and k@1
            assertThat(s(engine.get(b("k")))).isEqualTo("three");
            assertThat(scanAll(engine, 3)).isEqualTo(Map.of("k", "three"));
        }
        try (Engine engine = openManual()) {
            engine.put(b("other"), b("x"));           // 4, this time only in the log
        }
        try (Engine engine = openManual()) {
            assertThat(engine.lastVersion()).isEqualTo(4);
            assertThat(s(engine.get(b("k"), 1))).isEqualTo("one");
        }
    }

    /**
     * Catches: anything the hand-written cases miss. Random writes over keys that are
     * prefixes of each other, with files created and merged as it goes and a restart now
     * and then, checked against a complete history kept in plain maps.
     */
    @Test
    void agreesWithAFullHistoryAtRandomVersions() throws IOException {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        String[] keys = {"", "a", "aa", "aab", "ab", "a\0", "a\0b", "b", "b\u00ff", "longer-key-than-the-others"};

        // history.get(v) is the whole database as it was after write number v.
        List<TreeMap<String, String>> history = new ArrayList<>();
        history.add(new TreeMap<>());

        Engine engine = Engine.open(directory, 2_048, true);
        int mostFiles = 0;
        try {
            for (int version = 1; version <= 1_500; version++) {
                TreeMap<String, String> next = new TreeMap<>(history.get(version - 1));
                String key = keys[random.nextInt(keys.length)];
                if (random.nextInt(4) == 0) {
                    engine.delete(b(key));
                    next.remove(key);
                } else {
                    engine.put(b(key), b("v" + version));
                    next.put(key, "v" + version);
                }
                history.add(next);
                assertThat(engine.lastVersion()).isEqualTo(version);     // one write, one number
                mostFiles = Math.max(mostFiles, engine.tableCount());

                if (version % 400 == 0) {                                // numbering must survive this too
                    engine.close();
                    engine = Engine.open(directory, 2_048, true);
                }
                if (version % 50 == 0) {
                    for (int probe = 0; probe < 20; probe++) {
                        int asOf = random.nextInt(version + 1);
                        String moment = "seed %d, after %d writes, as of %d".formatted(seed, version, asOf);
                        for (String candidate : keys) {
                            assertThat(s(engine.get(b(candidate), asOf))).as("%s, get '%s'", moment, candidate)
                                    .isEqualTo(history.get(asOf).get(candidate));
                        }
                        assertThat(scanAll(engine, asOf)).as(moment).isEqualTo(history.get(asOf));
                    }
                }
            }
        } finally {
            engine.close();
        }
        assertThat(mostFiles).as("the test must actually create files").isGreaterThan(1);
    }

    private static Map<String, String> scanAll(Engine engine, long asOf) throws IOException {
        Map<String, String> found = new TreeMap<>();
        for (Scan scan = engine.scan(null, null, asOf); scan.hasEntry(); scan.advance()) {
            // put returns what was there before: anything but null means a key came out twice.
            assertThat(found.put(s(scan.key()), s(scan.value()))).isNull();
        }
        return found;
    }
}
