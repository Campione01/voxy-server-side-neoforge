package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.PositionUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.function.LongPredicate;

/**
 * Columns to request, the urgent ones first, then the closest, then the oldest. Looking at a column never changes its
 * place. Only the neighbours of the column that started generation last go before the others of their ring.
 * The request manager's lock guards it.
 */
final class DeferredColumnQueue implements Iterable<Long> {
    /**
     * What a column needs before it can be sent. FRESH has not been looked at yet, WINDOW is outside of what the
     * server reads now, LATER only waits for its time.
     */
    enum Need {
        FRESH, GENERATION, PROBE, SYNC, READ, DIRTY, WINDOW, LATER;
        final int bit = 1 << ordinal();
    }
    private static final int NEEDS = Need.values().length;
    // Whatever changes the need of a column offers it again. In case something forgets to, every pass takes a few
    // columns in turn that have waited this long. That is minutes for a full queue, but no work worth noting.
    static final long REVIEW_NANOS = 4_000_000_000L;
    static final int REVIEWS_PER_PASS = 16;
    private static final long NOWHERE = Long.MIN_VALUE;
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private final Long2ObjectOpenHashMap<Entry> columns = new Long2ObjectOpenHashMap<>();
    private final ArrayList<Entry> active = new ArrayList<>();
    private final Rings urgent = new Rings(), normal = new Rings();
    private final int maxColumns;
    private int centerCx = Integer.MIN_VALUE, centerCz = Integer.MIN_VALUE;
    private boolean moved, reconsider;
    private int queued;
    private int reviewed;
    private long generated = NOWHERE;

    DeferredColumnQueue(int maxColumns) {
        this.maxColumns = Math.max(1, maxColumns);
    }

    boolean contains(long packed) { return columns.containsKey(packed); }
    int size() { return active.size(); }
    int queuedEntries() { return queued; }

    @Override
    public Iterator<Long> iterator() { return columns.keySet().iterator(); }

    void clear() {
        columns.clear();
        active.clear();
        normal.clear();
        urgent.clear();
        queued = 0;
        moved = reconsider = false;
        centerCx = centerCz = Integer.MIN_VALUE;
        generated = NOWHERE;
    }

    boolean remove(long packed) {
        Entry entry = columns.remove(packed);
        if (entry == null) return false;
        unlink(entry);
        Entry last = active.remove(active.size() - 1);
        if (last != entry) {
            active.set(entry.slot, last);
            last.slot = entry.slot;
        }
        return true;
    }

    void recenter(int playerCx, int playerCz) {
        if (playerCx == centerCx && playerCz == centerCz) return;
        centerCx = playerCx;
        centerCz = playerCz;
        // A full request window can skip polling for several ticks. Only the
        // next poll or capacity eviction needs distances at the latest center.
        moved = true;
        queued = active.size();
    }

    void defer(long packed) { defer(packed, false); }
    void defer(long packed, boolean priority) { offer(packed, priority); }
    void requeue(long packed, boolean priority) { offer(packed, priority); }

    /** The columns beside this one need mostly the same chunks around them, so they are the cheapest to generate next. */
    void generationStarted(long packed) { generated = packed; }

    /** Puts a column back that was looked at and cannot be sent until there is room for its need. */
    void park(long packed, boolean priority, Need need, long now) {
        putBack(packed, priority, need, now + REVIEW_NANOS);
    }

    /** Puts a column back that can be sent from this time on. */
    void parkUntil(long packed, boolean priority, long time) {
        putBack(packed, priority, Need.LATER, time);
    }

    private void putBack(long packed, boolean priority, Need need, long wake) {
        refreshRings();
        Entry entry = columns.get(packed);
        if (entry != null && entry.urgent && !priority) {
            // It was looked at before all others of its ring, so there it goes to the front.
            unlink(entry);
            entry.urgent = false;
            enqueue(entry, true);
            queued++;
        } else offer(packed, priority);
        entry = columns.get(packed);
        if (entry != null) change(entry, need, wake); // A full queue can refuse it.
    }

