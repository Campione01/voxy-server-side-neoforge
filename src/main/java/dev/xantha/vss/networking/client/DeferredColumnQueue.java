package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.PositionUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import java.util.ArrayList;
import java.util.Iterator;

/** Columns to request, the urgent ones first, then the closest, then the oldest. The request manager's lock guards it. */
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

    private final Long2ObjectOpenHashMap<Entry> columns = new Long2ObjectOpenHashMap<>();
    private final ArrayList<Entry> active = new ArrayList<>();
    private final Rings urgent = new Rings(), normal = new Rings();
    private final int maxColumns;
    private int centerCx = Integer.MIN_VALUE, centerCz = Integer.MIN_VALUE;
    private boolean moved, reconsider;
    private int queued;
    private int reviewed;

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
    void defer(long packed, boolean priority) { offer(packed, priority, false); }
    void requeue(long packed, boolean priority) { offer(packed, priority, true); }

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
        if (entry != null && entry.urgent && !priority) remove(packed); // It goes back behind the urgent ones.
        requeue(packed, priority);
        entry = columns.get(packed);
        if (entry != null) entry.bucket.change(entry, need, wake); // A full queue can refuse it.
    }

    private void offer(long packed, boolean priority, boolean retry) {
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
            if (!retry && entry.bucket != null && (!priority || entry.urgent)) {
                entry.bucket.change(entry, Need.FRESH, 0L);
                return;
            }
            unlink(entry);
            entry.need = Need.FRESH;
        }
        entry.urgent |= priority;
        if (!moved) enqueue(entry);
        queued++;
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
                if (entry.bucket != null && entry.need != Need.FRESH && entry.need != Need.LATER && now - entry.wake >= 0L)
                    entry.bucket.change(entry, Need.FRESH, 0L);
            }
        }

        /** The columns passed over so far, because there was no room for what they need. */
        int parked() { return parked; }

        /**
         * Takes out the next columns that are fresh, that need something there is room for, or whose time has come.
         * @param room bits of the needs that can be met now; a pass never sees more room than it had before
         */
        LongList next(int maxAttempts, int room) {
            int count = Math.min(queued, Math.max(0, maxAttempts));
            LongArrayList candidates = new LongArrayList(count);
            if (count == 0) return candidates;
            var found = new ArrayList<Entry>(count);
            while (found.size() < count) {
                if (!collect(found, count, room | Need.FRESH.bit)) {
                    if (rings == normal) break;
                    rings = normal;
                    ring = Integer.MIN_VALUE;
                }
            }
            for (Entry entry : found) {
                unlink(entry);
                candidates.add(entry.packed);
            }
            return candidates;
        }

        /** Returns false after the last ring. Taking an entry out can remove its bucket, so that waits for the walk. */
        private boolean collect(ArrayList<Entry> found, int count, int room) {
            for (Bucket bucket : rings.ordered.tailMap(ring).values()) {
                ring = bucket.ring;
                if (!bucket.offers(room, now)) {
                    parked += bucket.size;
                    continue;
                }
                int before = found.size();
                long wake = Long.MAX_VALUE; // From now to the first of the LATER columns that stay.
                for (Entry entry = bucket.head; entry != null; entry = entry.next) {
                    if (found.size() == count) return true;
                    if (entry.offered(room, now)) found.add(entry);
                    else if (entry.need == Need.LATER) wake = Math.min(wake, entry.wake - now);
                }
                bucket.wake = now + wake;
                parked += bucket.size - (found.size() - before);
                ring++;
                if (found.size() == count) return true;
            }
            return false;
        }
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

    private void refreshRings() {
        if (!moved) return;
        normal.clear();
        urgent.clear();
        for (int i = 0; i < active.size(); i++) {
            Entry entry = active.get(i);
            if (reconsider) entry.need = Need.FRESH;
            enqueue(entry);
        }
        moved = reconsider = false;
    }

    private int ringFor(long packed) {
        if (centerCx == Integer.MIN_VALUE || centerCz == Integer.MIN_VALUE) return 0;
        return PositionUtil.chebyshevDistance(PositionUtil.unpackX(packed), PositionUtil.unpackZ(packed), centerCx, centerCz);
    }

    private void enqueue(Entry entry) {
        Bucket bucket = (entry.urgent ? urgent : normal).bucket(ringFor(entry.packed));
        entry.bucket = bucket;
        entry.previous = bucket.tail;
        entry.next = null;
        if (bucket.tail == null) bucket.head = entry;
        else bucket.tail.next = entry;
        bucket.tail = entry;
        bucket.add(entry);
    }

    private void unlink(Entry entry) {
        if (moved) {
            queued--;
            return;
        }
        Bucket bucket = entry.bucket;
        if (bucket == null) return;
        queued--;
        bucket.remove(entry);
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
        Bucket bucket;
        Entry previous, next;
        Need need = Need.FRESH;
        long wake; // For LATER the time to send it, for the other needs the time from which it is reviewed.
        Entry(long packed, int slot) { this.packed = packed; this.slot = slot; }

        boolean offered(int room, long now) {
            return (need.bit & room) != 0 || need == Need.LATER && now - wake >= 0L;
        }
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

        void change(Entry entry, Need need, long wake) {
            remove(entry);
            entry.need = need;
            entry.wake = wake;
            add(entry);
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
