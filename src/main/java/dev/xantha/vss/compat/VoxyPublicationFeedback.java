package dev.xantha.vss.compat;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Failure history belongs to one renderer, never to the shared update worker. */
final class VoxyPublicationFeedback {
    private static final int RETRIES = 2;
    private static final int HISTORY = 1024;
    private record Failure(long version, boolean withdrawal, int attempts) { }
    private final Map<Long, Failure> failed = new HashMap<>();
    private volatile boolean pendingRetries;
    private static final class Flight {
        final long started;
        long version, sentAt;
        boolean deferred;
        Flight(long started, long version) { this.started = this.sentAt = started; this.version = version; }
    }
    private final Long2ObjectLinkedOpenHashMap<Flight> remeshes = new Long2ObjectLinkedOpenHashMap<>();
    // Only deferred edits block the strict handoff. The native pipeline already
    // tracks the original request. Never extend the deadline on another edit.
    private final VoxyPendingSections deferred = new VoxyPendingSections();
    static final long REMESH_TIMEOUT = 250_000_000L;
    private long merged, timedOut, republished, staleCoalesced;
    private final long[] commitWaits = new long[512];
    private long commits, droppedSamples;
    // Diagnostic samples only: collisions evict evidence, never suppress a native update.
    private final long[] positions = new long[HISTORY], versions = new long[HISTORY];
    private final byte[] masks = new byte[HISTORY];
    private long parentMeshes, emptyMasks, repeatedMasks, changedMasks;
    private final java.util.concurrent.atomic.LongAdder emptyNonRootWaits = new java.util.concurrent.atomic.LongAdder();

    void emptyNonRootWait() { emptyNonRootWaits.increment(); }
    private static int slot(long position) {
        return (int) it.unimi.dsi.fastutil.HashCommon.mix(position) & (HISTORY - 1);
    }
    private long failures, retries, exhausted, fallbackFaces, lastLog;
    private volatile long pressureYields;
    volatile GapWatch watch;

    // One renderer session, one bounded trace for the configured diagnostic columns.
    // This data never controls queue ordering or certifies an uploaded display goal.
    static final class GapWatch {
        enum Event { REQUEST, CANDIDATE, PROMOTE, TAKE, MESH, ROOT_DRAW, COVERED, UNWATCHED, CANCEL, ROOT_REMOVED }
        private static final int LIMIT = 512;
        private static final class Row {
            final long[] first = new long[Event.values().length];
            boolean changed;
        }
        final long[] points;
        final long origin;
        private final it.unimi.dsi.fastutil.longs.LongOpenHashSet columns =
                new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        private final java.util.Map<Long,Row> rows = new java.util.HashMap<>();
        private final java.util.ArrayDeque<Long> changed = new java.util.ArrayDeque<>();
        private final java.util.ArrayDeque<Long> probes = new java.util.ArrayDeque<>();
        private final long[] totals = new long[Event.values().length];
        private long scans, empty, hits, coveredRoots, overflow;

        GapWatch(long[] points, long origin) {
            this.points = points;
            this.origin = origin;
            for (long point : points) for (int lod = 0; lod <= 4; lod++) {
                int shift = lod + 5;
                columns.add(VoxyPredictionBridge.position(lod,(int)(point >> 32) >> shift,0,(int)point >> shift));
            }
        }

        synchronized void scan(int promoted, int alreadyDrawable) {
            scans++;
            if (promoted == 0) empty++;
            hits += promoted;
            coveredRoots += alreadyDrawable;
        }

        void event(long pos, Event event) {
            int lod = VoxyPredictionBridge.level(pos);
            if (lod > 4 || !columns.contains(VoxyPredictionBridge.position(lod,
                    VoxyPredictionBridge.x(pos),0,VoxyPredictionBridge.z(pos)))) return;
            if (!dev.xantha.vss.config.VSSClientConfig.CONFIG.farDiagnostics) return;
            synchronized (this) {
                totals[event.ordinal()]++;
                var row = rows.get(pos);
                if (row == null) {
                    if (rows.size() == LIMIT) { overflow++; return; }
                    rows.put(pos,row=new Row());
                }
                if (row.first[event.ordinal()] != 0) return;
                row.first[event.ordinal()] = System.nanoTime();
                if (!row.changed) { row.changed = true; changed.addLast(pos); }
                if (event == Event.MESH && lod < 4) probes.addLast(pos);
            }
        }

