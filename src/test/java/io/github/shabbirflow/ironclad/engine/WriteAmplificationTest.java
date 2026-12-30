package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.sstable.SsTableInfo;
import io.github.shabbirflow.ironclad.storage.VersionedKey;
import io.github.shabbirflow.ironclad.wal.WalCodec;
import io.github.shabbirflow.ironclad.wal.WalRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: counts how many bytes reach the disk for each byte the user wrote.
 *
 * A count, not a timing, so it is the same on every machine and can be a test. Every
 * byte is written once to the log and once by the flush, then copied again each time
 * its file is merged. Merging four files at a time should mean one more copy each time
 * the data grows 4x, not one more copy per flush.
 */
class WriteAmplificationTest {

    /**
     * 64 flushes is 4 x 4 x 4, three rounds of merging. Two more, because each flush does
     * at most one merge: at exactly 64 the biggest merges are due but not yet paid for,
     * and stopping there would make us look better than we are.
     */
    private static final int FLUSHES = 66;
    private static final int PUTS_PER_FLUSH = 40;

    @TempDir
    Path directory;

    /**
     * Catches: a compaction policy that merges too eagerly. Rewriting everything on every
     * flush returns the same answers and copies each byte over 30 times here, so no test of
     * correctness would notice.
     */
    @Test
    void eachByteIsRewrittenOncePerFourfoldGrowthNotOncePerFlush() throws IOException {
        byte[] value = new byte[100];
        long userBytes = 0;
        long logBytes = 0;
        long flushBytes = 0;
        long mergeBytes = 0;

        // Manual flush and compact, because both return the size of the file they wrote.
        // The engine calls them in this same order when left to itself.
        try (Engine engine = Engine.open(directory, Long.MAX_VALUE, false)) {
            for (int flush = 1; flush <= FLUSHES; flush++) {
                for (int i = 0; i < PUTS_PER_FLUSH; i++) {
                    // 7919 is prime, so this visits every key exactly once, in shuffled order.
                    int number = ((flush * PUTS_PER_FLUSH + i) * 7919) % (FLUSHES * PUTS_PER_FLUSH);
                    byte[] key = String.format("key%09d", number).getBytes(StandardCharsets.UTF_8);
                    engine.put(key, value);
                    userBytes += key.length + value.length;
                    logBytes += WalCodec.encode(new WalRecord.Put(new VersionedKey(key, engine.lastVersion()), value)).remaining();
                }
                flushBytes += engine.flush().map(SsTableInfo::fileBytes).orElseThrow();
                mergeBytes += engine.compact().map(SsTableInfo::fileBytes).orElse(0L);

                if (flush == 4 || flush == 18 || flush == 64 || flush == FLUSHES) {
                    System.out.printf("%2d flushes: log %.2f + flush %.2f + merges %.2f = %.2f bytes per user byte, %d files%n",
                            flush, (double) logBytes / userBytes, (double) flushBytes / userBytes,
                            (double) mergeBytes / userBytes,
                            (double) (logBytes + flushBytes + mergeBytes) / userBytes, engine.tableCount());
                }
            }
        }

        // Three rounds of merging: about three extra copies of everything, never more.
        assertThat((double) mergeBytes / flushBytes).as("copies made by merging").isBetween(2.5, 3.1);
    }
}
