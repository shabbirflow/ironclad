# Decisions

## 2026-09-28 — Run Maelstrom under WSL2, build on Windows

**Context.** Maelstrom is a Clojure program started by a bash script. It launches
each node as a Unix process, talks to it over stdin/stdout, and needs graphviz
and gnuplot for its reports. My machine is Windows 11.

**Chose.** Run Maelstrom inside WSL2 (Ubuntu, OpenJDK 21+, graphviz, gnuplot).
Code and builds stay on Windows (IntelliJ + gradlew). WSL reads the repo
directly at /mnt/c/Users/shabb/dev/ironclad, so nothing is copied.

**Rejected.**
- Git Bash on Windows. Maelstrom would still be a Windows Java process, so
  Windows would still be the thing launching my node, and Windows picks how to
  launch a file by its extension. The launcher script has none.
- Docker. An extra layer to debug, and on Windows it runs on WSL2 anyway.
- A Linux VM or dual boot. More machine than the problem needs.

**Known cost.** Reading files across /mnt/c is slower, so each node's JVM starts
more slowly. Irrelevant for echo. If it ever affects Raft timing tests, copy
build/install/ironclad into the WSL filesystem first (and chmod +x the script,
since Linux filesystems keep a real execute bit and /mnt/c fakes one).

## 2026-09-28 — Gradle application plugin, not a fat jar

**Problem.** Maelstrom's --bin takes the path of a file it can execute. Java
needs `java -classpath <every jar> <main class>`, and the dependency jars live
in Gradle's cache under hashed paths.

**Chose.** The `application` plugin. `./gradlew installDist` copies my jar and
every dependency jar into build/install/ironclad/lib, and generates
build/install/ironclad/bin/ironclad: a /bin/sh script that resolves its own
location, builds the classpath from its own lib/, and execs the JVM. Maelstrom
points at that script. The classpath is regenerated on every build, so adding a
dependency needs no manual work.

**Rejected.**
- Fat jar plus a hand-written wrapper. Needs an extra plugin or hand-rolled jar
  merging, jars can collide at runtime rather than build time, and a wrapper
  script would still have to be written and maintained.
- Pointing --bin at `./gradlew run`. Two fatal problems: Gradle writes progress
  output to stdout, which corrupts the message stream, and its `run` task feeds
  the program an empty stdin by default, so no message ever arrives.

**Also set.**
- Java 21 toolchain, matching the installed JDK. The JVM inside WSL must be 21
  or newer or it refuses the bytecode ("unsupported class file major version").
  Open question: the Foreign Memory API (MemorySegment, Arena) is preview on 21
  and final on 22. Decide whether to move to 25 before milestone 1.4.
- Jackson 2.19.2 as the only implementation dependency, for the Maelstrom
  protocol only. Test libraries get added when a milestone needs them.
- rootProject.name = "ironclad", so the launcher is bin/ironclad rather than
  bin/ironclad_db. Package renamed org.example -> io.github.shabbirflow.ironclad.

## 2026-09-30 — Milestone 0.3: the Maelstrom client

**Built.** `Message` (the src/dest/body envelope), `Body` (sealed interface, one
record per type), `Node` (the logic, currently echo), `MaelstromClient` (read a
line, parse, ask the Node, write one flushed line), `Main` (wires the real pipes).
Six JUnit tests, then the real gate: `maelstrom test -w echo` reports
`:valid? true`, 25 of 25 operations OK.

**Invariant.** Every request read from stdin produces exactly one complete,
flushed JSON line on stdout, addressed to its sender with `in_reply_to` set to
that request's `msg_id`, and nothing else ever reaches stdout.

**Chose.**
- Records + sealed interface + exhaustive switch (option A) over a generic
  `JsonNode` body. Costs Jackson annotations; buys a compile error instead of a
  silently unhandled message type. With 15 Raft message types that trade is
  obvious, and the build plan asks for this shape in 3.1 anyway.
- `Body.Unknown` as Jackson's `defaultImpl`, so an unmodelled type costs one
  error reply (code 10) instead of the run.
- `Long msgId`, not `long`: absent means null, where a primitive would silently
  become 0 and produce `in_reply_to: 0`, matching no request.
- The client takes a `Reader`/`Writer`, not `System.in`/`System.out`, so tests
  drive it with strings in milliseconds.
- Single-threaded loop. Raft will add timers, and at that point stdout needs one
  dedicated writer, because two threads writing half-lines splice them together.
- `out.write('\n')` rather than `newLine()`, which would emit `\r\n` on Windows
  and break framing.
- Explicit UTF-8 in `Main`, not the platform default.
- Unparseable input line: log to stderr and continue, never fatal.

**Rejected.** Replying to `*_ok` bodies. A reply to a reply ping-pongs forever
between two nodes; `handle` returns `Optional.empty()` for those, and a test
pins it.

**Not done, deliberately.** Gossip Glomers challenges 2 and 3. Unique-ids is
optional and broadcast teaches gossip, which Raft does not use. Echo passing is
what 0.3 existed to prove: Java, Gradle, WSL and Maelstrom work together.

