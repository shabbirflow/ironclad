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

    // ---- milestone 1.8: seeking into the middle of a file ----

    /**
     * Writes key000000, key000010, key000020 ... deliberately leaving holes, so a
     * seek can target a key that was never written and land between two real ones.
     */
    private void writeSparseKeys(int count) throws IOException {
        try (SsTableWriter writer = SsTableWriter.create(table())) {
            for (int i = 0; i < count; i++) {
                writer.add(b(String.format("key%06d", i * 10)), b("value-" + i));
            }
            writer.finish();
        }
    }

    /** Catches: a seek that overshoots or undershoots an exact hit. */
    @Test
    void seekLandsOnAnExactKey() throws IOException {
        writeSparseKeys(20_000);
        try (SsTableReader reader = SsTableReader.open(table())) {
            SsTableReader.Cursor cursor = reader.cursor(b("key001230"));
            assertThat(cursor.hasEntry()).isTrue();
            assertThat(s(cursor.key())).isEqualTo("key001230");
            assertThat(s(cursor.value())).isEqualTo("value-123");
        }
    }

    /**
     * Catches: a seek that stops on the key BELOW the target. The contract is
     * "first key >= target", because a scan from "m" must not return something
     * before "m". Off-by-one here silently widens every range scan.
     */
    @Test
    void seekLandsOnTheNextKeyAboveAMissingOne() throws IOException {
        writeSparseKeys(20_000);
        try (SsTableReader reader = SsTableReader.open(table())) {
            // key001235 was never written; it sits between key001230 and key001240.
            SsTableReader.Cursor cursor = reader.cursor(b("key001235"));
            assertThat(s(cursor.key())).isEqualTo("key001240");
        }
    }

    /**
     * Catches: blockFor returns -1 when the target sorts below every block's first
     * key. Unclamped that is an array index of -1, or a cursor that skips the whole
     * first block. A scan with no lower bound hits this on every file.
     */
    @Test
    void seekBelowEveryKeyLandsOnTheFirstEntry() throws IOException {
        writeSparseKeys(20_000);
        try (SsTableReader reader = SsTableReader.open(table())) {
            SsTableReader.Cursor cursor = reader.cursor(b("aaa"));
            assertThat(s(cursor.key())).isEqualTo("key000000");
        }
    }

    /** Catches: running off the end of the last block without reporting exhaustion. */
    @Test
    void seekAboveEveryKeyExhaustsTheCursor() throws IOException {
        writeSparseKeys(20_000);
        try (SsTableReader reader = SsTableReader.open(table())) {
            SsTableReader.Cursor cursor = reader.cursor(b("zzz"));
            assertThat(cursor.hasEntry()).isFalse();
        }
    }

    /**
     * Catches: the subtle one. The target can fall after the LAST key of the block
     * blockFor picks and before the FIRST key of the next block. The answer is then
     * in a different block than the binary search pointed at, so the seek has to
     * keep walking across the boundary instead of declaring the file exhausted.
     *
     * The boundary is discovered at run time from blockReads(), so this test does
     * not quietly stop testing anything if the block size ever changes.
     */
    @Test
    void seekIntoTheGapBetweenTwoBlocksCrossesIntoTheNextBlock() throws IOException {
        writeSparseKeys(20_000);
        String lastKeyOfFirstBlock = null;
        String firstKeyOfSecondBlock = null;
        try (SsTableReader reader = SsTableReader.open(table())) {
            SsTableReader.Cursor cursor = reader.cursor();
            String previous = s(cursor.key());
            while (cursor.hasEntry()) {
                cursor.advance();
                if (!cursor.hasEntry()) {
                    break;
                }
                if (reader.blockReads() == 2) {          // the first crossing
                    lastKeyOfFirstBlock = previous;
                    firstKeyOfSecondBlock = s(cursor.key());
                    break;
                }
                previous = s(cursor.key());
            }
        }
        assertThat(lastKeyOfFirstBlock).isNotNull();

        // A key strictly between them: the written keys end in 0, so swapping the
        // last digit for a 5 lands in the hole after the first block's last key.
        String inTheGap = lastKeyOfFirstBlock.substring(0, lastKeyOfFirstBlock.length() - 1) + "5";
        assertThat(inTheGap).isGreaterThan(lastKeyOfFirstBlock).isLessThan(firstKeyOfSecondBlock);

        try (SsTableReader reader = SsTableReader.open(table())) {
            SsTableReader.Cursor cursor = reader.cursor(b(inTheGap));
            assertThat(cursor.hasEntry()).isTrue();
            assertThat(s(cursor.key())).isEqualTo(firstKeyOfSecondBlock);
        }
    }

    /**
     * Catches: a seek that leaves the cursor in a state advance() cannot continue
     * from -- wrong block, wrong buffer position, stale entriesEnd. A scan is a
     * seek followed by thousands of advances, so this is the common case.
     */
    @Test
    void advancingAfterASeekWalksTheRestOfTheFileInOrder() throws IOException {
        writeSparseKeys(20_000);
        try (SsTableReader reader = SsTableReader.open(table())) {
            SsTableReader.Cursor cursor = reader.cursor(b("key199000"));
            byte[] previous = null;
            int seen = 0;
            while (cursor.hasEntry()) {
                if (previous != null) {
                    assertThat(Arrays.compareUnsigned(previous, cursor.key())).isNegative();
                }
                previous = cursor.key();
                seen++;
                cursor.advance();
            }
            // key199000 .. key199990 inclusive, step 10.
            assertThat(seen).isEqualTo(100);
            assertThat(s(previous)).isEqualTo("key199990");
        }
    }

    /**
     * Catches: the whole point of the feature. A "seek" written as advance-from-the-
     * start passes every test above and is useless -- it reads half the file to
     * reach the middle. This pins the cost to the binary search plus the one block
     * the target is in, plus at most one more when the target lands in a gap.
     */
    @Test
    void seekReadsOneBlockNotTheWholeFile() throws IOException {
        writeSparseKeys(20_000);
        try (SsTableReader reader = SsTableReader.open(table())) {
            assertThat(reader.blockReads()).isZero();
            SsTableReader.Cursor cursor = reader.cursor(b("key100000"));
            assertThat(s(cursor.key())).isEqualTo("key100000");
            assertThat(reader.blockReads()).isLessThanOrEqualTo(2);
        }
    }
}
