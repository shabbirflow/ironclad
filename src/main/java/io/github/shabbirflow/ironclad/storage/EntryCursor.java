package io.github.shabbirflow.ironclad.storage;

import java.io.IOException;

/**
 * IN ONE LINE: the shape every sorted source must have, so a merge can read the
 * memtable and SSTables without knowing which is which.
 *
 * A cursor, not an Iterator. The merge looks at the current entry several times --
 * to find the smallest key, then the winner, then which sources to move -- before
 * moving past it. Iterator.next() returns an entry AND moves past it in one call,
 * so it cannot be looked at twice.
 *
 * Contract for every implementation:
 *   - entries come out in strictly ascending VersionedKey order: by user key, and newest
 *     version first within one;
 *   - arrays returned by key() and value() stay valid after advance(). Never reuse
 *     or overwrite them. Bugs live here: the merge keeps one source's key() while it
 *     advances the others, so a cursor that recycled its key buffer for speed would
 *     silently change that key in the middle of a merge.
 */
public interface EntryCursor {

    /** False once the source is exhausted; the other getters are then meaningless. */
    boolean hasEntry();

    /** The current key and version. Only valid while hasEntry() is true. */
    VersionedKey key();

    /** The current value, or null when the current entry is a tombstone. */
    byte[] value();

    /** True when the current entry records a delete rather than a value. */
    boolean isTombstone();

    /** Moves to the next entry. Declared to throw because disk-backed sources do. */
    void advance() throws IOException;
}
