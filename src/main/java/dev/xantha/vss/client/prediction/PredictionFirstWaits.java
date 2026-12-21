package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionLoadingPreparation.DisplayGoal;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;

/** One clock per continuous demand. All calls hold the tile manager monitor. */
final class PredictionFirstWaits {
    static final int MAX_TRACKED = 16_384;
    static final int MAX_SAMPLES = 4_096;
    private final Map<PredictionTileKey, Demand> active = new HashMap<>();
    private final Level[] levels;
    // A coverage parent need not have an ordinary leaf goal. Retain just
    // its identity, never a resident tile, while looking for upload evidence.
    private final LinkedHashSet<PredictionTileKey> awaitingUpload = new LinkedHashSet<>();
    private long skipped;

    private static final class Demand {
        final long since;
        boolean queued, visible, vegetation;
        long revision, capture, mesh;
        Demand(long since) { this.since = since; }
    }

    private static final class Level {
        long coverage, refinement, resident;
        final Samples queue = new Samples(), visible = new Samples(), vegetation = new Samples();
    }

    // Keep exact nearest ranks within the bounded tail and an exact maximum
    // across the entire interval, even when older samples have rolled out.
    private static final class Samples {
        private long[] millis;
        private long count, maximum;
        void record(long elapsed) {
            if (millis == null) millis = new long[MAX_SAMPLES];
            long ms = Math.max(0, elapsed / 1_000_000L);
            millis[(int)(count++ % MAX_SAMPLES)] = ms;
            maximum = Math.max(maximum, ms);
        }
        String drain() {
            if (count == 0) return "0/-/-/-";
            int size = (int)Math.min(count, MAX_SAMPLES);
            Arrays.sort(millis, 0, size);
            String summary = count + "/" + millis[(size - 1) / 2] + "/"
                    + millis[(95 * size - 1) / 100] + "/" + maximum;
            count = maximum = 0;
            return summary;
        }
    }

    PredictionFirstWaits(VssLodLayout layout) {
        levels = new Level[layout.levelCount()];
        for (int i = 0; i < levels.length; i++) levels[i] = new Level();
    }

    boolean tracking(PredictionTileKey key) { return active.containsKey(key); }

    void demand(PredictionTileKey key, long now, boolean resident, boolean covered) {
        if (key.lod() < 0 || key.lod() >= levels.length || tracking(key)) return;
        if (active.size() >= MAX_TRACKED) { skipped++; return; }
        active.put(key, new Demand(now));
        var level = levels[key.lod()];
        if (resident) level.resident++;
        else if (covered) level.refinement++;
        else level.coverage++;
    }

    void withdraw(PredictionTileKey key) {
        active.remove(key);
        awaitingUpload.remove(key);
    }

    void retain(Set<PredictionTileKey> desired, Set<PredictionTileKey> surfaces,
                Set<PredictionTileKey> parents, Set<PredictionTileKey> owned) {
        active.keySet().removeIf(key -> owned.contains(key)
                || !desired.contains(key) && !surfaces.contains(key) && !parents.contains(key));
        awaitingUpload.retainAll(active.keySet());
    }

    void queued(PredictionTileKey key, long now) {
        var demand = active.get(key);
        if (demand == null || demand.queued) return;
        levels[key.lod()].queue.record(now - demand.since);
        demand.queued = true;
    }

    void goal(PredictionTile tile, DisplayGoal goal, long capture, long mesh, long now) {
        if (tile == null || tile.scopeOnly() || goal == null || goal.empty() || !goal.uploaded()
                || goal.revision() != tile.revision() || goal.captureEpoch() != capture
                || goal.meshRevision() != mesh || tile.cellAxis() < goal.axis()) return;
        visible(tile.key(), now);
    }

    private void visible(PredictionTileKey key, long now) {
        var demand = active.get(key);
        if (demand == null || demand.visible) return;
        levels[key.lod()].visible.record(now - demand.since);
        demand.visible = true;
        awaitingUpload.remove(key);
    }

    void accepted(PredictionTile tile, PredictionVoxySource.Tile projected, long capture, long mesh,
                  long now, boolean knownProjection) {
        if (knownProjection) vegetation(projected, now);
        var demand = active.get(tile.key());
        if (demand == null || demand.visible || tile.scopeOnly()) return;
        if (!projected.hasVegetation() && projected.features().isEmpty()) {
            boolean empty = true;
            for (var column : projected.columns()) {
                if (!column.runs().isEmpty()) { empty = false; break; }
            }
            if (empty) { awaitingUpload.remove(tile.key()); return; }
        }
        demand.revision = tile.revision();
        demand.capture = capture;
        demand.mesh = mesh;
        awaitingUpload.add(tile.key());
    }

    interface UploadProbe {
        boolean uploaded(PredictionTileKey key, long revision, long capture, long mesh);
    }

    void observe(UploadProbe probe, long now) {
        int limit = Math.min(4, awaitingUpload.size());
        long until = System.nanoTime() + 250_000L;
        for (int i = 0; i < limit; i++) {
            var key = awaitingUpload.removeFirst();
            var demand = active.get(key);
            if (probe.uploaded(key, demand.revision, demand.capture, demand.mesh)) visible(key, now);
            else awaitingUpload.add(key);
            if (System.nanoTime() >= until) break;
        }
    }

    void vegetation(PredictionVoxySource.Tile projected, long now) {
        var demand = active.get(projected.key());
        if (demand == null || demand.vegetation || !projected.hasVegetation()) return;
        levels[projected.key().lod()].vegetation.record(now - demand.since);
        demand.vegetation = true;
    }

    String drain() {
        var text = new StringBuilder(", firstWaitMs(n/p50/p95/max,percentileTail=")
                .append(MAX_SAMPLES).append(",active=").append(active.size())
                .append(",skippedStarts=").append(skipped).append(")");
        skipped = 0;
        for (int i = 0; i < levels.length; i++) {
            var level = levels[i];
            text.append(" L").append(i).append("{demand(coverage/refinement/resident)=")
                    .append(level.coverage).append('/').append(level.refinement).append('/').append(level.resident)
                    .append(" queue=").append(level.queue.drain())
                    .append(" visible=").append(level.visible.drain())
                    .append(" vegetation=").append(level.vegetation.drain()).append('}');
            level.coverage = level.refinement = level.resident = 0;
        }
        return text.toString();
    }
}
