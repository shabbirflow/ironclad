package io.github.shabbirflow.ironclad.storage;

import java.util.Iterator;
import java.util.Random;

/**
 * IN ONE LINE: the writable top of the database — a sorted map held in RAM that
 * knows how big it has grown, so the engine knows when to flush it to a file.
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
public final class Memtable implements Iterable<SkipList.Entry<StoredValue>> {

    /**
     * Rough per-entry cost in RAM beyond the key and value bytes themselves, on a
     * 64-bit JVM with compressed object pointers. The arithmetic, since the old
     * estimate of 64 was simply wrong:
     *
     *   Node                  12 header + 3 references          = 24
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
    public static final int ENTRY_OVERHEAD_BYTES = 112;

    private final SkipList<StoredValue> entries;

    /** Running total, maintained on every put so a flush check is free. */
    private long sizeInBytes;

    public Memtable() {
        this(new SkipList<>());
    }

    /** Takes a Random so a failing random test can be replayed exactly. */
    public Memtable(Random random) {
        this(new SkipList<>(random));
    }

    private Memtable(SkipList<StoredValue> entries) {
        this.entries = entries;
    }

    /** Stores a value for the key, replacing whatever was there. */
    public void put(byte[] key, byte[] value) {
        store(key, new StoredValue.Value(value));
    }

    /**
     * Stores a tombstone for the key. Note what this does NOT do: it does not ask
     * whether the key is present, and it does not fail when it is absent. Deleting
     * a key this node has never seen still has to be recorded, because some older
     * SSTable may hold it.
     */
    public void delete(byte[] key) {
        store(key, StoredValue.TOMBSTONE);
    }

    private void store(byte[] key, StoredValue value) {
        StoredValue previous = entries.put(key, value);
        if (previous == null) {
            // A new key: the key bytes, the value bytes and one entry's overhead.
            sizeInBytes += key.length + payloadBytes(value) + ENTRY_OVERHEAD_BYTES;
        } else {
            // An overwrite: the key and the node are already counted, so only the
            // difference between the two values moves the total. This is why
            // SkipList.put hands back what it displaced.
            sizeInBytes += payloadBytes(value) - payloadBytes(previous);
        }
    }

    /** Switch rather than instanceof, so adding a third case breaks the build. */
    private static int payloadBytes(StoredValue value) {
        return switch (value) {
            case StoredValue.Value present -> present.bytes().length;
            case StoredValue.Tombstone ignored -> 0;
        };
    }

    /**
     * What this memtable knows about the key: a Value, a Tombstone, or null when
     * the key was never written here. The caller must keep those three apart —
     * null means "ask the files", Tombstone means "stop asking".
     */
    public StoredValue get(byte[] key) {
        return entries.get(key);
    }

    /** Keys held, tombstones included: a delete is an entry, not a subtraction. */
    public int size() {
        return entries.size();
    }

    public long sizeInBytes() {
        return sizeInBytes;
    }

    public boolean isEmpty() {
        return entries.size() == 0;
    }

    /** Ascending key order, which is exactly the order a flush writes. */
    @Override
    public Iterator<SkipList.Entry<StoredValue>> iterator() {
        return entries.iterator();
    }
}
