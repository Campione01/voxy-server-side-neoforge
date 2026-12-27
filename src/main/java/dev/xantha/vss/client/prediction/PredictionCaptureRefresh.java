package dev.xantha.vss.client.prediction;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Coalesce repeated capture refreshes while keeping resident coverage visible. Manager lock owns this state. */
final class PredictionCaptureRefresh {
    static final long QUIET_NANOS = 100_000_000L, MAX_NANOS = 500_000_000L;
    // Real terrain crosses a finished tile in strips. The columns of one mostly come within 5 to 9 s.
    static final long STRIP_QUIET_NANOS = 5_000_000_000L, STRIP_MAX_NANOS = 15_000_000_000L;
    // A strip dates a tile and its children alike, so they are due together. Their builds are out within seconds.
    static final long CHILDREN_MAX_NANOS = 10_000_000_000L;
    static final long PAUSE_NANOS = 500_000_000L;
    private record Burst(long first, long latest, boolean repeated, boolean strip, boolean started, boolean background) {
        long deadline() { return background ? 1_000_000_000L : MAX_NANOS; }
    }
    private final Map<PredictionTileKey, Burst> bursts = new HashMap<>();
    private final Map<PredictionTileKey, Long> pausedUntil = new HashMap<>();
    void changed(PredictionTileKey key, long now) {
        changed(key, now, false);
    }
    void changed(PredictionTileKey key, long now, boolean interruptedGrid) {
        changed(key, now, interruptedGrid, false);
    }
    void changed(PredictionTileKey key, long now, boolean interruptedGrid, boolean background) {
        Burst old = bursts.get(key);
        bursts.put(key, old == null || old.started()
                ? new Burst(now, now, interruptedGrid || background, false, false, background)
                : new Burst(old.first(), now, true, false, false, old.background() && background));
        pausedUntil.remove(key);
    }
    /** Another column has its first real terrain. Only for a tile that is finished and needs its build for nothing else. */
    void arrived(PredictionTileKey key, long now) {
        Burst old = bursts.get(key);
        // A column that comes during the build withdraws it. The strip has waited since its first column all the same.
        bursts.put(key, old == null ? new Burst(now, now, false, true, false, false)
                : new Burst(old.first(), now, true, old.strip(), false, false));
    }
    boolean strip(PredictionTileKey key) {
        Burst burst = bursts.get(key);
        return burst != null && burst.strip();
    }
    boolean defer(PredictionTileKey key, long now) {
        Burst burst = bursts.get(key);
        if (burst == null || burst.started()) return false;
        return burst.strip() ? now - burst.latest() < STRIP_QUIET_NANOS && now - burst.first() < STRIP_MAX_NANOS
                : burst.repeated() && now - burst.latest() < (burst.background() ? 250_000_000L : QUIET_NANOS)
                && now - burst.first() < burst.deadline();
    }
    /** Whether the strip has ended just now, so that a tile can still let its children go first. */
    boolean ended(PredictionTileKey key, long now) {
        Burst burst = bursts.get(key);
        if (burst == null || !burst.strip() || burst.started() || defer(key, now)) return false;
        long quiet = now - burst.latest() - STRIP_QUIET_NANOS, late = now - burst.first() - STRIP_MAX_NANOS;
        return Math.max(quiet, late) < CHILDREN_MAX_NANOS;
    }
    /** Whether a build would be refused, as far as it is known here. Another rule can still refuse it. */
    boolean waits(PredictionTileKey key, long now) {
        Long until = pausedUntil.get(key);
        return until != null && now - until < 0 || defer(key, now);
    }
    /** A build was refused. If another rule did it, that rule is asked again after a pause and not on every turn. */
    void refused(PredictionTileKey key, long now) {
        if (!waits(key, now)) pausedUntil.put(key, now + PAUSE_NANOS);
    }
    /** The tile needs its build for another reason by now, which does not wait for real terrain. */
    void hurry(PredictionTileKey key) {
        if (strip(key)) bursts.remove(key);
        pausedUntil.remove(key);
    }
    void started(PredictionTileKey key) {
        bursts.computeIfPresent(key, (k, burst) -> burst.strip()
                ? new Burst(burst.first(), burst.latest(), false, true, true, false) : null);
        pausedUntil.remove(key);
    }
    /** The tile has taken in every change so far. */
    void settled(PredictionTileKey key) { bursts.remove(key); pausedUntil.remove(key); }
    void retain(Set<PredictionTileKey> keys) { bursts.keySet().retainAll(keys); pausedUntil.keySet().retainAll(keys); }
    void clear() { bursts.clear(); pausedUntil.clear(); }
}
