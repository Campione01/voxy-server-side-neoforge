package dev.xantha.vss.client.prediction;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

final class PredictionBuildLifecycle<K> {
    private final PredictionTileManager owner;
    private final PredictionTileStates<K> states;
    private final AtomicInteger wideGrids = new AtomicInteger();
    private final AtomicInteger details, surfaces, completions, previews;

    PredictionBuildLifecycle(PredictionTileManager owner, PredictionTileStates<K> states) {
        this(owner, states, owner.activeDetailBuilds, owner.activeSurfaceBuilds,
                owner.activeFarCompletions, owner.activeFarPreviews);
    }

    PredictionBuildLifecycle(PredictionTileStates<K> states, AtomicInteger details, AtomicInteger surfaces,
                             AtomicInteger completions, AtomicInteger previews) {
        this(null, states, details, surfaces, completions, previews);
    }

    private PredictionBuildLifecycle(PredictionTileManager owner, PredictionTileStates<K> states,
                                     AtomicInteger details, AtomicInteger surfaces,
                                     AtomicInteger completions, AtomicInteger previews) {
        this.owner = owner;
        this.states = states;
        this.details = details;
        this.surfaces = surfaces;
        this.completions = completions;
        this.previews = previews;
    }

    Slots reserve(boolean surface, boolean farCompletion, boolean farPreview) {
        return reserve(surface, farCompletion, farPreview, false);
    }

    int wideGrids() { return wideGrids.get(); }

    Slots reserve(boolean surface, boolean farCompletion, boolean farPreview, boolean wideGrid) {
        return reserve(null, surface, farCompletion, farPreview, false, false, false, wideGrid);
    }

    Slots reserve(PredictionTileKey key, boolean surface, boolean farCompletion, boolean farPreview,
                  boolean companion, boolean wide, boolean second, boolean wideGrid) {
        if (wideGrid) wideGrids.incrementAndGet();
        details.incrementAndGet();
        if (surface) surfaces.incrementAndGet();
        if (farCompletion) completions.incrementAndGet();
        if (second) owner.activeSecond.incrementAndGet();
        else if (companion) owner.activeSmallPreviews.incrementAndGet();
        else if (farPreview) previews.incrementAndGet();
        var slots = new Slots(this, surface, farCompletion, farPreview,
                key != null && farPreview ? owner.firstPreviewRing(key) : 0);
        slots.companion = companion;
        slots.wide = wide;
        slots.second = second;
        slots.wideGrid = wideGrid;
        slots.fullGrid = key != null && !surface && owner.fullGrid(key);
        if (slots.fullGrid) owner.activeFullGrids.incrementAndGet();
        if (wide && !second) owner.activeWidePreviews.incrementAndGet();
        return slots;
    }

    void finish(K key) {
        finish(key, false);
    }

    void finish(K key, boolean yieldedGrid) {
        if (owner != null) {
            if (key.equals(owner.seamPreviewKey)) owner.seamPreviewKey = null;
            if (key.equals(owner.repairing)) owner.repairing = null;
        }
        // Flags 1..7 belong to this build. A yielded grid keeps flag 4 until releaseGrid parks its ticket.
        states.clearFlags(key, yieldedGrid ? 0xeeL : 0xfeL, 4);
    }

    /** Held from admission through completion, including queue cancellation/reprioritization. */
    static final class Slots implements AutoCloseable {
        private final PredictionBuildLifecycle<?> lifecycle;
        final boolean surface;
        final boolean farCompletion;
        final boolean farPreview;
        final int previewRing;
        boolean wide, companion, second, fullGrid, wideGrid;
        final long viewGeneration;
        final AtomicBoolean held;
        Slots(PredictionBuildLifecycle<?> lifecycle, boolean surface, boolean farCompletion, boolean farPreview, int previewRing) {
            this.lifecycle = lifecycle;
            this.viewGeneration = lifecycle.owner == null ? 0 : lifecycle.owner.previewGeneration;
            this.held = new AtomicBoolean(true);
            this.previewRing = previewRing;
            this.surface = surface;
            this.farCompletion = farCompletion;
            this.farPreview = farPreview;
        }
        @Override public void close() {
            if (!held.compareAndSet(true, false)) return;
            var owner = lifecycle.owner;
            if (surface) lifecycle.surfaces.decrementAndGet();
            if (farCompletion) lifecycle.completions.decrementAndGet();
            if (fullGrid) owner.activeFullGrids.decrementAndGet();
            if (wideGrid) lifecycle.wideGrids.decrementAndGet();
            if (wide && !second) owner.activeWidePreviews.decrementAndGet();
            if (second) owner.activeSecond.decrementAndGet();
            else if (companion) owner.activeSmallPreviews.decrementAndGet();
            else if (farPreview) lifecycle.previews.decrementAndGet();
            lifecycle.details.decrementAndGet();
        }
    }
}
