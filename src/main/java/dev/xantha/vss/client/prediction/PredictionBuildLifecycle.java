package dev.xantha.vss.client.prediction;

import java.util.concurrent.atomic.AtomicBoolean;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

final class PredictionBuildLifecycle {
    private final PredictionTileManager owner;

    PredictionBuildLifecycle(PredictionTileManager owner) {
        this.owner = owner;
    }

    Slots reserve(PredictionTileKey key, boolean surface, boolean farCompletion, boolean farPreview,
                  boolean companion, boolean wide, boolean second) {
        owner.activeDetailBuilds.incrementAndGet();
        if (surface) owner.activeSurfaceBuilds.incrementAndGet();
        if (farCompletion) owner.activeFarCompletions.incrementAndGet();
        if (second) owner.activeSecond.incrementAndGet();
        else if (companion) owner.activeSmallPreviews.incrementAndGet();
        else if (farPreview) owner.activeFarPreviews.incrementAndGet();
        var slots = new Slots(owner, surface, farCompletion, farPreview, farPreview ? owner.firstPreviewRing(key) : 0);
        slots.companion = companion;
        slots.wide = wide;
        slots.second = second;
        slots.fullGrid = !surface && owner.fullGrid(key);
        if (slots.fullGrid) owner.activeFullGrids.incrementAndGet();
        if (wide && !second) owner.activeWidePreviews.incrementAndGet();
        return slots;
    }

    void finish(PredictionTileKey key) {
        owner.backgroundPending.remove(key);
        owner.surfacePending.remove(key);
        if (key.equals(owner.seamPreviewKey)) owner.seamPreviewKey = null;
        if (key.equals(owner.repairing)) owner.repairing = null;
        owner.idlePending.remove(key);
        owner.refinementPending.remove(key);
        owner.cachePending.remove(key);
        owner.scopePending.remove(key);
    }

    void rejected(PredictionTileKey key) {
        owner.idlePending.remove(key);
        owner.backgroundPending.remove(key);
        owner.surfacePending.remove(key);
        owner.refinementPending.remove(key);
        owner.cachePending.remove(key);
        owner.scopePending.remove(key);
        owner.pending.remove(key);
    }

    /** Held from admission through completion, including queue cancellation/reprioritization. */
    static final class Slots implements AutoCloseable {
        private final PredictionTileManager owner;
        final boolean surface;
        final boolean farCompletion;
        final boolean farPreview;
        final int previewRing;
        boolean wide, companion, second, fullGrid;
        final long viewGeneration;
        final AtomicBoolean held;
        Slots(PredictionTileManager owner, boolean surface, boolean farCompletion, boolean farPreview, int previewRing) {
            this.owner = owner;
            this.viewGeneration = owner.previewGeneration;
            this.held = new AtomicBoolean(true);
            this.previewRing = previewRing;
            this.surface = surface;
            this.farCompletion = farCompletion;
            this.farPreview = farPreview;
        }
        @Override public void close() {
            if (!held.compareAndSet(true, false)) return;
            if (surface) owner.activeSurfaceBuilds.decrementAndGet();
            if (farCompletion) owner.activeFarCompletions.decrementAndGet();
            if (fullGrid) owner.activeFullGrids.decrementAndGet();
            if (wide && !second) owner.activeWidePreviews.decrementAndGet();
            if (second) owner.activeSecond.decrementAndGet();
            else if (companion) owner.activeSmallPreviews.decrementAndGet();
            else if (farPreview) owner.activeFarPreviews.decrementAndGet();
            owner.activeDetailBuilds.decrementAndGet();
        }
    }
}
