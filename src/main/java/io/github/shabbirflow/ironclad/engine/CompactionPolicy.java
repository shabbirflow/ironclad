package io.github.shabbirflow.ironclad.engine;

import java.util.Optional;

/**
 * IN ONE LINE: decides which files to merge, and nothing else — given a list of
 * file sizes it returns a range to compact, or nothing.
 *
 * A pure function over numbers, deliberately. Deciding what to merge and actually
 * merging it are separate problems, and the deciding half is where the policy
 * arguments live, so it is the half worth being able to test without touching a
 * disk.
 *
 * Size-tiered: merge a group of files of ROUGHLY EQUAL SIZE once there are enough
 * of them. Four 1 MB files become one 4 MB file, four of those become one 16 MB
 * file, and so on, so each byte is rewritten about log(N) times over its life
 * rather than once per compaction.
 */
public final class CompactionPolicy {

    /**
     * Fewer than this and a merge is not worth the rewrite; many more and files
     * pile up between compactions. Four is the usual choice and the one Cassandra
     * ships.
     */
    public static final int MIN_FILES_PER_RUN = 4;

    /**
     * Files count as "roughly equal" when the largest is within this factor of the
     * smallest. Merging a 1 MB file into a 1 GB file would rewrite a gigabyte to
     * absorb a megabyte, which is the write amplification this bound exists to
     * prevent.
     */
    public static final double SIZE_RATIO = 2.0;

    /** Which files to merge: indices [from, to) into the age-ordered list. */
    public record Run(int from, int to) {

        public int length() {
            return to - from;
        }
    }

    private CompactionPolicy() {
    }

    /**
     * Picks a run to compact, given every file's size in AGE ORDER, oldest first.
     *
     * The run must be CONTIGUOUS IN AGE, and that is a correctness requirement
     * rather than a tidiness one. A merged file takes the position of its oldest
     * input, so any file left un-merged between two inputs would sit between the
     * output and the newer data it already contains — and a read would then find
     * that in-between file's older version first and return it. Merging files 2
     * and 5 while leaving 3 and 4 alone returns stale data; merging 2, 3, 4, 5
     * cannot.
     *
     * Among the candidate runs it takes the one with the fewest total bytes, so
     * the cheapest useful work happens first and small files never accumulate
     * while a large merge is being contemplated.
     */
    public static Optional<Run> plan(long[] sizesOldestFirst) {
        Run best = null;
        long fewestBytes = Long.MAX_VALUE;

        for (int from = 0; from + MIN_FILES_PER_RUN <= sizesOldestFirst.length; from++) {
            long smallest = sizesOldestFirst[from];
            long largest = sizesOldestFirst[from];
            long total = 0;

            for (int to = from; to < sizesOldestFirst.length; to++) {
                smallest = Math.min(smallest, sizesOldestFirst[to]);
                largest = Math.max(largest, sizesOldestFirst[to]);

                // Including this file would make the run too uneven, so the run
                // ends here. Checked before the file is counted, so `total` only
                // ever holds files that are actually in the run.
                if (largest > smallest * SIZE_RATIO) {
                    break;
                }
                total += sizesOldestFirst[to];

                int length = to - from + 1;
                if (length >= MIN_FILES_PER_RUN && total < fewestBytes) {
                    best = new Run(from, to + 1);
                    fewestBytes = total;
                }
            }
        }
        return Optional.ofNullable(best);
    }
}
