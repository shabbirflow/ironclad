package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.storage.Memtable;
import io.github.shabbirflow.ironclad.storage.VersionedKey;
import io.github.shabbirflow.ironclad.wal.WalCodec;
import io.github.shabbirflow.ironclad.wal.WalRecord;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * IN ONE LINE: how long a put takes, and how much of that is the disk rather than us.
 *
 * Three measurements: the whole put, the same bytes written and fsynced with no
 * engine around them, and the memtable insert with no disk at all. The parts will not
 * add up exactly; what matters is which one is nearly all of the total.
 */
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(2)                                    // two fresh JVMs, so one lucky JIT decision cannot decide the result
@Warmup(iterations = 3, time = 1)           // thrown away: the code is still being compiled
@Measurement(iterations = 5, time = 2)
public class PutBenchmark {

    private static final int VALUE_BYTES = 100;

    /** About how many entries of this size fill a 4 MB memtable and trigger a flush. */
    private static final int KEYS_PER_MEMTABLE = 16_384;

    static byte[][] randomKeys(int count) {
        Random random = new Random(42);
        byte[][] keys = new byte[count][16];
        for (byte[] key : keys) {
            random.nextBytes(key);
        }
        return keys;
    }

    // ---- the whole thing: log, fsync, memtable, and now and then a flush ----

    @State(Scope.Benchmark)
    public static class RealEngine {
        private final byte[][] keys = randomKeys(65_536);       // a power of two, so the index can wrap with a mask
        private final byte[] value = new byte[VALUE_BYTES];
        private Path directory;
        private Engine engine;
        private int next;

        @Setup
        public void open() throws IOException {
            directory = Files.createTempDirectory("ironclad-put");
            engine = Engine.open(directory);
        }

        @TearDown
        public void close() throws IOException {
            engine.close();
            deleteFolder(directory);
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.SampleTime)         // records single calls, which is what gives p50 and p99
    public void wholePut(RealEngine state) throws IOException {
        state.engine.put(state.keys[state.next++ & 65_535], state.value);
    }

    // ---- only the disk: the exact bytes a put logs, written and forced ----

    @State(Scope.Benchmark)
    public static class BareFile {
        private final ByteBuffer record = WalCodec.encode(
                new WalRecord.Put(new VersionedKey(randomKeys(1)[0], 1), new byte[VALUE_BYTES]));
        private Path file;
        private FileChannel channel;

        @Setup
        public void open() throws IOException {
            file = Files.createTempFile("ironclad-fsync", ".log");
            channel = FileChannel.open(file, StandardOpenOption.APPEND);
        }

        @TearDown
        public void close() throws IOException {
            channel.close();
            Files.delete(file);
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public void writeAndFsyncOnly(BareFile state) throws IOException {
        state.record.rewind();
        state.channel.write(state.record);
        state.channel.force(false);
    }

    // ---- only our memory work: one memtable filled from empty to flush size ----

    @State(Scope.Benchmark)
    public static class MemtableInput {
        private final byte[][] keys = randomKeys(KEYS_PER_MEMTABLE);
        private final byte[] value = new byte[VALUE_BYTES];
    }

    /**
     * Filling a whole memtable per call, rather than inserting into one that stays the
     * same size, because a real one grows until the flush and later inserts cost more.
     * JMH divides by the key count, so the result is still time per insert.
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OperationsPerInvocation(KEYS_PER_MEMTABLE)
    public Memtable memtableInsertOnly(MemtableInput state) {
        Memtable memtable = new Memtable(new Random(1));
        for (byte[] key : state.keys) {
            memtable.put(new VersionedKey(key, 1), state.value);
        }
        return memtable;                    // returned so the JIT cannot delete the work as unused
    }

    static void deleteFolder(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(directory);
    }
}