    private void offer(long packed, boolean priority) {
        // It failed, or has changed since. Two neighbours that keep failing would pass a single slot to each other.
        if (packed == generated) generated = NOWHERE;
        Entry entry = columns.get(packed);
        if (entry == null) {
            if (active.size() >= maxColumns && !makeRoom(packed, priority)) return;
            entry = new Entry(packed, active.size());
            columns.put(packed, entry);
            active.add(entry);
        } else {
            if (moved) {
                entry.urgent |= priority;
                entry.need = Need.FRESH;
                return;
            }
            if (!priority || entry.urgent) {
                change(entry, Need.FRESH, 0L);
                return;
            }
            unlink(entry);
            entry.need = Need.FRESH;
        }
        entry.urgent |= priority;
        if (!moved) enqueue(entry, false);
        queued++;
    }

    /** Changes what a column needs where it stands. One that was taken out is back then. */
    private void change(Entry entry, Need need, long wake) {
        if (!entry.out) take(entry);
        entry.need = need;
        entry.wake = wake;
        entry.out = false;
        entry.bucket.add(entry);
        queued++;
    }

    private void take(Entry entry) {
        entry.bucket.remove(entry);
        entry.out = true;
        queued--;
    }

    private boolean makeRoom(long packed, boolean priority) {
        refreshRings();
        Rings candidates = priority && normal.empty() ? urgent : normal;
        if (candidates.empty()) return false;
        Bucket far = candidates.last();
        if ((!priority || candidates == urgent) && ringFor(packed) >= far.ring) return false;
        return remove(far.tail.packed);
    }

    /** Takes out the next columns, whatever they need. */
    LongList pollClosestCandidates(int maxAttempts) { return new Pass(0L).next(maxAttempts, -1); }

    void pollInto(int maxAttempts, LongArrayList candidates) {
        new Pass(0L).pollInto(maxAttempts, -1, candidates);
    }

    /** Sent, discarded and already parked members must not be restored again. */
    void restoreDeferred(LongArrayList candidates, java.util.function.LongPredicate dirty) {
        if (moved) return; // The next pass rebuilds every entry from active membership.
        for (int i = 0; i < candidates.size(); i++) {
            Entry entry = columns.get(candidates.getLong(i));
            if (entry != null && entry.out) requeue(entry.packed, dirty.test(entry.packed));
        }
    }

    Pass pass(long now) { return new Pass(now); }

    /** One walk over the queue at one time. Nothing may be offered or put back before it ends. */
    final class Pass {
        private final long now;
        private Rings rings = urgent;
        private int ring = Integer.MIN_VALUE;
        private int parked;

        private Pass(long now) {
            this.now = now;
            refreshRings();
            for (int i = Math.min(REVIEWS_PER_PASS, active.size()); i > 0; i--) {
                if (++reviewed >= active.size()) reviewed = 0;
                Entry entry = active.get(reviewed);
                if (!entry.out && entry.need != Need.FRESH && entry.need != Need.LATER && now - entry.wake >= 0L)
                    change(entry, Need.FRESH, 0L);
            }
        }

        /** The columns passed over so far, because there was no room for what they need. */
        int parked() { return parked; }

        /**
         * Takes out the next columns that are fresh, that need something there is room for, or whose time has come.
         * They keep their places until they are put back or removed.
         * @param room bits of the needs that can be met now; a pass never sees more room than it had before
         */
        LongList next(int maxAttempts, int room) {
            LongArrayList candidates = new LongArrayList(Math.min(queued, Math.max(0, maxAttempts)));
            pollInto(maxAttempts, room, candidates);
            return candidates;
        }

        void pollInto(int maxAttempts, int room, LongArrayList candidates) {
            int count = candidates.size() + Math.min(queued, Math.max(0, maxAttempts));
            while (candidates.size() < count) {
                if (!collect(candidates, count, room | Need.FRESH.bit)) {
                    if (rings == normal) break;
                    rings = normal;
                    ring = Integer.MIN_VALUE;
                }
            }
        }

