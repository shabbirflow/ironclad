package io.github.shabbirflow.ironclad.engine;

/**
 * IN ONE LINE: the moments inside flush and compact where dying would be most
 * dangerous, named so a test can kill the process at exactly that moment.
 *
 * Each one sits between two file operations that cannot happen as a single step. The
 * engine announces them; in normal use nobody is listening.
 */
enum CrashPoint {

    /** The new file is complete, but still under its .tmp name. */
    FLUSH_BEFORE_RENAME,

    /** The new file is published and the log still holds the same writes: an overlap. */
    FLUSH_BEFORE_LOG_DELETE,

    /** The old log is gone and the next one does not exist yet. */
    FLUSH_AFTER_LOG_DELETE,

    /** The merged file is complete, but still under its .tmp name. */
    COMPACT_BEFORE_RENAME,

    /** The merged file has replaced the oldest input; the other inputs are still there. */
    COMPACT_BEFORE_INPUT_DELETES,

    /** Some of the other inputs are deleted and some are not. Announced after each one. */
    COMPACT_BETWEEN_INPUT_DELETES
}