## 2026-10-05 — Milestone 0.4: CI and the benchmark harness

**Built.** `.github/workflows/ci.yml` running `./gradlew test` plus
`jmhClasses` on every push and pull request, and one JMH benchmark
(`MessageParseBenchmark`) measuring the cost of parsing a Maelstrom message.
First number: 2.14 ops/us, around 2.1 million messages a second.

**Chose.**
- The `me.champeau.jmh` Gradle plugin (0.7.3) over wiring the annotation
  processor and source set by hand. One line of config instead of fifteen, and
  benchmark plumbing is not where the learning budget belongs.
- A benchmark that measures something real (message parsing) rather than a
  placeholder, so the number is worth looking at even though the point was to
  prove the harness runs.
- Small iteration counts (1 fork, 3 warmup, 3 measurement) so the smoke test
  takes seconds. Real runs at 1.1 will use proper counts.
- CI compiles benchmarks but does not run them: shared CI runners have noisy
  neighbours, so timings from them would be worthless.
- Unit tests only in CI. Maelstrom runs need Maelstrom installed and take
  minutes; they stay local and deliberate.

**Fixed.** git had `gradlew` as mode 100644, with no execute bit, because
Windows does not track one. `./gradlew` on the Linux runner would have failed
with "Permission denied" on the very first CI run. `git update-index --chmod=+x`
records it. Exactly the trap from lesson 2, met for real.

## 2026-10-05 — Milestone 1.1: the skip list, and losing to the JDK

**Built.** `SkipList`: byte[] keys ordered by `Arrays.compareUnsigned`, coin-flip
heights capped at 12 lanes, head sentinel, `put` / `get` / `remove` / `Iterable`,
running byte total for the future flush threshold. 16 tests with `TreeMap` as the
oracle, including 30,000 random put/get/remove operations under fixed seeds.

**Chose.**
- Single-threaded (option 1A). A wrong answer should have exactly one possible
  cause. Concurrency gets its own milestone, with these tests and this benchmark
  already in place to price it.
- `byte[]` keys (option 2A), because that is what the SSTables will hold, and
  `String` ordering is UTF-16 code-unit order, not unsigned byte order. Changing
  key type later would silently change sort order, which the whole engine rests on.
- `remove` physically unlinks the node rather than storing a tombstone. This
  class is a sorted map; shadowing values that already reached disk is the
  engine's rule, and belongs in milestone 1.5. It also keeps the comparison with
  ConcurrentSkipListMap honest, since that is what its `remove` does.
- `Iterable<Entry>` rather than a `Consumer`, so flushing and milestone 1.8's
  merge iterator both read as ordinary loops.
- An injectable `Random`, so a failure in a probabilistic structure replays.

**Measured** (JMH, 1 fork, 3x1s warmup, 3x1s measurement, 8192 random 16-byte
keys, 100-byte values, single thread, on a laptop — indicative, not publishable):

| benchmark | ours | ConcurrentSkipListMap |
|---|---|---|
| insert (per key) | 2.63 ops/us | 2.79 ops/us |
| get, key present | 2.97 ops/us | 3.66 ops/us |
| get, key absent | 2.82 ops/us | 3.58 ops/us |
| full ordered scan (per key) | 172 ops/us | 457 ops/us |

**We lose, and the reason is memory layout, not algorithm.** Each of our nodes
holds its tower as a separate `Node[]` object, so following one pointer is two
dereferences: node, then its array, then the slot. Two objects to pull into cache
per hop instead of one. The JDK's structure uses dedicated index nodes with
direct fields, so a hop is one dereference, and Doug Lea has had a decade to tune
the layout. Our scan also allocates an `Entry` record per step.

Insert is a statistical tie (error bars overlap). The scan gap, 2.7x, is the one
that is unambiguous, and it is the operation a flush performs.

**Deliberately not fixed yet.** Flattening the tower, or iterating without
allocating, are real optimisations with real numbers behind them now. They belong
after the engine works end to end, and the benchmark exists to prove any change
helps. Using the JDK's map instead would have been the fastest path and would
have taught nothing: the point of writing this was to be able to explain the gap,
and the explanation is the deliverable.

## 2026-10-05 — 1.1 follow-up: the allocation hypothesis was wrong

**Claim being tested.** The previous entry blamed the scan gap on two things:
per-entry allocation, and our two-dereference node layout.

**Allocation: ruled out, by measurement.** JMH's `gc` profiler reports
`gc.alloc.rate.norm` of roughly 10^-6 B/op for *every* scan variant, including
the ones that construct an `Entry` per step. Escape analysis deletes the record
outright, because it never leaves the loop; the JDK's `SimpleImmutableEntry`
gets the same treatment. The "no allocation" variants therefore measure call
shape (visitor callback versus iterator), not allocation. The earlier entry's
claim about scan allocating is **wrong** and this corrects it.