        // Sample only a few committed sections per tick, never under the watcher
        // lock. A resident ancestor can supply coverage before this section does.
        void sample(net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension) {
            int budget;
            synchronized (this) { budget=Math.min(8,probes.size()); }
            while (budget-- > 0) {
                Long pos;
                synchronized (this) { pos=probes.pollFirst(); }
                if (pos == null) return;
                int width = 2 << VoxyPredictionBridge.level(pos);
                int x = VoxyPredictionBridge.x(pos)*width, z = VoxyPredictionBridge.z(pos)*width;
                int y = VoxyPredictionBridge.y(pos)*width*16;
                if (StrictLodVisibility.overlayResident(dimension,x,y,z,x+width-1,y+width*16-1,z+width-1))
                    event(pos,Event.COVERED);
                else synchronized (this) { probes.addLast(pos); }
            }
        }

        synchronized String drain() {
            StringBuilder text = new StringBuilder(", nativeGap(scans/empty/new/rootReady/overflow)=")
                    .append(scans).append('/').append(empty).append('/').append(hits)
                    .append('/').append(coveredRoots).append('/').append(overflow);
            scans=empty=hits=coveredRoots=overflow=0;
            text.append(" nativeCounts(request/candidate/promote/take/mesh/rootDraw/covered/unwatched/cancel/rootRemoved)=")
                    .append(Arrays.toString(totals)).append(" firstMs");
            Arrays.fill(totals,0);
            for (int i=0; i<64 && !changed.isEmpty(); i++) {
                long pos=changed.removeFirst();
                Row row=rows.get(pos);
                row.changed=false;
                text.append(" {native=").append(VoxyPredictionBridge.x(pos)).append('/')
                        .append(VoxyPredictionBridge.y(pos)).append('/').append(VoxyPredictionBridge.z(pos))
                        .append('/').append(VoxyPredictionBridge.level(pos)).append(" ms=");
                for (int j=0;j<row.first.length;j++) {
                    if (j!=0) text.append('/');
                    text.append(row.first[j]==0 ? -1 : (row.first[j]-origin)/1_000_000L);
                }
                text.append('}');
            }
            return text.toString();
        }
    }

    synchronized boolean retry(long position, long version, boolean withdrawal) {
        failures++;
        Failure previous = failed.get(position);
        int attempts = previous != null && previous.version == version && previous.withdrawal == withdrawal
                ? previous.attempts + 1 : 1;
        // Never evict an outstanding retry for another position: a corrupt region
        // larger than the history could otherwise cycle forever through the queue.
        if (attempts > RETRIES || previous == null && failed.size() >= HISTORY) {
            failed.remove(position);
            pendingRetries = !failed.isEmpty();
            exhausted++;
            return false;
        }
        failed.put(position, new Failure(version, withdrawal, attempts));
        pendingRetries = true;
        retries++;
        return true;
    }

