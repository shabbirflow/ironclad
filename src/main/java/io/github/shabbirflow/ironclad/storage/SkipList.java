package io.github.shabbirflow.ironclad.storage;

import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Random;

/**
 * IN ONE LINE: a sorted map from keys to values of any type, built from linked
 * lists and coin flips, which is what the memtable is made of.
 *
 * It knows nothing about its keys except the comparator it is given, which is the
 * single source of the order. The memtable uses VersionedKey keys, so two versions of
 * one user key are simply two different keys here and both stay.
 *
 * Single-threaded for now, deliberately: a wrong answer here should have exactly
 * one possible cause. Concurrency is its own milestone, with these tests and the
 * JMH benchmark already in place to show what it costs.
 *
 * Invariant: walking lane 0 from the head visits every live key exactly once, in
 * ascending order of the comparator.
 */
public final class SkipList<K, V> implements Iterable<SkipList.Entry<K, V>> {

    /**
     * How many lanes there are. Half the nodes of each lane reach the next one up, so
     * the top lane holds about size / 2048 nodes, and that lane is walked one node at a
     * time. A full memtable has ~17,000 entries, so ~8 nodes: nothing. At a million
     * entries it is ~490 and lookups slow down visibly (see SkipListSizeBenchmark), so
     * raise this before ever using the list at that size.
     */
    private static final int MAX_HEIGHT = 12;

    /** Probability of promoting a node one more lane. */
    private static final double PROMOTE = 0.5;

    /**
     * One entry, handed to callers during iteration. A record, so nobody can
     * reach in and mutate the list through it.
     */
    public record Entry<K, V>(K key, V value) {}

    private static final class Node<K, V> {
        final K key;
        V value;                  // replaced in place when a key is put again
        final Node<K, V>[] next;  // one slot per lane this node reaches

        /**
         * The cast is the standard generic-array dance. `new Node&lt;K, V&gt;[height]`
         * does not compile: generics are erased at runtime while arrays check
         * element types at runtime, so a genuinely typed array of a type that no
         * longer exists is impossible. Make a raw array, assert its type.
         *
         * Safe here, and only here, because the array never leaves this class and
         * nothing but a Node&lt;K, V&gt; is ever stored in it. ArrayList has the same
         * line for the same reason.
         */
        @SuppressWarnings("unchecked")
        Node(K key, V value, int height) {
            this.key = key;
            this.value = value;
            this.next = (Node<K, V>[]) new Node[height];
        }
    }

    /** Sentinel standing left of every key, with a pointer in every lane. */
    private final Node<K, V> head = new Node<>(null, null, MAX_HEIGHT);

    private final Comparator<? super K> order;   // decides every "before" and "after" in this class
    private final Random random;
    private int height = 1;       // tallest tower currently in use
    private int size;

    public SkipList(Comparator<? super K> order) {
        this(order, new Random());
    }

    /** Takes a Random so a failing random test can be replayed exactly. */
    public SkipList(Comparator<? super K> order, Random random) {
        this.order = Objects.requireNonNull(order, "order");
        this.random = random;
    }

    public int size() {
        return size;
    }

    /** The only comparison in this class: negative when a sorts before b. */
    private int compare(K a, K b) {
        return order.compare(a, b);
    }

    /**
     * Coin flips, capped at MAX_HEIGHT. Each node decides its own height without
     * consulting anything else, which is why there is no rebalancing in this
     * class at all.
     */
    private int randomHeight() {
        int h = 1;
        while (h < MAX_HEIGHT && random.nextDouble() < PROMOTE) {
            h++;
        }
        return h;
    }

    /**
     * For each lane, the last node whose key is strictly less than the target:
     * the nodes whose pointers have to change if we splice something in here.
     *
     * This is the one loop that matters. Start in the highest lane at the head,
     * step right while the next key is still smaller, drop a lane when it is not.
     * Dropping a lane does not move sideways: it follows a lower pointer of the
     * node we are already standing on.
     */
    @SuppressWarnings("unchecked")
    private Node<K, V>[] findPredecessors(K key) {
        // One array allocated per call, in the hot path. Known cost: milestone 1.9
        // can reuse a scratch array once there are numbers to justify it.
        Node<K, V>[] predecessors = (Node<K, V>[]) new Node[MAX_HEIGHT];
        Node<K, V> current = head;
        for (int lane = height - 1; lane >= 0; lane--) {
            while (current.next[lane] != null && compare(current.next[lane].key, key) < 0) {
                current = current.next[lane];
            }
            predecessors[lane] = current;
        }
        for (int lane = height; lane < MAX_HEIGHT; lane++) {
            predecessors[lane] = head;      // lanes nobody reaches yet
        }
        return predecessors;
    }

