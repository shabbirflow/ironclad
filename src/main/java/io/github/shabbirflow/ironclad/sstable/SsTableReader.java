package io.github.shabbirflow.ironclad.sstable;

import io.github.shabbirflow.ironclad.bytes.Varints;
import io.github.shabbirflow.ironclad.storage.EntryCursor;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * IN ONE LINE: finds one key in an SSTable by reading the footer, the index, and
 * exactly one block.
 *
 * Invariant: a lookup returns what the writer wrote for that key, or says the key
 * is not in this file, and never reads a byte outside the file or trusts a block
 * whose checksum does not match.
 *
 * Everything here treats the file as untrusted input. Every offset we act on came
 * out of the file itself, so a corrupt one is a number we are about to seek to.
 */
public final class SsTableReader implements Closeable {

    /** One parsed index row: which block, where it is, how long it is. */
    private record IndexRow(byte[] firstKey, long offset, int length) {}

    private final FileChannel channel;

    /** Kept so compaction can name, replace and delete this file. */
    private final Path path;

    private final long fileBytes;

    /** Parsed once at open. Rows are variable length, so they cannot be searched in place. */
    private final IndexRow[] index;

    /** Parsed once at open and held in RAM: answers "definitely not here" for free. */
    private final BloomFilter filter;

    private final long entryCount;

    /** Computed on demand: the index only holds each block's FIRST key. */
    private byte[] lastKey;

    /** Counts block reads, so a test can prove a lookup costs exactly one. */
    private long blockReads;

    /** Counts lookups the filter answered alone, so a test can prove it is working. */
    private long filterRejections;

