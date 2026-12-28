package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionDispatch.Wait;
import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionDemandChanged;
import dev.xantha.vss.client.prediction.PredictionTileManager.SurfaceCacheAttempt;

final class PredictionTileBuild implements Runnable {
    private final PredictionTileManager owner;
    private final PredictionBuildMetrics metrics;
    private final PredictionTileKey key;
    private final VssLodLayout tileLayout;
    private final boolean surface, cacheOnly, idle, scopePromoted, finishedCacheOnly;
    private final long revision, navigation, enqueueNanos;
    private final int buildSurfaceSettings;
    private final PredictionCpuBudget.Reservation cpuReservation;
    private final PredictionBuildLifecycle.Slots buildSlots;

    PredictionTileBuild(PredictionTileManager owner, PredictionTileKey key, boolean surface, long enqueueNanos,
                        boolean cacheOnly, long revision, boolean idle, VssLodLayout tileLayout,
                        PredictionCpuBudget.Reservation cpuReservation, PredictionBuildLifecycle.Slots buildSlots,
                        int buildSurfaceSettings, boolean scopePromoted, boolean finishedCacheOnly, long navigation) {
        this.owner = owner;
        this.metrics = owner.metrics;
        this.key = key;
        this.tileLayout = tileLayout;
        this.surface = surface;
        this.cacheOnly = cacheOnly;
        this.idle = idle;
        this.scopePromoted = scopePromoted;
        this.finishedCacheOnly = finishedCacheOnly;
        this.cpuReservation = cpuReservation;
        this.buildSlots = buildSlots;
        this.revision = revision;
        this.navigation = navigation;
        this.buildSurfaceSettings = buildSurfaceSettings;
        this.enqueueNanos = enqueueNanos;
    }

    private String exitStage = "prepare";
    private PredictionMemoryBudget.Reservation reservation;
    private PredictionCpuBudget.Lease cpuLease;
    private PredictionDiskCache.Lease diskLease;
    private boolean continueSurface;
    private boolean buildAdmitted;
    private ClientColumnSample[] resumableGrid;
    private PredictionSuspendedSamples.Identity resumeIdentity;
    private int seedSamples, pendingSeeds;
    private boolean resumedGrid;
    private LegacyGridWait.Attempt gridAttempt;
    // Keep ownership across canopy generation and publication, including the strip path.
    static final ThreadLocal<PredictionTileBuild> ACTIVE = new ThreadLocal<>();
    PredictionInputWait unclaimed;
    PredictionTile structureBase;
    PredictionVoxelData.StructureWait expectedStructures;

    static PredictionWorkDeferred holdStructures(PredictionWorkDeferred deferred) {
        var build = ACTIVE.get();
        if (build != null) build.unclaimed = deferred.wait;
        return deferred;
    }

