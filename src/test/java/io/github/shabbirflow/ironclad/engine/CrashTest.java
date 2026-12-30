package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.wal.RecoveryResult;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: kills a process that is writing to the engine, at random moments and at
 * the most dangerous ones, and checks that every write it was promised is still there.
 *
 * Invariant: after a kill, the database holds exactly the first M writes, where M is
 * the last acknowledged write or the one after it. One more is allowed because the
 * writer can die after the engine saved a write but before it was noted down. Write
 * number M also has version M, and the database can still be read as of any version
 * before it.
 *
 * What this cannot catch: a missing fsync. Bytes handed to the operating system
 * survive the death of the process whether or not they reached the disk; only a
 * power cut tells the two apart.
 *
 * A dozen random kills by default. For a real run: ./gradlew test --tests '*CrashTest*' -Pkills=100
 */
@Execution(ExecutionMode.CONCURRENT)             // four databases at once; each has its own directory
class CrashTest {

    private static final int DATABASES = 4;
    private static final int KILLS_EACH = Integer.getInteger("ironclad.kills", 12) / DATABASES;

    @TempDir
    Path directory;

    // What the database should hold after its first `applied` writes. JUnit builds a new
    // CrashTest for every case, so each one starts from an empty database.
    private final TreeMap<String, String> expected = new TreeMap<>();
    private int applied;

    /**
     * Catches: an acknowledged write that was lost, a write that appears without the
     * ones before it, a deleted key that came back, and a half-written file that stops
     * the engine opening. The same database is killed again and again, so each round
     * also starts from whatever the last crash left behind.
     */
    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3, 4})
    void everyAcknowledgedWriteSurvivesAKillAtARandomMoment(long seed) throws Exception {
        Random random = new Random(seed);
        for (int kill = 1; kill <= KILLS_EACH; kill++) {
            Process writer = startWriter(seed);
            if (random.nextInt(5) == 0) {
                Thread.sleep(random.nextInt(500));            // may land in startup or recovery
            } else {
                waitForFirstPromise(writer);
                Thread.sleep(random.nextInt(300));            // lands somewhere in the writing
            }
            boolean wasRunning = writer.isAlive();
            writer.destroyForcibly().waitFor();               // kill -9, then wait until it is really gone
            // If it had already stopped, the engine threw. That is a failure, not a kill.
            assertThat(wasRunning).as("the writer stopped by itself:%n%s", writerOutput()).isTrue();

            checkAfterCrash(seed, "seed %d, kill %d".formatted(seed, kill));
        }
        assertThat(applied).as("the writer must actually have written").isPositive();
    }

    /**
     * Catches: file operations done in the wrong order. Random kills reach these gaps
     * only by luck; here the writer dies inside each one every time. Dying on the 1st,
     * 2nd and 3rd visit makes later crashes start from a database that already crashed.
     */
    @ParameterizedTest
    @EnumSource(CrashPoint.class)
    void everyAcknowledgedWriteSurvivesDyingAt(CrashPoint point) throws Exception {
        long seed = 100 + point.ordinal();
        for (int visit = 1; visit <= 3; visit++) {
            Process writer = startWriter(seed, point.name(), Integer.toString(visit));
            boolean died = writer.waitFor(60, TimeUnit.SECONDS);
            writer.destroyForcibly().waitFor();               // no effect if it is already gone
            assertThat(died).as("%s was never reached", point).isTrue();
            // Any other code means the engine threw before it got here.
            assertThat(writer.exitValue()).as(writerOutput()).isEqualTo(CrashWriter.DIED_ON_PURPOSE);

            checkAfterCrash(seed, "%s, visit %d".formatted(point, visit));
        }
    }

    /** Reopens the database and checks it holds exactly the promised writes, or those and one more. */
    private void checkAfterCrash(long seed, String crash) throws IOException {
        int promised = applied + (Files.exists(promises()) ? (int) Files.size(promises()) : 0);
        for (int number = applied + 1; number <= promised; number++) {
            apply(expected, CrashWriter.op(seed, number));
        }
        String moment = "%s, last promise %d".formatted(crash, promised);
        try (Engine engine = Engine.open(database(), CrashWriter.FLUSH_THRESHOLD_BYTES, true)) {
            // A kill can tear the end of the log. It must never look like corruption.
            assertThat(engine.recovery().stopReason()).as(moment)
                    .isNotEqualTo(RecoveryResult.StopReason.CORRUPT);

            // Every write takes one number, so the engine itself says how many it holds. Fewer
            // than promised is a lost write; more than one extra is a number skipped or reused.
            applied = (int) engine.lastVersion();
            assertThat(applied).as(moment).isBetween(promised, promised + 1);
            if (applied > promised) {
                apply(expected, CrashWriter.op(seed, applied));   // saved, but killed before the promise
            }

            assertThat(scanEverything(engine, applied)).as(moment).isEqualTo(expected);
            assertGetAgrees(engine, expected, moment);        // the other read path

            // The past must survive too: the database halfway through its life, rebuilt
            // from the same list of writes.
            TreeMap<String, String> halfway = new TreeMap<>();
            for (int number = 1; number <= applied / 2; number++) {
                apply(halfway, CrashWriter.op(seed, number));
            }
            assertThat(scanEverything(engine, applied / 2)).as("%s, as of %d", moment, applied / 2)
                    .isEqualTo(halfway);
        }
    }

    /** Starts a new JVM that carries on writing from where the last one got to. */
    private Process startWriter(long seed, String... crashPointAndVisit) throws Exception {
        Files.deleteIfExists(promises());
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", locationOf(Engine.class) + File.pathSeparator + locationOf(CrashWriter.class),
                CrashWriter.class.getName(),
                database().toString(), promises().toString(), Long.toString(seed), Integer.toString(applied + 1)));
        command.addAll(List.of(crashPointAndVisit));
        return new ProcessBuilder(command)
                .redirectErrorStream(true)                    // if the engine throws, the reason lands here
                .redirectOutput(directory.resolve("writer-output.txt").toFile())
                .start();
    }

    private String writerOutput() throws IOException {
        return Files.readString(directory.resolve("writer-output.txt"));
    }

    private void waitForFirstPromise(Process writer) throws Exception {
        for (int i = 0; i < 6_000 && writer.isAlive(); i++) {     // gives up after ~30 s
            if (Files.exists(promises()) && Files.size(promises()) > 0) {
                return;
            }
            Thread.sleep(5);
        }
    }

    private Path database() {
        return directory.resolve("db");
    }

    /** The writer's tally: one byte for every write the engine has returned from. */
    private Path promises() {
        return directory.resolve("promises");
    }

    private static void apply(Map<String, String> state, CrashWriter.Op op) {
        if (op.isDelete()) {
            state.remove(op.key());
        } else {
            state.put(op.key(), op.value());
        }
    }

    private static Map<String, String> scanEverything(Engine engine, long asOf) throws IOException {
        Map<String, String> found = new TreeMap<>();
        for (Scan scan = engine.scan(null, null, asOf); scan.hasEntry(); scan.advance()) {
            found.put(text(scan.key()), text(scan.value()));
        }
        return found;
    }

    private static void assertGetAgrees(Engine engine, Map<String, String> expected, String moment)
            throws IOException {
        for (int i = 0; i < CrashWriter.KEYS; i++) {
            String key = String.format("k%03d", i);
            byte[] value = engine.get(key.getBytes(StandardCharsets.UTF_8));
            assertThat(value == null ? null : text(value)).as("%s, get %s", moment, key).isEqualTo(expected.get(key));
        }
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** The folder a class was loaded from, so the new JVM can load it too. */
    private static Path locationOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }
}