**Layout: supported but not proven.** Added `scanFlatBaseline`, a bare singly
linked list over the same keys, where `next` is a direct field rather than an
array slot. Within a single run the ordering is consistent:
flat linked list and ConcurrentSkipListMap are close to each other, and our skip
list is several times slower than both. That points at per-node indirection
(node -> Node[] -> slot, so two objects per hop) rather than the algorithm.

**The honest caveat, which matters more than the result.** Absolute numbers moved
by 7x across runs on this laptop: our scan measured 153 ops/us under the Gradle
plugin and 20 ops/us running the same jar directly minutes later, with tight
error bars inside each run. Something environmental dominates (CPU frequency and
power state, background load, repeated JMH runs heating the machine). So only
**within-run** comparisons mean anything here, and no absolute figure from this
machine belongs in a write-up without a methodology note.

**Two process fixes applied.**
- A `jmh` block in build.gradle.kts: 2 forks, 5 warmup and 5 measurement
  iterations, the gc profiler always on, and `-Pbench=<regex>` to narrow a run.
  One fork and three iterations is a smoke test, not a measurement.
- Found and fixed a real benchmark bug: two `@Setup(Level.Trial)` methods, whose
  order JMH does not guarantee, so the second could run before the data it
  needed existed. Benchmarks need the same scrutiny as production code.

**Open question, parked deliberately.** Whether flattening the tower (fixed-size
node arrays, or an arena of primitives) closes the gap. It needs a quiet machine
and a real experiment, and it is worth nothing until the engine works end to end.
Noted for milestone 1.9, where there will also be an fsync to compare against.

## 2026-10-05 — Milestone 1.2, part 1: the record codec

**Built.** `WalRecord` (sealed: Put and Delete), `DecodeResult` (sealed: Ok,
Incomplete, Corrupt) and `WalCodec`, with 10 tests driven entirely in memory.

**Layout, big-endian because an on-disk format must choose a byte order rather
than inherit the machine's:**

```
[ crc32c : 4 ][ length : 4 ][ payload : length bytes ]
payload = [ kind : 1 ][ keyLen : varint ][ key ][ valueLen : varint ][ value ]
          kind 1 = put, 2 = delete (stops after the key)
```

**Chose.**
- Checksum over length and payload (option B), with a 16 MB ceiling checked
  before the length is believed, so a corrupt length cannot make us allocate
  gigabytes.
- Varints for the lengths: a 20-byte key spends one byte on its length instead of
  four, and the WAL is the file written most.
- A `kind` byte, because `remove` exists and a replay that only knew about puts
  would resurrect every deleted key.
- `DecodeResult` as a sealed result type rather than exceptions: "the file ended
  mid-record" is how a crashed log normally ends, not an error, and recovery has
  to tell it apart from corruption.
- Codec separate from any file handling, so corruption tests are three lines of
  buffer poking instead of a test nobody writes.

**Corrected: option B is not measurably stronger than option A.** Mutating the
codec so the checksum covers only the payload leaves all 10 tests passing. The
reason is that a corrupted length makes the decoder hash the wrong range of
bytes, so the checksum fails either way: header corruption is caught indirectly
without being covered. LevelDB checksums only its type and data for this reason.
B is kept because it costs nothing and makes the detection direct, but the
earlier claim that it "detects more corruption" was overstated, and no test here
can tell the two apart.

**Verified the tests bite.** Besides the mutation above, the suite covers a
flipped payload bit, a flipped length bit, an impossible length, every truncation
from 0 bytes to one short of complete (each must be Incomplete, not Corrupt), and
reading three records back to back from one buffer.

## 2026-10-08 — Varints write the high group first

**Changed.** `putVarint` and `getVarint` now put the most significant seven-bit
group first, so the whole record reads most significant first: the big-endian
`crc32c` and `length` fields and the varints all agree on direction.

**Why.** The record previously carried two byte orders, which is a thing a reader
has to remember rather than derive. High-first needs the group count before the
first byte can be written, and we were already computing exactly that to size the
buffer, so it costs nothing. Decoding also loses its shift counter:
`result = (result << 7) | group`.

**What it is not.** Not a correctness fix. Low-group-first is what Protobuf,
LevelDB and RocksDB use and it is perfectly sound; SQLite, MIDI and ASN.1 are
high-first. Nothing outside this repo reads our files, so internal consistency
wins over matching LevelDB's convention. Free to do now because nothing is on
disk yet; after milestone 1.3 it would be a format migration.

**Correction to the record.** I had claimed the low group "has to" lead because
the byte count is unknowable up front, and that SQLite agreed. Both wrong.

**Pinned with a test.** `varintsPutTheHighGroupFirst` asserts the exact bytes
`0x82 0x2C` for 300. Round-trip tests pass under either direction, so without an
exact-bytes test a future edit could silently flip the order and make every
existing file unreadable. Two more tests cover every byte boundary from 0 to
Integer.MAX_VALUE and reject a varint with no terminating byte.

**Also noted.** `encode` returns the buffer with position 0 and limit at the end
of the record, ready to hand to a channel. The explicit `limit(...)` call is
redundant, since the buffer was allocated at exactly that size.