    /**
     * The first node whose key is >= the target, or null when every key is smaller.
     * A null target means the very first node, so callers can say "from the start".
     *
     * This is the same descent as findPredecessors, kept rather than thrown away.
     * get() wants it to check for an exact match; a range scan wants it as the
     * place to start walking. One loop, two callers.
     */
    private Node<K, V> firstAtOrAfter(K key) {
        if (key == null) {
            return head.next[0];
        }
        Node<K, V> current = head;
        for (int lane = height - 1; lane >= 0; lane--) {
            // Step right while the NEXT key is still smaller: never move onto a node
            // at or past the target, so current stays strictly before it.
            while (current.next[lane] != null && compare(current.next[lane].key, key) < 0) {
                current = current.next[lane];
            }
            // Dropping a lane does not move sideways; it reads a finer pointer of
            // the node we are already standing on.
        }
        // current is the last node strictly before the target, so the first node at
        // or after it is the very next one in lane 0.
        return current.next[0];
    }

    /**
     * The first entry at or after the target, or null when nothing is. The entry may
     * hold a different key from the target, so the caller must look at what it got.
     */
    public Entry<K, V> seek(K target) {
        Node<K, V> landed = firstAtOrAfter(target);
        return landed == null ? null : new Entry<>(landed.key, landed.value);
    }

    /** The value for this key, or null when the key is not in the list. */
    public V get(K key) {
        Node<K, V> candidate = firstAtOrAfter(key);
        // firstAtOrAfter only promises >=; get needs exactly ==.
        return candidate != null && compare(candidate.key, key) == 0 ? candidate.value : null;
    }

    /**
     * Inserts the key, or replaces its value if it is already here. Returns the
     * value that was there before, or null if the key is new.
     *
     * The return value is not decoration: Memtable keeps a running byte total and
     * cannot know whether to add a whole entry or only the difference in value
     * sizes without being told what it displaced.
     */
    public V put(K key, V value) {
        Node<K, V>[] predecessors = findPredecessors(key);
        Node<K, V> existing = predecessors[0].next[0];

        if (existing != null && compare(existing.key, key) == 0) {
            V previous = existing.value;
            existing.value = value;
            return previous;
        }

        int newHeight = randomHeight();
        if (newHeight > height) {
            height = newHeight;             // the head already has pointers up here
        }

        Node<K, V> node = new Node<>(key, value, newHeight);
        for (int lane = 0; lane < newHeight; lane++) {
            node.next[lane] = predecessors[lane].next[lane];
            predecessors[lane].next[lane] = node;
        }

        size++;
        return null;
    }

    /**
     * Unlinks the key, returning the value it held, or null if it was not here.
     *
     * Physical removal, not a tombstone: this class is a sorted map and knows
     * nothing about shadowing values in older files. The engine deletes by
     * putting a tombstone instead, because a delete has to hide values that
     * already reached disk. Nothing in the write path calls this; it stays
     * because compaction in milestone 1.7 drops entries for real.
     *
     * Bugs live here. The node must be unlinked from every lane it reaches and no
     * further: predecessors[lane].next[lane] is the target only for lanes the
     * target actually occupies, which is why the loop bounds are the target's own
     * height rather than the list's.
     */
    public V remove(K key) {
        Node<K, V>[] predecessors = findPredecessors(key);
        Node<K, V> target = predecessors[0].next[0];
        if (target == null || compare(target.key, key) != 0) {
            return null;
        }

        for (int lane = 0; lane < target.next.length; lane++) {
            predecessors[lane].next[lane] = target.next[lane];
        }

        // Give back the empty top lanes, so later searches do not start above the
        // tallest node that is actually left.
        while (height > 1 && head.next[height - 1] == null) {
            height--;
        }

        size--;
        return target.value;
    }

    /** Receives a key and value without an object being created to hold them. */
    public interface EntryVisitor<K, V> {
        void visit(K key, V value);
    }

    /**
     * The same ordered walk as the iterator, but nothing is allocated per entry:
     * the lambda is created once, and the key and value are passed straight
     * through.
     *
     * Exists because a flush walks every entry, and allocating a wrapper per
     * entry turns a flush into garbage-collector work. The iterator stays for
     * callers that want a plain loop, or that need to throw a checked exception
     * from the body — which a lambda cannot.
     */
    public void visitAll(EntryVisitor<K, V> visitor) {
        for (Node<K, V> node = head.next[0]; node != null; node = node.next[0]) {
            visitor.visit(node.key, node.value);
        }
    }

    /**
     * Walks lane 0 from the first key to the last, which is every entry in
     * ascending order. This walk is what a flush writes to disk: one sweep, no
     * sorting step.
     *
     * Implementing Iterable means callers write an ordinary for-each loop, and
     * milestone 1.8 needs a real Iterator anyway to merge several of these.
     */
    @Override
    public Iterator<Entry<K, V>> iterator() {
        return iterator(null);
    }

    /**
     * Walks ascending from the first key >= from. A null from starts at the
     * beginning, which is what makes this the single implementation behind both
     * iterator() and a bounded range scan.
     */
    public Iterator<Entry<K, V>> iterator(K from) {
        return new Iterator<>() {
            // The descent runs once, here; every step after it is a lane-0 hop.
            private Node<K, V> next = firstAtOrAfter(from);

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Entry<K, V> next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Entry<K, V> entry = new Entry<>(next.key, next.value);
                next = next.next[0];
                return entry;
            }
        };
    }
}
