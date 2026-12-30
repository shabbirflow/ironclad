package io.github.shabbirflow.ironclad.storage;

import java.io.IOException;
import java.util.List;

/**
 * IN ONE LINE: merges several sorted sources into one sorted stream of every version
 * of every key.
 *
 * The procedure: look at the current entry of every source, take the one that sorts
 * first, then move every source that was sitting on that same entry. Repeat. One entry
 * per source is in memory at a time, which is why this works on data larger than RAM.
 *
 * Which version is newest is decided by the version number, not by which source it
 * came from, so the order the sources are passed in does not change the result.
 *
 * The same entry can be in two sources: after a crash between publishing a file and
 * deleting what it replaced, both hold it. Same key, same version, same contents, so it
 * comes out once.
 *
 * Nothing is hidden: old versions and tombstones all come out. Compaction keeps them, a
 * scan picks one version per key. Only the caller knows which, so this class does neither.
 *
 * It is itself an EntryCursor: a merged stream has the same shape as its inputs, so
 * callers drive it with the same five methods they would use on a single source.
 */
public final class MergingCursor implements EntryCursor {

    private final EntryCursor[] sources;

    // The current merged entry, copied out of the source that held it.
    private VersionedKey key;              // null once every source is exhausted
    private byte[] value;                  // null for a tombstone
    private boolean tombstone;

    public MergingCursor(List<? extends EntryCursor> sources) throws IOException {
        this.sources = sources.toArray(new EntryCursor[0]);
        advance();                         // start positioned on the first merged entry
    }

    @Override
    public boolean hasEntry() {
        return key != null;
    }

    @Override
    public VersionedKey key() {
        return key;
    }

    @Override
    public byte[] value() {
        return value;
    }

    @Override
    public boolean isTombstone() {
        return tombstone;
    }

    /** One round of the procedure: produces the next merged entry, or exhausts. */
    @Override
    public void advance() throws IOException {
        // Step 1. The source whose entry sorts first. A linear scan, not a heap: there are
        // only a handful of files, so a heap costs more than it saves.
        EntryCursor first = null;
        for (EntryCursor source : sources) {
            if (source.hasEntry()
                    && (first == null || source.key().compareTo(first.key()) < 0)) {
                first = source;
            }
        }
        if (first == null) {
            key = null;                    // every source exhausted; hasEntry() now false
            value = null;
            tombstone = false;
            return;
        }

        // Step 2. Copy the entry out NOW, before step 3 moves its source on. Keeping the
        // objects themselves is safe only because EntryCursor forbids recycling them.
        key = first.key();
        value = first.value();
        tombstone = first.isTombstone();

        // Step 3. Move every source sitting on this exact entry: the one it came from, and
        // any other holding a copy. Other VERSIONS of the key stay put; they come out next.
        for (EntryCursor source : sources) {
            if (source.hasEntry() && source.key().equals(key)) {
                source.advance();
            }
        }
    }
}
