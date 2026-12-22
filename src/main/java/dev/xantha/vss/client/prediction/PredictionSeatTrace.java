package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLongArray;

/** One timeline across dimensions, like the shared CPU budget. No terrain or worker references. */
final class PredictionSeatTrace {
    static final int COVERAGE = 0, TURN = 1, SLOT = 2, BYTES = 3;
    private static final int LEVELS = PredictionTileManager.MAX_LOD_LEVEL + 1;
    private static final long PERIOD = 2_000_000_000L;
    static final int MAX_EVENTS = 512;

    private static volatile PredictionSeatTrace current;
    private static long sequence;
    private final AtomicLongArray refusals = new AtomicLongArray((LEVELS + 1) * 4);
    private final Attempt[] seats = new Attempt[Math.max(64, Runtime.getRuntime().availableProcessors())];
    private ArrayList<Event> events = new ArrayList<>();
    private long clipped, nextReport;

    private static boolean enabled() {
        var config = VSSClientConfig.CONFIG;
        return config != null && config.farDiagnostics;
    }

    private static synchronized PredictionSeatTrace getOrCreate() {
        if (current == null) current = new PredictionSeatTrace();
        return current;
    }

    // This path can run many times per planner scan. Only count, without taking the event lock.
    static void refused(PredictionTileKey key, int reason) {
        if (!enabled()) return;
        var trace = current;
        if (trace == null) trace = getOrCreate();
        int lod = key == null ? -1 : key.lod();
        trace.refusals.incrementAndGet(4 * (lod >= 0 && lod < LEVELS ? lod : LEVELS) + reason);
    }

    static final class Attempt {
        final long id = ++sequence;
        final long thread = Thread.currentThread().threadId();
        final int seat;
        String stage;
        PredictionTileKey key;
        Event opening;

        private Attempt(int seat, boolean detail) {
            this.seat = seat;
            stage = detail ? "detail" : "urgent";
        }
    }

    private static final class Event {
        final long nanos = System.nanoTime();
        final long thread = Thread.currentThread().threadId();
        final String kind;
        final long attempt;
        final int seat;
        PredictionTileKey key;
        String stage;

        Event(String kind, Attempt owner, PredictionTileKey key) {
            this.kind = kind;
            this.key = key;
            attempt = owner == null ? 0 : owner.id;
            seat = owner == null ? 0 : owner.seat;
            stage = owner == null ? "unleased" : owner.stage;
        }

        void append(StringBuilder out) {
            out.append(' ').append(kind).append('(').append(nanos).append(',').append(attempt)
                    .append(',').append(seat).append(',').append(thread).append(',').append(stage).append(',');
            if (key == null) out.append('-');
            else out.append(key.dimension().location()).append('/').append(key.tileX()).append('/')
                    .append(key.tileZ()).append('/').append(key.lod());
            out.append(')');
        }
    }

    private Event record(String kind, Attempt owner, PredictionTileKey key) {
        if (events.size() >= MAX_EVENTS) {
            clipped++;
            return null;
        }
        var event = new Event(kind, owner, key);
        events.add(event);
        return event;
    }

    // Logical seats are assigned only after actual admission. The budget holds its own lock
    // across both boundaries. Trace code never enters the budget or the tile manager.
    static Attempt begin(boolean detail) {
        if (!enabled()) return null;
        synchronized (PredictionSeatTrace.class) {
            var trace = getOrCreate();
            for (int i = 0; i < trace.seats.length; i++) {
                if (trace.seats[i] != null) continue;
                var attempt = new Attempt(i + 1, detail);
                trace.seats[i] = attempt;
                attempt.opening = trace.record("leaseStart", attempt, null);
                return attempt;
            }
            trace.clipped++;
            return null;
        }
    }

    private static boolean live(Attempt attempt) {
        return current != null && current.seats[attempt.seat - 1] == attempt;
    }

    static synchronized void end(Attempt attempt) {
        if (!live(attempt)) return;
        current.seats[attempt.seat - 1] = null;
        if (enabled()) current.record("leaseEnd", attempt, attempt.key);
    }

