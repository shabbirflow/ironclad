package io.github.shabbirflow.ironclad.storage;

import io.github.shabbirflow.ironclad.bytes.Varints;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * IN ONE LINE: a user's key plus the number of the write that produced it, and
 * the
 * one rule for sorting them.
 *
 * Invariant: entries sort by user key first, then newest version first,
 * whatever the
 * key lengths. So "the value of alice as of version 4" is the first entry at or
 * after
 * alice @4, as long as that entry is still alice's.
 *
 * On disk it is [ keyLen : varint ][ key ][ version : 8 ], the same in the log
 * and in
 * the files. Those bytes are never compared directly: every comparison goes
 * through
 * compareTo, which is why the version can be stored as a plain number.
 */
public record VersionedKey(byte[] userKey, long version) implements Comparable<VersionedKey> {

    /** Asks for the newest version there is: no real version is ever higher. */
    public static final long LATEST = Long.MAX_VALUE;

    /** Runs before the fields are set, so a bad key can never exist. */
    public VersionedKey {
        Objects.requireNonNull(userKey, "userKey");
        // Below zero would sort after every real version, where no read would find it.
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative: " + version);
        }
    }

    /** Negative means this one sorts first. */
    @Override
    public int compareTo(VersionedKey other) {
        // The key alone decides, unless the keys are equal. This is what keeps `a`
        // before
        // `ab`: a version is never compared with a letter.
        int byKey = Arrays.compareUnsigned(userKey, other.userKey);
        if (byKey != 0) {
            return byKey;
        }
        // Bugs live here: `other` comes first ON PURPOSE, so the higher version sorts
        // first.
        // Long.compare, not subtraction, which can overflow and flip the sign.
        return Long.compare(other.version, version);
    }

    /**
     * True when both are versions of one key: the check every seek needs after
     * landing.
     */
    public boolean hasSameUserKey(VersionedKey other) {
        return Arrays.equals(userKey, other.userKey);
    }

    /**
     * How many bytes writeTo will write, because buffers are sized before they are
     * filled.
     */
    public int encodedLength() {
        return Varints.length(userKey.length) + userKey.length + Long.BYTES; // Long.BYTES is 8
    }

    /** Appends this key at the buffer's position. */
    public void writeTo(ByteBuffer buffer) {
        Varints.put(buffer, userKey.length);
        buffer.put(userKey);
        buffer.putLong(version);
    }

    /**
     * Reads one back, refusing a length that would run past the end of the buffer.
     */
    public static VersionedKey readFrom(ByteBuffer buffer) {
        int length = Varints.get(buffer); // -1 when the bytes are not a varint at all
        // Subtract on the right rather than add on the left: length + 8 could overflow
        // an int.
        if (length < 0 || length > buffer.remaining() - Long.BYTES) {
            throw new IllegalArgumentException("key length " + length + " does not fit");
        }
        byte[] userKey = new byte[length];
        buffer.get(userKey);
        return new VersionedKey(userKey, buffer.getLong()); // the constructor refuses a negative version
    }

    /**
     * Written by hand: a record's own equals asks "same array object?", not "same
     * bytes?".
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof VersionedKey that
                && version == that.version
                && Arrays.equals(userKey, that.userKey);
    }

    /** Must match equals: equal keys have to give equal hash codes. */
    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(userKey) + Long.hashCode(version);
    }

    /** Readable in a failing test: alice@3 rather than an array's address. */
    @Override
    public String toString() {
        return new String(userKey, StandardCharsets.UTF_8) + "@" + version;
    }
}
