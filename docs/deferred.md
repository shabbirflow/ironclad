# Deferred on purpose

Decisions taken knowing they are not the final answer, each with the trigger that
should bring it back. Not a wish list: every item here is a thing we chose to do
later for a stated reason.

## WAL durability: upgrade from fsync-per-write

**Now:** `force()` on every record, acknowledge after it returns. Nothing
acknowledged is ever lost, at roughly 100 to 1000 writes a second.

**Later:** group commit (option B1). Collect the writes that are in flight at the
same moment, `force()` once for all of them, then acknowledge them all. Still
loses nothing, and throughput multiplies because many writes share one fsync.
Option B2, fsync on a timer with immediate acknowledgement, is faster still and
loses a bounded window of acknowledged writes; it is a knob to offer, not a
default.

**Trigger:** the first time several writes are genuinely in flight at once. Today
the node is single-threaded, so there is nothing to batch and B1 would be A with
extra machinery. Revisit when Phase 3 puts many clients on one leader, or at
milestone 1.9 when there are throughput numbers to beat.

**What to measure:** writes per second and p99 latency at 1, 8 and 64 concurrent
writers, for A, B1 and B2 side by side. Keep the fsync call in one place so
swapping is a small change.

## Segmented log

**Now:** one log file, deleted whole on flush and reopened empty (milestone 1.5).
Good enough while the engine is single-threaded: nothing can be appended to the
log during the flush, so nothing can be lost by deleting it.

**Later:** segments (`wal-000001.log`, `wal-000002.log`), always rotating **on a
record boundary** so no record spans two files, with a segment deleted once a
flush has covered its records. Needed because with a second thread the memtable
has to be frozen and a *new* segment opened before the flush starts, so writes
arriving mid-flush land somewhere that will not be deleted.

**Trigger:** the first concurrent writer, which is also the trigger for the WAL
group-commit item above. Both are the same underlying change.

**What to measure:** the pause a flush introduces to writes arriving during it.

## The flush window, once there are threads

**Now:** `Engine.flush()` writes the memtable, publishes the file, deletes the
log and swaps in a fresh memtable, all with no other thread running. A write
landing between the write and the log deletion would be appended to a log that is
about to go, and would not be in the new file either.

**Later:** freeze the memtable, open a new one and a new log segment, *then*
write the frozen one out in the background.

**Trigger:** the moment anything other than one thread calls into the engine.
Marked in the code at step 5 of `flush()`.

**What to measure:** write latency during a flush, which is the whole reason to
do it in the background.

## Directory fsync on Windows

**Now:** after publishing a new SSTable by rename, `Engine.syncDirectory()`
attempts to fsync the directory and swallows the failure. On Linux it works; on
Windows, opening a directory as a `FileChannel` fails and Java offers no
alternative.

**Consequence, stated plainly:** on Windows a published table can be durable while
its directory entry is not, so a crash immediately after a flush could lose the
new file. The records are still in the log only if the crash also predates the log
deletion, which it may not.

**Later:** a platform-specific path — on Windows, `FlushFileBuffers` on a handle
opened with `FILE_FLAG_BACKUP_SEMANTICS`, reachable only through the Foreign
Function API or JNI.

**Trigger:** before any durability claim is made about a Windows deployment, or
before the 1.9 torture tests run on Windows. Linux CI is not affected.

## Skip list node layout

**Now:** each node holds its tower as a `Node[]`, so one hop is two
dereferences. We measured ourselves losing to `ConcurrentSkipListMap`, and a bare
linked list over the same keys lands near the JDK, which points at that
indirection.

**Later:** fixed-size node arrays, or an arena of primitives, so a hop is one
dereference.

**Trigger:** milestone 1.9, when there is an fsync in the same write path to
compare against. Right now our entire disadvantage is a few percent of a single
fsync, so the work cannot show up.

## A Memtable interface

**Now:** a concrete `Memtable` class wrapping `SkipList<StoredValue>` (milestone
1.5). The engine depends on the class, not on an interface.

**Later:** extract an interface, so `ConcurrentSkipListMap` stays a swappable
baseline and a concurrent memtable can be dropped in without touching the engine.

**Trigger:** the first alternative implementation — either the concurrent
memtable, or 1.9 wanting to benchmark the engine on the JDK map to separate our
skip list's cost from the engine's.

## Scratch array in findPredecessors

**Now:** `put` allocates a `Node[MAX_HEIGHT]` per call.

**Later:** reuse one array per writer thread.

**Trigger:** only if 1.9's allocation profile shows it. The gc profiler already
caught me being wrong about allocation once.

## Java 21 or 25

**Now:** Java 21 toolchain, matching the installed JDK.

**Later:** the Foreign Memory API (`MemorySegment`, `Arena`) is preview on 21 and
final on 22.

**Trigger:** before milestone 1.4, the SSTable reader, which is where off-heap
access starts to matter.

## A trustworthy benchmark environment

**Now:** numbers come from a laptop where the same scan measured 153 and 20
ops/us minutes apart. Only within-run comparisons are used.

**Later:** a quiet machine, pinned CPU frequency, more forks, and a methodology
note beside every published number.

**Trigger:** before any number leaves the repo, which the build plan wants in
Phase 5.
