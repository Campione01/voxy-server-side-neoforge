package dev.xantha.vss.client.prediction;

import java.util.LinkedHashMap;
import java.util.Map;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Task-owned sample grids retained briefly across changes to view priority. */
final class PredictionSuspendedSamples {
    private static final long MAX_BYTES = 16L << 20;
    private final Map<PredictionTileKey, Grid> grids = new LinkedHashMap<>();
    private long bytes, saved, resumed, reused, evictions, waitingBytes, skipped;

    final class Hold implements AutoCloseable {
        private final PredictionCpuBudget cpu;
        private final PredictionMemoryBudget.Reservation charge;
        private final boolean far;
        private final long weight;
        private boolean closed;

        Hold(PredictionCpuBudget cpu, PredictionMemoryBudget.Reservation charge, boolean far, long weight) {
            this.cpu = cpu;
            this.charge = charge;
            this.far = far;
            this.weight = weight;
        }

        @Override public void close() {
            synchronized (PredictionSuspendedSamples.this) {
                if (closed) return;
                closed = true;
                waitingBytes -= weight;
            }
            charge.close();
            cpu.releaseGrid(far);
        }
    }

    private final java.util.Map<String,Long> denied = new LinkedHashMap<>();
    private synchronized Hold rejected(String reason) {
        var config=dev.xantha.vss.config.VSSClientConfig.CONFIG;
        if (config!=null && config.farDiagnostics) denied.put(reason,denied.getOrDefault(reason,0L)+1);
        return null;
    }

    synchronized String drainCapacity() {
        String counts=denied.toString();
        denied.clear();
        return counts;
    }

    Hold reserveGrid(PredictionCpuBudget cpu, PredictionMemoryBudget memory,
                     ClientColumnSample[] samples, boolean far) {
        String reason=cpu.reserveGridResult(far);
        if (reason!=null) return rejected(reason);
        // Charge the whole array conservatively before relinquishing the column.
        long weight = 512L + 112L*samples.length + PredictionSampleCompaction.volumeBytes(samples);
        synchronized (this) {
            if (weight + waitingBytes + bytes <= MAX_BYTES) {
                var charge = memory.tryReserve(weight);
                if (charge != null) {
                    if (charge.retain(weight)) {
                        waitingBytes += weight;
                        return new Hold(cpu,charge,far,weight);
                    }
                    charge.close();
                }
                reason="heapBytes";
            } else reason="sampleBytes";
        }
        cpu.releaseGrid(far);
        return rejected(reason);
    }

    record Identity(long revision, long capture, int axis, boolean basicSurface) { }
    private record Grid(Identity identity, ClientColumnSample[] samples, int filled, long bytes) { }

    synchronized ClientColumnSample[] take(PredictionTileKey key, Identity identity) {
        var grid = grids.get(key);
        if (grid == null) return null;
        // A temporary preview must not consume a suspended finer grid.
        if (!identity.equals(grid.identity())) {
            if (identity.revision() != grid.identity().revision() || identity.capture() != grid.identity().capture())
                discard(key);
            return null;
        }
        discard(key);
        resumed++;
        reused += grid.filled();
        return grid.samples();
    }

    synchronized void discardAll(java.util.Set<PredictionTileKey> affected) {
        if (grids.isEmpty()) return;
        for (var key : affected) discard(key);
    }

    synchronized void discard(PredictionTileKey key) {
        var grid = grids.remove(key);
        if (grid != null) bytes -= grid.bytes();
    }

    void keep(PredictionTileKey key, Identity identity, ClientColumnSample[] samples, int initial,
              int pendingSeeds, boolean transientWindow) {
        int minimum = transientWindow ? Math.max(1, identity.axis()) : 1;
        // Resumed points are not counted as seeds. A fresh, already seeded grid
        // cannot earn a checkpoint unless it has outstanding surface work.
        if (pendingSeeds == 0 && samples.length - initial < minimum) {
            synchronized (this) { skipped++; }
            return;
        }
        int filled = 0, pending = 0;
        for (var sample : samples) if (sample != null) {
            filled++;
            if (sample.surfacePending()) pending++;
        }
        // Completed surface hooks also count: a fully seeded grid can still make progress.
        // Require one useful row for passing windows before walking potentially large volumes.
        int progress = filled - initial;
        if (pending >= pendingSeeds && progress < minimum) {
            synchronized (this) { skipped++; }
            return;
        }
        long weight = 128L + 8L * samples.length + 104L * filled + PredictionSampleCompaction.volumeBytes(samples);
        if (weight > MAX_BYTES) return;
        synchronized (this) {
            var previous = grids.get(key);
            if (previous != null && previous.identity().revision() == identity.revision()
                    && previous.identity().capture() == identity.capture() && previous.identity().axis() > identity.axis()) {
                skipped++;
                return;
            }
            grids.put(key, new Grid(identity, samples, filled, weight));
            bytes += weight - (previous == null ? 0 : previous.bytes());
            saved++;
            while (bytes + waitingBytes > MAX_BYTES) {
                bytes -= grids.remove(grids.keySet().iterator().next()).bytes();
                evictions++;
            }
        }
    }

    synchronized void clear() {
        grids.clear();
        bytes = 0;
    }

    synchronized Map<String, Long> statistics() {
        return Map.of("entries", (long)grids.size(), "bytes", bytes + waitingBytes, "saved", saved,
                "resumed", resumed, "reusedPoints", reused, "evictions", evictions, "skipped", skipped);
    }
}