    static void tag(PredictionCpuBudget.Lease lease, PredictionTileKey key, String stage) {
        if (lease == null || lease.trace == null) return;
        var attempt = lease.trace;
        synchronized (PredictionSeatTrace.class) {
            if (!live(attempt) || !enabled()) return;
            attempt.key = key;
            attempt.stage = stage;
            // Attach the first tag to the original timestamp. Retags and late tags after
            // a drain get a separate event with the same attempt ID.
            if (attempt.opening != null) {
                attempt.opening.key = key;
                attempt.opening.stage = stage;
                attempt.opening = null;
            } else current.record("tag", attempt, key);
        }
    }

    static void segment(PredictionCpuBudget.Lease lease, boolean start) {
        if (lease == null || lease.trace == null) return;
        var attempt = lease.trace;
        synchronized (PredictionSeatTrace.class) {
            if (live(attempt) && enabled())
                current.record(start ? "wideStart" : "wideEnd", attempt, attempt.key);
        }
    }

    static void retag(PredictionTileKey key, String stage) {
        if (!enabled()) return;
        synchronized (PredictionSeatTrace.class) {
            if (current == null) return;
            for (var a : current.seats) {
                if (a != null && a.thread == Thread.currentThread().threadId() && a.stage.equals(stage)) {
                    a.key = key;
                    current.record("tag", a, key);
                    return;
                }
            }
        }
    }

    static void first(PredictionTileKey key) {
        if (!enabled()) return;
        synchronized (PredictionSeatTrace.class) {
            var trace = getOrCreate();
            long thread = Thread.currentThread().threadId();
            Attempt owner = null;
            for (var a : trace.seats)
                if (a != null && a.thread == thread && (owner == null || a.id > owner.id)) owner = a;
            if (owner != null && !key.equals(owner.key)) owner = null;
            trace.record("first", owner, key);
        }
    }

    static void report(long now) {
        String line = drain(now, false);
        if (!line.isEmpty()) VSSLogger.warn(line);
    }

    static void flush() {
        String line = drain(System.nanoTime(), true);
        if (!line.isEmpty()) VSSLogger.warn(line);
    }

    // Detach the batch before any formatting or logging. An in-flight lease keeps its
    // seat and ID through a drain. Disabling diagnostics discards the whole trace only.
    static String drain(long now, boolean force) {
        ArrayList<Event> events;
        long[] counts;
        long clipped, wallMs, nowNs;
        synchronized (PredictionSeatTrace.class) {
            if (!enabled()) {
                current = null;
                return "";
            }
            var trace = current;
            if (trace == null || !force && trace.nextReport != 0 && now - trace.nextReport < 0) return "";
            trace.nextReport = now + PERIOD;
            counts = new long[trace.refusals.length()];
            boolean any = false;
            for (int i = 0; i < counts.length; i++) {
                counts[i] = trace.refusals.getAndSet(i, 0);
                any |= counts[i] != 0;
            }
            if (!any && trace.events.isEmpty() && trace.clipped == 0) return "";
            nowNs = System.nanoTime();
            wallMs = System.currentTimeMillis();
            events = trace.events;
            trace.events = new ArrayList<>();
            for (var a : trace.seats) if (a != null) a.opening = null;
            clipped = trace.clipped;
            trace.clipped = 0;
        }
        var out = new StringBuilder("VSS prediction seats: wallMs=").append(wallMs)
                .append(" nowNs=").append(nowNs).append(" clipped=").append(clipped)
                .append(" refused(coverage/turn/slot/bytes)");
        for (int i = 0; i < counts.length; i += 4) {
            if ((counts[i] | counts[i + 1] | counts[i + 2] | counts[i + 3]) == 0) continue;
            out.append(" L").append(i / 4 == LEVELS ? "?" : Integer.toString(i / 4)).append('=')
                    .append(counts[i]).append('/').append(counts[i + 1]).append('/')
                    .append(counts[i + 2]).append('/').append(counts[i + 3]);
        }
        out.append(" events(ns,attempt,seat,thread,stage,dimension/x/z/lod)");
        for (var event : events) event.append(out);
        return out.toString();
    }
}