## 2026-10-09 — Milestone 1.2 complete: the write-ahead log

**Built.** `WalWriter` (append, write-loop, force, fail-stop), `WalReader`
(chunked streaming replay into the memtable, truncating what a crash left),
`RecoveryResult` with a `StopReason`. 12 file-level tests on top of the codec's
13; 47 tests in the project.

**Invariants.**
- Writer: append returns only once that record's bytes are durable, and the file
  is always whole records followed by at most one partial one.
- Reader: the memtable ends up in exactly the state it had when the last durable
  record was written, and the file is left holding only that prefix.

**Chose.**
- **Fail-stop on durability failure (option A).** When `force()` throws we do not
  know whether the bytes landed, so the writer poisons itself and every later
  append throws. Carrying on would make the prefix unreasonable about. Postgres
  reached the same conclusion in 2018: on Linux a failed fsync can drop the dirty
  pages and report the error once, so a later fsync succeeds for data that is
  gone. It is also what Raft needs: a node that cannot persist must stop
  promising, because consensus is built on those promises.
- **Streaming replay (option B), not whole-log.** Memory is one chunk plus one
  record whatever the log size; records are applied as they are read so there is
  no temporary list; the same code survives milestone 1.3's segments; and it uses
  `compact()`, which the SSTable reader will need too. Cost is roughly 30 lines
  and one genuinely subtle case.
- **`Incomplete` stays a single codec result.** The codec cannot tell "this chunk
  ran out" from "the log ran out": it only sees the bytes in front of it. The
  reader knows whether the file had more, so the distinction lives in
  `StopReason` (CLEAN_END / TORN_TAIL / CORRUPT) instead. Each layer reports only
  what it can see.
- **A write loop**, because `FileChannel.write` promises only "the number of bytes
  written". For small writes to a regular file it will take everything every time,
  which is exactly what makes depending on it dangerous.
- **`force(false)`**, which flushes the data plus the metadata needed to find it,
  including the file's new length. `force(true)` would also flush timestamps we
  never read. Truncation uses `force(true)`, since the length change *is* the
  metadata there.
- **The chunk size is a parameter** so tests can set it to 17 bytes and force
  records across boundaries. The subtle path has to be the easy one to test.
- **Buffer growth** when a single record exceeds the chunk, doubling up to
  `HEADER + MAX_RECORD`. Without it a 5 KB record and a 1 KB chunk spin forever.
- **The reader takes a `SkipList` directly.** A `Memtable` interface is already in
  docs/deferred.md for 1.3; inventing it now would be a layer with one
  implementation and no second caller.

**Verified the tests bite, by mutation.**
- Dropping the `endOfFile` guard, so every `Incomplete` is treated as a torn tail:
  `recordsSpanningChunkBoundariesAreStillRead` and `aRecordLargerThanTheChunkIsRead`
  fail. That is the headline streaming bug caught.
- Disabling truncation: three tests fail, including
  `appendingAfterRecoveryContinuesTheLog`, which shows the real consequence —
  leave the torn tail and every future recovery stops at the same byte forever.

**What I got wrong along the way, twice.**
- My mutation script reported "nothing failed" for both mutations. It captured
  only stdout, and Gradle prints test failures to stderr. The tooling lied, and I
  nearly concluded the tests were weak. Merging the streams showed five failures.
- Earlier in the session Gradle also reported `compileJmhJava UP-TO-DATE` after a
  benchmark source change, and ran a stale jar. Open question whether to disable
  the daemon's file-system watching in gradle.properties; running stale code while
  believing you tested the new code is the worst failure mode a build can have.

**Known gap.** The `kill -9` crash test from milestone 1.9 cannot distinguish
fsync-per-write from no fsync at all, because killing the process leaves the page
cache intact and the OS writes it out anyway. Only a real power cut, or a
simulated one, separates them.


## 2026-10-20 — Milestone 1.3 part 1: the SSTable writer

**Built.** `SsTableFormat` (the layout in one place), `SsTableWriter`,
`SsTableInfo`, and `Varints` extracted to a shared package so the WAL and the
SSTable cannot drift apart. 12 tests that parse the written bytes with a parser
sharing no code with the writer, including its own varint decoding. 59 tests
total, all green.

**Layout chosen.**
```
file  = [data block]* [index block] [footer : 32]
block = [entry]* [crc32c : 4]
entry = [kind : 1][keyLen varint][key][valueLen varint][value]   kind 2 = tombstone, no value
index = one row per block: [keyLen varint][first key][offset : 8][length : 4]
footer= [indexOffset : 8][indexLength : 4][entryCount : 8][version : 4][magic : 8]
```

**Chose.**
- Blocks sealed by size (~4 KB) rather than entry count, because the page is the
  unit the operating system actually reads. 128 entries would be 500 bytes of
  2-byte values or 1.3 MB of 10 KB values.
- The `kind` byte reserved now, though tombstones only arrive in 1.5. One byte on
  a 100-byte entry, against every pre-1.5 file becoming unreadable later.