    @Override
    public void run() {
        long buildStartedNanos = System.nanoTime();
        long buildCpuStart = PredictionTileManager.currentCpuNanos();
        boolean visibleBuild = owner.viewWork(key, surface);
        long waitNanos = buildStartedNanos - enqueueNanos;
        metrics.queueWaitNanos.add(waitNanos);
        metrics.maxQueueWaitNanos.accumulateAndGet(waitNanos, Math::max);
        ClientTerrainSampler.SamplingScope terrainRequest = null;
        PredictionDecorationRange.Scope decorationRequest = null;
        PredictionDecorationLevel.GroundScope groundRequest = null;
        var buildOutcome = PredictionMemoryBudget.BuildOutcome.CANCELLED;
        boolean captureDeferred = false;
        PredictionDenseAdmission.Run denseRun = null;
        LegacyGridWait.Ticket yieldedGrid = null;
        if (owner.dirtyTiles.contains(key) && owner.ready.containsKey(key)) {
            synchronized (owner) {
                captureDeferred = owner.captureRefresh.defer(key, System.nanoTime());
            }
        }
        // Read content validity and its epoch together; terrain generation stays outside the lock.
        final long captureEpoch;
        final boolean retainSurface, localEdit, strip;
        synchronized (owner) {
            captureEpoch = owner.captureEpochs.getOrDefault(key, 0L);
            if (!surface && !cacheOnly)
                denseRun = owner.denseAdmission.begin(key, Thread.currentThread().getId(), buildCpuStart);
            retainSurface = !owner.invalidatedSurfaces.contains(key);
            localEdit = owner.localSurfaceEdits.contains(key);
            // Only the surface lane settles a tile that lay partly outside the placement range.
            strip = !cacheOnly && owner.captureRefresh.strip(key) && !owner.partialSurfaceRanges.containsKey(key);
        }
        owner.detailEvent(key,cacheOnly?"cache-running":"generation-running");
        owner.activeBuildThreads.add(Thread.currentThread());
        owner.runningTileBuilds.add(key);
        try {
            if (captureDeferred) { metrics.captureRefreshDeferrals.increment(); return; }
            if (!owner.captureCurrent(key, captureEpoch, revision)) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NOT_DESIRED].increment();
                return;
            }
            if (!cacheOnly && owner.deferBackground(key, surface)) { owner.detailEvent(key,"view-deferred");metrics.viewDeferredAdmissions.increment(); return; }
            if (idle && (!owner.idleAdmissionReady() || !owner.idleTargets.containsKey(key))) return;
            // A queued coverage/scope task may have become ordinary work.
            // Release it for bounded admission instead of filling the CPU.
            if (!cacheOnly && !(surface && owner.visibleSurface(key)) && owner.ordinaryRefinement(key) && !owner.refinementPending.contains(key)) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_RELEASED].increment();
                return;
            }
            if (!cacheOnly && !owner.localWorkAllowed(key, surface)) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_MEDIUM].increment();
                return;
            }
            if (!cacheOnly && !surface && !owner.terrainBuildNeeded(key)) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_TERRAIN_NEEDED].increment();
                return;
            }
            if (surface && !owner.surfaceBuildReady(key)) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_SURFACE_READY].increment();
                return;
            }
            PredictionTile previousTerrain = surface ? owner.ready.get(key) : null;
            if (surface && previousTerrain == null) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_PREVIOUS].increment();
                return;
            }
            boolean workerUrgent = !idle && (owner.urgentDirty(key)
                    || surface && owner.visibleSurface(key) || !surface && owner.voxyDetail(key)
                    || !surface && (owner.ready.get(key) == null || owner.mediumCoverageWork(key))
                    || PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus));
            // A queued grid may have crossed a view change. Recheck only
            // before taking the first lease, never inside a running grid.
            if (!cacheOnly && !surface && key.lod()>=3 && !cpuReservation.gridResume) {
                synchronized (owner) {
                    if (owner.effectivelyDesired(key) && owner.holdOuter(key)) {
                        owner.deferOuter(key);
                        return;
                    }
                }
            }
            // Keep queued capacity until all validity checks pass, then
            // transfer it to execution under the budget's single lock.
            cpuLease = cacheOnly ? null : cpuReservation.acquire(workerUrgent);
            PredictionSeatTrace.tag(cpuLease,key,buildSlots!=null && buildSlots.wide
                    ? (buildSlots.second ? "wide2" : "wide") : surface ? "surface" : "terrain");
            if (!cacheOnly && cpuLease == null) {
                owner.recordBudgetRefusal(key, tileLayout, surface ? Stage.SURFACE : Stage.TERRAIN, Wait.CPU);
                owner.detailEvent(key,"cpu-budget");metrics.admissionReasons[PredictionBuildMetrics.ADMIT_CPU_BUDGET].increment();
                // The task already waited in the executor queue. Let the
                // next planner tick decide when to retry; adding another
                // wall-clock backoff here would restart a detail delay
                // that may have elapsed while this worker was waiting.
                return;
            }
            // Lease acquisition can span a camera update. Check before opening any sampler context.
            if (!cacheOnly && !owner.buildCurrent(key, captureEpoch, revision, 0, surface, false, null)) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NOT_DESIRED].increment();
                return;
            }
            decorationRequest = owner.decorationRange.enter();
            ACTIVE.set(this);
            if (surface && !owner.sampler.basicInteriorTerrain())
                groundRequest = new PredictionDecorationLevel.GroundScope(owner.sampler, owner.capturedTerrain);
            boolean previewSurface=surface && !cacheOnly && owner.farTemplatePreview(key);
            // Decide at execution time, after queue wait. Keep the existing completion slot
            // and the resident preview until the normal exact publisher accepts the result.
            boolean templateBuild = surface && !cacheOnly && owner.templateMode(key);
            boolean promote = !templateBuild && !previewSurface && !cacheOnly && buildSlots != null && buildSlots.farCompletion
                    && owner.farCompletion(key) && owner.flight.approaching(owner.cameraBlockX,owner.cameraBlockZ,
                    previousTerrain.baseBlockX(),previousTerrain.baseBlockZ(),previousTerrain.spanBlocks(),
                    owner.farDecorationRadius(),System.nanoTime());
            boolean approximateSurface=templateBuild || previewSurface || surface && !cacheOnly && !promote && owner.useFarSurface(key);
            // A queued preview or wide completion can change bands while the camera moves.
            // Yield through the same surface-band handoff instead of starting exact work.
            if (buildSlots != null && buildSlots.farPreview != previewSurface
                    || surface && !cacheOnly && !approximateSurface && !PredictionWorkOrder.surfaceTile(key,tileLayout)) {
                continueSurface = true;
                return;
            }
            if (surface && !cacheOnly && !approximateSurface) {
                int span = tileLayout.tileBlocks(key.lod());
                owner.vegetationForBuild(buildSurfaceSettings).deferIfRenderingBusy(key.tileX() * span,
                        key.tileZ() * span, span, 1,
                        () -> owner.buildCurrent(key, captureEpoch, revision, previousTerrain.cellAxis(), true, false, null));
            }
            boolean noBuilder;
            synchronized (owner) {
                // Tasks already queued must honor the same workspace handoff.
                if (owner.reclaimAdmissionTarget != null && !key.equals(owner.reclaimAdmissionTarget)) return;
                synchronized (owner.memoryBudget) {
                    reservation = cacheOnly ? owner.memoryBudget.tryReserveRestore()
                            : owner.memoryBudget.tryReserveBuild(surface ? PredictionMemoryBudget.BuildKind.SURFACE
                            : PredictionMemoryBudget.BuildKind.TERRAIN);
                    noBuilder = reservation==null && !cacheOnly && VSSClientConfig.CONFIG.farDiagnostics
                            && owner.memoryBudget.activeBuildCount()>=owner.memoryBudget.buildLimit();
                }
                if (reservation != null && key.equals(owner.reclaimAdmissionTarget)) owner.reclaimAdmissionTarget = null;
            }
            if (reservation == null) {
                owner.budgetGate(key, tileLayout, cacheOnly ? Stage.CACHE : surface ? Stage.SURFACE : Stage.TERRAIN,
                        Wait.MEMORY,noBuilder);
                owner.detailEvent(key,"memory-budget");metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_RESERVATION].increment();
                return;
            }
            if (!cacheOnly) owner.requireBuildCurrent(key, captureEpoch, revision, 0, surface, false, null);
            if (!surface && !cacheOnly) owner.watchTerrainStart(key);
            terrainRequest = owner.sampler.terrainRequest();
            byte[] voxelIdentity = owner.diskCache == null ? null : owner.voxelContentIdentity();
            PredictionTile voxelResident = owner.ready.get(key);
            var hint = owner.diskCache == null || voxelResident == null ? PredictionDiskCache.TerrainHint.NONE
                    : owner.diskCache.cachedTerrainHint(PredictionTileManager.diskKey(key));
            boolean sameAxis = cacheOnly && voxelResident != null && hint.axis() == voxelResident.cellAxis();
            boolean lookupUpgrade = owner.diskCache != null && !surface && voxelResident != null && !cacheOnly
                    && (owner.diskCache.terrainProbePending(PredictionTileManager.diskKey(key)) || hint.axis() > voxelResident.cellAxis());
            boolean lookupVoxels = voxelResident == null || lookupUpgrade
                    || cacheOnly && (!sameAxis || (surface ? hint.sameAxisUpgrade(voxelResident) : owner.cachedUpgrade(key)));
            if (owner.diskCache != null && !owner.dirtyTiles.contains(key) && lookupVoxels) {
                long readStarted = System.nanoTime();
                try (var lease = owner.diskCache.lease(PredictionDiskCache.Key.voxels(key.tileX(),key.tileZ(),key.lod()))) {
                    PredictionVoxelCache.Data saved;
                    try (var stageRead = cacheOnly && voxelResident==null && PredictionTileManager.horizonKey(key)
                            && VSSClientConfig.CONFIG.predictionFarDecorations
                            ? PredictionVoxelCache.staged(key,owner.new TerrainHandoff(lease,revision,captureEpoch,scopePromoted))
                                    .budget(owner.memoryBudget).observe(VSSClientConfig.CONFIG.farDiagnostics?owner.stageMemory:null) : null) {
                        saved = owner.diskCache.readVoxels(lease,key,buildSurfaceSettings,voxelIdentity,owner.restoreTemplates());
                    }
                    owner.requireCaptureCurrent(key,captureEpoch,revision);
                    if (saved != null && (!lease.valid() || saved.voxels().axis() > tileLayout.cellAxis(key.lod()))) saved = null;
                    if (saved != null && saved.voxels().approximateDecorations()
                            && !VSSClientConfig.CONFIG.predictionFarDecorations) saved = saved.terrainOnly();
                    if (saved != null && PredictionVoxelCache.improves(saved, voxelResident)) {
                        // Restoring a tile bypasses TerrainGrid. It can predate the first city response.
                        var cached = saved.voxels();
                        if (cached.step() <= 16 && owner.decorationAllowed(key))
                            owner.cityHints.observeArea(cached.baseX() - 16, cached.baseZ() - 16, cached.span() + 32);
                        buildAdmitted = true;
                        var completed = saved.restore(owner.meshIds.incrementAndGet(),
                                scopePromoted && (voxelResident == null || voxelResident.scopeOnly()),voxelResident);
                        completed.data().restored = true;
                        if (owner.publishTile(completed,reservation,revision,captureEpoch,false,false,true,PredictionRelief.of(completed))) {
                            reservation.completeBuild(completed.retainedHeapBytes(),0,false); reservation = null;
                            owner.followSettledChildren(key, false);
                            if (completed.data().voxyTile != saved.voxels())
                                owner.persistVoxels(completed,revision,captureEpoch,buildSurfaceSettings,voxelIdentity);
                            owner.restoredViewTile(completed);
                            if (saved.completedTemplates()) metrics.templateRestores.increment();
                            metrics.voxelRestores.increment(); metrics.builtTiles.incrementAndGet();
                            continueSurface = owner.surfaceBuildReady(key);
                        }
                        return;
                    }
                } finally { metrics.diskReadNanos.add(System.nanoTime()-readStarted); }
            }
            // A same-axis miss cannot be repaired by reading the legacy terrain at this axis.
            // Keep the hint for later coverage, along with the quality just learned.
            if (finishedCacheOnly || sameAxis && !surface) return;
            if (surface) {
                // Decoration owns world-coordinate voxels, not the terrain sampling grid.
                // Attach it to the current immutable terrain instead of waiting for final
                // terrain resolution and replaying the complete density/colour build.
                buildAdmitted = true;
                if (!cacheOnly && !PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus)) owner.mediumSinceSurface.set(0);
                long surfaceStarted = System.nanoTime();
                owner.requireBuildCurrent(key, captureEpoch, revision, previousTerrain.cellAxis(), true, cacheOnly, null);
                var base = previousTerrain.data().templatesOnly && !templateBuild
                        ? PredictionFarDecorations.asPreview(previousTerrain.data().voxyTile)
                        : previousTerrain.data().voxyTile;
                var vegetation=approximateSurface ? null : owner.vegetationForBuild(buildSurfaceSettings);
                java.util.function.BooleanSupplier currentSurface=() ->
                        (cacheOnly || templateBuild == owner.templateMode(key))
                                && owner.buildCurrent(key,captureEpoch,revision,previousTerrain.cellAxis(),true,cacheOnly,null);
                var cachedPlants=cacheOnly ? vegetation.restoreForRendering(base.baseX(),base.baseZ(),
                        base.span(),1,tileLayout.trees(),owner.editedCells::contains,currentSurface) : null;
                var plants=approximateSurface ? PredictionVegetation.Tile.EMPTY : cacheOnly ? cachedPlants.tile()
                        : vegetation.tileForRendering(base.baseX(),base.baseZ(),base.span(),1,tileLayout.trees(),owner.editedCells::contains,currentSurface);
                boolean complete=!previewSurface && (!cacheOnly || cachedPlants.complete());
                owner.requireBuildCurrent(key, captureEpoch, revision, previousTerrain.cellAxis(), true, cacheOnly, null);
                if(cacheOnly)owner.surfaceCacheAttempts.put(key,new SurfaceCacheAttempt(captureEpoch,revision,buildSurfaceSettings));
                var cities = owner.cityHints.cacheSnapshot(base.baseX(), base.baseZ(), base.span()).buildings();
                PredictionVoxySource.Tile surfaceVoxels;
                PredictionWorkDeferred structures = null;
                if (previewSurface) {
                    var turn=owner.new PreviewTurn(previousTerrain,owner.farDecorations(),buildSlots,captureEpoch,
                            buildSurfaceSettings,revision,()->currentSurface.getAsBoolean() && owner.farTemplatePreview(key));
                    try (var scope=turn.range.enter()) {
                        var continuation=turn.begin();
                        PredictionFarDecorations.PreviewSegment part;
                        PredictionSeatTrace.segment(cpuLease,true);
                        try {
                            part=turn.owner.previewRegion(base,previousTerrain.samples(),cities,tileLayout.trees(),
                                    owner.editedCells::contains,turn,turn.version,continuation,PredictionTileManager.REGION_AREA,Long.MAX_VALUE);
                        } finally {
                            PredictionSeatTrace.segment(cpuLease,false);
                        }
                        surfaceVoxels=turn.finish(part,buildSlots,reservation);
                        if (surfaceVoxels == null) reservation = null;
                        structures = part.deferred();
                    }
                } else if (templateBuild) {
                    var waiting = previousTerrain.data().structures;
                    boolean reuse = waiting != null && PredictionTileManager.samePreviewMask(
                            waiting.range(), PredictionDecorationRange.current(), key);
                    var pass = owner.farDecorations().templatesOnly(base,previousTerrain.samples(),cities,
                            tileLayout.trees(),owner.editedCells::contains,currentSurface,reuse);
                    structures = pass.deferred();
                    if (reuse && structures != null) {
                        owner.waitForStructures(previousTerrain, structures);
                        return;
                    }
                    structureBase = reuse ? previousTerrain : null;
                    expectedStructures = waiting;
                    surfaceVoxels = pass.tile();
                } else if (approximateSurface) {
                    var completion = owner.farDecorations().build(base,cities,tileLayout.trees(),
                            owner.editedCells::contains,()->currentSurface.getAsBoolean() && owner.farRegion(key),true,null);
                    surfaceVoxels = completion.tile();
                    plants = completion.placement();
                } else {
                    surfaceVoxels = base.withVegetation(plants,cities,complete);
                }
                if (!cacheOnly && templateBuild != owner.templateMode(key)) throw new PredictionDemandChanged("template-mode");
                if (previewSurface && surfaceVoxels==null) {
                    // No publication, weather pass, coverage update or disk write on a yield.
                    metrics.decorationNanos.add(System.nanoTime()-surfaceStarted);
                    continueSurface=true;
                } else {
                    if(approximateSurface)complete=surfaceVoxels.surfaceComplete();
                    if(!complete && !approximateSurface && retainSurface)surfaceVoxels=surfaceVoxels.retainFeatures(base);
                    if (previewSurface) owner.watchWeather(key,true);
                    var completed = owner.withPlants(previousTerrain, surfaceVoxels, plants, templateBuild,
                            (!complete || approximateSurface) && retainSurface ? previousTerrain : null);
                    if (structures != null) completed.data().deferStructures(structures);
                    if (previewSurface) owner.watchWeather(key,false);
                    if (templateBuild) {
                        var before = previousTerrain.data();
                        if (before.templatesOnly && before.voxyTile.surfaceComplete()) metrics.templateUpgrades.increment();
                        if (!completed.data().completedTemplates) metrics.templatePartial.increment();
                        if (before.hintedTerrain) metrics.templateHinted.increment();
                        if (owner.dirtyTiles.contains(key)) metrics.templateDirty.increment();
                    }
                    if (!complete && !approximateSurface && retainSurface)
                        completed.data().weatherPending = PredictionVoxelCache.weatherStillPending(surfaceVoxels, previousTerrain);
                    metrics.decorationNanos.add(System.nanoTime() - surfaceStarted);
                    // Plants read from the vegetation cache are no planting.
                    completed.data().restored = cacheOnly && previousTerrain.data().restored;
                    if (owner.publishTile(completed, reservation, revision, captureEpoch, true, complete && !approximateSurface,
                            owner.storedTiles.contains(key), PredictionRelief.of(completed))) {
                        reservation.completeBuild(completed.retainedHeapBytes(), 0, false);
                        reservation = null;
                        if (!cacheOnly && previousTerrain.data().restored) metrics.restoresReplanted.increment();
                        if(promote)metrics.flightExactPromotions.increment();
                        // A partial cache hit can be the only visible stand of trees.
                        // Retain its boxes at stage zero without certifying weather.
                        if (complete || cacheOnly && !surfaceVoxels.approximateDecorations() && surfaceVoxels.hasVegetation()
                                || approximateSurface && (surfaceVoxels.levels() != null
                                || PredictionVoxelCache.finePreview(surfaceVoxels)))
                            owner.persistVoxels(completed,revision,captureEpoch,buildSurfaceSettings,voxelIdentity);
                        metrics.builtTiles.incrementAndGet();
                    }
                    continueSurface=!complete;
                }
                return;
            }
            new TerrainGrid().build(owner, key, lookupUpgrade, captureEpoch, retainSurface, localEdit, strip,
                    previousTerrain, voxelIdentity, buildStartedNanos);
        } catch (LegacyGridWait.Yield pause) {
            if (gridAttempt == null || gridAttempt.next == null) throw pause;
            yieldedGrid = gridAttempt.next;
        } catch (LegacyGridWait.Withdraw stale) {
            owner.gridWait.stale.increment();
            buildAdmitted = false;
        } catch (PredictionDemandChanged changed) {
            // Grace can expire between planning turns. First observation is the fallback split.
            if (denseRun != null && changed.reason.equals("no-demand"))
                owner.denseAdmission.lostDemand(key, PredictionTileManager.CPU_TIMES::getThreadCpuTime);
            // A turn/zoom is immediately retryable. Preserve the old tile,
            // release all leases in finally, and never create failure backoff.
            owner.detailEvent(key, "superseded");
            metrics.supersededBuilds.increment();
            metrics.withdrawnBuilds.computeIfAbsent((surface ? "surface/" : "terrain/") + changed.reason,
                    ignored -> new java.util.concurrent.atomic.LongAdder()).increment();
            long cost = Math.max(0, PredictionTileManager.currentCpuNanos() - buildCpuStart);
            metrics.withdrawnCpuNanos.add(cost);
            // Total cost of the cancelled build, grouped by exit site (not exclusive stage CPU).
            metrics.withdrawalCosts.computeIfAbsent((surface ? "surface/" : "terrain/") + changed.reason + "/" + exitStage,
                    ignored -> new java.util.concurrent.atomic.LongAdder()).add(cost);
            if (resumableGrid != null && navigation == owner.navigationGeneration
                    && !changed.reason.equals("no-demand") && !changed.reason.equals("real-coverage")
                    && (owner.desiredKeys.contains(key) || owner.voxyDetail(key) || resumedGrid)
                    && !owner.dirtyTiles.contains(key) && !owner.voxyOwnedTiles.contains(key)
                    && owner.captureContentCurrent(key, captureEpoch, revision)) {
                boolean passing = changed.reason.equals("transit") || changed.reason.equals("near-preload")
                        || owner.nearPreload.transit() != null;
                owner.suspendedSamples.keep(key, resumeIdentity, resumableGrid, seedSamples, pendingSeeds, passing && !resumedGrid);
                // Capture invalidation can race the volume accounting above.
                if (navigation != owner.navigationGeneration || !owner.captureContentCurrent(key, captureEpoch, revision)
                        || owner.dirtyTiles.contains(key) || owner.voxyOwnedTiles.contains(key))
                    owner.suspendedSamples.discard(key);
            }
        } catch (PredictionGridWait wait) {
            // Save progress only for the original demand. The usual finally releases CPU,
            // build memory and pending flags; the producer is never cancelled by a follower.
            if (owner.keepWaitingGrid(key, resumeIdentity, resumableGrid, seedSamples, pendingSeeds,
                    captureEpoch, revision, navigation))
                owner.gridWaits.defer(key, wait.ready, System.nanoTime(), captureEpoch, revision, navigation);
        } catch (PredictionWorkDeferred deferred) {
            owner.detailEvent(key,deferred.input ? "input" : "contention");
            (deferred.input ? metrics.inputDeferrals : metrics.contentionDeferrals).incrementAndGet();
            owner.keepWaitingGrid(key, resumeIdentity, resumableGrid, seedSamples, pendingSeeds,
                    captureEpoch, revision, navigation);
            // The owning chunk build will populate the shared cache. Give
            // this worker back to other terrain instead of parking it.
            if (!owner.closed && !owner.paused && revision == owner.meshRevision.get() && owner.effectivelyDesired(key)) {
                owner.deferredUntil.put(key, System.nanoTime() + deferred.retryNanos);
                owner.wantAgain(key, deferred);
            }
        } catch (java.util.concurrent.CancellationException cancelled) {
            // Lifecycle cancellation is immediately retryable after resume.
            // A backend declining a still-current tile needs backoff so it
            // cannot monopolize the first execution slot every replan.
            if (!owner.closed && !owner.paused && revision == owner.meshRevision.get()
                    && navigation == owner.navigationGeneration
                    && !Thread.currentThread().isInterrupted() && owner.effectivelyDesired(key)
                    && captureEpoch == owner.captureEpochs.getOrDefault(key, 0L)) {
                owner.failedAt.put(key, System.nanoTime());
            }
        } catch (OutOfMemoryError error) {
            buildOutcome = PredictionMemoryBudget.BuildOutcome.FAILED;
            metrics.failedTiles.incrementAndGet();
            if (owner.memoryBudget.pauseAfterOutOfMemory()) {
                dev.xantha.vss.common.VSSLogger.warn(
                        "VSS prediction builds paused after JVM heap exhaustion; retaining coarse coverage");
            }
        } catch (Error failure) {
            buildOutcome = PredictionMemoryBudget.BuildOutcome.FAILED;
            throw failure;
        } catch (Exception throwable) {
            buildOutcome = PredictionMemoryBudget.BuildOutcome.FAILED;
            owner.failedAt.put(key, System.nanoTime());
            if (owner.closed || owner.paused || Thread.currentThread().isInterrupted()) return;
            metrics.failedTiles.incrementAndGet();
            dev.xantha.vss.common.VSSLogger.error(
                    "VSS prediction tile build failed: " + key, throwable);
        } finally {
            if (denseRun != null) owner.denseAdmission.finish(key, denseRun, PredictionTileManager.currentCpuNanos());
            if (buildAdmitted) {
                (visibleBuild ? metrics.visibleCpuNanos : metrics.backgroundCpuNanos)
                        .add(Math.max(0, PredictionTileManager.currentCpuNanos() - buildCpuStart));
                (visibleBuild ? metrics.visibleQueueTimings : metrics.backgroundQueueTimings).record(waitNanos);
            }
            // Normal execution transfers the reservation to its lease;
            // early cancellation releases it here. Both closes are idempotent.
            if (cpuReservation != null) cpuReservation.close();
            if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L))
                metrics.captureDiscardNanos.add(System.nanoTime() - buildStartedNanos);
            try (var terrain = terrainRequest; var decoration = decorationRequest;
                 var disk = diskLease; var ground = groundRequest) {
                ACTIVE.remove();
                if (unclaimed != null) unclaimed.close();
                // Close in the original order even if a scope fails to unwind.
            } finally {
                owner.activeBuildThreads.remove(Thread.currentThread());
                owner.runningTileBuilds.remove(key);
                if (buildSlots!=null && buildSlots.farPreview) synchronized (owner) {
                    var turn = owner.runningPreviews.remove(key);
                    // Both a successful commit and a parked continuation transfer the reservation.
                    if (turn != null && reservation != null && VSSClientConfig.CONFIG.farDiagnostics)
                        owner.recordPreviewDiscard(key, turn.discardReason != null ? turn.discardReason
                                : turn.version.viewGeneration() != owner.previewGeneration ? "generation-reset"
                                : turn.owner != owner.farDecorations ? "owner"
                                : owner.ready.get(key) != turn.base ? "base-replaced"
                                : !PredictionTileManager.samePreviewMask(turn.range, owner.decorationRange, key) ? "range"
                                : buildOutcome == PredictionMemoryBudget.BuildOutcome.FAILED ? "failure" : "withdrawn");
                }
                if (buildSlots != null) buildSlots.close();
                if (reservation != null) { reservation.finishBuild(buildOutcome); reservation.close(); }
                if (cpuLease != null) cpuLease.close();
                owner.builds.finish(key, yieldedGrid != null);
                if (yieldedGrid != null) {
                    owner.releaseGrid(yieldedGrid);
                    if (!owner.closed && !owner.paused) owner.dispatch.signal();
                } else {
                    if (!owner.closed && !owner.paused) owner.dispatch.finish(new PredictionDispatch.Done<>(key, navigation, revision,
                            captureEpoch, !surface, continueSurface, cacheOnly, buildAdmitted, System.nanoTime()));
                }
            }
        }
    }

    private final class TerrainGrid {
        private void build(PredictionTileManager owner, PredictionTileKey key, boolean lookupUpgrade, long captureEpoch,
                           boolean retainSurface, boolean localEdit, boolean strip, PredictionTile previousTerrain,
                           byte[] voxelIdentity, long buildStartedNanos) throws Exception {
            // A voxel probe may have outlived the request. Do not start another read on a miss.
            if (!cacheOnly && owner.diskCache != null)
                owner.requireBuildCurrent(key, captureEpoch, revision, 0, false, false, null);
            PredictionTile resident = owner.ready.get(key);
            long diskStartedNanos = System.nanoTime();
            diskLease = owner.diskCache == null ? null : owner.diskCache.lease(PredictionDiskCache.Key.terrain(key.tileX(), key.tileZ(), key.lod()));
            // Expired header probes may still have a better legacy payload.
            // A resident preview is only useful if the saved grid improves it.
            PredictionDiskCache.TerrainData cached = diskLease == null
                    || resident != null && !surface && !cacheOnly && !lookupUpgrade ? null
                    : owner.diskCache.readTerrainData(diskLease, 0);
            metrics.diskReadNanos.add(System.nanoTime() - diskStartedNanos);
            owner.requireCaptureCurrent(key, captureEpoch, revision);
            if (cached != null && (cached.cellAxis() < 1 || cached.cellAxis() > tileLayout.cellAxis(key.lod())
                    || (cached.cellAxis() & (cached.cellAxis()-1)) != 0
                    || (cached.cellAxis()+2)*(cached.cellAxis()+2) != cached.samples().length
                    || PredictionSurfaceRefinement.pending(cached.samples())
                    || resident != null && (cached.cellAxis() < resident.cellAxis()
                        || !surface && cached.cellAxis() == resident.cellAxis()))) cached=null;
            if (cached != null && surface && java.util.Arrays.stream(cached.samples())
                    .anyMatch(sample -> !sample.reusableFor(false))) cached=null;
            if (cacheOnly && (cached == null || resident != null && cached.cellAxis() <= resident.cellAxis())) {
                owner.diskCache.forgetTerrain(PredictionTileManager.diskKey(key));
                return;
            }
            ClientColumnSample[] batch = cached == null ? null : cached.samples();
            boolean diskHit = batch != null;
            final int buildTargetAxis;
            final PredictionWorkView buildView;
            synchronized (owner) {
                buildTargetAxis = owner.targetCellAxis(key);
                buildView = owner.workView;
            }
            int cellAxis = diskHit ? cached.cellAxis() : surface ? tileLayout.cellAxis(key.lod())
                    : owner.terrainCellAxis(key, resident, buildTargetAxis);
            if (resident != null) cellAxis = Math.max(cellAxis, resident.cellAxis());
            if (!surface && cpuLease!=null && cpuLease.trace!=null)
                PredictionSeatTrace.tag(cpuLease,key,diskHit ? "disk" : cellAxis==tileLayout.cellAxis(key.lod())
                        ? "full" : resident == null ? "base" : "upgrade");
            if (surface && !PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus)) owner.mediumSinceSurface.set(0);
            buildAdmitted = true;
            // Recheck the actual axis before collecting parent inputs, not just before reduction.
            if (!cacheOnly && !diskHit)
                owner.requireBuildCurrent(key, captureEpoch, revision, cellAxis, surface, false, buildView);
            PredictionParentLod.Input parentSource = !surface && !cacheOnly && !diskHit
                    ? owner.reductionInput(key, resident, cellAxis, tileLayout) : null;
            if (parentSource != null) owner.requireBuildCurrent(key, captureEpoch, revision, cellAxis, surface, cacheOnly, buildView);
            PredictionParentLod.Result derivedParent = parentSource == null ? null : PredictionParentLod.reduce(parentSource, owner.sampler);
            if (derivedParent != null) batch = derivedParent.samples();
            final int activeAxis = cellAxis;
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            boolean preview = cellAxis < tileLayout.cellAxis(key.lod());
            boolean displayGoal = resident != null && cellAxis > resident.cellAxis() && !diskHit && !cacheOnly
                    && !surface && !PredictionVisualQuality.control(key)
                    && (preview || owner.sampler.stagedSurface())
                    && owner.visualTarget(key,resident,false) > 0;
            boolean basicSurface = !diskHit && derivedParent == null && (displayGoal && owner.sampler.stagedSurface() || PredictionSurfaceRefinement.basicPass(owner.sampler.stagedSurface(),
                    resident == null ? null : resident.samples(), cellAxis, buildTargetAxis));
            int gridSize = cellAxis + VssLodLayout.SAMPLE_MARGIN * 2;
            int stepBlocks = tileLayout.tileBlocks(key.lod()) / cellAxis;
            // Read the scope live.
            boolean denseUpgrade = batch == null && owner.unifiedVoxy && !surface && !cacheOnly
                    && !PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus)
                    && PredictionDenseAdmission.upgrade(resident, cellAxis, tileLayout.tileBlocks(key.lod()), owner.dirtyTiles.contains(key));
            if (denseUpgrade) {
                // A queued upgrade may have crossed the real window since admission.
                if (owner.nearDenseTakeover(key, tileLayout.tileBlocks(key.lod()))) {
                    metrics.admissionReasons[PredictionBuildMetrics.ADMIT_RELEASED].increment();
                    return;
                }
            }
            int baseBlockX = key.tileX() * (key.lod() < tileLayout.levelCount()
                    ? tileLayout.tileBlocks(key.lod()) : PredictionTileManager.TILE_CHUNKS << key.lod());
            int baseBlockZ = key.tileZ() * tileLayout.tileBlocks(key.lod());
            if (stepBlocks <= 16 && owner.decorationAllowed(key)
                    && (cpuReservation == null || !cpuReservation.gridResume))
                owner.cityHints.observeArea(baseBlockX - 16, baseBlockZ - 16,
                    tileLayout.tileBlocks(key.lod()) + 32);
            LostCityHints.Snapshot citySnapshot = stepBlocks <= 16 && owner.decorationAllowed(key)
                    ? owner.cityHints.cacheSnapshot(baseBlockX, baseBlockZ, tileLayout.tileBlocks(key.lod()))
                    : new LostCityHints.Snapshot(null, true);
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cityBuildings = citySnapshot.buildings();
            int[] heights = new int[gridSize * gridSize];
            boolean hintedTerrain = false, sparseTerrain = false, exteriorOnly = false;
            ClientColumnSample[] samples;
            var captureReader = owner.capturedTerrain.new GridReader();
            ClientColumnSample[] capturedOverrides = null;
            PredictionProvisionalTerrain.Build provisional = null;
            // Bounded native batches evaluate the grid; the Java fallback
            // samples the exterior surface without underground spans.
            exitStage = "grid";
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            long sampleStartedNanos = System.nanoTime();
            if (batch == null) {
                boolean captureChanged = owner.urgentDirty(key);
                LegacyGridWait.Stamp gridStamp = null;
                LegacyGridWait.Ticket continued = null;
                if (owner.unifiedVoxy && !surface && !cacheOnly && !owner.dirtyTiles.contains(key)) {
                    resumeIdentity = new PredictionSuspendedSamples.Identity(revision, captureEpoch, cellAxis, basicSurface);
                    if (owner.gridWait != null && owner.sampler.supportsLodGrid() && !owner.dirtyTiles.contains(key)
                            && !owner.sampler.preferChunkSurfaceGrid(stepBlocks)) {
                        gridStamp = new LegacyGridWait.Stamp(key,owner.sampler,tileLayout,navigation,revision,
                                captureEpoch,buildSurfaceSettings,resident == null ? -1L : resident.revision(),
                                cellAxis,stepBlocks,basicSurface,preview);
                        synchronized (owner) {
                            if (!owner.gridCurrent(gridStamp)) throw new PredictionDemandChanged("grid-superseded");
                            continued = owner.gridWait.take(gridStamp);
                        }
                    }
                    resumableGrid = continued == null ? owner.suspendedSamples.take(key, resumeIdentity) : continued.samples;
                    resumedGrid = resumableGrid != null;
                }
                samples = resumedGrid ? resumableGrid : new ClientColumnSample[gridSize * gridSize];
                boolean exterior = owner.exteriorView && owner.unifiedVoxy && !surface && !cacheOnly && !displayGoal
                        && !PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus)
                        && stepBlocks == 1 && gridSize == 66 && cityBuildings == null && !captureChanged
                        && !owner.dirtyTiles.contains(key) && owner.sampler() instanceof PredictionExteriorGrid
                        && owner.sampler().preferChunkSurfaceGrid(stepBlocks);
                if (resumedGrid && !exterior) {
                    for (int i = 0; i < samples.length; i++)
                        if (samples[i] != null && samples[i].exteriorOnly()) samples[i] = null;
                }
                PredictionTile reusable = resident;
                for (int z = 0; z < gridSize; z++) for (int x = 0; x < gridSize; x++) {
                    // Bound capture/retained lookups by points rather than eight potentially wide rows.
                    if (((z * gridSize + x) & 63) == 0)
                        owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
                    int blockX = baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int blockZ = baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    // The capture epoch and resident are unchanged. Preserve the original
                    // grid seeds rather than substituting later predicted answers.
                    if (continued != null) {
                        int savedIndex = z * gridSize + x;
                        if (samples[savedIndex] != null && samples[savedIndex].captured()) {
                            if (capturedOverrides == null) capturedOverrides = new ClientColumnSample[samples.length];
                            capturedOverrides[savedIndex] = samples[savedIndex];
                        }
                        continue;
                    }
                    ClientColumnSample captured = owner.gridSampler.cachedGridSample(blockX, blockZ, stepBlocks, captureReader);
                    if (captured != null && captured.captured()) {
                        if (capturedOverrides == null) capturedOverrides = new ClientColumnSample[samples.length];
                        capturedOverrides[z * gridSize + x] = captured;
                    }
                    boolean staged = owner.sampler.stagedSurface();
                    boolean replaceWithCache = captured != null && (!staged || captured.captured());
                    ClientColumnSample retained = replaceWithCache ? null
                            : PredictionGridSampler.retainedSample(reusable, x, z, stepBlocks, (preview || staged) && !surface, !preview && !surface && !staged);
                    if (captureChanged) retained = owner.sampler.retainAfterCapture(retained);
                    if (captured != null || retained != null) metrics.reusedPointBuilds.increment();
                    int index = z * gridSize + x;
                    if (resumedGrid && samples[index] != null
                            && (samples[index].terrainHint() || samples[index].sparsePreview())) samples[index] = null;
                    boolean seed = resumeIdentity != null && samples[index] == null;
                    // A point cache can contain a preview. Keep completed slices
                    // from this grid, while still giving real captures precedence.
                    if (retained != null && retained.terrainHint()) retained = null;
                    if (replaceWithCache) samples[index] = captured;
                    else if (samples[index] == null) samples[index] = retained != null ? retained : captured;
                    if (seed && samples[index] != null) {
                        seedSamples++;
                        if (samples[index].surfacePending()) pendingSeeds++;
                    }
                }
                // Don't enter a whole-grid backend or retain a seed-only array after withdrawal.
                owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
                if (resumeIdentity != null) resumableGrid = samples;
                provisional = owner.provisionalTerrain.new Build(owner.sampler, key, resident, owner.ready, tileLayout, activeAxis, owner.dirtyTiles.contains(key),
                        () -> owner.buildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView));
                if (!surface && !displayGoal && owner.sampler.preferChunkSurfaceGrid(stepBlocks)) {
                    if (!resumedGrid) owner.recordDenseStart(key,resident);
                    // Published columns should not consume the slice's chunk generation budget.
                    owner.sampler.reuseSurfaceGrid(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, provisional);
                    // Keep partial direct grids private. Only a completed grid may reach
                    // columns, mesh, disk or the renderer. First coverage never yields.
                    boolean sliced = denseUpgrade && resumeIdentity != null && owner.denseAdmission.slice(key, resumedGrid);
                    var gridCurrent = provisional;
                    boolean filled = exterior && PredictionExteriorGrid.prepare((PredictionExteriorGrid) owner.sampler,
                            baseBlockX, baseBlockZ, gridSize, samples, sliced, () -> owner.exteriorView && gridCurrent.getAsBoolean());
                    if (sliced) {
                        boolean complete = filled ? java.util.Arrays.stream(samples).noneMatch(PredictionSurfaceRefinement::required)
                                : provisional.completeSlice(baseBlockX, baseBlockZ, gridSize, samples, 32_000_000L, 8);
                        if (!complete) {
                            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, false, false, buildView);
                            if (navigation == owner.navigationGeneration && !owner.dirtyTiles.contains(key)) {
                                owner.suspendedSamples.keep(key, resumeIdentity, samples, seedSamples, pendingSeeds, false);
                                if (navigation != owner.navigationGeneration || !owner.captureContentCurrent(key, captureEpoch, revision)
                                        || owner.dirtyTiles.contains(key) || owner.voxyOwnedTiles.contains(key)) owner.suspendedSamples.discard(key);
                            }
                            metrics.gridSampleNanos.add(System.nanoTime() - sampleStartedNanos);
                            owner.detailEvent(key, "dense-slice");
                            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_RELEASED].increment();
                            return;
                        }
                    } else {
                        provisional.completeGrid(baseBlockX, baseBlockZ, gridSize, samples);
                    }
                    batch = samples;
                } else {
                    gridAttempt = gridStamp == null ? null : owner.gridWait.new Attempt(gridStamp,owner.cpuBudget,
                            owner.suspendedSamples,owner.memoryBudget,enqueueNanos,cpuReservation.gridPriority,
                            cpuReservation.rendererGrid,!owner.nearbyDetail(key),samples,continued);
                    boolean checkpointable = resumeIdentity != null && owner.sampler.supportsLodGrid();
                    if (checkpointable) PredictionGridWait.enter();
                    try (var attempt = gridAttempt) {
                        // Full geometry can still use a staged display grid. Never seed this
                        // upgrade with new server hints or let it mark surface rules complete.
                        if (displayGoal && !resumedGrid) owner.visualQuality.basicUpgrade();
                        batch = owner.gridSampler.sampleGridFast(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples,
                                (preview || displayGoal) && !surface, (!preview || displayGoal && !basicSurface) && !surface, basicSurface,
                                !cacheOnly && !displayGoal, provisional);
                    } finally {
                        if (checkpointable) PredictionGridWait.leave();
                    }
                }
            } else {
                // Disk and parent inputs remain immutable during capture overlays.
                samples = new ClientColumnSample[gridSize * gridSize];
            }
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            // Keep the raw batch across late withdrawals in transit and on retries.
            // Every output slot is written below; never checkpoint overlays or enrichment.
            if (resumableGrid != null && (resumedGrid || owner.nearPreload.transit() != null
                    || basicSurface && preview && cellAxis <= 16)
                    && (seedSamples < samples.length || pendingSeeds != 0)) {
                samples = new ClientColumnSample[samples.length];
            } else {
                resumableGrid = null;
            }
            exitStage = "columns";
            if (!diskHit && derivedParent == null) metrics.terrainResamples.increment();
            metrics.gridSampleNanos.add(System.nanoTime() - sampleStartedNanos);
            if (diskHit) metrics.diskHitBuilds.increment(); else metrics.diskMissBuilds.increment();
            long colorStartedNanos = System.nanoTime();
            for (int dz = 0; dz < gridSize; dz++) {
                owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
                if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L)) { metrics.captureEarlyExits.increment(); return; }
                if (owner.closed || owner.paused || revision != owner.meshRevision.get()
                        || Thread.currentThread().isInterrupted() || !owner.effectivelyDesired(key)) return;
                for (int dx = 0; dx < gridSize; dx++) {
                    int blockX = baseBlockX
                            + (dx - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int blockZ = baseBlockZ
                            + (dz - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int sampleIndex = dz * gridSize + dx;
                    // Captures are protected by captureEpoch; predicted columns can improve concurrently.
                    ClientColumnSample sample = derivedParent != null ? batch[sampleIndex]
                            : owner.sampler.stagedSurface() ? batch[sampleIndex] : owner.sampler.interiorTerrain() ? null
                            : !diskHit && capturedOverrides != null && capturedOverrides[sampleIndex] != null
                                    ? capturedOverrides[sampleIndex] : owner.gridSampler.cachedGridSample(blockX, blockZ, stepBlocks, captureReader);
                    if (sample == null && previousTerrain != null && dx >= 1 && dz >= 1) {
                        sample = previousTerrain.samples()[(dz - 1) * (cellAxis + 1) + dx - 1];
                        if (!sample.reusableFor(false) || owner.sampler.interiorTerrain() && sample.volume() == null) sample = null;
                    }
                    if (sample == null) sample = batch != null ? batch[sampleIndex] : samples[sampleIndex];
                    // The native grid misses are rare; fill individual
                    // holes through the per-column path rather than
                    // dropping the tile.
                    if (sample == null) {
                        // A single cold column can span a view or preload change. Hits stay on the row check.
                        if (!cacheOnly)
                            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, false, buildView);
                        metrics.colorFallbackPoints.increment();
                        sample = owner.gridSampler.sampleAt(blockX, blockZ, key.lod(), stepBlocks);
                    }
                    // Partial capture mips can blend a fallback and replace its flags.
                    exteriorOnly |= sample.exteriorOnly();
                    hintedTerrain |= sample.terrainHint();
                    sparseTerrain |= sample.sparsePreview();
                    if (!owner.sampler().interiorTerrain())
                        sample = owner.capturedTerrain.sample(blockX, blockZ, stepBlocks, sample, captureReader);
                    samples[sampleIndex] = sample;
                    heights[sampleIndex] = sample.surfaceY();
                }
            }
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            metrics.colorNanos.add(System.nanoTime() - colorStartedNanos);
            exitStage = "exterior";
            long exteriorStartedNanos = System.nanoTime();
            int exteriorUpdates = owner.previewOnly(key) || derivedParent != null || basicSurface || PredictionSurfaceRefinement.pending(samples) ? 0 : PredictionExteriorColumns.enrich(samples, gridSize, stepBlocks,
                    baseBlockX, baseBlockZ, owner.sampler, () -> owner.buildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView));
            // Complete floating columns can correct a preview's top as well as its underside.
            if (exteriorUpdates != 0)
                for (int i = 0; i < samples.length; i++) heights[i] = samples[i].surfaceY();
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            owner.sampler.resolveBiomeIndices(samples, gridSize, baseBlockX, baseBlockZ, stepBlocks);
            // Records and the tiles that a parent is reduced from have been through this.
            if (!diskHit && derivedParent == null) {
                owner.sampler.finishWater(samples, gridSize, baseBlockX, baseBlockZ, stepBlocks);
                owner.sampler.finishSnow(samples, gridSize, baseBlockX, baseBlockZ, stepBlocks);
            }
            metrics.exteriorNanos.add(System.nanoTime() - exteriorStartedNanos);
            if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L)) { metrics.captureEarlyExits.increment(); return; }
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            long surfaceStarted = System.nanoTime();
            metrics.samplingNanos.add(surfaceStarted - buildStartedNanos);
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            var cachedVegetation = owner.vegetation;
            PredictionVegetation.Tile plants = cachedVegetation != null && owner.decorationAllowed(key)
                    ? cachedVegetation.cachedDisplayForRendering(baseBlockX, baseBlockZ,
                        tileLayout.tileBlocks(key.lod()), stepBlocks, owner.editedCells::contains)
                    : PredictionVegetation.Tile.EMPTY;
            if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L)) { metrics.captureEarlyExits.increment(); return; }
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            exitStage = "mesh";
            long meshStarted = System.nanoTime();
            metrics.decorationNanos.add(meshStarted - surfaceStarted);
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            PredictionVoxySource.Tile voxels = PredictionVoxySource.build(key, samples,
                    gridSize, stepBlocks, owner.sampler, plants, cityBuildings, surface,
                    resident==null?null:resident.data().voxyTile,resident==null?null:resident.samples());
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            if (voxels != null && !surface && resident != null && retainSurface)
                voxels = voxels.retainFeatures(resident.data().voxyTile);
            else if (voxels != null && !surface && resident != null && localEdit)
                voxels = voxels.afterLocalEdit(resident.data().voxyTile, owner.editedCells::contains);
            PredictionVoxelData mesh = PredictionVoxelData.forVoxy(voxels);
            if (!surface && retainSurface) mesh.weatherPending = PredictionVoxelCache.weatherStillPending(voxels, resident);
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            int meshGridSize = cellAxis + 1;
            ClientColumnSample[] meshSamples = PredictionGridSampler.cropMargin(samples, gridSize, meshGridSize);
            int[] meshHeights = PredictionGridSampler.cropMargin(heights, gridSize, meshGridSize);
            if (cityBuildings != null) {
                meshSamples = PredictionCityGeometry.ground(meshSamples, cityBuildings, baseBlockX, baseBlockZ,
                        stepBlocks, meshGridSize, null).samples();
                for (int i = 0; i < meshHeights.length; i++) meshHeights[i] = meshSamples[i].surfaceY();
            }
            meshSamples = PredictionSnowCover.withWeather(meshSamples, voxels, plants, retainSurface ? resident : null);
            int[] meshGroundHeights = meshHeights;
            // Retain sampling provenance and immutable voxel columns for Voxy workers.
            mesh.parentLod = derivedParent == null ? null : derivedParent.proof();
            // Record provenance before cropping the halo or replacing city ground can hide a hint.
            boolean retainedPlants = resident != null && !surface && (retainSurface || localEdit)
                    && (voxels.approximateDecorations() || voxels.hasVegetation());
            mesh.exteriorOnly = exteriorOnly;
            mesh.hintedTerrain = hintedTerrain || retainedPlants && resident.data().hintedTerrain;
            mesh.sparseTerrain = sparseTerrain || retainedPlants && resident.data().sparseTerrain;
            mesh.provisional = provisional == null ? null : provisional.look();
            // Retained templates stood on the ground before this one. Without a certificate they are planted again.
            mesh.templatesOnly = retainedPlants && resident.data().templatesOnly;
            mesh.plantsFollow = resident != null && resident.cellAxis() == cellAxis
                    && (resident.data().plantsFollow || owner.plantsComplete(resident));
            if(owner.sampler.stagedSurface() && PredictionSurfaceRefinement.pending(samples))mesh.surfaceRefinement=samples;
            var retainedSamples=mesh.surfaceRefinement==null?new ClientColumnSample[0]:samples;
            mesh.retainedSampleObjects = PredictionSampleCompaction.compact(meshSamples,retainedSamples);
            mesh.retainedVolumeBytes = PredictionSampleCompaction.volumeBytes(meshSamples,retainedSamples);
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            PredictionDepthBound surfaceBounds = PredictionDepthBound.fromSamples(samples);
            if (resident != null && !surface && (retainSurface || localEdit)
                    && mesh.voxyTile.hasVegetation()) {
                int min = Math.min(surfaceBounds.minY(), resident.depthBound().minY());
                int max = Math.max(surfaceBounds.maxY(), resident.depthBound().maxY());
                // A retained template can rise above its old bound with the new terrain.
                if (localEdit && mesh.voxyTile.approximateDecorations()) {
                    var boxes = mesh.voxyTile.boxes();
                    for (int page = 0; page < boxes.pageCount(); page++) {
                        min = Math.min(min, boxes.pageCoordinate(page, 1));
                        max = Math.max(max, boxes.pageCoordinate(page, 4));
                    }
                    var layers = mesh.voxyTile.levels();
                    if (layers != null) {
                        min = Math.min(min, layers.bottom());
                        max = Math.max(max, layers.top());
                    }
                }
                surfaceBounds = new PredictionDepthBound(min, max);
            }
            PredictionTile ground = new PredictionTile(key, meshHeights, meshGroundHeights,
                    meshSamples, mesh, LostCityHints.includeBuildings(new PredictionDepthBound(surfaceBounds.minY(),
                    Math.max(surfaceBounds.maxY(), plants.maxY())), cityBuildings),
                    System.nanoTime(), owner.meshIds.incrementAndGet(), mesh.cellAxis(), stepBlocks,
                    // Refining an ordinary resident must not revoke its ordinary coverage.
                    scopePromoted && (resident == null || resident.scopeOnly()));
            long packStarted = System.nanoTime();
            metrics.meshingNanos.add(packStarted - meshStarted);
            owner.requireBuildCurrent(key, captureEpoch, revision, activeAxis, surface, cacheOnly, buildView);
            exitStage = "plants";
            PredictionTile completed = ground;
            if (strip && owner.takesTemplatesAlong(resident, ground)) {
                try (var scope = owner.sampler.basicInteriorTerrain() ? null
                        : new PredictionDecorationLevel.GroundScope(owner.sampler, owner.capturedTerrain)) {
                    completed = owner.withTemplates(ground, cityBuildings,
                            owner.new GroundCheck(key, captureEpoch, revision, activeAxis, buildView));
                }
            }
            if (owner.publishTile(completed, reservation, revision, captureEpoch, surface, surface,
                    diskHit && diskLease.valid(), PredictionRelief.of(completed))) {
                reservation.completeBuild(completed.retainedHeapBytes(), 0, false);
                reservation = null;
                long commitStartedNanos = System.nanoTime();
                if (!surface && parentSource == null) owner.followSettledChildren(key, !diskHit);
                owner.persistVoxels(completed,revision,captureEpoch,buildSurfaceSettings,voxelIdentity);
                // An unusually large feature set can exceed the voxel codec's limit.
                // Keep terrain recovery for that case without writing every grid twice.
                if (diskLease != null && !diskHit && derivedParent == null && !mesh.transientTerrain() && !mesh.exteriorOnly
                        && completed.data().voxyTile.features().size() > PredictionVoxelCache.MAX_FEATURES
                        && PredictionVoxelCache.persistable(completed, owner.decorationRange).data().voxyTile.features().size()
                        > PredictionVoxelCache.MAX_FEATURES) {
                    owner.persistTerrain(diskLease, completed, samples, revision, captureEpoch);
                }
                metrics.commitNanos.add(System.nanoTime() - commitStartedNanos);
                if (!surface && cellAxis >= PredictionWorkOrder.PREVIEW_CELL_AXIS
                        && (owner.terrainLeaves.contains(key) || owner.mediumCoverage.frontier().contains(key))
                        && (resident == null || resident.cellAxis() < cellAxis)) {
                    owner.mediumSinceSurface.updateAndGet(count -> Math.min(PredictionTileManager.MEDIUM_BUILDS_PER_SURFACE_TURN, count + 1));
                }
                continueSurface = !surface && owner.surfaceBuildReady(key);
                long built = metrics.builtTiles.incrementAndGet();
                if (built == 1L && metrics.firstTileLogged.compareAndSet(false, true) && VSSClientConfig.CONFIG.debugLogging) {
                    dev.xantha.vss.common.VSSLogger.info(
                            "VSS prediction first tile ready: key=" + key
                                    + ", samples=" + (gridSize * gridSize)
                                    + ", preview=" + preview
                                    + ", voxelBytes=" + mesh.voxyTile.bytes()
                                    + ", buildMs=" + String.format(java.util.Locale.ROOT,
                                    "%.1f", (System.nanoTime() - buildStartedNanos)
                                            / 1_000_000.0D));
                }
            }
        }
    }
}
