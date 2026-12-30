package io.github.shabbirflow.ironclad.wal;

import io.github.shabbirflow.ironclad.storage.VersionedKey;

/**
 * IN ONE LINE: one thing that happened, as the log remembers it.
 *
 * Sealed, so the codec's switch over the two kinds is checked by the compiler.
 * Delete exists because replaying a log that only knew about puts would
 * resurrect every deleted key.
 *
 * The version is part of the record, so a replay gives every write the same number it
 * had before the crash.
 */
public sealed interface WalRecord {

    VersionedKey key();

    record Put(VersionedKey key, byte[] value) implements WalRecord {}

    record Delete(VersionedKey key) implements WalRecord {}
}
