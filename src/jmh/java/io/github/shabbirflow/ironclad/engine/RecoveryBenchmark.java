package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.storage.VersionedKey;
import io.github.shabbirflow.ironclad.wal.WalCodec;
import io.github.shabbirflow.ironclad.wal.WalRecord;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * IN ONE LINE: how long the engine takes to open after a crash, as the log gets longer.
 *
 * No warm-up, on purpose, and ten fresh JVMs. A restart after a crash happens once, in
 * a process whose code has not been compiled yet, so a warmed-up number would flatter
 * us. The log is still in the operating system's memory, which a real reboot would not
 * give us.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)             // time one call, instead of repeating it for a second
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Fork(10)
@Warmup(iterations = 0)
@Measurement(iterations = 1)
public class RecoveryBenchmark {

    /** 18,000 is about a full log: the memtable flushes near there, and a flush deletes the log. */
    @Param({"0", "1000", "18000", "180000"})
    private int records;

    private Path directory;
    private Engine engine;

    @Setup
    public void writeLog() throws IOException {
        directory = Files.createTempDirectory("ironclad-recovery");
        byte[][] keys = PutBenchmark.randomKeys(records);
        byte[] value = new byte[100];
        // Written directly rather than through put, which would fsync every record.
        try (OutputStream log = new BufferedOutputStream(Files.newOutputStream(directory.resolve("wal.log")))) {
            long version = 0;
            for (byte[] key : keys) {
                ByteBuffer record = WalCodec.encode(new WalRecord.Put(new VersionedKey(key, ++version), value));
                byte[] bytes = new byte[record.remaining()];
                record.get(bytes);
                log.write(bytes);
            }
        }
    }

    @Benchmark
    public Engine open() throws IOException {
        engine = Engine.open(directory);
        return engine;
    }

    @TearDown
    public void checkAndClose() throws IOException {
        int applied = engine.recovery().recordsApplied();
        engine.close();
        PutBenchmark.deleteFolder(directory);
        if (applied != records) {
            throw new IllegalStateException("replayed " + applied + " of " + records + " records");
        }
    }
}
