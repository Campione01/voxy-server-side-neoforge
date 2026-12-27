package dev.xantha.vss.client.prediction;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

final class PredictionBuildMetrics {
    final java.util.concurrent.atomic.LongAdder terrainResamples = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder samplingNanos = new java.util.concurrent.atomic.LongAdder();
    // `samplingNanos` spans everything from thread start to the first vegetation
    // call, so it cannot answer "is this slow or is it waiting". These split the
    // same window into the phases that differ in nature: disk read/decode,
    // native terrain sampling, colour resolution and the synchronous commit.
    final java.util.concurrent.atomic.LongAdder diskReadNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder queueWaitNanos = new java.util.concurrent.atomic.LongAdder();
    final AtomicLong maxQueueWaitNanos = new AtomicLong();
    // P2-13: why a queued build did not run. The single `contentionDeferrals`
    // counter could not separate "the scheduler released this entry" from "a
    // resource permit was missing", which are different problems with different
    // fixes; this is what "near detail is not advancing" has to be read from.
    // Indexed by the ADMIT_* constants.
    static final int ADMIT_NOT_DESIRED = 0, ADMIT_RELEASED = 1, ADMIT_MEDIUM = 2,
            ADMIT_TERRAIN_NEEDED = 3, ADMIT_SURFACE_READY = 4,
            ADMIT_NO_PREVIOUS = 5, ADMIT_NO_RESERVATION = 6, ADMIT_NO_DETAIL_SLOT = 7,
            ADMIT_NO_SURFACE_SLOT = 8, ADMIT_CPU_BUDGET = 9, ADMIT_REASONS = 10;
    final java.util.concurrent.atomic.LongAdder[] admissionReasons =
            java.util.stream.IntStream.range(0, ADMIT_REASONS)
                    .mapToObj(i -> new java.util.concurrent.atomic.LongAdder())
                    .toArray(java.util.concurrent.atomic.LongAdder[]::new);
    final java.util.concurrent.atomic.LongAdder gridSampleNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder colorNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder exteriorNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder colorFallbackPoints = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder captureEarlyExits = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder captureDiscardNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder commitNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder diskHitBuilds = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder diskMissBuilds = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder reusedPointBuilds = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder adaptiveDisplayAccepted = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder adaptiveDisplayRejected = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder adaptiveDisplayFilled = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder decorationNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder meshingNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder cacheFastMisses = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder templateUpgrades = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder templatePartial = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder templateHinted = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder templateDirty = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder templateRestores = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder voxelRestores = new java.util.concurrent.atomic.LongAdder();
    /** Tiles of those restores that got a planting pass on the ground they came with, each counted once. */
    final java.util.concurrent.atomic.LongAdder restoresReplanted = new java.util.concurrent.atomic.LongAdder();
    // V13 write requests between far-ring reports, by stage of the saved record, per tile, and those stored.
    final java.util.concurrent.atomic.LongAdder[] voxelWriteStages = {new java.util.concurrent.atomic.LongAdder(),
            new java.util.concurrent.atomic.LongAdder(), new java.util.concurrent.atomic.LongAdder(), new java.util.concurrent.atomic.LongAdder()};
    final Map<PredictionTileKey, Integer> voxelWriteTiles = new ConcurrentHashMap<>();
    final java.util.concurrent.atomic.LongAdder voxelWritesStored = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder flightExactPromotions = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder viewRefreshes = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder viewDeferredAdmissions = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder visibleCpuNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder backgroundCpuNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> withdrawnBuilds =
            new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> withdrawalCosts =
            new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.concurrent.atomic.LongAdder withdrawnCpuNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder supersededBuilds = new java.util.concurrent.atomic.LongAdder();
    final PredictionQueueTimings visibleQueueTimings = new PredictionQueueTimings();
    final PredictionQueueTimings backgroundQueueTimings = new PredictionQueueTimings();
    final AtomicLong builtTiles = new AtomicLong();
    final java.util.concurrent.atomic.LongAdder publishedTileCount = new java.util.concurrent.atomic.LongAdder();
    final AtomicLong failedTiles = new AtomicLong();
    final AtomicLong contentionDeferrals = new AtomicLong();
    final AtomicLong inputDeferrals = new AtomicLong();
    final AtomicLong captureCancelledBuilds = new AtomicLong();
    final AtomicLong ignoredCaptureInvalidations = new AtomicLong();
    final java.util.concurrent.atomic.LongAdder captureRefreshDeferrals = new java.util.concurrent.atomic.LongAdder();
    final AtomicBoolean firstTileLogged = new AtomicBoolean();

