# Ironclad

A distributed key-value database in Java, built from the storage engine up, with
no database libraries. The goal is a store that keeps its promises while you
attack it: kill the leader, sever the network, restart nodes at random, and it
should lose nothing it ever acknowledged and never show a client an impossible
result.

**Status: in progress.** The storage engine is being built first. Nothing here is
production software; it is a learning project with production discipline.

```
   Layer 4   Sharding      many Raft groups                      not planned
   Layer 3   Raft          five machines agree on one truth      next
   Layer 2   versioned keys, so a reader sees a frozen snapshot  works, one thread
   Layer 1   Storage       survives kill -9                      works, one thread
```

Transactions and the Hermitage isolation suite are deliberately deferred: Raft
needs a state machine, not MVCC, and the headline result does not depend on them.
Versioned keys came first anyway, because changing the key encoding later would
have made every file on disk unreadable.

## What works today

- **Versioned keys** — nothing is overwritten. Every put and delete gets the next number
  and is stored beside the versions before it, sorted by user key and then newest first.
  `get(key, version)` jumps to where that version would sit and takes the first entry
  there, if it still belongs to the same key, so any past version can be read. A random
  test checks this against a complete history through flushes, merges and restarts, and
  the crash test checks that old versions survive being killed. Old versions are not
  cleaned up yet, so disk use grows with every overwrite.
- **Crash testing** — a separate process writes to the engine and is killed, at random
  moments and at six exact points between file operations, such as after a new file is
  published but before the log is deleted. After every kill the database must hold
  exactly the writes it acknowledged, or those and one more, and must still answer
  correctly as of an older version. This proves survival of a
  **process** crash. It cannot prove survival of a power cut: bytes handed to the
  operating system outlive the process whether or not they were fsynced.
- **Range scans** — `scan(from, to)` returns every live key in the range, in order,
  merged across the memtable and every file. It seeks straight to `from` with a
  binary search over each file's index, stops at `to`, and holds one entry per
  source in memory, so a scan never needs the range to fit in RAM. A scan reads as of
  one version, so writes made while it runs do not change what it returns. A compaction
  still ends it, with a clear error, because it deletes files the scan is reading.
- **Write amplification: about 5.6x** — after 66 flushes of unique keys, 5.6 bytes had
  reached the disk per byte written: 1.2 for the log, 1.1 for the flush and 3.3 for
  merging. Merging everything on every flush would have copied each byte over 30 times.
  This is a count, not a timing, so a test holds it there.
- **Compaction** — files of similar size are merged into one, so a lookup has fewer
  files to ask. Every version and every tombstone is kept, because dropping a tombstone
  while an older value is still there would bring the deleted key back. Size-tiered, over a run of files **contiguous in age** — which is
  a correctness requirement, not tidiness, and the merged file takes its oldest
  input's name so a crash mid-merge cannot produce a stale read.
- **Bloom filters** — a bitmap per file that answers "definitely not here" or
  "maybe", so a lookup for an absent key skips the file with **no disk read at
  all**. It can only err by saying "maybe" about a key that is absent, which wastes
  one read and still returns the right answer; a false negative is structurally
  impossible, because bits are only ever set. The first hash shipped with a real
  bug and the test blessed it: CRC32C is linear, so salting the front of the key
  gave two hashes that always differed by the same constant.
- **The engine** — `put`, `get` and `delete` over the log, the memtable and a
  stack of immutable files. A read checks the memtable, then the files newest to
  oldest, and **a tombstone stops the search**, so a deleted key reads as absent
  while older files still physically hold its value. A flush publishes a new file
  by atomic rename and only then drops the log, because replaying records that are
  already in a file changes no answer while losing them changes everything.
- **Skip-list memtable** — written by hand rather than using
  `ConcurrentSkipListMap`, then benchmarked against it with JMH. It loses,
  because our node holds its tower in a separate array, so every hop costs two dereferences instead of one.