- Magic last, so its presence proves the writer reached the end. An interrupted
  flush leaves a file without it: delete and replay, because the WAL is only
  trimmed after a flush completes. That ordering is the handshake between 1.2
  and 1.3.
- Keys must arrive ascending and unique; the writer throws otherwise. A file
  written out of order would fail to find keys that are in it.
- One `force(true)` at the end. Nothing in the file is usable before the footer,
  so there is nothing to protect earlier.

**Open, and honestly unresolved.** Four mutations of the block-sealing logic
(dropping the empty-block guard, dropping finishBlock's early return, dropping
both, and switching to count-based sealing) all reported "nothing failed". The
count-based mutation in particular *should* fail
`blocksAreSealedAtAboutTheTargetSize`. The guard line matches the mutation string
exactly, so this looks like the Gradle staleness seen twice before, where the
daemon runs stale classes after an external edit, rather than weak tests. To
settle: run the mutation by hand in the IDE, or add
`org.gradle.vfs.watch=false` to gradle.properties and repeat. Until then the
sealing policy is **not** considered test-pinned.

**Also noted.** Creating a file durably needs the parent directory fsynced too,
which Java cannot do portably. Not handled; belongs with the crash testing in 1.9.

## 2026-10-26 — No checksum over the SSTable footer

**Decided.** The 32-byte footer stays unchecksummed. Data blocks and the index
block keep theirs.

**Why, field by field.**

| field | if corrupted | caught |
|---|---|---|
| magic | no longer spells IRONCLAD | yes, checked first |
| version | reads as anything but 1 | yes, unknown version is refused |
| indexOffset | reader seeks to the wrong place | yes, the index block's own CRC fails |
| indexLength | reader hashes the wrong byte count | yes, same CRC |
| entryCount | bad bloom sizing, bad merge estimates | no, but it misdirects no read |

Four of the five fields are already protected, three of them by something else's
checksum. The unprotected one, `entryCount`, is advisory: nothing is read using
it, so a wrong value costs a few bloom-filter false positives rather than
correctness.

**Two conditions, both on the 1.4 reader.**
1. Bounds-check before trusting the offsets: `0 <= indexOffset` and
   `indexOffset + indexLength <= fileSize - 32`, so an absurd value is rejected
   cleanly instead of throwing from inside a buffer.
2. Check the magic and the version before believing any other footer field.

**Consistency.** This is the same argument as the WAL, where including the length
inside the checksum turned out to add nothing measurable, because a corrupt
length makes the decoder hash the wrong range anyway. Having admitted that there,
calling a footer checksum essential here would be arguing both sides.

**What would change this.** If the footer ever carries a field that a read
depends on, such as a bloom filter offset or a per-file key range, that field is
not advisory and the footer needs its own checksum.

## 2026-10-26 — Format costs, measured

The same pair, `user:42` -> `shabbir`, 14 bytes of information:

| | memtable | WAL | SSTable |
|---|---|---|---|
| cost | ~96 B | 25 B | ~17.3 B |
| overhead | ~7x | 79% | 24% |
| framing unit | a Java object | one record | one block |
| checksum unit | none | one record | one block |
| must survive | nothing | a power cut mid-write | being read for years |

In the memtable one entry is four separate Java objects (Node, key array, value
array, next array), each with a header and padded to 8 bytes. That is why
`SkipList.ENTRY_OVERHEAD_BYTES = 64` is described as an estimate in its own
comment: the real figure for small entries is nearer 80, and taller towers add a
reference per lane. Worth measuring properly at 1.9 rather than guessing again.

The pattern worth keeping: **framing is sized to the failure it defends against.**
The WAL can be torn mid-record, so it pays per record. An SSTable is never
modified once written, so it pays per block, with one 4-byte checksum shared
across roughly 240 entries. The memtable can be lost entirely without
consequence, so it pays nothing for durability and spends it all on pointers.


## 2026-12-14 — Milestone 1.4: the SSTable reader

**Built.** `SsTableReader` (open, validate, binary search the index, read one
block) and `Lookup`, a sealed result with three cases. 14 tests, 73 in total.

**Chose.**
- **Positional reads** (`channel.read(buffer, offset)`) over memory-mapping.
  Mapping is faster for random reads, but Java cannot unmap deterministically,
  and **on Windows a mapped file cannot be deleted** — which collides head-on
  with compaction in 1.7, whose job is deleting old SSTables. Also 2 GB per
  mapping and page faults that make benchmarks lie. Recorded in deferred.md with
  1.9 as the trigger, so it becomes a measured change rather than a guess.
- **A three-valued `Lookup`**: Found, Deleted, NotInThisFile. In 1.5 a read walks
  files newest to oldest and stops at the first answer. If Deleted and
  NotInThisFile were both null, the search would continue into older files and
  return data the user deleted. Exactly what tombstones exist to prevent.
- **Parse the index eagerly at open.** Rows are variable length, so they cannot
  be binary searched in place; an array of parsed rows can.
