package io.github.shabbirflow.ironclad.sstable;

import io.github.shabbirflow.ironclad.storage.Memtable;
import io.github.shabbirflow.ironclad.storage.VersionedKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * IN ONE LINE: writes real files and then takes them apart byte by byte, using a
 * parser written from the format description rather than from the writer's code.
 *
 * The milestone asks for a test that shares no code with the writer, and this is
 * why: if both sides called the same helper, a bug inside it would make them
 * agree with each other and both be wrong. The parser below re-implements the
 * varint decoding independently and checks every checksum itself.
 */
class SsTableWriterTest {

    @TempDir
    Path directory;

    private Path table() {
        return directory.resolve("000001.sst");
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    /** Version 1 of a key, for the tests that do not care about versions. */
    private static VersionedKey k(String key) {
        return new VersionedKey(b(key), 1);
    }

    // ---------------------------------------------------------------- tests

    /** Catches: versions of one key written oldest first, or not written at all. */
    @Test
    void everyVersionIsWrittenNewestFirst() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.addTombstone(new VersionedKey(b("alice"), 5));
            writer.add(new VersionedKey(b("alice"), 3), b("70"));
            writer.add(new VersionedKey(b("alice"), 2), b("100"));
            writer.add(new VersionedKey(b("bob"), 4), b("80"));
            writer.finish();
        }

        Parser parser = new Parser(Files.readAllBytes(table()));

