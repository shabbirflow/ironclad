package io.github.shabbirflow.ironclad.engine;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: the merge-selection rules, tested as arithmetic, with no disk in
 * sight.
 *
 * Sizes are in age order, oldest first, which is the order the policy reasons in.
 */
class CompactionPolicyTest {

    private static final long MB = 1024 * 1024;

    /** Catches: compacting constantly, rewriting files to absorb almost nothing. */
    @Test
    void threeFilesAreNotWorthMerging() {
        assertThat(CompactionPolicy.plan(new long[] {MB, MB, MB})).isEmpty();
        assertThat(CompactionPolicy.plan(new long[0])).isEmpty();
    }

    /** Catches: the threshold never firing, so files accumulate without bound. */
    @Test
    void fourSimilarFilesAreMerged() {
        Optional<CompactionPolicy.Run> run = CompactionPolicy.plan(new long[] {MB, MB, MB, MB});

        assertThat(run).isPresent();
        assertThat(run.get().from()).isZero();
        assertThat(run.get().to()).isEqualTo(4);
    }

    /**
     * Catches: the write amplification this whole policy exists to bound. Merging
     * a 1 MB file into a 1 GB file rewrites a gigabyte to absorb a megabyte.
     */
    @Test
    void aMuchLargerFileIsLeftOutOfTheRun() {
        Optional<CompactionPolicy.Run> run =
                CompactionPolicy.plan(new long[] {MB, MB, MB, MB, 1000 * MB});

        assertThat(run).isPresent();
        assertThat(run.get().to()).isEqualTo(4);        // the big one is excluded
    }

    /** Catches: a lone small file dragging a big run into a pointless rewrite. */
    @Test
    void aMuchSmallerFileIsAlsoLeftOut() {
        Optional<CompactionPolicy.Run> run =
                CompactionPolicy.plan(new long[] {1, 100 * MB, 100 * MB, 100 * MB, 100 * MB});

        assertThat(run).isPresent();
        assertThat(run.get().from()).isEqualTo(1);
        assertThat(run.get().to()).isEqualTo(5);
    }

    /**
     * THE CORRECTNESS TEST of this class. The run must be contiguous in age.
     *
     * Here there are four 1 MB files, but a 100 MB file sits between them. Merging
     * the four would produce a file positioned at the oldest input's place, with
     * the 100 MB file sitting between it and the newer data it already holds — so a
     * read would find that in-between file's older version first and return it.
     *
     * Catches: a policy that groups by size while ignoring age, which returns stale
     * data rather than merely doing redundant work.
     */
    @Test
    void aRunIsNeverSplitAroundAFileThatIsLeftBehind() {
        assertThat(CompactionPolicy.plan(new long[] {MB, MB, 100 * MB, MB, MB})).isEmpty();
    }

    /**
     * Catches: expensive work being chosen over cheap work, so small files pile up
     * while large merges are preferred.
     */
    @Test
    void theCheapestRunIsChosen() {
        // Four big ones first, then four small ones. Both are valid runs; the small
        // one is a fraction of the bytes.
        Optional<CompactionPolicy.Run> run = CompactionPolicy.plan(
                new long[] {100 * MB, 100 * MB, 100 * MB, 100 * MB, MB, MB, MB, MB});

        assertThat(run).isPresent();
        assertThat(run.get().from()).isEqualTo(4);
        assertThat(run.get().to()).isEqualTo(8);
    }

    /** Catches: a run growing without limit and rewriting far more than it must. */
    @Test
    void eightSimilarFilesMergeFourAtATime() {
        long[] eight = new long[8];
        java.util.Arrays.fill(eight, MB);

        Optional<CompactionPolicy.Run> run = CompactionPolicy.plan(eight);

        assertThat(run).isPresent();
        assertThat(run.get().length()).isEqualTo(4);
        assertThat(run.get().from()).isZero();          // oldest first, so they drain in order
    }

    /**
     * Catches: the 2x bound being applied to neighbours instead of to the whole run.
     *
     * Each file here is 1.5x its neighbour, so no adjacent PAIR breaks the bound —
     * but the first and last differ by 5x. The answer is that no run exists at all:
     * within a 2x band a 1.5x gradient fits only two files, and the policy needs
     * four. A policy comparing neighbours would happily merge all five and rewrite
     * a 506-byte file to absorb a 100-byte one.
     *
     * My first version of this test asserted a run WAS found. The policy was right
     * and the test was wrong.
     */
    @Test
    void theRatioIsMeasuredAcrossTheWholeRunNotBetweenNeighbours() {
        assertThat(CompactionPolicy.plan(new long[] {100, 150, 225, 337, 506})).isEmpty();

        // Flatten the gradient and four of them fit inside the band.
        assertThat(CompactionPolicy.plan(new long[] {100, 110, 120, 130, 140})).isPresent();
    }
}