- **Validate before believing.** Magic, then version, then bounds on
  `indexOffset` and `indexLength`, then bounds on every index row's offset and
  length. The footer carries no checksum by the earlier decision, and these
  checks are the other half of that bargain.
- **lastKey is lazy.** The index holds each block's first key only, so the
  largest key needs the last block. Computing it at open cost a third read and
  made a corrupt block anywhere stop the file opening. Now it is read on first
  use and remembered, and open stays at two reads whatever the file's size.

**Two bugs the tests caught, both mine.**
- `lastKeyOf` ignored the kind byte, so after a tombstone it read the next
  entry's kind as a value length and walked off the end of the block. The
  tombstone test found it immediately, which is the argument for having written
  that test before the code.
- The corrupt-block test wrote only 100 keys, which fit in a single block, so the
  damage landed in the block `open` was reading for lastKey and failed in the
  wrong place. Now it writes 2,000 keys and damages a block that is not the last.

**Measured.** `aLookupReadsExactlyOneBlock` asserts the milestone's own question:
one block read per lookup, whatever the file's size, via a counter on the reader.

## 2026-12-14 — Re-ordered the plan: versioned keys, then Raft, transactions last

**Changed.** The build plan runs Phase 2 (MVCC, 7 milestones) before Phase 3
(Raft). The new order is:

```
1.5 - 1.9    finish the storage engine (size-tiered compaction only)
2.1, 2.2     versioned key encoding + timestamp oracle
3.1 - 3.10   Raft
later/never  2.3 - 2.7 transactions, Hermitage, Phase 4 sharding
```

**Why Raft moves up.** Raft needs *a* state machine that applies committed
operations in order, and the Phase 1 engine is one. MVCC is about concurrency
within a node; Raft is about agreement between nodes. They are orthogonal, and
the headline result of the whole project — zero linearizability violations under
injected partitions, verified by Maelstrom — does not depend on MVCC.

**Why 2.1 and 2.2 stay, and stay early.** They are about two sessions, and they
buy consistent scans: a reader picks a timestamp and sees a frozen view, instead
of a scan seeing writes that land while it runs. More importantly they change the
**key encoding**, and changing that after real data exists is a migration that
makes every SSTable unreadable. Same lesson as the kind byte and the varint
direction: formats are free before data exists and expensive after. Doing them
before Raft means the decision is never forced later.

**What we give up by deferring 2.3 - 2.7.** Multi-key atomic commits,
read-your-own-writes inside a transaction, conflict detection, and the Hermitage
isolation suite. That also removes one of the three things the build plan names
as proof the project was not copied from a tutorial. Accepted: what remains is a
replicated, crash-safe, linearizable key-value store, which is the core of what
etcd provides, and the bullet that carries the most weight.

**Honest naming.** Without transactions this is a key-value store, not a
transactional database. Claims should say so.

**Also agreed, on pace.** Interactive pages only on request, docs batched to the
end of a milestone, mutation tests on the riskiest invariants rather than
everything, one milestone per session with scope cut rather than time extended.
Understanding is not what gets traded away; the ceremony around it is.

---

## Milestone 1.5 — the engine: put, get, delete over log + memtable + files

**What we built.** `Engine`, the first thing in this repo that is a database
rather than a part of one. `put`, `get`, `delete`, a flush when the memtable
passes a byte threshold, and recovery on open. Plus `Memtable` and `StoredValue`,
and `SkipList` became generic in its value type.

**The invariant.** A read returns the newest version of a key — memtable first,
then SSTables newest to oldest — and a tombstone **stops** the search, so a
deleted key reads as absent even while older files still physically hold its
value.

### Decision 1: an explicit two-case value, not a sentinel

A memtable slot holds either a value or a tombstone. Rejected: a reserved byte
array (say, zero-length) meaning "deleted". Every bit pattern is a legal value, so
any sentinel is a value some user cannot store; and `null` already means "this key
is not in the memtable", which is a different answer that sends the read in the
opposite direction.

Chosen: `sealed interface StoredValue { Value(byte[]), Tombstone }`. The
compiler then checks every switch over it, which is how `SsTableWriter.flush`
cannot forget to write tombstones and `Engine.get` cannot forget to stop at one.

**Cost:** `SkipList` could no longer hard-code `byte[]` values, so it became
`SkipList<V>`. That also pushed byte accounting up into `Memtable`, where it
belongs — a sorted map has no business knowing what a flush threshold is.

**Java learned:** you cannot create an array of a generic type. Erasure removes
`<V>` at runtime; arrays check element types at runtime. `(Node<V>[]) new
Node[height]` with a suppressed warning is what `ArrayList` itself does.

### Decision 2: trim the log on flush

Chosen: after a flush, delete the log and start a new one. Rejected for now:
segmented logs (`wal-000001.log`, …) deleted individually.

**The ordering is the whole decision:**

```
1. write the SSTable to sstable-00000N.sst.tmp   (fsync, magic last)
2. rename it to sstable-00000N.sst               (atomic publish)
3. open a reader on it
4. delete the log, open a new one
5. fresh memtable
```

