package io.github.shabbirflow.ironclad.storage;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * IN ONE LINE: does a skip list lookup stay fast as the list grows?
 *
 * Only the shape matters, not the numbers. With express lanes, 10x more keys costs 2 to
 * 3 times more. Without them it costs 10x or worse, and every answer is still correct,
 * so no ordinary test would notice.
 *
 * The step to a million is steeper on purpose: 12 lanes are too few for that many keys
 * and the list no longer fits in the CPU's cache. A real memtable flushes at ~17,000.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class SkipListSizeBenchmark {

    @Param({"1000", "10000", "100000", "1000000"})     // JMH runs the whole benchmark once per value
    private int size;

    private final byte[][] probes = new byte[4_096][];
    private SkipList<byte[], byte[]> list;
    private int next;

    @Setup
    public void fill() {
        Random random = new Random(42);
        byte[] value = new byte[100];
        list = new SkipList<>(Arrays::compareUnsigned, new Random(1));
        for (int i = 0; i < size; i++) {
            byte[] key = new byte[16];
            random.nextBytes(key);
            list.put(key, value);
            // Keeps a spread of real keys to look up: every slot is overwritten as we go.
            probes[i < probes.length ? i : random.nextInt(probes.length)] = key;
        }
        for (int i = size; i < probes.length; i++) {
            probes[i] = probes[i % size];                   // small lists: repeat their keys
        }
    }

    @Benchmark
    public byte[] get() {
        return list.get(probes[next++ & (probes.length - 1)]);
    }
}