        assertThat(parser.allEntries().stream().map(e -> s(e.key) + "@" + e.version).toList())
                .containsExactly("alice@5", "alice@3", "alice@2", "bob@4");
        assertThat(parser.maxVersion()).isEqualTo(5);
    }

    /** Catches: versions accepted oldest first, which would make every later seek land wrongly. */
    @Test
    void anOlderVersionCannotComeBeforeANewerOne() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(new VersionedKey(b("alice"), 2), b("100"));

            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> writer.add(new VersionedKey(b("alice"), 3), b("70")));
        }
    }

    /** Catches: the bloom filter growing with every version of a key, when it only answers about keys. */
    @Test
    void theFilterCountsKeysNotVersions() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int version = 5_000; version >= 1; version--) {
                writer.add(new VersionedKey(b("hot"), version), b("v"));
            }
            writer.finish();
        }
        int filterForOneKey = Footer.of(Files.readAllBytes(table())).filterLength;

        assertThat(filterForOneKey).isLessThan(100);          // 5,000 separate keys would need ~6,000 bytes
    }

    /** Catches: a file that is not identifiable, or silently a different format. */
    @Test
    void theFileEndsWithTheMagicAndTheFormatVersion() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("a"), b("1"));
            writer.finish();
        }

        byte[] bytes = Files.readAllBytes(table());
        Footer footer = Footer.of(bytes);

        assertThat(footer.magic).isEqualTo("IRONCLAD");
        assertThat(footer.version).isEqualTo(3);
        assertThat(footer.entryCount).isEqualTo(1);
    }

    /** Catches: the simplest break, one entry that cannot be found in the bytes. */
    @Test
    void oneEntryRoundTripsThroughTheRawBytes() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("user:42"), b("shabbir"));
            writer.finish();
        }

        List<Entry> entries = new Parser(Files.readAllBytes(table())).allEntries();

        assertThat(entries).hasSize(1);
        assertThat(s(entries.get(0).key)).isEqualTo("user:42");
        assertThat(s(entries.get(0).value)).isEqualTo("shabbir");
        assertThat(entries.get(0).kind).isEqualTo(SsTableFormat.KIND_VALUE);
    }

    /** Catches: entries lost or reordered once there are enough to need many blocks. */
    @Test
    void everyEntryComesBackInKeyOrderAcrossManyBlocks() throws IOException {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            keys.add(String.format("key%05d", i));
        }

        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (String key : keys) {
                writer.add(k(key), b("value-of-" + key));
            }
            SsTableInfo info = writer.finish();
            assertThat(info.entryCount()).isEqualTo(2_000);
            assertThat(info.blockCount()).isGreaterThan(1);      // it really did split
        }

        Parser parser = new Parser(Files.readAllBytes(table()));
        List<Entry> entries = parser.allEntries();

        assertThat(entries).hasSize(2_000);
        assertThat(entries.stream().map(e -> s(e.key)).toList()).isEqualTo(keys);
        assertThat(s(entries.get(1_999).value)).isEqualTo("value-of-key01999");
    }

    /**
     * Catches: blocks drifting away from the page size they exist to match. Every
     * block holds either one entry, or entries totalling no more than the target.
     */
    @Test
    void blocksAreSealedAtAboutTheTargetSize() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int i = 0; i < 2_000; i++) {
                writer.add(k(String.format("key%05d", i)), b("v".repeat(50)));
            }
            writer.finish();
        }

        Parser parser = new Parser(Files.readAllBytes(table()));
        for (Block block : parser.blocks()) {
            int entryBytes = block.length - SsTableFormat.CHECKSUM_BYTES;
            assertThat(block.entries.size() == 1 || entryBytes <= SsTableFormat.TARGET_BLOCK_BYTES)
                    .describedAs("block of %d entries, %d bytes", block.entries.size(), entryBytes)
                    .isTrue();
        }
    }

    /**
     * Catches: the empty-block guard going missing, which would spin forever, and
     * an oversized entry being split or refused.
     */
    @Test
    void anEntryLargerThanTheTargetGetsABlockOfItsOwn() throws IOException {
        byte[] huge = new byte[50_000];
        Arrays.fill(huge, (byte) 'x');

        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("a-before"), b("small"));
            writer.add(k("b-huge"), huge);
            writer.add(k("c-after"), b("small"));
            writer.finish();
        }

        Parser parser = new Parser(Files.readAllBytes(table()));
        Block hugeBlock = parser.blocks().stream()
                .filter(block -> block.entries.stream().anyMatch(e -> s(e.key).equals("b-huge")))
                .findFirst()
                .orElseThrow();

        assertThat(hugeBlock.entries).hasSize(1);
        assertThat(hugeBlock.length).isGreaterThan(SsTableFormat.TARGET_BLOCK_BYTES);
        assertThat(parser.allEntries().stream().map(e -> s(e.key)).toList())
                .containsExactly("a-before", "b-huge", "c-after");
    }

    /** Catches: a tombstone written with a value section, or as an ordinary entry. */
    @Test
    void aTombstoneHasNoValueSection() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("alive"), b("yes"));
            writer.addTombstone(k("dead"));
            writer.finish();
        }

        List<Entry> entries = new Parser(Files.readAllBytes(table())).allEntries();

        assertThat(entries.get(1).kind).isEqualTo(SsTableFormat.KIND_TOMBSTONE);
        assertThat(entries.get(1).value).isNull();
        assertThat(s(entries.get(1).key)).isEqualTo("dead");
    }

    /**
     * Catches: an index that does not describe the file. Offsets must be
     * contiguous and last keys must match the blocks they point at, or a lookup
     * reads the wrong bytes.
     */
    @Test
    void theIndexNamesEveryBlockInOrderWithContiguousOffsets() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int i = 0; i < 1_000; i++) {
                writer.add(k(String.format("key%05d", i)), b("value-" + i));
            }
            writer.finish();
        }

        Parser parser = new Parser(Files.readAllBytes(table()));
        List<IndexRow> index = parser.index();
        List<Block> blocks = parser.blocks();

        assertThat(index).hasSameSizeAs(blocks);

        long expectedOffset = 0;
        for (int i = 0; i < index.size(); i++) {
            assertThat(index.get(i).offset).isEqualTo(expectedOffset);
            assertThat(index.get(i).length).isEqualTo(blocks.get(i).length);
            List<Entry> entries = blocks.get(i).entries;
            assertThat(s(index.get(i).lastKey)).isEqualTo(s(entries.get(entries.size() - 1).key));
            expectedOffset += index.get(i).length;

            if (i > 0) {
                assertThat(Arrays.compareUnsigned(index.get(i - 1).lastKey, index.get(i).lastKey))
                        .isNegative();
            }
        }
    }

    /** Catches: out-of-order keys, which would make the index point at nonsense. */
    @Test
    void keysMustArriveInAscendingOrder() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("b"), b("1"));

            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> writer.add(k("a"), b("2")))
                    .withMessageContaining("ascending");
        }
    }

    /** Catches: the same key twice in one file, which has no defined winner. */
    @Test
    void theSameKeyCannotBeAddedTwice() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("k"), b("1"));

            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> writer.add(k("k"), b("2")));
        }
    }

    /** Catches: an empty flush producing an unreadable file rather than an empty one. */
    @Test
    void anEmptyTableIsStillAValidFile() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            SsTableInfo info = writer.finish();

            assertThat(info.isEmpty()).isTrue();
            assertThat(info.blockCount()).isZero();
        }

        Parser parser = new Parser(Files.readAllBytes(table()));

        assertThat(parser.footer().magic).isEqualTo("IRONCLAD");
        assertThat(parser.footer().entryCount).isZero();
        assertThat(parser.index()).isEmpty();
        assertThat(parser.allEntries()).isEmpty();
    }

    /** Catches: the flush path losing or reordering what the memtable held. */
    @Test
    void flushingAMemtableWritesEveryPairInOrder() throws IOException {
        Memtable memtable = new Memtable();
        for (String key : List.of("pear", "apple", "fig", "cherry", "date")) {
            memtable.put(new VersionedKey(b(key), 1), b(key.toUpperCase()));
        }

        SsTableInfo info = SsTableWriter.flush(memtable, table());

        assertThat(info.entryCount()).isEqualTo(5);
        assertThat(s(info.firstKey())).isEqualTo("apple");
        assertThat(s(info.lastKey())).isEqualTo("pear");

        List<Entry> entries = new Parser(Files.readAllBytes(table())).allEntries();
        assertThat(entries.stream().map(e -> s(e.key)).toList())
                .containsExactly("apple", "cherry", "date", "fig", "pear");
        assertThat(s(entries.get(0).value)).isEqualTo("APPLE");
    }

    /**
     * Catches: a flush that quietly drops tombstones. A file without them agrees
     * with the older files it is supposed to override, so the deleted key comes
     * back on the next read.
     */
    @Test
    void flushingAMemtableKeepsItsTombstones() throws IOException {
        Memtable memtable = new Memtable();
        memtable.put(new VersionedKey(b("alive"), 1), b("yes"));
        memtable.delete(new VersionedKey(b("dead"), 2));

        SsTableInfo info = SsTableWriter.flush(memtable, table());

        assertThat(info.entryCount()).isEqualTo(2);
        List<Entry> entries = new Parser(Files.readAllBytes(table())).allEntries();
        assertThat(s(entries.get(0).key)).isEqualTo("alive");
        assertThat(entries.get(0).kind).isEqualTo(SsTableFormat.KIND_VALUE);
        assertThat(s(entries.get(1).key)).isEqualTo("dead");
        assertThat(entries.get(1).kind).isEqualTo(SsTableFormat.KIND_TOMBSTONE);
        assertThat(entries.get(1).value).isNull();
    }

    /**
     * Catches: the filter landing in the wrong part of the file. The layout is
     * data, then filter, then index, then footer — if the filter overlapped either
     * neighbour, every lookup in the file would read the wrong bytes.
     */
    @Test
    void theFilterSitsBetweenTheDataAndTheIndex() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int i = 0; i < 500; i++) {
                writer.add(k(String.format("key%04d", i)), b("v" + i));
            }
            writer.finish();
        }

        Footer footer = new Parser(Files.readAllBytes(table())).footer();
        List<Block> blocks = new Parser(Files.readAllBytes(table())).blocks();
        Block lastDataBlock = blocks.get(blocks.size() - 1);

        assertThat(footer.filterOffset).isEqualTo(lastDataBlock.offset + lastDataBlock.length);
        assertThat(footer.filterOffset + footer.filterLength).isEqualTo(footer.indexOffset);
        assertThat(footer.version).isEqualTo(3);
    }

    /** Catches: a block checksum that is absent or does not cover the entries. */
    @Test
    void aFlippedByteInsideABlockBreaksThatBlocksChecksum() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(k("a"), b("one"));
            writer.add(k("b"), b("two"));
            writer.finish();
        }

        byte[] bytes = Files.readAllBytes(table());
        bytes[3] ^= 0x01;                       // inside the first block's entries

        assertThatIllegalStateException()
                .isThrownBy(() -> new Parser(bytes).allEntries())
                .withMessageContaining("checksum");
    }

    // ------------------------------------------------- the independent parser

    private record Entry(byte kind, byte[] key, long version, byte[] value) {}

    private record IndexRow(byte[] lastKey, long version, long offset, int length) {}

    private record Block(long offset, int length, List<Entry> entries) {}

    private record Footer(long indexOffset, int indexLength, long filterOffset, int filterLength,
                          long entryCount, int version, String magic) {

        static Footer of(byte[] file) {
            ByteBuffer buffer = ByteBuffer.wrap(file, file.length - SsTableFormat.FOOTER_BYTES,
                    SsTableFormat.FOOTER_BYTES);
            long indexOffset = buffer.getLong();
            int indexLength = buffer.getInt();
            long filterOffset = buffer.getLong();
            int filterLength = buffer.getInt();
            long entryCount = buffer.getLong();
            int version = buffer.getInt();
            byte[] magic = new byte[8];
            buffer.get(magic);
            return new Footer(indexOffset, indexLength, filterOffset, filterLength, entryCount,
                    version, new String(magic, StandardCharsets.US_ASCII));
        }
    }

    /**
     * Reads a file using only the written format description: seek to the footer,
     * find the index, walk the blocks. Its varint decoding is written differently
     * from the production one on purpose.
     */
    private static final class Parser {

        private final byte[] file;
        private final Footer footer;

        Parser(byte[] file) {
            this.file = file;
            this.footer = Footer.of(file);
        }

        Footer footer() {
            return footer;
        }

        List<IndexRow> index() {
            ByteBuffer buffer = ByteBuffer.wrap(file, (int) footer.indexOffset, footer.indexLength);
            verifyChecksum(buffer, (int) footer.indexOffset, footer.indexLength, "index");

            buffer.getLong();                        // maxVersion comes before the rows
            List<IndexRow> rows = new ArrayList<>();
            int end = (int) footer.indexOffset + footer.indexLength - SsTableFormat.CHECKSUM_BYTES;
            while (buffer.position() < end) {
                byte[] key = new byte[varint(buffer)];
                buffer.get(key);
                rows.add(new IndexRow(key, buffer.getLong(), buffer.getLong(), buffer.getInt()));
            }
            return rows;
        }

        long maxVersion() {
            return ByteBuffer.wrap(file).getLong((int) footer.indexOffset);
        }

        List<Block> blocks() {
            List<Block> blocks = new ArrayList<>();
            for (IndexRow row : index()) {
                ByteBuffer buffer = ByteBuffer.wrap(file, (int) row.offset, row.length);
                verifyChecksum(buffer, (int) row.offset, row.length, "block");

                List<Entry> entries = new ArrayList<>();
                int end = (int) row.offset + row.length - SsTableFormat.CHECKSUM_BYTES;
                while (buffer.position() < end) {
                    byte kind = buffer.get();
                    byte[] key = new byte[varint(buffer)];
                    buffer.get(key);
                    long version = buffer.getLong();
                    byte[] value = null;
                    if (kind == SsTableFormat.KIND_VALUE) {
                        value = new byte[varint(buffer)];
                        buffer.get(value);
                    }
                    entries.add(new Entry(kind, key, version, value));
                }
                blocks.add(new Block(row.offset, row.length, entries));
            }
            return blocks;
        }

        List<Entry> allEntries() {
            List<Entry> all = new ArrayList<>();
            for (Block block : blocks()) {
                all.addAll(block.entries);
            }
            return all;
        }

        private void verifyChecksum(ByteBuffer buffer, int offset, int length, String what) {
            int bodyLength = length - SsTableFormat.CHECKSUM_BYTES;
            CRC32C crc = new CRC32C();
            crc.update(file, offset, bodyLength);
            int stored = ByteBuffer.wrap(file, offset + bodyLength, 4).getInt();
            if ((int) crc.getValue() != stored) {
                throw new IllegalStateException(what + " checksum mismatch at offset " + offset);
            }
        }

        /** Deliberately a different implementation from Varints.get. */
        private static int varint(ByteBuffer buffer) {
            int result = 0;
            while (true) {
                int next = buffer.get() & 0xFF;
                result = (result << 7) | (next & 0x7F);
                if (next < 0x80) {
                    return result;
                }
            }
        }
    }
}