A crash between 1 and 4 leaves a log whose records are **already** in the
published file. Recovery replays them, they end up in a newer file later, and no
read changes: re-putting a value yields the same value, re-putting a tombstone
yields the same absence. **Replay is idempotent, so overlap is free.** Reverse the
order — log deleted, then a crash before the fsync — and the records exist
nowhere. Overlap is free; gaps are fatal.

**Not test-pinned, and said plainly:** no test here can crash between steps 1 and
4. `aCrashBetweenPublishingAndTrimmingReplaysWithoutHarm` reconstructs the state
such a crash would leave and proves recovery handles it, which is the reachable
half. The *ordering itself* rests on the argument above, not on a red bar. Pinning
it needs a fault-injection hook, which belongs with the torture tests in 1.9.

### Decision 3: publish by atomic rename

A table is written under `.tmp` and renamed. A rename within one directory is
atomic: the directory entry exists complete or not at all, so a reader can never
open a half-written table. `open()` deletes any `.tmp` it finds, since nothing
referenced those bytes and the records are still in the log.

The directory is fsynced after the rename, because the file's bytes and the
directory entry naming them are separate writes. On Windows that call fails —
Java cannot open a directory as a channel — and we swallow it. **Durability on
Windows is therefore weaker than on Linux by exactly that gap.** Recorded in
docs/deferred.md, not pretended away.

### Decision 4: close() does not flush

So that a clean shutdown and a `kill -9` take the identical path. Flushing on
close would mean the recovery path only ever runs after accidents.

### The byte estimate, corrected

`ENTRY_OVERHEAD_BYTES` was 64 in `SkipList`. That was an underestimate before the
`StoredValue` wrapper existed and is worse after it. Recomputed, with compressed
oops: node 24, key array header 16, value array header 16, pointer tower ~24,
wrapper 16, padding slop ~16 → **112**, and charged to tombstones too even though
they carry no value array. Deliberately rounded up: overestimating flushes
slightly early, underestimating overruns the heap. Still an estimate; the
threshold only has to be roughly right.

### Mutation testing

Three mutations, all caught:

| mutation | caught by |
| --- | --- |
| `Lookup.Deleted` no longer stops the search | the gate test, and the random oracle |
| a replayed delete removes the key instead of storing a tombstone | 11 tests |
| flush silently drops tombstones | the gate test and 2 others |

The gate test —
`deletedKeysStayDeletedWhileOlderFilesStillHoldThem` — catches all three on its
own. It flushes `k=v`, deletes `k`, flushes again, asserts the engine reports
absent, then **opens the older file directly and proves the value is still
physically there**. That is the shape of the whole milestone: correctness by
shadowing, not by erasure.

96 tests, up from 73.

### Still open, carried from 1.3

The block-sealing policy remains not test-pinned: four mutations of it reported
"nothing failed", which is still believed to be Gradle staleness rather than weak
tests. The mutation runner now uses `--rerun-tasks` and parses the XML results
rather than the console text, so the next attempt should be trustworthy.

---

## Milestone 1.6 — bloom filters, and a bug that got past its own test

**What we built.** A bloom filter per SSTable, stored inside the file between the
data blocks and the index, loaded into RAM at `open`, consulted before the index
on every lookup. An absent key now costs zero disk reads instead of one per file.
Format version 1 -> 2, footer 32 -> 44 bytes.

**The invariant.** A key that was added always answers "maybe". False positives
are possible and cost one wasted block read; false negatives are impossible,
because bits are only ever set, never cleared. That one-sidedness is the whole
reason this is safe in a database — a false negative would skip a file holding a
tombstone and resurrect deleted data.

### Decision 1: the filter lives inside the SSTable file

Chosen over a sidecar `.bloom` file. One file cannot desync from itself, and
keeping two files in step across every crash, rename and future compaction is a
crash-consistency problem we would have been inventing for ourselves. The cost is
a format version bump, which is free today and expensive once real data exists —
the same lesson already paid for with the kind byte and the varint direction.

The footer grew `filterOffset` and `filterLength`, 44 bytes total. Worth noting:
`version` sits immediately before `magic`, so it is always at `fileSize - 12`
whatever the footer's size. A future reader could therefore read the version first
and then choose how many footer bytes to parse. This build does not — with no
version 1 files in existence there is nothing to be compatible with.

### Decision 2: the hash, and getting it wrong

Chosen: CRC32C, because it is in the JDK, is a single CPU instruction, and is
already used here for checksums. Rejected: writing Murmur3 by hand.

The first implementation ran CRC32C twice — once over the key, once over
`SALT || key` — and packed the results into a 64-bit value, with Kirsch and
Mitzenmacher double hashing deriving the k positions as `h1 + i*h2`.

**It was wrong, and the test blessed it.** CRC is linear, so prepending fixed
bytes leaves the key-dependent part of the result unchanged. That made
`high XOR low` a *constant* for any given key length: exactly one distinct value
across 20,000 random keys at every length tried. Double hashing was using the same
32 bits twice.

