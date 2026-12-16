package io.github.shabbirflow.ironclad.storage;

/**
 * IN ONE LINE: what the memtable remembers for a key — either a value, or the
 * fact that the key was deleted.
 *
 * Two cases rather than one nullable byte[], because "deleted" is a real answer
 * that has to survive all the way to disk. Every bit pattern is a legal value, so
 * there is no byte[] left over to mean "gone"; and null already means "this key
 * is not in the memtable at all", which sends the engine in the opposite
 * direction: a tombstone stops the search, an absence continues it into the older
 * files.
 *
 * The memtable's twin of sstable/Lookup. Lookup needs a third case because a file
 * can be asked about a key it has never held; here the skip list answers that with
 * null before a StoredValue is ever produced.
 */
public sealed interface StoredValue {

    /** The key is here, and these are its bytes. */
    record Value(byte[] bytes) implements StoredValue {}

    /** The key was deleted. Carries no data: the fact is the entire message. */
    record Tombstone() implements StoredValue {}

    /**
     * One shared instance, since Tombstone has no state to vary. Every delete in
     * the memtable points at this same object, so a million deletes cost a million
     * pointers and not a million objects.
     */
    Tombstone TOMBSTONE = new Tombstone();
}
