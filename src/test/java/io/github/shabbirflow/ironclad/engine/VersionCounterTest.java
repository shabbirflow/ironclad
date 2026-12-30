package io.github.shabbirflow.ironclad.engine;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IN ONE LINE: checks that version numbers only go up and are never shared, however many
 * threads ask at once.
 */
class VersionCounterTest {

    private static final int THREADS = 8;
    private static final int PER_THREAD = 50_000;

    /** Catches: a restart handing out the last used number again. */
    @Test
    void carriesOnFromTheNumberItWasGiven() {
        VersionCounter counter = new VersionCounter(33);

        assertThat(counter.last()).isEqualTo(33);       // looking does not use up a number
        assertThat(counter.next()).isEqualTo(34);
        assertThat(counter.next()).isEqualTo(35);
        assertThat(counter.last()).isEqualTo(35);
    }

    /**
     * Catches: two threads given one number, so one of their writes would vanish. Also
     * numbers that are unique but out of order, such as a private block per thread: a
     * number taken now must be above every number already handed out.
     */
    @Test
    void manyThreadsNeverShareANumberAndNeverGoBackwards() throws Exception {
        VersionCounter counter = new VersionCounter(0);
        long[][] taken = new long[THREADS][PER_THREAD];      // one row per thread, so they share nothing
        CountDownLatch start = new CountDownLatch(1);        // a gate: all threads wait here, then go at once
        List<Future<Integer>> backwards = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            for (long[] mine : taken) {
                backwards.add(pool.submit(() -> {
                    start.await();
                    int wrong = 0;
                    for (int i = 0; i < mine.length; i++) {
                        long alreadyOut = counter.last();
                        mine[i] = counter.next();
                        if (mine[i] <= alreadyOut) {
                            wrong++;
                        }
                    }
                    return wrong;
                }));
            }
            start.countDown();                               // open the gate
        }                                                    // close() waits for every thread to finish

        int total = THREADS * PER_THREAD;
        long different = Arrays.stream(taken).flatMapToLong(Arrays::stream).distinct().count();
        assertThat(different).as("different numbers out of %d", total).isEqualTo(total);
        assertThat(counter.last()).isEqualTo(total);         // and none was skipped
        for (Future<Integer> thread : backwards) {
            assertThat(thread.get()).as("numbers not above one already handed out").isZero();
        }
    }
}