Measured cost of that mistake:

| keys | today's fix | the shipped bug |
| --- | --- | --- |
| 100k, variable-length text | 0.78% | 0.625% |
| 100k, fixed-width 8-byte binary | 0.80% | 1.47% |
| 104,852 (bitCount lands on 2^20), 8-byte binary | 1.03% | **33.26%** |

The last row is the one that matters. `bitCount` is `ceil(10n/64)*64`, and when it
lands exactly on a power of two, `floorMod` keeps only the low bits; with dependent
halves the probes collapse onto a handful of positions. **Nothing chooses n** — it
is however many entries a memtable flush happens to contain. A filter answering
"maybe" a third of the time is worse than no filter, because you pay the hash *and*
the disk read.

**But that 33.26% needs a caveat, found by two of my own measurements disagreeing.**
A first version of the cliff test probed 104,852 consecutive absent keys and
measured **0.76%** with the same broken hash, at the same n, while the standalone
experiment probing 200,000 measured 33.26%. Neither was wrong. With the broken
hash the bit positions depend on the low bits of the key, so **the error rate is
not a rate** — each numeric range of absent keys behaves completely differently,
and any single range is unrepresentative. 0.76% and 33% are both true, of different
questions.

That is a worse property than a high rate. A high rate is at least predictable;
this is a filter whose usefulness depends on which keys you happen to ask about.
The test therefore probes ten disjoint ranges and asserts the **worst** of them.
As first written — one range — it passed with the broken hash and proved nothing,
which is the second time in this milestone a test of mine has done that.

**Fixed** by replacing both CRC passes with one CRC32C plus the splitmix64
finalizer: three multiply-and-xor-shift lines that make every output bit depend on
every input bit. Measured at parity with a SHA-256 control on every distribution
tried, at every key count tried, on and off the cliff — and it is *faster* than the
code it replaced, because it runs one CRC pass instead of two.

### How the bug was found, and why not by me

Two subagents were given opposing briefs — one to defend CRC32C, one to break it —
and both were required to run real experiments and report numbers that damaged
their own case. The agent assigned to *defend* it found the root cause. They then
disagreed about the fix, and both were partly wrong: the attacker claimed no salt
placement could help (appending it does fix the rate), the defender claimed the job
was done by moving the salt (it does not address the 32-bit entropy floor). Every
number above was re-measured here before being believed or acted on.

### The honest record

I reported **0.625%** as evidence the hash was fine. It was evidence of the defect.
Two errors compounded:

1. **0.625% is below the 0.819% theoretical rate, and I read that as good.** Theory
   is a bound you approach, not beat. A result better than theory is a symptom.
2. **Every key in the test was variable-length text** — the single family where the
   length-dependent XOR constant accidentally decorrelates the halves. The correct
   implementation measures 0.841% on those same keys. The test was sampling the one
   favourable case and I generalised from it.

The lesson is not "measure more". I did measure. It is that **a measurement needs a
predicted value to be checked against**, and a result that beats the prediction
deserves more suspicion than one that misses it.

Also corrected: the comment over `h2 |= 1` claimed the filter "would silently get
worse" without it. A mutation removed the line and nothing failed, so it was
measured: with the fixed hash it makes no difference at all — 0.75% to 0.87% with
and without, at 100k, at 1M, and at a power-of-two bit count. The line stays
because it is free and conventional. It is a tuning habit, not an invariant, and
the comment now says so. "Bugs live here" is for crash and concurrency hazards,
not for tuning constants.

### What the tests now pin

The old test suite passed completely with the broken hash. Three tests were added
that do not — verified by mutating `hash64` back to the broken version and
confirming all three go red:

- `theTwoHalvesOfTheHashAreIndependent` — tests the **mechanism**, not a rate:
  `high XOR low` must take many distinct values. Fails instantly on the old hash.
  This is the test that should have existed first.
- `theRateHoldsForFixedWidthBinaryKeys` — ids, timestamps, composite keys. 1.47%
  on the old hash against a 1% bar.
- `theRateHoldsWhenTheBitCountLandsOnAPowerOfTwo` — pinned at n = 104,852, probing
  ten disjoint ranges and asserting the worst. The single-range version of this
  test passed with the broken hash; see the caveat above.

The main rate threshold also went from 3% to 1%. The old bar was loose enough to
pass everything above it.

### Deferred, with triggers

Two weaknesses remain and are recorded in `docs/deferred.md` rather than papered
over: the hash still carries only 32 bits of entropy (481 collisions per 2M random
keys, worth 0.02 points of FPR, matters above ~10M keys in one file), and CRC32C's
linearity means collisions can be *constructed* — XORing `f1 76 ec 05 01` into any
key leaves the hash unchanged, verified 20000/20000. Neither is fixable by salt
placement or mixing; both need a different hash family. Neither is live for a
single-tenant database, and neither can cause a wrong answer — only wasted reads.

114 tests, up from 96.