        /** Returns false after the last ring. */
        private boolean collect(LongArrayList candidates, int count, int room) {
            // A column that needs generation is never urgent.
            boolean generation = rings == normal && (room & Need.GENERATION.bit) != 0;
            for (Bucket bucket : rings.ordered.tailMap(ring).values()) {
                ring = bucket.ring;
                if (!bucket.offers(room, now)) {
                    parked += bucket.size;
                    ring++;
                    continue;
                }
                if (generation) follow(generated, bucket, candidates, count);
                long wake = Long.MAX_VALUE; // From now to the first of the LATER columns that stay.
                Entry entry = bucket.head;
                for (; entry != null && candidates.size() < count; entry = entry.next) {
                    if (entry.out) continue;
                    if (entry.offered(room, now)) {
                        take(entry);
                        candidates.add(entry.packed);
                        if (generation && entry.mayGenerate()) follow(entry.packed, bucket, candidates, count);
                    } else if (entry.need == Need.LATER) wake = Math.min(wake, entry.wake - now);
                }
                if (entry != null) return true;
                bucket.wake = now + wake;
                parked += bucket.size;
                ring++;
                if (candidates.size() == count) return true;
            }
            return false;
        }

        /** Takes a neighbour of this column in the ring that may wait for generation, then a neighbour of that one, and so on. */
        private void follow(long packed, Bucket bucket, LongArrayList candidates, int count) {
            while (candidates.size() < count) {
                Entry entry = beside(packed, bucket);
                if (entry == null) return;
                take(entry);
                candidates.add(packed = entry.packed);
            }
        }
    }

    private Entry beside(long packed, Bucket bucket) {
        if (packed == NOWHERE) return null;
        for (int[] side : SIDES) {
            Entry entry = columns.get(PositionUtil.packPosition(
                    PositionUtil.unpackX(packed) + side[0], PositionUtil.unpackZ(packed) + side[1]));
            if (entry != null && entry.bucket == bucket && !entry.out && entry.mayGenerate()) return entry;
        }
        return null;
    }

    void compact() {
        moved = true;
        queued = active.size();
    }

    /** For a change that can give any column another need: the next poll offers all of them again. */
    void reconsider() {
        reconsider = true;
        compact();
    }

    // Wake only queued columns whose permission changed. Keep their priority and age.
    void reconsiderBoundary(int oldX, int oldZ, int x, int z, int radius, long entering) {
        if (reconsider || active.isEmpty()) return;
        if (2 * entering >= active.size() || LodRequestManager.disjointWindows(oldX, oldZ, x, z, radius)) {
            for (int i = 0; i < active.size(); i++) {
                Entry entry = active.get(i);
                if (entry.need != Need.FRESH && PositionUtil.isOutOfRange(entry.packed, oldX, oldZ, radius)
                        != PositionUtil.isOutOfRange(entry.packed, x, z, radius)) wake(entry);
            }
        } else {
            LodRequestManager.visitEnteringColumns(oldX, oldZ, x, z, radius, this::wakeColumn);
            LodRequestManager.visitEnteringColumns(x, z, oldX, oldZ, radius, this::wakeColumn);
        }
    }

    private void wakeColumn(long packed) {
        Entry entry = columns.get(packed);
        if (entry != null && entry.need != Need.FRESH) wake(entry);
    }

    private void wake(Entry entry) {
        if (moved) entry.need = Need.FRESH;
        else change(entry, Need.FRESH, 0L);
    }

    LongOpenHashSet matchingOutside(int x, int z, int radius, LongPredicate matches) {
        LongOpenHashSet result = new LongOpenHashSet();
        // Ring links can still refer to an older center until the next poll.
        for (int i = 0; i < active.size(); i++) {
            long packed = active.get(i).packed;
            if (PositionUtil.isOutOfRange(packed, x, z, radius) && matches.test(packed)) result.add(packed);
        }
        return result;
    }

