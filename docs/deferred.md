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

## The bloom hash carries 32 bits, not 64

**Now:** `BloomFilter.hash64` is CRC32C expanded to 64 bits by the splitmix64
finalizer. The spreading is excellent — measured at parity with SHA-256 on every
key distribution tried, including at a power-of-two bit count — but the *entropy*
is still CRC32C's 32 bits. Two distinct keys whose CRC32C collides get the same
64-bit hash. Measured: 481 collisions per 2,000,000 random 16-byte keys, exactly
the 32-bit birthday prediction. SHA-256 over the same keys: zero.

**Consequence:** about 0.02 percentage points of extra false positives at a
million keys per file, which is 2% of the 0.82% budget and invisible. It scales as
n / 2^32, so at roughly 43 million keys in one file it would equal the entire
budget and double the filter's error rate.

**Later:** a full 64-bit hash — Murmur3 x64_128 or xxHash64, about 25 to 30 lines
with no new dependency. A cheaper half-measure also works: a second CRC32C over
the key *reversed*, which restores full entropy at roughly 1.7x the hash cost on
short keys.

**Trigger:** SSTables above ~10 million entries, which compaction in 1.7 can
produce by merging. Not reachable from a single memtable flush.

**What to measure:** distinct-hash count at the target key count, and the false
positive rate against the 0.82% theoretical.

## Bloom filters are defeatable by chosen keys

**Now:** CRC32C is linear over GF(2), so hash *differences* depend linearly on key
differences and collisions can be CONSTRUCTED rather than searched for. XORing the
five bytes `f1 76 ec 05 01` into the start of any key leaves `hash64` unchanged —
verified at 20000/20000 random keys at lengths 8, 16 and 40, for every CRC-based
variant tried, including the salt placements and the splitmix finalizer. The
kernel for a 16-byte key has dimension 96, so 2^96 - 1 such masks exist.

**Consequence:** a caller who chooses keys can insert one key and then look up its
masked twins, each of which the filter is guaranteed to wave through, turning a
free negative lookup into a full block read in every file. An amplification denial
of service, not a correctness break: no false negative is possible, so nothing is
ever lost or resurrected — only slowed down.

**Why no fix is in place:** this is a property of CRC itself. Salt placement does
not help, the splitmix finalizer does not help, and Murmur3 and xxHash are also
non-cryptographic, so they raise the cost from "linear algebra" to "collision
search" without closing the door. Actually closing it needs a keyed hash, or a
per-file random seed stored in the footer so the attacker cannot predict the
mapping.

**Trigger:** the moment keys become attacker-controlled — a multi-tenant
deployment, a public API, or any user-supplied key namespace. Not live for a
single-tenant learning database, and the whole point of recording it here is that
it must not be forgotten if that changes.

**What to measure:** false positive rate against masked twins, which should be
0.8% and is currently 100%.