    String diagnostics(ThreadPoolExecutor cacheExecutor) {
        return ",stageTotalMs={sample=" + samplingNanos.sum() / 1_000_000
                + ",surface=" + decorationNanos.sum() / 1_000_000
                + ",mesh=" + meshingNanos.sum() / 1_000_000
                + "}"
                // Grid includes lookup and Java refinement. JNI timings are reported by the sampler.
                + ",stageDetailMs={disk=" + diskReadNanos.sum() / 1_000_000
                + ",grid=" + gridSampleNanos.sum() / 1_000_000
                + ",color=" + colorNanos.sum() / 1_000_000
                + ",exterior=" + exteriorNanos.sum() / 1_000_000
                + ",commit=" + commitNanos.sum() / 1_000_000 + "}"
                + ",sampleFallbackPoints=" + colorFallbackPoints.sum()
                + ",adaptiveDisplay={accepted=" + adaptiveDisplayAccepted.sum()
                + ",rejected=" + adaptiveDisplayRejected.sum()
                + ",filled=" + adaptiveDisplayFilled.sum() + "}"
                + ",earlyCaptureExits=" + captureEarlyExits.sum() + ",captureDiscardMs=" + captureDiscardNanos.sum()/1_000_000 + "}"
                + ",buildSources={diskHit=" + diskHitBuilds.sum()
                + ",diskMiss=" + diskMissBuilds.sum()
                + ",reusedPoints=" + reusedPointBuilds.sum()
                + ",cacheFastMisses=" + cacheFastMisses.sum()
                + ",cacheWorkers=" + cacheExecutor.getActiveCount() + "}"
                // Queue wait is outside the `sample` window on purpose: a tile
                // that waited 200 ms and computed for 5 ms is a scheduling
                // problem, and averaging the two together hides that.
                + ",scheduling={queuedMs=" + queueWaitNanos.sum() / 1_000_000
                + ",maxQueuedMs=" + maxQueueWaitNanos.get() / 1_000_000
                + ",tilesBuilt=" + builtTiles.get()
                + ",avgQueuedMs=" + (builtTiles.get() == 0 ? 0
                        : queueWaitNanos.sum() / builtTiles.get() / 1_000_000) + "}"
                // Why a queued build did not run, by reason. Read together with
                // `scheduling`: a large `noDetailSlot`/`noSurfaceSlot` means the
                // bounded lanes are saturated, while a large `released`/`medium`
                // means admission policy itself is holding work back.
                + ",admission={notDesired=" + admissionReasons[ADMIT_NOT_DESIRED].sum()
                + ",released=" + admissionReasons[ADMIT_RELEASED].sum()
                + ",medium=" + admissionReasons[ADMIT_MEDIUM].sum()
                + ",terrainNeeded=" + admissionReasons[ADMIT_TERRAIN_NEEDED].sum()
                + ",surfaceReady=" + admissionReasons[ADMIT_SURFACE_READY].sum()
                + ",noPrevious=" + admissionReasons[ADMIT_NO_PREVIOUS].sum()
                + ",noReservation=" + admissionReasons[ADMIT_NO_RESERVATION].sum()
                + ",noDetailSlot=" + admissionReasons[ADMIT_NO_DETAIL_SLOT].sum()
                + ",noSurfaceSlot=" + admissionReasons[ADMIT_NO_SURFACE_SLOT].sum()
                + ",cpuBudget=" + admissionReasons[ADMIT_CPU_BUDGET].sum() + "}"
                + ",voxelRestores=" + voxelRestores.sum() + ",restoresReplanted=" + restoresReplanted.sum();
    }
}