    void succeeded(long position, long version, boolean withdrawal) {
        if (!pendingRetries) return;
        synchronized (this) {
            Failure item = failed.get(position);
            if (item != null && item.version == version && item.withdrawal == withdrawal) failed.remove(position);
            pendingRetries = !failed.isEmpty();
        }
    }
    synchronized void resetPending() {
        Arrays.fill(versions, 0L);
        failed.clear(); pendingRetries = false; remeshes.clear(); deferred.clear();
    }
    synchronized void retire(long position) {
        var trace = watch;
        if (trace != null) trace.event(position,GapWatch.Event.UNWATCHED);
        int index = slot(position);
        if (positions[index] == position) versions[index] = 0;
        if (pendingRetries && failed.remove(position) != null) pendingRetries = !failed.isEmpty();
        cancelRemesh(position);
    }
    synchronized void cancelRemesh(long position) {
        Flight flight = remeshes.remove(position);
        if (flight == null) return;
        var trace = watch;
        if (trace != null) trace.event(position,GapWatch.Event.CANCEL);
        if (flight.deferred) deferred.remove(position);
    }
    synchronized void remesh(long position, long now) { remesh(position, now, -1); }
    synchronized void remesh(long position, long now, long version) {
        Flight current = remeshes.get(position);
        if (current != null && (current.deferred || now - current.started < REMESH_TIMEOUT)) {
            // A replacement takes over the existing request. Moving it to the tail
            // would let repeated stale callbacks postpone the final edit forever.
            // Duplicate callbacks use the latest send time, not the edit deadline.
            current.sentAt = now;
            current.version = version;
            return;
        }
        if (current != null) remeshes.remove(position);
        if (remeshes.size() >= 8192) { droppedSamples++; return; }
        remeshes.put(position, new Flight(now, version));
    }
    // A stale callback does not own a newer native request. Never cancel or
    // reissue that request just because another old result arrived.
    synchronized boolean replacementPending(long position, long version, long now) {
        Flight flight = remeshes.get(position);
        if (version < 0 || flight == null || flight.version != version
                || now - flight.sentAt >= REMESH_TIMEOUT) return false;
        staleCoalesced++;
        return true;
    }
    synchronized boolean merge(long position, long now) {
        Flight flight = remeshes.get(position);
        if (flight == null) return false;
        if (now - flight.started >= REMESH_TIMEOUT) {
            cancelRemesh(position);
            timedOut++;
            return false;
        }
        // A burst after the first edit never touches the spatial queue again.
        if (!flight.deferred) {
            deferred.defer(position);
            flight.deferred = true;
        }
        merged++;
        return true;
    }
    boolean pending(int minX, int minZ, int maxX, int maxZ) {
        return deferred.intersects(minX, minZ, maxX, maxZ);
    }
    synchronized boolean due(long now) {
        return !remeshes.isEmpty() && now - remeshes.get(remeshes.firstLongKey()).started >= REMESH_TIMEOUT;
    }
    synchronized void expire(long now, java.util.Set<Long> dirty) {
        for (int i = 0; i < 256 && due(now); i++) {
            long pos = remeshes.firstLongKey();
            Flight flight = remeshes.removeFirst();
            timedOut++;
            if (flight.deferred) {
                // Publish before dropping the handoff fence. A queued real edit
                // already covers this key: retain its original age and priority.
                if (dirty.add(pos)) republished++;
                deferred.remove(pos);
            }
        }
    }
    synchronized void committed(long position, long version, byte children) {
        if (version >= 0 && VoxyPredictionBridge.level(position) > 0) {
            parentMeshes++;
            if (children == 0) emptyMasks++;
            int index = slot(position);
            // Reserve zero for an unused slot. A matching mask does not prove identical geometry.
            if (positions[index] == position && versions[index] == version + 1) {
                if (masks[index] == children) repeatedMasks++;
                else changedMasks++;
            }
            positions[index] = position;
            versions[index] = version + 1;
            masks[index] = children;
        }
        Flight flight = remeshes.get(position);
        var trace = watch;
        if (trace != null && (flight == null || version >= flight.version)) trace.event(position,GapWatch.Event.MESH);
        // A worker can acquire a newer epoch than was sent, but an older
        // result cannot acknowledge the replacement or clear its final edit.
        if (flight != null && version >= flight.version) {
            remeshes.remove(position);
            if (flight.deferred) deferred.remove(position);
            commitWaits[(int) (commits++ % commitWaits.length)] = System.nanoTime() - flight.sentAt;
        }
    }
    synchronized void fallbackFace() { fallbackFaces++; }
    synchronized boolean shouldLog() {
        long now = System.nanoTime();
        if (lastLog != 0 && now - lastLog < 5_000_000_000L) return false;
        lastLog = now;
        return true;
    }

    static int batchLimit(int backlog, int normal) {
        return backlog >= 512 ? 8 : backlog >= 128 ? 64 : normal;
    }
    // Only the update worker writes this counter.
    void pressureYield() { pressureYields++; }
    synchronized Map<String, Object> snapshot() {
        long[] sorted = Arrays.copyOf(commitWaits, (int) Math.min(commits, commitWaits.length));
        Arrays.sort(sorted);
        long p95 = sorted.length == 0 ? 0 : sorted[(sorted.length * 95 - 1) / 100];
        return Map.of("failures", failures, "retries", retries, "exhausted", exhausted,
                "neighborFallbacks", fallbackFaces, "pressureYields", pressureYields,
                "remeshCommitSamples", commits, "remeshCommitP95Nanos", p95,
                "pendingCommitSamples", remeshes.size(), "droppedCommitSamples", droppedSamples,
                "inFlight", Map.of("merged", merged, "deferred", deferred.size(),
                        "expired", timedOut, "republished", republished, "staleCoalesced", staleCoalesced,
                        "occupancy", Map.of("parentMeshes", parentMeshes, "emptyMasks", emptyMasks,
                                "sameVersionSameMask", repeatedMasks, "sameVersionChangedMask", changedMasks,
                                "emptyNonRootWaits", emptyNonRootWaits.sum())));
    }
}
