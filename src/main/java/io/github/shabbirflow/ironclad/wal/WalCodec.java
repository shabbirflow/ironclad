package io.github.shabbirflow.ironclad.wal;

import io.github.shabbirflow.ironclad.bytes.Varints;
import io.github.shabbirflow.ironclad.storage.VersionedKey;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * IN ONE LINE: turns one WalRecord into bytes and back, and detects bytes that
 * were damaged or never finished being written.
 *
 * Layout on disk, big-endian, because an on-disk format has to pick a byte order
 * explicitly instead of inheriting whatever the machine prefers:
 *
 *   [ crc32c : 4 ][ length : 4 ][ payload : length bytes ]
 *     the crc covers the length field AND the payload
 *
 * By byte index, for a 7-byte key and a 7-byte value:
 *
 *   0  1  2  3 | 4  5  6  7 | 8     9     10..16   17..24    25      26..32
 *   \--crc32c-/ \--length--/ kind  keyLen  key     version  valLen   value
 *                            \----------------- payload --------------/
 *
 *   payload = [ kind : 1 ][ keyLength : varint ][ key ][ version : 8 ]
 *             [ valueLength : varint ][ value ]
 *             kind 1 = put, kind 2 = delete, which stops after the version
 *
 * Varints here are high-group-first, matching the big-endian fixed fields, so the
 * whole record reads most significant first in one direction.
 *
 * Why a checksum and not just the length: if the power died halfway through
 * writing the payload, the length field still reads perfectly and you would
 * deserialise garbage with complete confidence. Only a checksum over the content
 * proves the content is complete. That is a torn write, and detecting it is the
 * entire basis of recovery.
 *
 * Why CRC32C rather than CRC32: a different polynomial (Castagnoli) that detects
 * more error patterns at the record sizes storage uses, and the one the industry
 * standardised on for this job (iSCSI, ext4, LevelDB). The JDK has provided it,
 * hardware-accelerated, since Java 9.
 */
public final class WalCodec {

    /** Header is crc(4) + length(4). */
    public static final int HEADER_BYTES = 8;

    /**
     * A ceiling on one record, checked before we believe the length field. A
     * corrupted length could otherwise ask us to allocate two gigabytes before we
     * are in any position to verify it.
     */
    public static final int MAX_RECORD_BYTES = 16 * 1024 * 1024;

    private static final byte KIND_PUT = 1;
    private static final byte KIND_DELETE = 2;

    private WalCodec() {
    }

    /** The complete on-disk record, header included, ready to append. */
    public static ByteBuffer encode(WalRecord record) {
        VersionedKey key = record.key();
        // An exhaustive switch over the sealed interface, not an instanceof check:
        // add a third kind of record and this stops compiling until it is handled.
        byte[] value = switch (record) {
            case WalRecord.Put put -> put.value();
            case WalRecord.Delete delete -> null;
        };

        int payloadBytes = 1 + key.encodedLength()
                + (value == null ? 0 : Varints.length(value.length) + value.length);

        ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + payloadBytes);
        buffer.position(HEADER_BYTES);                      // leave room for the header
        buffer.put(value == null ? KIND_DELETE : KIND_PUT);
        key.writeTo(buffer);                                // key length, key, version
        if (value != null) {
            Varints.put(buffer, value.length);
            buffer.put(value);
        }

        // Absolute puts, so filling in the header does not disturb the position
        // the payload was written with.
        buffer.putInt(4, payloadBytes);          // 4 bytes at indices 4..7: the length field

        // update(array, offset, LENGTH): start at byte 4 and hash (4 + payloadBytes)
        // bytes, which is the length field plus the whole payload. The second
        // argument is an offset, the third is a count, despite looking alike.
        CRC32C crc = new CRC32C();
        crc.update(buffer.array(), 4, 4 + payloadBytes);
        buffer.putInt(0, (int) crc.getValue());  // 4 bytes at indices 0..3: the crc field

        // flip(): limit = where writing stopped, position = 0. The buffer turns
        // from "being filled" into "ready to be read", which is what a channel
        // write wants. Equivalent to position(0) here, since the buffer was
        // allocated at exactly this size, but flip says the intent.
        return buffer.flip();
    }

    /**
     * Reads one record starting at the buffer's position, without moving it. The
     * caller advances by bytesConsumed, and only when the result is Ok.
     */
    public static DecodeResult decode(ByteBuffer source) {
        int start = source.position();
        int available = source.limit() - start;
        if (available < HEADER_BYTES) {
            return new DecodeResult.Incomplete();
        }

        int expectedCrc = source.getInt(start);
        int length = source.getInt(start + 4);

        if (length < 0 || length > MAX_RECORD_BYTES) {
            return new DecodeResult.Corrupt("length " + length + " is not a real record size");
        }
        if (available < HEADER_BYTES + length) {
            return new DecodeResult.Incomplete();
        }

        CRC32C crc = new CRC32C();
        crc.update(source.slice(start + 4, 4 + length));
        if ((int) crc.getValue() != expectedCrc) {
            return new DecodeResult.Corrupt("checksum mismatch");
        }

        // Past this point the bytes are proven intact, so a parse failure means
        // our own format is wrong rather than the disk having lied.
        ByteBuffer payload = source.slice(start + HEADER_BYTES, length);
        byte kind = payload.get();
        VersionedKey key;
        try {
            key = VersionedKey.readFrom(payload);
        } catch (IllegalArgumentException impossible) {      // a length or version that cannot be real
            return new DecodeResult.Corrupt(impossible.getMessage());
        }

        return switch (kind) {
            case KIND_DELETE -> new DecodeResult.Ok(
                    new WalRecord.Delete(key), HEADER_BYTES + length);
            case KIND_PUT -> {
                int valueLength = Varints.get(payload);
                if (valueLength < 0 || valueLength > payload.remaining()) {
                    yield new DecodeResult.Corrupt(
                            "value length " + valueLength + " does not fit the record");
                }
                byte[] value = new byte[valueLength];
                payload.get(value);
                yield new DecodeResult.Ok(new WalRecord.Put(key, value), HEADER_BYTES + length);
            }
            default -> new DecodeResult.Corrupt("unknown record kind " + kind);
        };
    }

}
