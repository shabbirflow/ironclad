package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.sstable.SsTableWriter;
import io.github.shabbirflow.ironclad.storage.VersionedKey;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * IN ONE LINE: how long a get takes against four files on disk, for keys that exist
 * and keys that do not.
 *
 * Read the result honestly. The files are ~50 MB and stay in the operating system's
 * memory, so a "block read" here is a copy from RAM, not a trip to the disk. This
 * measures our code and the system call, and says nothing about a cold disk.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class GetBenchmark {

    private static final int FILES = 4;
    private static final int KEYS = 400_000;
    private static final int PROBES = 65_536;       // a power of two, so the index can wrap with a mask

    private final byte[][] present = new byte[PROBES][];
    private final byte[][] absent = new byte[PROBES][];
    private Path directory;
    private Engine engine;
    private int next;

    @Setup
    public void build() throws IOException {
        directory = Files.createTempDirectory("ironclad-get");
        byte[] value = new byte[100];
        // Written straight to files: 400,000 puts would spend minutes in fsync. Each
        // file takes every fourth key, so all four cover the whole range and none can
        // be ruled out without asking its bloom filter.
        for (int file = 0; file < FILES; file++) {
            Path path = directory.resolve(String.format("sstable-%06d.sst", file + 1));
            try (SsTableWriter writer = SsTableWriter.create(path)) {
                for (int key = file; key < KEYS; key += FILES) {
                    writer.add(new VersionedKey(key(key, ""), 1), value);
                }
                writer.finish();
            }
        }
        Random random = new Random(42);
        for (int i = 0; i < PROBES; i++) {
            int key = random.nextInt(KEYS);
            present[i] = key(key, "");
            absent[i] = key(key, "x");              // sorts between two real keys
        }
        engine = Engine.open(directory);
        if (engine.get(present[0]) == null || engine.get(absent[0]) != null) {
            throw new IllegalStateException("the benchmark data is wrong");
        }
    }

    private static byte[] key(int number, String suffix) {
        return (String.format("key%09d", number) + suffix).getBytes(StandardCharsets.UTF_8);
    }

    @TearDown
    public void close() throws IOException {
        engine.close();
        PutBenchmark.deleteFolder(directory);
    }

    @Benchmark
    public byte[] presentKey() throws IOException {
        return engine.get(present[next++ & (PROBES - 1)]);
    }

    @Benchmark
    public byte[] absentKey() throws IOException {
        return engine.get(absent[next++ & (PROBES - 1)]);
    }
}