    private SsTableReader(FileChannel channel, Path path, long fileBytes, IndexRow[] index,
                          BloomFilter filter, long entryCount) {
        this.channel = channel;
        this.path = path;
        this.fileBytes = fileBytes;
        this.index = index;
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
            if (indexOffset < 0 || indexLength < SsTableFormat.CHECKSUM_BYTES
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

            IndexRow[] index = readIndex(channel, path, indexOffset, indexLength, indexEnd);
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

    /** Reads and verifies the index block, then parses its rows into an array. */
    private static IndexRow[] readIndex(FileChannel channel, Path path,
                                        long indexOffset, int indexLength, long indexEnd)
            throws IOException {
        ByteBuffer buffer = readAt(channel, indexOffset, indexLength);
        verifyChecksum(buffer, indexLength, path + " index");

        // The checksum sits in the last four bytes, so rows stop before it.
        int rowsEnd = indexLength - SsTableFormat.CHECKSUM_BYTES;
        IndexRow[] rows = new IndexRow[countRows(buffer, rowsEnd)];

        buffer.position(0);
        for (int i = 0; i < rows.length; i++) {
            byte[] firstKey = new byte[Varints.get(buffer)];
            buffer.get(firstKey);
            long offset = buffer.getLong();
            int length = buffer.getInt();

            // A block must live in the data region, before the index starts.
            if (offset < 0 || length <= SsTableFormat.CHECKSUM_BYTES || offset + length > indexOffset) {
                throw new IOException(path + " index row " + i + " points outside the data: offset "
                        + offset + ", length " + length);
            }
            rows[i] = new IndexRow(firstKey, offset, length);
        }
        return rows;
    }

    /** A first pass purely to size the array, since rows are variable length. */
    private static int countRows(ByteBuffer buffer, int rowsEnd) throws IOException {
        int rows = 0;
        buffer.position(0);
        while (buffer.position() < rowsEnd) {
            int keyLength = Varints.get(buffer);
            // A negative length means the bytes are not a varint; a huge one means
            // the row claims more than the index block holds.
            if (keyLength < 0 || buffer.position() + keyLength + 12 > rowsEnd) {
                throw new IOException("index row " + rows + " has an impossible key length: " + keyLength);
            }
            buffer.position(buffer.position() + keyLength + 12);   // key + offset(8) + length(4)
            rows++;
        }
        return rows;
    }

    /**
     * Walks the last block to its final entry, which is the largest key in the
     * file. Not counted as a lookup read, since it answers about the file rather
     * than about a key.
     */
    private byte[] computeLastKey() throws IOException {
        IndexRow row = index[index.length - 1];
        ByteBuffer block = readAt(channel, row.offset(), row.length());
        verifyChecksum(block, row.length(), "block at " + row.offset());

        int entriesEnd = row.length() - SsTableFormat.CHECKSUM_BYTES;
        byte[] key = null;
        while (block.position() < entriesEnd) {
            byte kind = block.get();                 // kind decides whether a value follows
            key = new byte[Varints.get(block)];
            block.get(key);                          // keep overwriting; the last one wins
            skipValueFor(kind, block);               // a tombstone has nothing to skip
        }
        return key;
    }

    /**
     * The value for this key, a tombstone, or nothing. One block read at most.
     */
    public Lookup get(byte[] key) throws IOException {
        // The filter first, because a definite "no" here costs ZERO disk reads.
        // It can only err by saying "maybe" about a key that is absent, which
        // wastes one block read and still returns the right answer. It can never
        // say "no" about a key that is present — see BloomFilter's invariant.
        if (!filter.mightContain(key)) {
            filterRejections++;
            return Lookup.NOT_IN_THIS_FILE;
        }

        // An empty file answers for nothing. Also guards the binary search below.
        if (index.length == 0) {
            return Lookup.NOT_IN_THIS_FILE;
        }

        int row = blockFor(key);
        // Before the first key in the file, so no block could hold it.
        if (row < 0) {
            return Lookup.NOT_IN_THIS_FILE;
        }

        ByteBuffer block = readBlock(index[row]);
        int entriesEnd = index[row].length() - SsTableFormat.CHECKSUM_BYTES;

        // Entries are sorted, so scanning stops as soon as we pass the key.
        while (block.position() < entriesEnd) {
            byte kind = block.get();
            byte[] candidate = new byte[Varints.get(block)];
            block.get(candidate);

            int comparison = Arrays.compareUnsigned(candidate, key);
            if (comparison > 0) {
                return Lookup.NOT_IN_THIS_FILE;     // past where it would have been
            }
            if (comparison == 0) {
                // The one distinction the whole engine depends on.
                if (kind == SsTableFormat.KIND_TOMBSTONE) {
                    return Lookup.DELETED;
                }
                byte[] value = new byte[Varints.get(block)];
                block.get(value);
                return new Lookup.Found(value);
            }
            skipValueFor(kind, block);              // not this one, step over it
        }
        return Lookup.NOT_IN_THIS_FILE;             // ran off the end of the block
    }

    /**
     * The last row whose first key is less than or equal to the target: the only
     * block that could hold it. Plain binary search over the parsed rows.
     */
    private int blockFor(byte[] key) {
        int low = 0;
        int high = index.length - 1;
        int found = -1;
        while (low <= high) {
            int mid = (low + high) >>> 1;           // >>> avoids overflow on huge indexes
            if (Arrays.compareUnsigned(index[mid].firstKey(), key) <= 0) {
                found = mid;                        // candidate; look for a later one
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return found;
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

    /** Smallest key, free from the index. Null for an empty file. */
    public byte[] firstKey() {
        return index.length == 0 ? null : index[0].firstKey();
    }

    /**
     * Largest key, found by reading the last block the first time it is asked
     * for, then remembered. Null for an empty file.
     */
    public byte[] lastKey() throws IOException {
        if (lastKey == null && index.length > 0) {
            lastKey = computeLastKey();
        }
        return lastKey;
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
     * A cursor positioned on the first entry whose key is >= from, or exhausted if
     * no such key exists. A null from starts at the beginning of the file.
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

        private byte[] key;                // null once the file is exhausted
        private byte kind;
        private byte[] value;              // null for a tombstone

        private Cursor(byte[] from) throws IOException {
            if (from == null) {
                advance();                 // start positioned on the first entry
                return;
            }
            // Binary search picks the only block whose range can contain from. -1
            // means from sorts below every block, so start at block 0 instead; the
            // -1 after that is because advance() steps onto row + 1.
            row = Math.max(blockFor(from), 0) - 1;
            advance();
            // Inside a block there is no offset table, so the entry can only be
            // reached by parsing forward. This also crosses into the next block on
            // its own when from falls in the gap after this block's last key,
            // because advance() already handles running out of entries.
            while (hasEntry() && Arrays.compareUnsigned(key, from) < 0) {
                advance();
            }
        }

        /** False once the file is exhausted. */
        @Override
        public boolean hasEntry() {
            return key != null;
        }

        @Override
        public byte[] key() {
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
            key = new byte[Varints.get(block)];
            block.get(key);
            // A tombstone has no value section at all, so there is nothing to read.
            value = isTombstone() ? null : new byte[Varints.get(block)];
            if (value != null) {
                block.get(value);
            }
        }
    }

    /** How many blocks have been read since opening: one per lookup, by design. */
    /** How many lookups the filter settled without touching the disk. */
    public long filterRejections() {
        return filterRejections;
    }

    public BloomFilter filter() {
        return filter;
    }

    public long blockReads() {
        return blockReads;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
