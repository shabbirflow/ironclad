package io.github.shabbirflow.ironclad.sstable;

/**
 * IN ONE LINE: the three possible answers to "is this key in this file?".
 *
 * Three, not two, because "deleted here" and "not here" send the engine in
 * opposite directions. Milestone 1.5 searches files newest to oldest and stops
 * at the first answer: Deleted must stop the search, NotInThisFile must continue
 * it. Collapsing both to null resurrects deleted data, which is the exact bug
 * tombstones exist to prevent.
 */
public sealed interface Lookup {

    /** The key is here and this is its value. */
    record Found(byte[] value) implements Lookup {}

    /** A tombstone is here: the key was deleted. Stop looking in older files. */
    record Deleted() implements Lookup {}

    /** This file knows nothing about the key. Keep looking in older files. */
    record NotInThisFile() implements Lookup {}

    /** Shared instances, since neither case carries any data. */
    Deleted DELETED = new Deleted();
    NotInThisFile NOT_IN_THIS_FILE = new NotInThisFile();
}