    private void refreshRings() {
        if (!moved) return;
        normal.clear();
        urgent.clear();
        for (int i = 0; i < active.size(); i++) {
            Entry entry = active.get(i);
            if (reconsider) entry.need = Need.FRESH;
            enqueue(entry, false);
        }
        moved = reconsider = false;
    }

    private int ringFor(long packed) {
        if (centerCx == Integer.MIN_VALUE || centerCz == Integer.MIN_VALUE) return 0;
        return PositionUtil.chebyshevDistance(PositionUtil.unpackX(packed), PositionUtil.unpackZ(packed), centerCx, centerCz);
    }

    private void enqueue(Entry entry, boolean first) {
        Bucket bucket = (entry.urgent ? urgent : normal).bucket(ringFor(entry.packed));
        entry.bucket = bucket;
        entry.previous = first ? null : bucket.tail;
        entry.next = first ? bucket.head : null;
        if (entry.previous == null) bucket.head = entry;
        else entry.previous.next = entry;
        if (entry.next == null) bucket.tail = entry;
        else entry.next.previous = entry;
        entry.out = false;
        bucket.add(entry);
    }

    private void unlink(Entry entry) {
        if (moved) {
            queued--;
            return;
        }
        if (!entry.out) take(entry);
        Bucket bucket = entry.bucket;
        if (entry.previous == null) bucket.head = entry.next;
        else entry.previous.next = entry.next;
        if (entry.next == null) bucket.tail = entry.previous;
        else entry.next.previous = entry.previous;
        if (bucket.head == null) (entry.urgent ? urgent : normal).remove(bucket.ring);
        entry.bucket = null;
        entry.next = entry.previous = null;
    }

    // Membership is already unique in columns. Link the same entries directly
    // instead of hashing every position into two more sets on every chunk crossing.
    private static final class Entry {
        final long packed;
        int slot;
        boolean urgent;
        boolean out; // Taken by a pass, but still in its place.
        Bucket bucket;
        Entry previous, next;
        Need need = Need.FRESH;
        long wake; // For LATER the time to send it, for the other needs the time from which it is reviewed.
        Entry(long packed, int slot) { this.packed = packed; this.slot = slot; }

        boolean offered(int room, long now) {
            return (need.bit & room) != 0 || need == Need.LATER && now - wake >= 0L;
        }

        boolean mayGenerate() { return need == Need.GENERATION || need == Need.FRESH; }
    }

    private static final class Bucket {
        final int ring;
        Entry head, tail;
        int size;
        private long wake; // Not after the time of any LATER entry.
        private final int[] needs = new int[NEEDS];
        private int present;
        Bucket(int ring) { this.ring = ring; }

        void add(Entry entry) {
            if (entry.need == Need.LATER && ((present & Need.LATER.bit) == 0 || entry.wake - wake < 0L)) wake = entry.wake;
            size++;
            if (needs[entry.need.ordinal()]++ == 0) present |= entry.need.bit;
        }

        void remove(Entry entry) {
            size--;
            if (--needs[entry.need.ordinal()] == 0) present &= ~entry.need.bit;
        }

        boolean offers(int room, long now) {
            return (present & room) != 0 || (present & Need.LATER.bit) != 0 && now - wake >= 0L;
        }
    }

    private static final class Rings {
        private final Int2ObjectOpenHashMap<Bucket> index = new Int2ObjectOpenHashMap<>();
        private final Int2ObjectAVLTreeMap<Bucket> ordered = new Int2ObjectAVLTreeMap<>();

        Bucket bucket(int ring) {
            Bucket bucket = index.get(ring);
            if (bucket == null) {
                bucket = new Bucket(ring);
                index.put(ring, bucket);
                ordered.put(ring, bucket);
            }
            return bucket;
        }
        boolean empty() { return ordered.isEmpty(); }
        Bucket last() { return index.get(ordered.lastIntKey()); }
        void remove(int ring) { index.remove(ring); ordered.remove(ring); }
        void clear() { index.clear(); ordered.clear(); }
    }
}