- **Write-ahead log** — records framed with a length and a CRC32C, `fsync` before
  any write is acknowledged, and recovery that replays the longest intact prefix
  and truncates whatever a crash left behind. A torn tail is told apart from
  corruption, because they mean different things.
- **SSTable writer** — a hand-designed immutable file format: ~4 KB data blocks,
  a checksum per block, a sparse index of one row per block, and a 44-byte footer
  whose magic bytes are written last, so their presence proves the file is
  complete.
- **Maelstrom client** — the node speaks Jepsen's
  [Maelstrom](https://github.com/jepsen-io/maelstrom) protocol over stdin and
  stdout. The `echo` workload passes, which is what proves Java, Gradle, WSL and
  Maelstrom work together before Raft depends on it.

207 tests, run on every push. Several of them have been mutation-checked by deliberately breaking the code to confirm the
tests notice.

## The file formats

The same pair, `user:42` → `shabbir`, 14 bytes of information:

| | memtable | write-ahead log | SSTable |
|---|---|---|---|
| costs | ~150 B | 33 B | ~26.5 B |
| framing unit | a Java object | one record | one ~4 KB block |
| checksum unit | none | one record | one block |
| must survive | nothing | a power cut mid-write | being read for years |

Framing is sized to the failure it defends against. The log can be torn
mid-record, so it pays per record. An SSTable is never modified once written, so
one checksum covers roughly 160 entries. The memtable can be lost entirely
without consequence, so it pays nothing for durability and spends it all on
pointers.

```
SSTable:  [ data block ][ data block ] … [ bloom filter ][ index block ][ footer : 44 B ]
block:    [ entry ][ entry ] … [ crc32c : 4 ]
entry:    [ kind : 1 ][ keyLen : varint ][ key ][ version : 8 ][ valueLen : varint ][ value ]
filter:   [ bitCount : 4 ][ hashCount : 1 ][ bits ][ crc32c : 4 ]
index:    [ maxVersion : 8 ][ row per block ] … [ crc32c : 4 ]
row:      [ keyLen : varint ][ last key ][ version : 8 ][ offset : 8 ][ length : 4 ]
footer:   [ indexOffset : 8 ][ indexLength : 4 ][ filterOffset : 8 ][ filterLength : 4 ]
          [ entryCount : 8 ][ version : 4 ][ magic : 8 ]
```

Opening a file of any size costs three small reads — footer, index, filter — all of
which then stay in RAM. After that a present key costs **one block read**, and an
absent one usually costs **none**.

## The read path

```
get("user:42", as of version 90)
  memtable           Value -> return it | Tombstone -> absent | nothing that old -> keep going
  sstable-000007     newest file
  sstable-000006       Found         -> return it
  sstable-000005       Deleted       -> absent.  STOP: do not read older files
  sstable-000001       NotInThisFile -> keep going
                     out of files    -> absent
```

Each file is asked only after its bloom filter says "maybe", so most of those steps
cost nothing. Deletes work by shadowing, not by erasure: the old value is still on
the disk, and a read as of an older version can still reach it. That is forced by the
format — an SSTable is immutable, so a delete has nowhere to go but a newer file.

## Running it

```bash
./gradlew test          # 207 tests
./gradlew test --tests '*CrashTest*' -Pkills=100   # a longer crash run
./gradlew jmh           # benchmarks: -Pbench=<regex> to narrow the run
./gradlew installDist   # builds build/install/ironclad/bin/ironclad
```

The Maelstrom harness is a Unix program, so on Windows it runs under WSL2 while
the code is built natively:

```bash
~/maelstrom/maelstrom test -w echo \
  --bin /mnt/c/path/to/ironclad/build/install/ironclad/bin/ironclad \
  --node-count 1 --time-limit 5
```

**Requirements:** JDK 21+. For Maelstrom: WSL2 with a JDK, graphviz and gnuplot.

## Built on

Java 21, Gradle, JUnit 5, AssertJ, JMH, Jackson for the Maelstrom protocol, and
nothing else. No Guava, no Netty, no embedded database. The parts you would
normally reach for a library to get are the parts worth building.
