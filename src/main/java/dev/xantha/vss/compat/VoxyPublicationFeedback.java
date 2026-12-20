package dev.xantha.vss.compat;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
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
    private final Long2LongLinkedOpenHashMap remeshes = new Long2LongLinkedOpenHashMap();
    // Only deferred edits block the strict handoff. The native pipeline already
    // tracks the original request. Never extend the deadline on another edit.
    private final VoxyPendingSections deferred = new VoxyPendingSections();
    static final long REMESH_TIMEOUT = 250_000_000L;
    private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap sentVersions = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    private long merged, timedOut, republished, staleCoalesced;
    private final long[] commitWaits = new long[512];
    private long commits, droppedSamples;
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
        failed.clear(); pendingRetries = false; remeshes.clear(); sentVersions.clear(); deferred.clear();
    }
    synchronized void retire(long position) {
        var trace = watch;
        if (trace != null) trace.event(position,GapWatch.Event.UNWATCHED);
        failed.remove(position); cancelRemesh(position);
    }
    synchronized void cancelRemesh(long position) {
        if (remeshes.remove(position) != 0) {
            var trace = watch;
            if (trace != null) trace.event(position,GapWatch.Event.CANCEL);
            sentVersions.remove(position);
            deferred.remove(position);
        }
    }
    synchronized void remesh(long position, long now) { remesh(position, now, -1); }
    synchronized void remesh(long position, long now, long version) {
        if (remeshes.size() >= 8192 && !remeshes.containsKey(position)) { droppedSamples++; return; }
        remeshes.putAndMoveToLast(position, now);
        sentVersions.put(position, version);
    }
    // A stale callback does not own a newer native request. Never cancel or
    // reissue that request just because another old result arrived.
    synchronized boolean replacementPending(long position, long version, long now) {
        if (version < 0 || !remeshes.containsKey(position) || sentVersions.get(position) != version
                || now - remeshes.get(position) >= REMESH_TIMEOUT) return false;
        staleCoalesced++;
        return true;
    }
    synchronized boolean merge(long position, long now) {
        long started = remeshes.get(position);
        if (started == 0) return false;
        if (now - started >= REMESH_TIMEOUT) {
            cancelRemesh(position);
            timedOut++;
            return false;
        }
        deferred.add(position);
        merged++;
        return true;
    }
    boolean pending(int minX, int minZ, int maxX, int maxZ) {
        return deferred.intersects(minX, minZ, maxX, maxZ);
    }
    synchronized boolean due(long now) {
        return !remeshes.isEmpty() && now - remeshes.get(remeshes.firstLongKey()) >= REMESH_TIMEOUT;
    }
    synchronized void expire(long now, java.util.Set<Long> dirty) {
        for (int i = 0; i < 256 && due(now); i++) {
            long pos = remeshes.firstLongKey();
            remeshes.removeFirstLong();
            sentVersions.remove(pos);
            timedOut++;
            if (deferred.contains(pos)) {
                dirty.add(pos);
                deferred.remove(pos);
                republished++;
            }
        }
    }
    synchronized void committed(long position) {
        var trace = watch;
        if (trace != null) trace.event(position,GapWatch.Event.MESH);
        long started = remeshes.remove(position);
        if (started != 0) {
            sentVersions.remove(position);
            deferred.remove(position);
            commitWaits[(int) (commits++ % commitWaits.length)] = System.nanoTime() - started;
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
                        "expired", timedOut, "republished", republished, "staleCoalesced", staleCoalesced));
    }
}
