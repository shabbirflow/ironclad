package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.sstable.Lookup;
import io.github.shabbirflow.ironclad.sstable.SsTableInfo;
import io.github.shabbirflow.ironclad.sstable.SsTableReader;
import io.github.shabbirflow.ironclad.sstable.SsTableWriter;
import io.github.shabbirflow.ironclad.storage.Memtable;
import io.github.shabbirflow.ironclad.storage.StoredValue;
import io.github.shabbirflow.ironclad.wal.RecoveryResult;
import io.github.shabbirflow.ironclad.wal.WalReader;
import io.github.shabbirflow.ironclad.wal.WalRecord;
import io.github.shabbirflow.ironclad.wal.WalWriter;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IN ONE LINE: the database itself — put, get and delete over a log, a memtable
 * and a stack of immutable files, surviving being killed at any moment.
 *
 * Invariant: a read returns the newest version of a key. The memtable is searched
 * first, then the SSTables newest to oldest, and a tombstone stops the search —
 * so a deleted key reads as absent even while older files still physically hold
 * its value.
 *
 * Second invariant, the durable one: put and delete return only once the record is
 * on the disk. Anything this engine acknowledged is still there after a crash;
 * anything it did not acknowledge may or may not be, which is the honest promise.
 *
 * Single-threaded, like everything below it. The concurrency points are marked.
 */
public final class Engine implements Closeable {

    /** Flush once the memtable passes this. Four megabytes is a guess, not a measurement. */
    public static final long DEFAULT_FLUSH_THRESHOLD_BYTES = 4L * 1024 * 1024;

    /** Zero-padded on purpose: sorting the names alphabetically then sorts by age. */
    private static final String TABLE_FORMAT = "sstable-%06d.sst";
    private static final Pattern TABLE_PATTERN = Pattern.compile("sstable-(\\d{6})\\.sst");
    private static final String TEMP_SUFFIX = ".tmp";
    private static final String LOG_NAME = "wal.log";

    private final Path directory;
    private final Path logPath;
    private final long flushThresholdBytes;

    /** Replaced wholesale by a flush rather than cleared, so no entry is ever half-moved. */
    private Memtable memtable = new Memtable();

    /** Reopened after every flush, because a flush deletes the file underneath it. */
    private WalWriter log;

    /**
     * Newest first. The read path walks this in iteration order, so "newest first"
     * is not a convention to remember — it is the data structure.
     */
    private final Deque<SsTableReader> tables = new ArrayDeque<>();

    /** The number the next flush will use; one past the highest on disk. */
    private int nextTableNumber = 1;

    /** What recovery found on open, kept so tests and the CLI can report it. */
    private RecoveryResult recovery;

    private Engine(Path directory, long flushThresholdBytes) {
        this.directory = directory;
        this.logPath = directory.resolve(LOG_NAME);
        this.flushThresholdBytes = flushThresholdBytes;
    }

    public static Engine open(Path directory) throws IOException {
        return open(directory, DEFAULT_FLUSH_THRESHOLD_BYTES);
    }

    /**
     * Opens or creates a database in this directory. Order is load-bearing: the
     * files on disk are the older half of the truth and the log is the newer half,
     * so the files are opened first and the log replayed on top of them.
     */
    public static Engine open(Path directory, long flushThresholdBytes) throws IOException {
        Files.createDirectories(directory);
        Engine engine = new Engine(directory, flushThresholdBytes);
        engine.openExistingTables();
        engine.recovery = WalReader.replay(engine.logPath, engine.memtable);
        // Opened after replay, not before: replay truncates a torn tail, and a
        // writer appending at the same time would be writing past the truncation.
        engine.log = WalWriter.open(engine.logPath);
        return engine;
    }

