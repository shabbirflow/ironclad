package io.github.shabbirflow.ironclad.engine;

import java.util.concurrent.atomic.AtomicLong;

/**
 * IN ONE LINE: hands out version numbers, each one higher than every number before it,
 * to any number of threads.
 *
 * Not a clock. Two writes can share a millisecond, and a clock can be set back, which
 * would make a newer write look older than the one it replaces.
 *
 * Bugs live here: this makes numbers unique, not writes finished. The write that took 35
 * can finish before the one that took 34, so last() is the newest number HANDED OUT.
 * Nothing goes wrong while one thread writes; with more, a reader needs to know which
 * writes are complete.
 */
final class VersionCounter {

    // Java Memory Model: an AtomicLong makes read, add and write back one step that no other
    // thread can get inside, and every thread sees the result. A plain long promises neither.
    private final AtomicLong last;

    /** Starts just above a number already used: the highest one on disk, or 0 when there is none. */
    VersionCounter(long lastUsed) {
        this.last = new AtomicLong(lastUsed);
    }

    /** Takes the next number. No other call, on any thread, ever returns the same one. */
    long next() {
        return last.incrementAndGet();          // add first, then return: 33 becomes 34, and 34 comes back
    }

    /** The newest number handed out, without using one up. */
    long last() {
        return last.get();
    }
}
