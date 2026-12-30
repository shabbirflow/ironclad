package io.github.shabbirflow.ironclad.storage;

import java.util.Comparator;
import java.util.Iterator;
import java.util.Random;

/**
 * IN ONE LINE: the writable top of the database — a sorted map held in RAM that
 * knows how big it has grown, so the engine knows when to flush it to a file.
 *
 * Every version of a key is its own entry, so a write never destroys what was there
 * before it. A read names the version it wants to see the world as of.
 *
 * Invariant: a delete is stored, never erased. Putting a tombstone is the only
 * way to delete, because an older file on disk may still hold a value for the key
 * and immutable files cannot be edited. Physically removing the key here would
 * uncover that value on the next read, which is the one bug this whole layer
 * exists to prevent.
 *
 * Two jobs, both of which the skip list deliberately refuses: deciding what a
 * delete means, and counting bytes. SkipList is a sorted map and nothing else.
 */
public final class Memtable implements Iterable<SkipList.Entry<VersionedKey, StoredValue>> {

    /**
     * Rough per-entry cost in RAM beyond the key and value bytes themselves, on a
     * 64-bit JVM with compressed object pointers. The arithmetic, since the old
     * estimate of 64 was simply wrong:
     *
     *   Node                  12 header + 3 references          = 24
     *   VersionedKey          12 header + 1 reference + 8 long   = 24
     *   key byte[]            12 header + 4 length               = 16
     *   value byte[]          12 header + 4 length               = 16
     *   Node[] tower          16 + 4 per lane, average 2 lanes   = 24
     *   StoredValue.Value     12 header + 1 reference            = 16
     *   array padding slop                                       ~ 16
     *
     * An estimate on purpose: the flush threshold only needs to be roughly right,
     * and measuring exactly would cost more than it is worth. Deliberately rounded
     * up, and charged to tombstones too even though they carry no value array —
     * overestimating flushes slightly early, underestimating overruns the heap.
     * Wrong in the safe direction.
     */
    public static final int ENTRY_OVERHEAD_BYTES = 136;

    private final SkipList<VersionedKey, StoredValue> entries;

    /** Running total, maintained on every put so a flush check is free. */
    private long sizeInBytes;

    public Memtable() {
        this(new Random());
    }

    /** Takes a Random so a failing random test can be replayed exactly. */
    public Memtable(Random random) {
        // naturalOrder means "use VersionedKey.compareTo", so the sorting rule lives in one place.
        this.entries = new SkipList<>(Comparator.naturalOrder(), random);
    }

    /** Stores a value as this version of the key. Older versions stay where they are. */
    public void put(VersionedKey key, byte[] value) {
        store(key, new StoredValue.Value(value));
    }

    /**
     * Stores a tombstone as this version of the key. Note what this does NOT do: it does not ask
     * whether the key is present, and it does not fail when it is absent. Deleting
     * a key this node has never seen still has to be recorded, because some older
     * SSTable may hold it.
     */
    public void delete(VersionedKey key) {
        store(key, StoredValue.TOMBSTONE);
    }

    /** Adds one entry and counts it, refusing a version of this key that is already here. */
    private void store(VersionedKey key, StoredValue value) {
        StoredValue previous = entries.put(key, value);
        if (previous != null) {
            // Two writes were given one number, which should be impossible. The first was
            // already promised to its caller, so put it back, then fail loudly.
            entries.put(key, previous);
            throw new IllegalStateException("version used twice: " + key);
        }
        // Every version is a whole entry: key bytes, value bytes and overhead.
        sizeInBytes += key.userKey().length + payloadBytes(value) + ENTRY_OVERHEAD_BYTES;
    }

    /** Switch rather than instanceof, so adding a third case breaks the build. */
    private static int payloadBytes(StoredValue value) {
        return switch (value) {
            case StoredValue.Value present -> present.bytes().length;
            case StoredValue.Tombstone ignored -> 0;
        };
    }

    /**
     * What this memtable knows about the key as of a version: a Value, a Tombstone, or
     * null when it holds no version that old. The caller must keep those three apart —
     * null means "ask the files", Tombstone means "stop asking".
     */
    public StoredValue get(byte[] userKey, long asOf) {
        // Newest first, so everything too new for this reader sits before this spot and
        // the seek jumps over all of it at once.
        VersionedKey target = new VersionedKey(userKey, asOf);
        SkipList.Entry<VersionedKey, StoredValue> landed = entries.seek(target);

        // Bugs live here: with no version old enough, the seek lands on the NEXT KEY.
        // Skip this check and the caller is handed someone else's value.
        if (landed == null || !landed.key().hasSameUserKey(target)) {
            return null;
        }
        return landed.value();
    }

    /** Entries held: every version counts, and so does every tombstone. */
    public int size() {
        return entries.size();
    }

    public long sizeInBytes() {
        return sizeInBytes;
    }

    public boolean isEmpty() {
        return entries.size() == 0;
    }

    /** Key order, newest version first, which is exactly the order a flush writes. */
    @Override
    public Iterator<SkipList.Entry<VersionedKey, StoredValue>> iterator() {
        return entries.iterator();
    }

    /**
     * A cursor over every version, starting at the newest version of the first user key
     * >= from (null: the first key of all), so the memtable can sit in a merge beside
     * the SSTables.
     *
     * Tombstones are reported, not hidden: a delete in RAM has to reach the merge to
     * beat the older value still sitting in a file.
     */
    public EntryCursor cursor(byte[] from) {
        // LATEST sorts before every real version of `from`, so none of them is skipped.
        return new Cursor(entries.iterator(
                from == null ? null : new VersionedKey(from, VersionedKey.LATEST)));
    }

    /**
     * Turns the skip list's Iterator into an EntryCursor.
     *
     * The mismatch: Iterator.next() hands over an entry AND moves past it, while the
     * merge must look at the same entry several times before moving on. So this holds
     * exactly one entry pulled ahead of time, and only advance() pulls the next one.
     *
     * Static nested, not inner: it needs nothing from the Memtable except the
     * iterator it is handed, so it carries no hidden reference to one.
     */
    private static final class Cursor implements EntryCursor {

        private final Iterator<SkipList.Entry<VersionedKey, StoredValue>> source;
        private SkipList.Entry<VersionedKey, StoredValue> current;     // the entry being looked at; null once exhausted

        Cursor(Iterator<SkipList.Entry<VersionedKey, StoredValue>> source) {
            this.source = source;
            advance();                                   // pull the first entry so the cursor starts on it
        }

        @Override
        public boolean hasEntry() {
            return current != null;
        }

        @Override
        public VersionedKey key() {
            return current.key();                        // looking does not pull; only advance() does
        }

        @Override
        public byte[] value() {
            // Exhaustive over the sealed type: a third kind of StoredValue would make
            // this a compile error rather than a silent default.
            return switch (current.value()) {
                case StoredValue.Value present -> present.bytes();
                case StoredValue.Tombstone ignored -> null;
            };
        }

        @Override
        public boolean isTombstone() {
            return current.value() instanceof StoredValue.Tombstone;
        }

        // No `throws IOException`: an implementation may throw less than its
        // interface declares, and walking RAM cannot fail the way a disk read can.
        @Override
        public void advance() {
            current = source.hasNext() ? source.next() : null;
        }
    }
}
