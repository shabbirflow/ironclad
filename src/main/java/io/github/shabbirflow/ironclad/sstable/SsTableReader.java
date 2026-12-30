package io.github.shabbirflow.ironclad.sstable;

import io.github.shabbirflow.ironclad.bytes.Varints;
import io.github.shabbirflow.ironclad.storage.EntryCursor;
import io.github.shabbirflow.ironclad.storage.VersionedKey;

import java.io.Closeable;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * IN ONE LINE: finds one key as of a version in an SSTable by reading the footer, the
 * index, and at most one block.
 *
 * Invariant: a lookup returns the newest version the writer wrote for that key that is
 * not above the one asked for, or says there is none in this file, and never reads a byte outside the file or trusts a block
 * whose checksum does not match.
 *
 * Everything here treats the file as untrusted input. Every offset we act on came
 * out of the file itself, so a corrupt one is a number we are about to seek to.
 */
public final class SsTableReader implements Closeable {

    /** One parsed index row: which block, where it is, how long it is. */
    private record IndexRow(VersionedKey lastKey, long offset, int length) {}

    private final FileChannel channel;

    /** Kept so compaction can name, replace and delete this file. */
    private final Path path;

    private final long fileBytes;

    /** Parsed once at open. Rows are variable length, so they cannot be searched in place. */
    private final IndexRow[] index;

    /** Parsed once at open and held in RAM: answers "definitely not here" for free. */
    private final BloomFilter filter;

    private final long entryCount;

    /** The highest version in the file: on a restart, numbering carries on above it. */
    private final long maxVersion;

    /** Counts block reads, so a test can prove a lookup costs at most one. */
    private long blockReads;

    /** Counts lookups the filter answered alone, so a test can prove it is working. */
    private long filterRejections;

    private SsTableReader(FileChannel channel, Path path, long fileBytes, Index index,
                          BloomFilter filter, long entryCount) {
        this.channel = channel;
        this.path = path;
        this.fileBytes = fileBytes;
        this.index = index.rows();
        this.maxVersion = index.maxVersion();
        this.filter = filter;
        this.entryCount = entryCount;
    }

