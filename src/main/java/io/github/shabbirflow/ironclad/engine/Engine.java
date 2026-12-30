package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.sstable.Lookup;
import io.github.shabbirflow.ironclad.sstable.SsTableInfo;
import io.github.shabbirflow.ironclad.sstable.SsTableReader;
import io.github.shabbirflow.ironclad.sstable.SsTableWriter;
import io.github.shabbirflow.ironclad.storage.EntryCursor;
import io.github.shabbirflow.ironclad.storage.Memtable;
import io.github.shabbirflow.ironclad.storage.MergingCursor;
import io.github.shabbirflow.ironclad.storage.SkipList;
import io.github.shabbirflow.ironclad.storage.StoredValue;
import io.github.shabbirflow.ironclad.storage.VersionedKey;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IN ONE LINE: the database itself — put, get and delete over a log, a memtable
 * and a stack of immutable files, surviving being killed at any moment.
 *
 * Nothing is ever overwritten. Every put and delete gets the next version number and
 * is stored beside the versions before it.
 *
 * Invariant: a read as of version R returns the newest version of the key that is not
 * above R. The memtable is searched first, then the SSTables newest to oldest, and a
 * tombstone stops the search — so a deleted key reads as absent even while older
 * versions of it are still there.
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
     * Newest first, so index 0 is the newest file. The read path walks this in
     * iteration order, so "newest first" is not a convention to remember — it is
     * the data structure.
     *
     * Was an ArrayDeque until 1.7, on the argument that compaction would remove
     * from the old end. That argument was wrong: compaction removes a contiguous
     * run from the MIDDLE and inserts one file in its place, which a deque cannot
     * do at all. A list it is.
     */
    private final List<SsTableReader> tables = new ArrayList<>();

    /** The number the next flush will use; one past the highest on disk. */
    private int nextTableNumber = 1;

    /** What recovery found on open, kept so tests and the CLI can report it. */
    private RecoveryResult recovery;

    private Engine(Path directory, long flushThresholdBytes, boolean autoCompact,
                   Consumer<CrashPoint> crashHook) {
        this.directory = directory;
        this.logPath = directory.resolve(LOG_NAME);
        this.flushThresholdBytes = flushThresholdBytes;
        this.autoCompact = autoCompact;
        this.crashHook = crashHook;
    }

    /** Whether a flush may trigger a compaction. Only tests turn this off. */
    private final boolean autoCompact;

    // The number of the newest write. Never reused, even across a restart: two writes with
    // one number could not be told apart by any reader.
    //
    // Java Memory Model: a plain long, so this is correct for one thread only. With two,
    // both could read 7 and both hand out 8, and nothing would make one thread's update
    // visible to the other.
    private long lastVersion;

    // Bumped by every compaction that merges, because it closes and deletes files an open
    // Scan may be reading. Each Scan remembers the value it started with and compares on
    // every advance(). Puts, deletes and flushes do not count: they only add versions, and
    // a scan ignores any version newer than itself.
    //
    // Java Memory Model: a plain int again. Across threads the bump may never become
    // visible to the scanning thread, so this only catches single-threaded misuse.
    private int compactionCount;

    // Told each time a CrashPoint is reached. Does nothing except in the crash test,
    // where it kills the process on the spot.
    private final Consumer<CrashPoint> crashHook;

    public static Engine open(Path directory) throws IOException {
        return open(directory, DEFAULT_FLUSH_THRESHOLD_BYTES);
    }

    public static Engine open(Path directory, long flushThresholdBytes) throws IOException {
        return open(directory, flushThresholdBytes, true);
    }

    /**
     * Opens or creates a database in this directory. Order is load-bearing: the
     * files on disk are the older half of the truth and the log is the newer half,
     * so the files are opened first and the log replayed on top of them.
     */
    public static Engine open(Path directory, long flushThresholdBytes, boolean autoCompact)
            throws IOException {
        return open(directory, flushThresholdBytes, autoCompact, point -> { });
    }

    /** Package-private: only the crash test passes a hook that does anything. */
    static Engine open(Path directory, long flushThresholdBytes, boolean autoCompact,
                       Consumer<CrashPoint> crashHook) throws IOException {
        Files.createDirectories(directory);
        Engine engine = new Engine(directory, flushThresholdBytes, autoCompact, crashHook);
        engine.openExistingTables();
        engine.recovery = WalReader.replay(engine.logPath, engine.memtable);
        engine.lastVersion = engine.highestVersionOnDisk();
        // Opened after replay, not before: replay truncates a torn tail, and a
        // writer appending at the same time would be writing past the truncation.
        engine.log = WalWriter.open(engine.logPath);
        return engine;
    }

    /**
     * The highest version any file or the replayed log holds. Bugs live here: look only at
     * the log and, after a flush has deleted it, numbering starts again from 1. New writes
     * then sort as OLDER than what is on disk: scans miss them, and so do gets once merged.
     */
    private long highestVersionOnDisk() {
        long highest = 0;                                 // an empty database: the first write is 1
        for (SsTableReader table : tables) {
            highest = Math.max(highest, table.maxVersion());
        }
        // A walk over the memtable, once per start: a full log is only ~17,000 entries.
        for (SkipList.Entry<VersionedKey, StoredValue> entry : memtable) {
            highest = Math.max(highest, entry.key().version());
        }
        return highest;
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
            tables.add(0, SsTableReader.open(table));        // ends up newest-first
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
        VersionedKey versioned = nextVersionOf(key);
        log.append(new WalRecord.Put(versioned, value));
        memtable.put(versioned, value);
        flushIfFull();
    }

    /**
     * A delete is a write. It goes through the log like any other record and lands
     * in the memtable as a tombstone, because the value it hides may already be in
     * a file that cannot be edited.
     */
    public void delete(byte[] key) throws IOException {
        Objects.requireNonNull(key, "key");
        VersionedKey versioned = nextVersionOf(key);
        log.append(new WalRecord.Delete(versioned));
        memtable.delete(versioned);
        flushIfFull();
    }

    /**
     * Stamps a key with the next number. The counter moves BEFORE the write is attempted,
     * so a write that fails halfway leaves a gap. A gap is harmless; moving it afterwards
     * could give two different writes the same number.
     */
    private VersionedKey nextVersionOf(byte[] key) {
        lastVersion++;
        return new VersionedKey(key, lastVersion);
    }

    /** The number of the newest write. Pass it to get or scan later to read the database as it is now. */
    public long lastVersion() {
        return lastVersion;
    }

    /** The newest version of the key, or null if it is absent or deleted. */
    public byte[] get(byte[] key) throws IOException {
        return get(key, VersionedKey.LATEST);
    }

    /**
     * The value the key had as of a version, or null if it was absent or deleted then.
     *
     * This method is the invariant. Memtable first, then files newest to oldest,
     * stopping at the first answer that is not "no version that old here".
     *
     * Why stopping is right: a flush moves a whole memtable at once, so every version in
     * a newer place is higher than every version in an older one. The first place holding
     * a version not above asOf therefore holds the highest such version. (After a crash
     * an older file may hold copies of a newer one's entries. A copy is the same answer.)
     */
    public byte[] get(byte[] key, long asOf) throws IOException {
        Objects.requireNonNull(key, "key");

        StoredValue inMemory = memtable.get(key, asOf);
        if (inMemory != null) {
            // The memtable has spoken, and it is newer than every file by
            // construction. A tombstone here means absent; no file is consulted.
            return switch (inMemory) {
                case StoredValue.Value value -> value.bytes();
                case StoredValue.Tombstone ignored -> null;
            };
        }

        for (SsTableReader table : tables) {        // newest to oldest
            switch (table.get(key, asOf)) {
                // Found: the newest file with a version old enough wins, and we are in it.
                case Lookup.Found found -> {
                    return found.value();
                }
                // Deleted: bugs live here. Returning null is not "I gave up", it is
                // "the answer is absent". Continuing the loop instead would find the
                // pre-delete value in an older file and resurrect it.
                case Lookup.Deleted ignored -> {
                    return null;
                }
                // No version old enough here: keep going. It may hold only versions from
                // this reader's future, with the right one in an older file. Collapsing
                // this case into Deleted is the same bug seen from the other side.
                case Lookup.NotInThisFile ignored -> {
                }
            }
        }
        return null;        // nowhere at all
    }

    /** Every live key in [from, to) as the database is right now. See the method below. */
    public Scan scan(byte[] from, byte[] to) throws IOException {
        return scan(from, to, lastVersion);
    }

    /**
     * Every key in [from, to) that was live as of a version, ascending, with the value it
     * had then. A null from starts at the first key; a null to runs to the last.
     *
     * Frozen: puts, deletes and flushes made while the scan is open do not change what it
     * returns. Only a compaction ends it, by deleting files it reads: the next advance()
     * then throws ConcurrentModificationException. Start again with the same version to
     * get the same answer.
     *
     * Lazy: the scan reads only as it is driven and holds one entry per source in
     * memory, so scanning the whole database costs constant memory.
     */
    public Scan scan(byte[] from, byte[] to, long asOf) throws IOException {
        List<EntryCursor> sources = new ArrayList<>(tables.size() + 1);
        sources.add(memtable.cursor(from));
        for (SsTableReader table : tables) {
            sources.add(table.cursor(from));         // seeks: one block read, not a walk from the start
        }
        // Capped at the newest write there is. Otherwise a scan "as of LATEST" would let in
        // writes made after it began, and would not be frozen at all.
        return new Scan(this, new MergingCursor(sources), to, Math.min(asOf, lastVersion));
    }

    /** Package-private: only Scan needs it, to notice its files being deleted under it. */
    int compactionCount() {
        return compactionCount;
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
        crashHook.accept(CrashPoint.FLUSH_BEFORE_RENAME);

        // 2. Publish by rename. A rename within one directory is atomic: the
        //    directory entry either exists complete or does not exist at all, so
        //    nobody can ever open a half-written table.
        Files.move(temporary, published, StandardCopyOption.ATOMIC_MOVE);
        syncDirectory();

        // 3. Open the reader before the log goes. If opening fails, the records are
        //    still in the log and the next start replays them.
        tables.add(0, SsTableReader.open(published));
        nextTableNumber++;

        // 4. Now, and only now, every record in the log is also in a durable file,
        //    so the log is redundant and can go. Order matters absolutely: delete
        //    the log before step 1 and a crash in between loses everything. The
        //    other direction is free — a crash here leaves a log whose records are
        //    already in the file, and replaying them a second time changes no read.
        //    Overlap is idempotent, gaps are fatal.
        crashHook.accept(CrashPoint.FLUSH_BEFORE_LOG_DELETE);
        log.close();
        Files.delete(logPath);
        crashHook.accept(CrashPoint.FLUSH_AFTER_LOG_DELETE);
        log = WalWriter.open(logPath);

        // 5. A fresh memtable, not a cleared one, so there is no moment where it is
        //    half-emptied, and an open scan keeps walking the old one. Bugs live here the day a second thread exists: a write
        //    landing between steps 1 and 4 goes into a log that is about to be
        //    deleted and is not in the new file either. Concurrency needs the
        //    memtable frozen and a new log opened *before* step 1.
        memtable = new Memtable();

        // A flush is the only thing that creates files, so it is the only moment
        // the file layout can have become worth compacting.
        if (autoCompact) {
            compact();
        }

        return Optional.of(info);
    }

    /**
     * Merges a run of similarly sized files into one, if the policy finds a run
     * worth merging. Returns what was written, or empty when nothing was done.
     *
     * Invariant: the merged file answers every read, as of every version, identically to
     * the files it replaced. So it keeps every version and every tombstone.
     */
    public Optional<SsTableInfo> compact() throws IOException {
        // The policy thinks in age order, oldest first; `tables` is newest first.
        List<SsTableReader> oldestFirst = new ArrayList<>(tables);
        Collections.reverse(oldestFirst);

        long[] sizes = new long[oldestFirst.size()];
        for (int i = 0; i < sizes.length; i++) {
            sizes[i] = oldestFirst.get(i).fileBytes();
        }

        Optional<CompactionPolicy.Run> planned = CompactionPolicy.plan(sizes);
        if (planned.isEmpty()) {
            return Optional.empty();              // nothing merged, so open scans stay valid
        }
        // About to close and delete files that open scans hold cursors into.
        compactionCount++;
        CompactionPolicy.Run run = planned.get();
        List<SsTableReader> inputs = new ArrayList<>(oldestFirst.subList(run.from(), run.to()));

        // The output takes the oldest input's NAME, so it sorts as older than every
        // input still waiting to be deleted. While they are all present they answer
        // exactly as they did before the merge, so a crash in that window changes no
        // read. Name it after the newest input instead and the output would shadow
        // files that are actually newer than its contents.
        Path published = inputs.get(0).path();
        Path temporary = directory.resolve(published.getFileName() + TEMP_SUFFIX);

        SsTableInfo info = merge(inputs, temporary);
        crashHook.accept(CrashPoint.COMPACT_BEFORE_RENAME);

        // Every input reader closes BEFORE the file operations. Windows refuses to
        // replace or delete a file that still has an open handle, so leaving them
        // open would make the move below fail with AccessDeniedException. Safe only
        // because the engine is single threaded: no read can arrive between closing
        // these and installing the merged reader below.
        for (SsTableReader input : inputs) {
            input.close();
        }

        // Atomic replace: the oldest input's name now points at the merged file,
        // and no reader can ever observe a half-written one.
        Files.move(temporary, published,
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        crashHook.accept(CrashPoint.COMPACT_BEFORE_INPUT_DELETES);
        // Bugs live here: OLDEST FIRST, and the order matters. Die halfway and the
        // files left are the newest ones, so anything they say is still the newest
        // version. Delete the newest first and a leftover older file would sit above
        // the merged one and answer with a stale value, or bring back a deleted key.
        for (int i = 1; i < inputs.size(); i++) {
            Files.deleteIfExists(inputs.get(i).path());
            crashHook.accept(CrashPoint.COMPACT_BETWEEN_INPUT_DELETES);
        }
        syncDirectory();

        SsTableReader merged = SsTableReader.open(published);

        // Rebuild the age ordering with the run replaced by its single output.
        List<SsTableReader> rebuilt = new ArrayList<>();
        for (int i = 0; i < oldestFirst.size(); i++) {
            if (i == run.from()) {
                rebuilt.add(merged);                 // the output sits where the run began
            }
            if (i >= run.from() && i < run.to()) {
                continue;                            // the inputs are gone
            }
            rebuilt.add(oldestFirst.get(i));
        }
        tables.clear();
        for (int i = rebuilt.size() - 1; i >= 0; i--) {
            tables.add(rebuilt.get(i));              // back to newest first
        }

        return Optional.of(info);
    }

    /**
     * Streams several sorted files into one sorted file, every version included.
     *
     * Nothing is dropped, because there is no way yet to know which old versions someone
     * may still ask for. A tombstone goes with them: drop dog @5 = deleted while dog @2 is
     * still in the file, and the deleted dog comes back. The price is that overwritten and
     * deleted data stays on disk.
     */
    private static SsTableInfo merge(List<SsTableReader> inputs, Path path) throws IOException {
        List<EntryCursor> sources = new ArrayList<>(inputs.size());
        for (SsTableReader input : inputs) {
            sources.add(input.cursor());
        }
        MergingCursor merged = new MergingCursor(sources);

        try (SsTableWriter writer = SsTableWriter.create(path)) {
            while (merged.hasEntry()) {
                if (merged.isTombstone()) {
                    writer.addTombstone(merged.key());
                } else {
                    writer.add(merged.key(), merged.value());
                }
                merged.advance();
            }
            return writer.finish();
        }
    }

    /**
     * fsyncs the directory itself. The file's bytes and the directory entry naming
     * them are two separate writes, so a durable file can still be invisible after
     * a crash until the directory is synced too.
     *
     * Opening a directory as a channel is a POSIX idea; Windows refuses, and Java
     * exposes no alternative. Swallowed rather than crashing the engine, which
     * means durability on Windows is weaker than on Linux by precisely this gap.
     * A known gap, stated rather than pretended away.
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
