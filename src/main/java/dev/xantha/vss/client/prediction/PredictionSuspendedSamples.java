package dev.xantha.vss.client.prediction;

import java.util.LinkedHashMap;
import java.util.Map;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Task-owned sample grids retained briefly across changes to view priority. */
final class PredictionSuspendedSamples {
    private static final long MAX_BYTES = 16L << 20;
    private final Map<PredictionTileKey, Grid> grids = new LinkedHashMap<>();
    private long bytes, saved, resumed, reused, evictions, waitingBytes;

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

    Hold reserveGrid(PredictionCpuBudget cpu, PredictionMemoryBudget memory,
                     ClientColumnSample[] samples, boolean far) {
        if (!cpu.reserveGrid(far)) return null;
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
            }
        }
        cpu.releaseGrid(far);
        return null;
    }

    record Identity(long revision, long capture, int axis, boolean basicSurface) { }
    private record Grid(Identity identity, ClientColumnSample[] samples, int filled, long bytes) { }

    synchronized ClientColumnSample[] take(PredictionTileKey key, Identity identity) {
        var grid = grids.remove(key);
        if (grid == null) return null;
        bytes -= grid.bytes();
        if (!identity.equals(grid.identity())) return null;
        resumed++;
        reused += grid.filled();
        return grid.samples();
    }

    void keep(PredictionTileKey key, Identity identity, ClientColumnSample[] samples, int initial) {
        int filled = 0;
        for (var sample : samples) if (sample != null) filled++;
        if (filled == 0 || filled <= initial) return;
        long weight = 128L + 8L * samples.length + 104L * filled + PredictionSampleCompaction.volumeBytes(samples);
        if (weight > MAX_BYTES) return;
        synchronized (this) {
            var previous = grids.put(key, new Grid(identity, samples, filled, weight));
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
                "resumed", resumed, "reusedPoints", reused, "evictions", evictions);
    }
}
