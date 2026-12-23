package io.github.shabbirflow.ironclad.engine;

import io.github.shabbirflow.ironclad.storage.MergingCursor;

import java.io.IOException;
import java.util.Arrays;
import java.util.ConcurrentModificationException;

/**
 * IN ONE LINE: a range scan in progress -- hands out the live keys in [from, to),
 * one at a time, in order.
 *
 * MergingCursor has already picked the newest version of every key. This class adds
 * the three rules a caller cares about: hide deleted keys, stop at `to`, and refuse
 * to continue if the engine was written to since the scan began.
 *
 * Deliberately NOT an EntryCursor. Its tombstones have been removed, so used as a
 * merge source it would say nothing about a deleted key, and an older value would
 * win. Being a different type turns that mistake into a compile error.
 */
public final class Scan {

    private final Engine engine;                 // only asked for its modification count
    private final MergingCursor merged;
    private final byte[] to;                     // exclusive upper bound; null = none
    private final int expectedModifications;     // the engine's count when this scan began
    private boolean exhausted;                   // true once past `to` or out of entries

    /** Package-private: Engine.scan() is the only way to start one. */
    Scan(Engine engine, MergingCursor merged, byte[] to) throws IOException {
        this.engine = engine;
        this.merged = merged;
        this.to = to;
        this.expectedModifications = engine.modificationCount();
        skipToLiveEntry();                       // start on the first live key in range
    }

    /** False once the range is used up. */
    public boolean hasEntry() {
        return !exhausted;
    }

    /** The current key; null once exhausted. */
    public byte[] key() {
        return exhausted ? null : merged.key();
    }

    /** The current value; null once exhausted, never null for a live entry. */
    public byte[] value() {
        return exhausted ? null : merged.value();
    }

    /** Moves to the next live key in range. Throws if the engine changed since the scan began. */
    public void advance() throws IOException {
        // Checked BEFORE any reading: after a compaction the merge's cursors may point
        // into closed files, and the caller should learn why rather than get a
        // ClosedChannelException from deep inside a block read.
        if (engine.modificationCount() != expectedModifications) {
            throw new ConcurrentModificationException(
                    "the engine was written to while this scan was open; start a new scan");
        }
        if (exhausted) {
            return;                              // nothing left; reading further is wasted I/O
        }
        merged.advance();
        skipToLiveEntry();
    }

    /**
     * Moves the merge forward until it sits on a live key below `to`, or marks the
     * scan exhausted. Bugs live here: this is where a tombstone is DISCARDED. It has
     * already won its key inside the merge, which is what silenced the older
     * versions; throwing it away is safe only because that already happened.
     */
    private void skipToLiveEntry() throws IOException {
        while (true) {
            // The range check comes first and applies to tombstones too, so a long run
            // of deletes past `to` cannot drag the scan beyond its range.
            if (!merged.hasEntry()
                    || (to != null && Arrays.compareUnsigned(merged.key(), to) >= 0)) {
                exhausted = true;
                return;
            }
            if (!merged.isTombstone()) {
                return;                          // a live key inside the range: stop here
            }
            merged.advance();                    // a deleted key: discard it, keep looking
        }
    }
}
