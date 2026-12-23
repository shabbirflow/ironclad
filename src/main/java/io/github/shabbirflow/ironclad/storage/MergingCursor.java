package io.github.shabbirflow.ironclad.storage;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * IN ONE LINE: merges several sorted sources into one sorted stream, each key once,
 * carrying the newest version of it.
 *
 * The procedure: look at the current key of every source, take the smallest, take
 * its version from the newest source holding it, then move every source past that
 * key. Repeat. One entry per source is in memory at a time, which is why this works
 * on data far larger than RAM.
 *
 * Sources are passed NEWEST FIRST, and that order is the only thing deciding who
 * wins a duplicate key: no timestamps, no file numbers. Pass them oldest first and
 * every overwritten key silently reads stale. Bugs live here, at the call sites.
 *
 * Tombstones are surfaced, never filtered. Compaction writes or drops them; a scan
 * hides them. Only the caller knows which, so this class does neither.
 *
 * It is itself an EntryCursor: a merged stream has the same shape as its inputs, so
 * callers drive it with the same five methods they would use on a single source.
 */
public final class MergingCursor implements EntryCursor {

    private final EntryCursor[] sources;   // newest first: array index IS age

    // The current merged entry, copied out of the winning source.
    private byte[] key;                    // null once every source is exhausted
    private byte[] value;                  // null for a tombstone
    private boolean tombstone;

    public MergingCursor(List<? extends EntryCursor> newestFirst) throws IOException {
        this.sources = newestFirst.toArray(new EntryCursor[0]);
        advance();                         // start positioned on the first merged entry
    }

    @Override
    public boolean hasEntry() {
        return key != null;
    }

    @Override
    public byte[] key() {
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
        // Step 1. The smallest key any source is sitting on. A linear scan, not a
        // heap: k is a handful of files, so a heap costs more than it saves.
        byte[] smallest = null;
        for (EntryCursor source : sources) {
            if (source.hasEntry()
                    && (smallest == null || Arrays.compareUnsigned(source.key(), smallest) < 0)) {
                smallest = source.key();
            }
        }
        if (smallest == null) {
            key = null;                    // every source exhausted; hasEntry() now false
            value = null;
            tombstone = false;
            return;
        }

        // Step 2. The winner: the FIRST source holding this key. Newest-first order
        // makes "first" mean "newest", so its version is the answer.
        EntryCursor winner = null;
        for (EntryCursor source : sources) {
            if (source.hasEntry() && Arrays.equals(source.key(), smallest)) {
                winner = source;
                break;                     // decided: nothing later can outrank it
            }
        }

        // Step 3. Copy the winner's entry out NOW, before step 4 moves it on, because
        // advance() changes what key() and value() return. Keeping `smallest` itself
        // is safe only because EntryCursor forbids recycling returned arrays.
        key = smallest;
        value = winner.value();
        tombstone = winner.isTombstone();

        // Step 4. Move every source sitting on this key, losers included. The losers
        // hold older versions; leave one behind and it wins the next round.
        for (EntryCursor source : sources) {
            if (source.hasEntry() && Arrays.equals(source.key(), smallest)) {
                source.advance();
            }
        }
    }
}