    /**
     * Finds every published table and opens a reader on it, newest at the front.
     *
     * A .tmp file is a flush that died before its rename. Nothing ever referenced
     * those bytes — the records are still in the log — so they are deleted rather
     * than salvaged.
     */
    private void openExistingTables() throws IOException {
        List<Path> published = new ArrayList<>();
        List<Path> abandoned = new ArrayList<>();

        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.endsWith(TEMP_SUFFIX)) {
                    abandoned.add(file);
                } else if (TABLE_PATTERN.matcher(name).matches()) {
                    published.add(file);
                }
            }
        }
        // Deleted after the walk, not during it: mutating a directory while
        // streaming it is not guaranteed to behave on every filesystem.
        for (Path corpse : abandoned) {
            Files.delete(corpse);
        }

        published.sort(Comparator.comparing(path -> path.getFileName().toString()));
        for (Path table : published) {
            tables.addFirst(SsTableReader.open(table));     // ends up newest-first
        }

        if (!published.isEmpty()) {
            Path newest = published.get(published.size() - 1);
            Matcher number = TABLE_PATTERN.matcher(newest.getFileName().toString());
            if (number.matches()) {
                nextTableNumber = Integer.parseInt(number.group(1)) + 1;
            }
        }
    }

    /** Durable first, visible second: the log is appended and fsynced before the memtable moves. */
    public void put(byte[] key, byte[] value) throws IOException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        log.append(new WalRecord.Put(key, value));
        memtable.put(key, value);
        flushIfFull();
    }

    /**
     * A delete is a write. It goes through the log like any other record and lands
     * in the memtable as a tombstone, because the value it hides may already be in
     * a file that cannot be edited.
     */
    public void delete(byte[] key) throws IOException {
        Objects.requireNonNull(key, "key");
        log.append(new WalRecord.Delete(key));
        memtable.delete(key);
        flushIfFull();
    }

    /**
     * The newest version of the key, or null if it is absent or deleted.
     *
     * This method is the invariant. Memtable first, then files newest to oldest,
     * stopping at the first answer that is not "never heard of it".
     */
    public byte[] get(byte[] key) throws IOException {
        Objects.requireNonNull(key, "key");

        StoredValue inMemory = memtable.get(key);
        if (inMemory != null) {
            // The memtable has spoken, and it is newer than every file by
            // construction. A tombstone here means absent; no file is consulted.
            return switch (inMemory) {
                case StoredValue.Value value -> value.bytes();
                case StoredValue.Tombstone ignored -> null;
            };
        }

        for (SsTableReader table : tables) {        // newest to oldest
            switch (table.get(key)) {
                // Found: the newest file holding the key wins, and we are in it.
                case Lookup.Found found -> {
                    return found.value();
                }
                // Deleted: bugs live here. Returning null is not "I gave up", it is
                // "the answer is absent". Continuing the loop instead would find the
                // pre-delete value in an older file and resurrect it.
                case Lookup.Deleted ignored -> {
                    return null;
                }
                // Never held this key: keep going. Collapsing this case into
                // Deleted is the same bug seen from the other side.
                case Lookup.NotInThisFile ignored -> {
                }
            }
        }
        return null;        // nowhere at all
    }

    private void flushIfFull() throws IOException {
        if (memtable.sizeInBytes() >= flushThresholdBytes) {
            flush();
        }
    }

    /**
     * Writes the memtable to a new SSTable, publishes it, and drops the log.
     * Returns what was written, or empty when there was nothing to write.
     *
     * The ordering here is the whole milestone. Read the numbered steps.
     */
    public Optional<SsTableInfo> flush() throws IOException {
        if (memtable.isEmpty()) {
            return Optional.empty();
        }

        Path published = directory.resolve(String.format(TABLE_FORMAT, nextTableNumber));
        Path temporary = directory.resolve(published.getFileName() + TEMP_SUFFIX);

        // 1. Write the file under a name nothing reads. finish() fsyncs it and
        //    writes the magic last, so a crash anywhere in here leaves only an
        //    unreferenced .tmp that the next open() sweeps away.
        SsTableInfo info = SsTableWriter.flush(memtable, temporary);

        // 2. Publish by rename. A rename within one directory is atomic: the
        //    directory entry either exists complete or does not exist at all, so
        //    nobody can ever open a half-written table.
        Files.move(temporary, published, StandardCopyOption.ATOMIC_MOVE);
        syncDirectory();

        // 3. Open the reader before the log goes. If opening fails, the records are
        //    still in the log and the next start replays them.
        tables.addFirst(SsTableReader.open(published));
        nextTableNumber++;

        // 4. Now, and only now, every record in the log is also in a durable file,
        //    so the log is redundant and can go. Order matters absolutely: delete
        //    the log before step 1 and a crash in between loses everything. The
        //    other direction is free — a crash here leaves a log whose records are
        //    already in the file, and replaying them a second time changes no read.
        //    Overlap is idempotent, gaps are fatal.
        log.close();
        Files.delete(logPath);
        log = WalWriter.open(logPath);

        // 5. A fresh memtable, not a cleared one, so there is no moment where it is
        //    half-emptied. Bugs live here the day a second thread exists: a write
        //    landing between steps 1 and 4 goes into a log that is about to be
        //    deleted and is not in the new file either. Concurrency needs the
        //    memtable frozen and a new log opened *before* step 1.
        memtable = new Memtable();
        return Optional.of(info);
    }

    /**
     * fsyncs the directory itself. The file's bytes and the directory entry naming
     * them are two separate writes, so a durable file can still be invisible after
     * a crash until the directory is synced too.
     *
     * Opening a directory as a channel is a POSIX idea; Windows refuses, and Java
     * exposes no alternative. Swallowed rather than crashing the engine, which
     * means durability on Windows is weaker than on Linux by precisely this gap.
     * Recorded in docs/deferred.md rather than pretended away.
     */
    private void syncDirectory() {
        try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
            dir.force(true);
        } catch (IOException notSupportedHere) {
            // Nothing honest to do about it: see above.
        }
    }

    /** What the last open() found in the log. */
    public RecoveryResult recovery() {
        return recovery;
    }

    public int tableCount() {
        return tables.size();
    }

    public long memtableBytes() {
        return memtable.sizeInBytes();
    }

    /**
     * Block reads across every open table. The one number that says whether the
     * bloom filters are earning their keep: without them an absent key costs one
     * read per file, with them it costs none.
     */
    public long blockReads() {
        long total = 0;
        for (SsTableReader table : tables) {
            total += table.blockReads();
        }
        return total;
    }

    /**
     * Closes the log and every open table, and deliberately does NOT flush.
     * Everything in the memtable is already in the log, and the next open replays
     * it — so a clean shutdown and a kill -9 take the identical code path. Flushing
     * here would mean the recovery path is only ever exercised by crashes, which is
     * the one way to have a recovery path nobody has tested.
     */
    @Override
    public void close() throws IOException {
        IOException first = null;
        try {
            log.close();
        } catch (IOException failure) {
            first = failure;
        }
        // Every table is closed even if one throws: leaking file handles because an
        // earlier close failed would turn one bad file into a resource leak.
        for (SsTableReader table : tables) {
            try {
                table.close();
            } catch (IOException failure) {
                if (first == null) {
                    first = failure;
                }
            }
        }
        tables.clear();
        if (first != null) {
            throw first;
        }
    }
}