    /**
     * Opens a file and validates it far enough to trust its offsets. Two small
     * reads: the footer, then the index.
     */
    public static SsTableReader open(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            long fileBytes = channel.size();

            // Below the footer size it cannot be an SSTable at all; without this
            // the footer read would be reading other files' business.
            if (fileBytes < SsTableFormat.FOOTER_BYTES) {
                throw new IOException(path + " is too small to be an SSTable: " + fileBytes + " bytes");
            }

            // The footer is always the last 44 bytes, which is the one thing a
            // reader can know without knowing anything else.
            ByteBuffer footer = readAt(channel, fileBytes - SsTableFormat.FOOTER_BYTES,
                    SsTableFormat.FOOTER_BYTES);
            long indexOffset = footer.getLong();
            int indexLength = footer.getInt();
            long filterOffset = footer.getLong();
            int filterLength = footer.getInt();
            long entryCount = footer.getLong();
            int version = footer.getInt();
            byte[] magic = new byte[SsTableFormat.MAGIC.length];
            footer.get(magic);

            // Magic first: it says both "this is ours" and "the writer reached the
            // end", since it is the last thing written.
            if (!Arrays.equals(magic, SsTableFormat.MAGIC)) {
                throw new IOException(path + " is not an SSTable, or the write never finished");
            }
            // Version next, so an unknown layout is refused rather than misparsed.
            if (version != SsTableFormat.VERSION) {
                throw new IOException(path + " is format version " + version
                        + ", this build understands " + SsTableFormat.VERSION);
            }

            // Bounds before belief. The footer carries no checksum, so these two
            // checks are what stop a corrupt offset becoming a wild read.
            long indexEnd = fileBytes - SsTableFormat.FOOTER_BYTES;
            if (indexOffset < 0 || indexLength < Long.BYTES + SsTableFormat.CHECKSUM_BYTES
                    || indexOffset + indexLength > indexEnd) {
                throw new IOException(path + " has an impossible index: offset " + indexOffset
                        + ", length " + indexLength + ", in a file of " + fileBytes + " bytes");
            }

            // The filter lives between the data and the index, so its end must not
            // run into the index. Same rule as above: bounds before belief.
            if (filterOffset < 0 || filterLength <= SsTableFormat.CHECKSUM_BYTES
                    || filterOffset + filterLength > indexOffset) {
                throw new IOException(path + " has an impossible bloom filter: offset " + filterOffset
                        + ", length " + filterLength + ", with the index at " + indexOffset);
            }

            Index index = readIndex(channel, path, indexOffset, indexLength);
            BloomFilter filter = BloomFilter.parse(
                    readAt(channel, filterOffset, filterLength), path + " bloom filter");

            // Three reads to open, whatever the file's size: footer, index, filter.
            // All three then live in RAM for as long as the reader is open, so a
            // lookup costs at most one more.
            return new SsTableReader(channel, path, fileBytes, index, filter, entryCount);
        } catch (IOException | RuntimeException e) {
            channel.close();        // do not leak a handle when open fails
            throw e;
        }
    }

    /** What the index block holds once parsed. */
    private record Index(long maxVersion, IndexRow[] rows) {}

    /** Reads and verifies the index block, then parses its rows into an array. */
    private static Index readIndex(FileChannel channel, Path path,
                                   long indexOffset, int indexLength)
            throws IOException {
        ByteBuffer buffer = readAt(channel, indexOffset, indexLength);
        verifyChecksum(buffer, indexLength, path + " index");      // also hides the crc from the loop below

        try {
            long maxVersion = buffer.getLong();
            List<IndexRow> rows = new ArrayList<>();               // rows vary in size, so count as we go
            while (buffer.hasRemaining()) {
                VersionedKey lastKey = VersionedKey.readFrom(buffer);
                long offset = buffer.getLong();
                int length = buffer.getInt();

                // A block must live in the data region, before the index starts.
                if (offset < 0 || length <= SsTableFormat.CHECKSUM_BYTES || offset + length > indexOffset) {
                    throw new IOException(path + " index row " + rows.size()
                            + " points outside the data: offset " + offset + ", length " + length);
                }
                rows.add(new IndexRow(lastKey, offset, length));
            }
            return new Index(maxVersion, rows.toArray(new IndexRow[0]));
        } catch (IllegalArgumentException | BufferUnderflowException impossible) {
            // The checksum passed, so the disk did not lie: the writer and reader disagree.
            throw new IOException(path + " has an unreadable index", impossible);
        }
    }

    /**
     * The newest version of this key not above asOf: its value, a tombstone, or
     * nothing. At most one block read.
     */
    public Lookup get(byte[] userKey, long asOf) throws IOException {
        // The filter first, because a definite "no" here costs ZERO disk reads. It is
        // asked about the plain key: ask about alice @4 when only alice @3 was written and
        // it would say "definitely not here", which is wrong.
        if (!filter.mightContain(userKey)) {
            filterRejections++;
            return Lookup.NOT_IN_THIS_FILE;
        }

        VersionedKey target = new VersionedKey(userKey, asOf);
        int row = blockFor(target);
        // Every entry in the file sorts before the target. True of an empty file too.
        if (row == index.length) {
            return Lookup.NOT_IN_THIS_FILE;
        }

        ByteBuffer block = readBlock(index[row]);
        while (block.hasRemaining()) {
            byte kind = block.get();
            VersionedKey candidate = VersionedKey.readFrom(block);

            // Still before the target: a smaller key, or a version too new for this reader.
            if (candidate.compareTo(target) < 0) {
                skipValueFor(kind, block);
                continue;
            }
            // The first entry at or after the target decides everything. Bugs live here:
            // if it belongs to another key, this file has no version old enough. That is
            // "not here", NOT "deleted": an older file may still hold one.
            if (!candidate.hasSameUserKey(target)) {
                return Lookup.NOT_IN_THIS_FILE;
            }
            if (kind == SsTableFormat.KIND_TOMBSTONE) {
                return Lookup.DELETED;
            }
            byte[] value = new byte[Varints.get(block)];
            block.get(value);
            return new Lookup.Found(value);
        }
        // The index said this block reaches the target. If it does not, the two disagree,
        // and guessing "not here" could hide a value that exists.
        throw new IOException(path + ": block at " + index[row].offset() + " ends before its index row says");
    }

    /**
     * The first row whose last key is at or after the target: the one block that holds
     * the first entry at or after it. index.length when every entry comes before.
     */
    private int blockFor(VersionedKey target) {
        int low = 0;
        int high = index.length;                    // one past the end means "no such block"
        while (low < high) {
            int mid = (low + high) >>> 1;           // >>> avoids overflow on huge indexes
            if (index[mid].lastKey().compareTo(target) < 0) {
                low = mid + 1;                      // this block ends too early; look later
            } else {
                high = mid;                         // reaches far enough; maybe an earlier one does too
            }
        }
        return low;
    }

    /** Reads one block and verifies it before a single byte is believed. */
    private ByteBuffer readBlock(IndexRow row) throws IOException {
        ByteBuffer block = readAt(channel, row.offset(), row.length());
        verifyChecksum(block, row.length(), "block at " + row.offset());
        blockReads++;
        block.position(0);
        return block;
    }

    // ---- small helpers over the entry layout ----

    /** Steps over a value, or over nothing at all when this is a tombstone. */
    private static void skipValueFor(byte kind, ByteBuffer block) {
        if (kind == SsTableFormat.KIND_TOMBSTONE) {
            return;                                  // a tombstone stops after the key
        }
        int valueLength = Varints.get(block);
        block.position(block.position() + valueLength);
    }

    // ---- reading and verifying ----

    /** Positional read: no shared file cursor, so it is safe to call concurrently. */
    private static ByteBuffer readAt(FileChannel channel, long offset, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        // read() may return fewer bytes than asked for; keep going until it is full.
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) {
                throw new IOException("file ended early while reading " + length
                        + " bytes at " + offset);
            }
        }
        return buffer.flip();
    }

    /** Recomputes the checksum over the body and compares it with the stored one. */
    private static void verifyChecksum(ByteBuffer buffer, int length, String what) throws IOException {
        int bodyLength = length - SsTableFormat.CHECKSUM_BYTES;
        CRC32C crc = new CRC32C();
        crc.update(buffer.array(), 0, bodyLength);
        int stored = buffer.getInt(bodyLength);
        if ((int) crc.getValue() != stored) {
            throw new IOException(what + ": checksum mismatch, the bytes on disk are not what was written");
        }
        buffer.position(0).limit(bodyLength);        // hide the checksum from callers
    }

    // ---- what the engine asks about a file without reading it ----

    public long entryCount() {
        return entryCount;
    }

    /** The highest version in this file, or 0 when it is empty. */
    public long maxVersion() {
        return maxVersion;
    }

    /** Smallest user key, or null for an empty file. Reads the first block to find out. */
    public byte[] firstKey() throws IOException {
        Cursor first = cursor();
        return first.hasEntry() ? first.key().userKey() : null;
    }

    /** Largest user key, free from the index. Null for an empty file. */
    public byte[] lastKey() {
        return index.length == 0 ? null : index[index.length - 1].lastKey().userKey();
    }

    public int blockCount() {
        return index.length;
    }

    public long fileBytes() {
        return fileBytes;
    }

    public Path path() {
        return path;
    }

    /**
     * A sequential walk over every entry in the file, in key order. Compaction
     * merges several of these; milestone 1.8's range scans will use the same thing.
     *
     * Not an Iterator: reading touches the disk, so every step can throw IOException,
     * which Iterator.next() is not allowed to do. A cursor with an explicit advance()
     * keeps the checked exception where it belongs instead of wrapping it.
     */
    public Cursor cursor() throws IOException {
        return new Cursor(null);
    }

    /**
     * A cursor positioned on the newest version of the first user key >= from, or
     * exhausted if no such key exists. A null from starts at the beginning of the file.
     *
     * Taking from here rather than offering a separate seek() is not cosmetic: the
     * constructor reads a block, so seeking afterwards would read block 0, discard
     * it, and then read the block actually wanted.
     */
    public Cursor cursor(byte[] from) throws IOException {
        return new Cursor(from);
    }

    public final class Cursor implements EntryCursor {   // one of the merge's two kinds of source

        private int row = -1;              // which block we are inside
        private ByteBuffer block;
        private int entriesEnd;            // where this block's entries stop, before its crc

        private VersionedKey key;          // null once the file is exhausted
        private byte kind;
        private byte[] value;              // null for a tombstone

        private Cursor(byte[] from) throws IOException {
            if (from == null) {
                advance();                 // start positioned on the first entry
                return;
            }
            // LATEST sorts before every real version of from, so none of them is skipped.
            VersionedKey target = new VersionedKey(from, VersionedKey.LATEST);
            // Binary search picks the one block holding the first entry at or after the
            // target. The -1 is because advance() steps onto row + 1.
            row = blockFor(target) - 1;
            advance();
            // Inside a block there is no offset table, so the entry can only be reached
            // by parsing forward.
            while (hasEntry() && key.compareTo(target) < 0) {
                advance();
            }
        }

        /** False once the file is exhausted. */
        @Override
        public boolean hasEntry() {
            return key != null;
        }

        @Override
        public VersionedKey key() {
            return key;
        }

        @Override
        public boolean isTombstone() {
            return kind == SsTableFormat.KIND_TOMBSTONE;
        }

        /** The value, or null when this entry is a tombstone. */
        @Override
        public byte[] value() {
            return value;
        }

        /**
         * Moves to the next entry, crossing into the next block when this one runs
         * out. One block read per block, so a full scan of the file costs exactly
         * blockCount reads however many entries it holds.
         */
        @Override
        public void advance() throws IOException {
            // A while, not an if: it has to keep walking if a block were ever empty,
            // and it is also what moves onto the first block at construction.
            while (block == null || block.position() >= entriesEnd) {
                row++;
                if (row >= index.length) {
                    key = null;            // exhausted; hasEntry() now false
                    value = null;
                    block = null;
                    return;
                }
                block = readBlock(index[row]);
                entriesEnd = index[row].length() - SsTableFormat.CHECKSUM_BYTES;
            }

            kind = block.get();
            key = VersionedKey.readFrom(block);
            // A tombstone has no value section at all, so there is nothing to read.
            value = isTombstone() ? null : new byte[Varints.get(block)];
            if (value != null) {
                block.get(value);
            }
        }
    }

    /** How many lookups the filter settled without touching the disk. */
    public long filterRejections() {
        return filterRejections;
    }

    public BloomFilter filter() {
        return filter;
    }

    /** How many blocks have been read since opening: at most one per lookup, by design. */
    public long blockReads() {
        return blockReads;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
