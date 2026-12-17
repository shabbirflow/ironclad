package io.github.shabbirflow.ironclad.sstable;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * IN ONE LINE: writes real files, reads keys back out of them, and damages them
 * in the ways a bad disk would.
 *
 * These tests use the writer, unlike the writer's own tests, which parse bytes
 * independently. That is deliberate: the format is already pinned by those, so
 * here the question is only whether the reader honours it.
 */
class SsTableReaderTest {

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

    /** Writes keyNNNNN -> value-NNNNN for i in [0, count). */
    private void writeNumberedKeys(int count) throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int i = 0; i < count; i++) {
                writer.add(b(String.format("key%05d", i)), b("value-" + i));
            }
            writer.finish();
        }
    }

    /** Catches: the simplest break, a key that was written and cannot be found. */
    @Test
    void findsAKeyInASingleBlockFile() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(b("alpha"), b("1"));
            writer.add(b("beta"), b("2"));
            writer.finish();
        }

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("beta"))).isInstanceOfSatisfying(Lookup.Found.class,
                    found -> assertThat(s(found.value())).isEqualTo("2"));
        }
    }

    /**
     * Catches: a binary search that works for one block and not for many, which
     * is most of the interesting ways this can be wrong.
     */
    @Test
    void findsEveryKeyAcrossManyBlocks() throws IOException {
        writeNumberedKeys(2_000);

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.blockCount()).isGreaterThan(1);       // it really did split

            for (int i = 0; i < 2_000; i++) {
                Lookup result = reader.get(b(String.format("key%05d", i)));
                assertThat(result)
                        .describedAs("key%05d", i)
                        .isInstanceOfSatisfying(Lookup.Found.class,
                                found -> assertThat(s(found.value())).startsWith("value-"));
            }
        }
    }

    /**
     * Catches: the milestone's own question, how many disk reads a lookup costs.
     * The answer must be one, whatever the file's size.
     */
    @Test
    void aLookupReadsExactlyOneBlock() throws IOException {
        writeNumberedKeys(2_000);

        try (SsTableReader reader = SsTableReader.open(table())) {
            long before = reader.blockReads();
            reader.get(b("key01234"));

            assertThat(reader.blockReads() - before).isEqualTo(1);
        }
    }

    /** Catches: a missing key between two present ones reported as found. */
    @Test
    void aKeyBetweenTwoPresentOnesIsNotFound() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(b("apple"), b("1"));
            writer.add(b("cherry"), b("3"));
            writer.finish();
        }

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("banana"))).isInstanceOf(Lookup.NotInThisFile.class);
        }
    }

    /** Catches: the edges, where a binary search with an off-by-one reads block -1. */
    @Test
    void keysOutsideTheFilesRangeAreNotFound() throws IOException {
        writeNumberedKeys(500);

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("aaaaa"))).isInstanceOf(Lookup.NotInThisFile.class);
            assertThat(reader.get(b("zzzzz"))).isInstanceOf(Lookup.NotInThisFile.class);
        }
    }

    /**
     * Catches: the bug this whole three-valued result exists to prevent. A
     * tombstone must not read as "not here", or milestone 1.5 keeps searching
     * older files and returns data the user deleted.
     */
    @Test
    void aTombstoneReadsAsDeletedNotAsMissing() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(b("alive"), b("yes"));
            writer.addTombstone(b("dead"));
            writer.add(b("zebra"), b("z"));
            writer.finish();
        }

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("dead"))).isInstanceOf(Lookup.Deleted.class);
            assertThat(reader.get(b("missing"))).isInstanceOf(Lookup.NotInThisFile.class);
            // and the entry after the tombstone is still reachable, so skipping
            // a value-less entry did not lose the cursor
            assertThat(reader.get(b("zebra"))).isInstanceOf(Lookup.Found.class);
        }
    }

    /** Catches: an empty file throwing instead of answering "not here". */
    @Test
    void anEmptyTableAnswersNotInThisFile() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.finish();
        }

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("anything"))).isInstanceOf(Lookup.NotInThisFile.class);
            assertThat(reader.entryCount()).isZero();
            assertThat(reader.firstKey()).isNull();
            assertThat(reader.lastKey()).isNull();
        }
    }

    /** Catches: an oversized entry, whose block breaks the usual size assumptions. */
    @Test
    void readsAnEntryLargerThanABlock() throws IOException {
        byte[] huge = new byte[50_000];
        Arrays.fill(huge, (byte) 'x');

        try (SsTableWriter writer = SsTableWriter.create(table())) {
            writer.add(b("a-before"), b("small"));
            writer.add(b("b-huge"), huge);
            writer.add(b("c-after"), b("small"));
            writer.finish();
        }

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("b-huge"))).isInstanceOfSatisfying(Lookup.Found.class,
                    found -> assertThat(found.value()).hasSize(50_000));
            assertThat(reader.get(b("c-after"))).isInstanceOf(Lookup.Found.class);
        }
    }

    /** Catches: the key range being wrong, which milestone 1.5 uses to skip files. */
    @Test
    void reportsItsKeyRangeAndEntryCount() throws IOException {
        writeNumberedKeys(1_000);

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.entryCount()).isEqualTo(1_000);
            assertThat(s(reader.firstKey())).isEqualTo("key00000");
            assertThat(s(reader.lastKey())).isEqualTo("key00999");
        }
    }

    /** Catches: serving corrupt data confidently, which is worse than failing. */
    @Test
    void aFlippedByteInABlockIsRefused() throws IOException {
        writeNumberedKeys(2_000);                       // many blocks, so block 0 is not the last
        flipByte(20);                                   // inside the first block

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThatExceptionOfType(IOException.class)
                    .isThrownBy(() -> reader.get(b("key00001")))
                    .withMessageContaining("checksum");
        }
    }

    /** Catches: a half-written file being read as if it were complete. */
    @Test
    void aFileWithoutTheMagicIsRefused() throws IOException {
        writeNumberedKeys(10);
        flipByte(Files.size(table()) - 1);              // last byte of the magic

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> SsTableReader.open(table()))
                .withMessageContaining("not an SSTable");
    }

    /** Catches: a future format being misparsed instead of refused. */
    @Test
    void anUnknownFormatVersionIsRefused() throws IOException {
        writeNumberedKeys(10);
        // version sits 12 bytes from the end: 4 for itself, 8 for the magic
        overwriteInt(Files.size(table()) - 12, 99);

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> SsTableReader.open(table()))
                .withMessageContaining("version 99");
    }

    /**
     * Catches: trusting an offset that came out of a damaged file. Without the
     * bounds check this is a wild read, reported as some obscure buffer error.
     */
    @Test
    void anImpossibleIndexOffsetIsRefused() throws IOException {
        writeNumberedKeys(10);
        // indexOffset is the first field of the 32-byte footer
        overwriteLong(Files.size(table()) - SsTableFormat.FOOTER_BYTES, Long.MAX_VALUE / 2);

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> SsTableReader.open(table()))
                .withMessageContaining("impossible index");
    }

    /** Catches: a stray file being read as a table instead of rejected. */
    @Test
    void aFileTooSmallToBeATableIsRefused() throws IOException {
        Files.write(table(), new byte[] {1, 2, 3});

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> SsTableReader.open(table()))
                .withMessageContaining("too small");
    }

    // ---- damage helpers ----

    private void flipByte(long index) throws IOException {
        try (FileChannel channel = FileChannel.open(table(),
                StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            channel.read(one, index);
            one.put(0, (byte) (one.get(0) ^ 0x01));
            channel.write(one.flip(), index);
        }
    }

    /**
     * THE GATE TEST for 1.6. The whole milestone exists to make an absent key cost
     * nothing, so the proof is a block-read counter that stays at zero.
     *
     * Catches: the filter not being consulted, consulted after the index search, or
     * being so full of ones that it says "maybe" to everything.
     */
    @Test
    void anAbsentKeyCostsNoBlockReadsAtAll() throws IOException {
        writeNumberedKeys(5_000);

        try (SsTableReader reader = SsTableReader.open(table())) {
            int rejected = 0;
            for (int i = 0; i < 1_000; i++) {
                assertThat(reader.get(b("missing" + i))).isEqualTo(Lookup.NOT_IN_THIS_FILE);
                rejected++;
            }

            // A handful of false positives are allowed and cost one read each; the
            // claim is that the overwhelming majority cost none.
            assertThat(reader.blockReads()).isLessThan(50);
            assertThat(reader.filterRejections()).isGreaterThan(rejected - 50);
        }
    }

    /** Catches: the filter wrongly rejecting keys that are really there. */
    @Test
    void everyPresentKeyIsStillFound() throws IOException {
        writeNumberedKeys(5_000);

        try (SsTableReader reader = SsTableReader.open(table())) {
            for (int i = 0; i < 5_000; i++) {
                Lookup found = reader.get(b(String.format("key%05d", i)));
                assertThat(found).as("key " + i).isInstanceOf(Lookup.Found.class);
                assertThat(s(((Lookup.Found) found).value())).isEqualTo("value-" + i);
            }
            assertThat(reader.filterRejections()).isZero();      // never rejected a real key
        }
    }

    /**
     * Catches: tombstone keys being left out of the filter. The filter would then
     * reject a deleted key, the engine would skip this file, and an older file
     * would answer with the value the tombstone exists to hide. Resurrection, one
     * layer lower than milestone 1.5 fixed it.
     */
    @Test
    void tombstonedKeysAreInTheFilterToo() throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int i = 0; i < 500; i++) {
                writer.add(b(String.format("key%05d", i)), b("v" + i));
            }
            writer.addTombstone(b("zzz-deleted"));
            writer.finish();
        }

        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.get(b("zzz-deleted"))).isEqualTo(Lookup.DELETED);
            assertThat(reader.filterRejections()).isZero();
        }
    }

    /** Catches: a filter whose offset or length is nonsense being trusted. */
    @Test
    void anImpossibleFilterOffsetIsRefused() throws IOException {
        writeNumberedKeys(100);
        // filterOffset is the third field of the footer: 8 + 4 bytes in.
        overwriteLong(Files.size(table()) - SsTableFormat.FOOTER_BYTES + 12, Long.MAX_VALUE / 2);

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> SsTableReader.open(table()))
                .withMessageContaining("bloom filter");
    }

    /** Catches: damage inside the filter block passing unnoticed. */
    @Test
    void aFlippedByteInTheFilterIsCaughtOnOpen() throws IOException {
        writeNumberedKeys(1_000);
        ByteBuffer footer = readFooter();
        long filterOffset = footer.getLong(8 + 4);

        flipByte(filterOffset + 8);

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(() -> SsTableReader.open(table()))
                .withMessageContaining("checksum");
    }

    private ByteBuffer readFooter() throws IOException {
        byte[] file = Files.readAllBytes(table());
        return ByteBuffer.wrap(file, file.length - SsTableFormat.FOOTER_BYTES,
                SsTableFormat.FOOTER_BYTES).slice();
    }

    private void overwriteInt(long index, int value) throws IOException {
        try (FileChannel channel = FileChannel.open(table(), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(4).putInt(value).flip(), index);
        }
    }

    private void overwriteLong(long index, long value) throws IOException {
        try (FileChannel channel = FileChannel.open(table(), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(8).putLong(value).flip(), index);
        }
    }
}
