package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.storage.MergingCursor;
import io.github.shabbirflow.ironclad.storage.VersionedKey;

import java.io.IOException;
import java.util.Arrays;
import java.util.ConcurrentModificationException;

/**
 * IN ONE LINE: a range scan in progress -- hands out the keys in [from, to) that were
 * live as of one version, one at a time, in order.
 *
 * MergingCursor delivers every version of every key, newest first. This class picks one
 * per key: it ignores versions newer than the scan, lets the first one left decide the
 * key, and skips the older ones. It also hides deleted keys and stops at `to`.
 *
 * Invariant: what a scan returns depends only on the range and the version it was
 * started with, never on writes made since.
 *
 * Deliberately NOT an EntryCursor. Its tombstones have been removed, so used as a
 * merge source it would say nothing about a deleted key, and an older value would
 * win. Being a different type turns that mistake into a compile error.
 */
public final class Scan {

    private final Engine engine;                 // only asked for its compaction count
    private final MergingCursor merged;
    private final byte[] to;                     // exclusive upper bound; null = none
    private final long asOf;                     // versions above this are this scan's future
    private final int expectedCompactions;       // the engine's count when this scan began
    private VersionedKey decided;                // the entry that settled the current user key
    private boolean exhausted;                   // true once past `to` or out of entries

    /** Package-private: Engine.scan() is the only way to start one. */
    Scan(Engine engine, MergingCursor merged, byte[] to, long asOf) throws IOException {
        this.engine = engine;
        this.merged = merged;
        this.to = to;
        this.asOf = asOf;
        this.expectedCompactions = engine.compactionCount();
        skipToVisibleEntry();                    // start on the first live key in range
    }

    /** False once the range is used up. */
    public boolean hasEntry() {
        return !exhausted;
    }

    /** The current key; null once exhausted. */
    public byte[] key() {
        return exhausted ? null : merged.key().userKey();
    }

    /** The current value; null once exhausted, never null for a live entry. */
    public byte[] value() {
        return exhausted ? null : merged.value();
    }

    /** Moves to the next live key in range. Throws if a compaction ran since the scan began. */
    public void advance() throws IOException {
        // Checked BEFORE any reading: the merge's cursors may now point into closed files,
        // and the caller should learn why rather than get a ClosedChannelException from
        // deep inside a block read.
        if (engine.compactionCount() != expectedCompactions) {
            throw new ConcurrentModificationException(
                    "a compaction deleted files this scan was reading; start a new scan");
        }
        if (exhausted) {
            return;                              // nothing left; reading further is wasted I/O
        }
        merged.advance();
        skipToVisibleEntry();
    }

    /**
     * Moves the merge forward until it sits on a value this scan should hand out, or marks
     * the scan exhausted.
     */
    private void skipToVisibleEntry() throws IOException {
        while (true) {
            // The range check comes first and applies to every entry, so a long run of
            // deletes past `to` cannot drag the scan beyond its range.
            if (!merged.hasEntry()
                    || (to != null && Arrays.compareUnsigned(merged.key().userKey(), to) >= 0)) {
                exhausted = true;
                return;
            }
            VersionedKey candidate = merged.key();
            boolean tooNew = candidate.version() > asOf;
            boolean alreadyDecided = decided != null && candidate.hasSameUserKey(decided);

            if (!tooNew && !alreadyDecided) {
                // The newest version this scan may see, so it settles this user key. Bugs
                // live here: a TOMBSTONE settles it too. Record only live values and the
                // next, older version of a deleted key would be handed out as if alive.
                decided = candidate;
                if (!merged.isTombstone()) {
                    return;                      // a live key inside the range: stop here
                }
            }
            merged.advance();                    // from the future, or settled, or deleted
        }
    }
}
