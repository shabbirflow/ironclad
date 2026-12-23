package io.github.shabbirflow.ironclad.engine;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.SplittableRandom;
import java.util.function.Consumer;

/**
 * IN ONE LINE: the program CrashTest kills -- writes to an engine forever, noting
 * each write in a second file only after the engine has returned from it.
 *
 * It runs in its own JVM, because the only honest way to test a crash is to have a
 * process that really dies: no close(), no finally blocks, no shutdown hooks.
 */
final class CrashWriter {

    /** Few keys, so writes keep overwriting and deleting each other. */
    static final int KEYS = 200;

    /** Tiny, so flushes and compactions happen constantly and kills can land in them. */
    static final long FLUSH_THRESHOLD_BYTES = 4_096;

    /** Exit code when the writer killed itself at a crash point, so a test can tell that from an error. */
    static final int DIED_ON_PURPOSE = 42;

    /** One write: either "set key to value" or "delete key". A delete has no value to carry. */
    record Op(String key, String value) {
        boolean isDelete() {
            return value == null;
        }
    }

    /**
     * Write number `number`, always the same for the same seed. The checker calls this
     * too, so it knows what every write was without being told.
     */
    static Op op(long seed, int number) {
        SplittableRandom random = new SplittableRandom(seed * 1_000_003 + number);
        String key = String.format("k%03d", random.nextInt(KEYS));
        // The value carries its own write number, so a failure says which write is wrong.
        return random.nextInt(4) == 0 ? new Op(key, null) : new Op(key, "write-" + number);
    }

    /**
     * Arguments: database directory, acknowledgement file, seed, first write number, and
     * optionally a crash point and which visit to it to die on.
     */
    public static void main(String[] args) throws IOException {
        long seed = Long.parseLong(args[2]);
        int first = Integer.parseInt(args[3]);

        try (Engine engine = Engine.open(Path.of(args[0]), FLUSH_THRESHOLD_BYTES, true, dieAt(args));
             FileOutputStream acknowledged = new FileOutputStream(args[1])) {
            for (int number = first; ; number++) {          // no end: only a kill stops it
                Op op = op(seed, number);
                byte[] key = op.key().getBytes(StandardCharsets.UTF_8);
                if (op.isDelete()) {
                    engine.delete(key);
                } else {
                    engine.put(key, op.value().getBytes(StandardCharsets.UTF_8));
                }
                // The engine has returned, so this write is a promise. One byte per
                // promise: the file's length is how many were made. Unbuffered, so the
                // byte is with the operating system before the next write starts.
                acknowledged.write(1);
            }
        }
    }

    /** A hook that kills this process on the nth visit to the chosen point, or never if none was given. */
    private static Consumer<CrashPoint> dieAt(String[] args) {
        if (args.length < 6) {
            return point -> { };
        }
        CrashPoint target = CrashPoint.valueOf(args[4]);
        int[] visitsLeft = {Integer.parseInt(args[5])};     // an array, because a lambda cannot change a local
        return point -> {
            if (point == target && --visitsLeft[0] == 0) {
                // halt, not exit: exit runs shutdown hooks. halt stops the JVM here and now.
                Runtime.getRuntime().halt(DIED_ON_PURPOSE);
            }
        };
    }
}
