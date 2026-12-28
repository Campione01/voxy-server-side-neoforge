package dev.xantha.vss.client.prediction;

import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** World-owned distant decoration context. Approximate placements never enter exact surface/disk caches. */
final class PredictionFarDecorations {
    static boolean supported(ClientTerrainSampler terrain) {
        return terrain.supportsFarDecorations();
    }
    private final ClientTerrainSampler terrain;
    private volatile PredictionVegetation vegetation;
    private volatile PredictionTemplateStructures structures;

    private PredictionTemplateStructures structures() {
        var value = structures;
        if (value != null) return value;
        synchronized (this) {
            if (structures == null) structures = new PredictionTemplateStructures(terrain);
            return structures;
        }
    }
    private volatile PredictionFarDecoration models;
    private PredictionFarDecoration initializingModels;
    private final java.util.concurrent.atomic.LongAdder woodyAnchors=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder scatteredBoxes=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder builds=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder nanos=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder previews=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder previewNanos=new java.util.concurrent.atomic.LongAdder();
    private final GpuPlantQueue gpuPlants;
    PredictionFarDecorations(ClientTerrainSampler terrain) { this(terrain,null); }
    PredictionFarDecorations(ClientTerrainSampler terrain,GpuPlantQueue gpuPlants) {
        this.gpuPlants=gpuPlants;
        this.terrain=terrain;
    }
    private PredictionVegetation vegetation() {
        var value=vegetation;
        if(value!=null)return value;
        synchronized(this) {
            if(vegetation==null)vegetation=new PredictionVegetation(terrain,null,true);
            return vegetation;
        }
    }
    private PredictionFarDecoration models(BooleanSupplier current) {
        var value=models;
        if(value!=null)return value;
        synchronized(this) {
            if (models == null) {
                if (initializingModels == null) initializingModels = new PredictionFarDecoration(terrain, true, 8);
                initializingModels.initialize(current);
                models = initializingModels;
                initializingModels = null;
            }
            return models;
        }
    }
    PredictionVoxySource.Tile build(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current) {
        return build(base,cities,trees,captured,current,true,null,
                base.key().dimension().equals(net.minecraft.world.level.Level.NETHER)).tile();
    }

    // The exact fallback also ran weather. Pass that proof to the mesh samples
    // without retaining the placement map in the published tile.
    record Completion(PredictionVoxySource.Tile tile, PredictionVegetation.Tile placement, PredictionWorkDeferred deferred) {
        Completion(PredictionVoxySource.Tile tile, PredictionVegetation.Tile placement) { this(tile, placement, null); }
    }

    /** Publish template coverage without executing the remaining exact placement graph. */
    PredictionVoxySource.Tile preview(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current) {
        return preview(base,null,cities,trees,captured,current);
    }
    PredictionVoxySource.Tile preview(PredictionVoxySource.Tile base, ClientColumnSample[] ground,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current) {
        return build(base,cities,trees,captured,current,false,ground).tile();
    }
    PredictionVoxySource.Tile templatesOnly(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean trees,
            LongPredicate captured, BooleanSupplier current) {
        return templatesOnly(base,null,cities,trees,captured,current);
    }
    PredictionVoxySource.Tile templatesOnly(PredictionVoxySource.Tile base, ClientColumnSample[] ground,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean trees,
            LongPredicate captured, BooleanSupplier current) {
        return templatesOnly(base,ground,cities,trees,captured,current,false).tile();
    }
    Completion templatesOnly(PredictionVoxySource.Tile base, ClientColumnSample[] ground,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean trees,
            LongPredicate captured, BooleanSupplier current, boolean structuresOnly) {
        if (!structuresOnly) return build(base,cities,trees,captured,current,true,ground,true);
        var exclusions = PredictionCityGeometry.templateExclusions(cities,base,captured);
        try (var scope = models(current).session().enter(current,exclusions,base)) {
            var placed = structures().tile(base,captured,current);
            return assemble(base,cities,current,true,false,placed,null,0,base.levels(),exclusions);
        } catch (PredictionWorkDeferred waiting) {
            return new Completion(base,PredictionVegetation.Tile.EMPTY,waiting);
        }
    }

    // A template-only completion has no proof of mixed placement. Reuse its geometry and index.
    static PredictionVoxySource.Tile asPreview(PredictionVoxySource.Tile tile) {
        if (!tile.surfaceComplete()) return tile;
        return new PredictionVoxySource.Tile(tile.key(), tile.baseX(), tile.baseZ(), tile.span(), tile.axis(),
                tile.step(), tile.columns(), tile.features(), tile.terrainBytes(), false, tile.cityFeatures(),
                tile.featureIndex(), tile.approximateDecorations(), tile.decorationStep(), tile.templateFeatures(),
                tile.levels());
    }
    Completion build(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current,boolean complete,ClientColumnSample[] ground) {
        return build(base,cities,trees,captured,current,complete,ground,false);
    }
    private Completion build(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current,boolean complete,ClientColumnSample[] ground,boolean templatesOnly) {
        long start=System.nanoTime();
        var session=models(current).session();
        var exclusions = PredictionCityGeometry.templateExclusions(cities,base,captured);
        try(var scope=session.enter(current,exclusions,base)) {
            boolean regenerate=templatesOnly || !base.approximateDecorations() || base.needsDecorationRefinement()
                    // Recheck the live capture mask at completion. Shared world-space
                    // selection pages keep anchors stable across the two projections.
                    || complete && !base.surfaceComplete() && base.decorationStep() >= 4
                    || PredictionDecorationRange.partial(base);
            var fallback = complete && !templatesOnly && !base.surfaceComplete() ? vegetation().tileForRendering(base.baseX(),base.baseZ(),base.span(),1,trees,captured,current)
                    : PredictionVegetation.Tile.EMPTY;
            PredictionWorkDeferred deferred = null;
            if (templatesOnly && PredictionTemplateStructures.eligible(base.span(), base.step())) {
                try { fallback = structures().tile(base, captured, current); }
                catch (PredictionWorkDeferred waiting) { deferred = PredictionTileBuild.holdStructures(waiting); }
            }
            if (trees && regenerate && (templatesOnly || !complete || unbatchedJavaTerrain() || terrain.floatingTerrain()))
                previewGround(session, base, ground);
            if (gpuPlants != null && trees && regenerate && base.span() == GpuPlantQueue.SPAN)
                session.gpuCandidates = gpuPlants.consume(base, session.anchorGround);
            var scattered=trees && regenerate ? session.generateForMesh(base.baseX(),base.baseZ(),base.span(),Math.min(16,base.step())) : null;
            var levels = complete && !templatesOnly ? session.levels : refreshable(base, exclusions, session.levels);
            var result = assemble(base,cities,current,complete,regenerate,fallback,scattered,session.woodyCount,levels,
                    templatesOnly ? exclusions : null);
            return deferred == null ? result : new Completion(asPreview(result.tile()), fallback, deferred);
        } finally {
            long elapsed=System.nanoTime()-start;
            if(complete)nanos.add(elapsed);else previewNanos.add(elapsed);
        }
    }
    // A Java generator without a batched sampler must not run the density graph for every root.
    private boolean unbatchedJavaTerrain() {
        return !(terrain instanceof RustTerrainSampler) && !terrain.supportsLodGrid()
                && !(terrain.decorationContext() instanceof RustTerrainSampler) && supported(terrain);
    }

    private void previewGround(PredictionFarDecoration session, PredictionVoxySource.Tile base,
                               ClientColumnSample[] ground) {
        // Completion policy must not change the ground or seed of a preview root.
        if (base.step() > 16 || terrain.floatingTerrain() || unbatchedJavaTerrain()) session.usePreviewGround(ground);
        else if (base.step() < 4 && ground != null && terrain instanceof RustTerrainSampler rust)
            session.useAnchorGrid(rust, ground);
        else if (terrain.supportsLodGrid() && !(terrain instanceof RustTerrainSampler))
            session.useResidentAnchors(ground);
    }

    private Completion assemble(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, BooleanSupplier current,
            boolean complete, boolean regenerate, PredictionVegetation.Tile fallback,
            PredictionFarDecoration.Result scattered, long woody, PredictionFarProjection.Levels levels,
            LongPredicate templateExclusions) {
        var retained=base.withVegetation(fallback,cities,complete);
        if(scattered!=null) {
            woodyAnchors.add(woody);
            scatteredBoxes.add(scattered.boxes().size());
        }
        var boxes=new PredictionVoxyBoxes.Builder();
        // City box offsets retain their documented prefix; actual fallback edits win over scattered templates.
        boxes.addRange(retained.features(),0,retained.cityFeatures());
        if(scattered!=null) {
            boxes.addAll(scattered.boxes());
        } else if(!regenerate) base.copyTemplates(boxes,base);
        int templateFeatures=boxes.size()-retained.cityFeatures();
        // A geometric upgrade replaces templates; completed fallback placement stays immutable.
        if (templateExclusions != null) {
            // Replace completed structures at block precision, outside the canopy partition.
            // A partial exact pass may already have contributed independent placements.
            boolean partialPlacement = (!base.surfaceComplete() || !base.approximateDecorations())
                    && base.features().size() > base.cityFeatures() + base.templateFeatures();
            if (!partialPlacement) boxes.addRange(retained.features(), retained.cityFeatures(), retained.features().size());
            else if (retained.features().size() == retained.cityFeatures()) retainPlacements(base, boxes, templateExclusions);
            else {
                var partial = new PredictionVoxyBoxes.Builder();
                retainPlacements(base, partial, templateExclusions);
                var placements = retained.boxes().retainVegetation(retained.cityFeatures(), partial.build(), 0);
                boxes.addRange(placements, retained.cityFeatures(), placements.size());
            }
        } else if(base.approximateDecorations() && (base.surfaceComplete() || !complete))
            boxes.addRange(base.features(),base.cityFeatures()+base.templateFeatures(),base.features().size());
        else if(!complete)boxes.addRange(base.features(),base.cityFeatures(),base.features().size());
        else boxes.addRange(retained.features(),retained.cityFeatures(),retained.features().size());
        if(!current.getAsBoolean())throw new java.util.concurrent.CancellationException("far decoration changed");
        if(complete)builds.increment();else previews.increment();
        var tile = new PredictionVoxySource.Tile(base.key(),base.baseX(),base.baseZ(),base.span(),base.axis(),base.step(),
                base.columns(),boxes.build(),base.terrainBytes(),complete || base.surfaceComplete(),retained.cityFeatures(),null,true,
                regenerate?base.step():base.decorationStep(),templateFeatures,
                regenerate ? levels : base.levels());
        return new Completion(tile, fallback);
    }

    // A template-only pass never runs the graph that would replace partial exact placement.
    private static void retainPlacements(PredictionVoxySource.Tile base, PredictionVoxyBoxes.Builder boxes,
                                         LongPredicate captured) {
        var source = base.boxes();
        int start = base.cityFeatures() + base.templateFeatures();
        long last = Long.MIN_VALUE;
        boolean excluded = false;
        for (int i = start; i < source.size(); i++) {
            int cx = (base.baseX() + source.coordinate(i,0)) >> 4;
            int cz = (base.baseZ() + source.coordinate(i,2)) >> 4;
            long chunk = ((long)cx << 32) | (cz & 0xffffffffL);
            if (last != chunk) { last = chunk; excluded = captured.test(chunk); }
            if (!excluded) continue;
            boxes.addRange(source, start, i);
            start = i + 1;
        }
        boxes.addRange(source, start, source.size());
    }

    // The first coarse preview may be the only planting pass a wide parent gets.
    // Keep the shared catalog, not its worker session, and freeze the original
    // exclusions. A terrain-only publication has no placement callback of its own.
    private PredictionFarProjection.Levels refreshable(PredictionVoxySource.Tile tile, LongPredicate edited,
                                                       PredictionFarProjection.Levels levels) {
        if (levels == null || tile.step() <= 16) return levels;
        int x = (tile.baseX() >> 4) - 2, z = (tile.baseZ() >> 4) - 2, size = (tile.span() >> 4) + 4;
        var mask = new java.util.BitSet(size * size);
        for (int j=0; j<size; j++) for (int i=0; i<size; i++)
            if (edited.test(((long)(x+i) << 32) | ((z+j) & 0xffffffffL))) mask.set(j*size+i);
        return new PredictionFarProjection.Levels(levels.eight(), levels.sixteen(), levels.bottom(), levels.top(),
                levels.surface(), new Refresh(models, PredictionDecorationRange.current(), x, z, size, mask));
    }

    record Refresh(PredictionFarDecoration catalog, PredictionDecorationRange range, int x, int z,
                   int size, java.util.BitSet excluded) implements LongPredicate {
        long bytes() { return 112L + excluded.size()/8; }
        @Override public boolean test(long chunk) {
            int dx = (int)(chunk >> 32) - x, dz = (int)chunk - z;
            return dx >= 0 && dz >= 0 && dx < size && dz < size && excluded.get(dz*size+dx);
        }

        // A new grid changes root supports as well as heights. Re-run selection
        // on the resident columns and swap all three views together. Never call
        // the terrain sampler to build a second grid inside a terrain job.
        PredictionVoxySource.Tile project(PredictionVoxySource.Tile base, LongPredicate edited,
                                          PredictionVoxyBoxes placements) {
            var session = catalog.session();
            var exclusions = PredictionCityGeometry.templateExclusions(null, base, edited == null ? this : edited);
            try (var area = range == null ? null : range.enter();
                 var scope = session.enter(Refresh::active, exclusions, base)) {
                session.usePreviewGround();
                var page = session.generateForMesh(base.baseX(), base.baseZ(), base.span(), base.step());
                int cities = base.cityFeatures();
                var boxes = new PredictionVoxyBoxes.Builder();
                boxes.addRange(placements, 0, cities);
                boxes.addAll(page.boxes());
                boxes.addRange(placements, cities, placements.size());
                return new PredictionVoxySource.Tile(base.key(), base.baseX(), base.baseZ(), base.span(), base.axis(),
                        base.step(), base.columns(), boxes.build(), base.terrainBytes(), false, cities, null, true,
                        base.step(), page.boxes().size(), session.levels);
            }
        }

        private static boolean active() { return !Thread.currentThread().isInterrupted(); }
    }

    /** Caller epochs cover the view, terrain (including halo/cities), edited chunks and settings. */
    record PreviewVersion(long viewGeneration, long baseVersion, long captureGeneration, int settings,
                          boolean templatesOnly) {
        PreviewVersion(long viewGeneration, long baseVersion, long captureGeneration, int settings) {
            this(viewGeneration, baseVersion, captureGeneration, settings, false);
        }
    }
    record PreviewSegment(int area, long elapsedNanos, long retainedBytes, PreviewState next,
                          PredictionVoxySource.Tile tile, PredictionWorkDeferred deferred) {
        PreviewSegment(int area, long elapsedNanos, long retainedBytes, PreviewState next, PredictionVoxySource.Tile tile) {
            this(area, elapsedNanos, retainedBytes, next, tile, null);
        }
    }

    private final Object previewOwner = new Object();

    /** Single-owner handoff. No callback, sampler, session, base or ground array is retained. */
    static final class PreviewState {
        private final Object owner;
        private final PredictionTileManager.PredictionTileKey key;
        private final int x, z, span, step;
        private final boolean trees;
        private final PreviewVersion version;
        private final PredictionDecorationRange range;
        private PredictionFarProjection.Regions work;

        private PreviewState(Object owner, PredictionVoxySource.Tile base, boolean trees, PreviewVersion version,
                             PredictionFarProjection.Regions work) {
            this.owner = owner;
            this.key = base.key();
            this.x = base.baseX();
            this.z = base.baseZ();
            this.span = base.span();
            this.step = base.step();
            this.trees = trees;
            this.version = version;
            this.range = PredictionDecorationRange.current();
            this.work = work;
        }

        void discard() { work = null; }

        private PredictionFarProjection.Regions take(Object owner, PredictionVoxySource.Tile base,
                                                     boolean trees, PreviewVersion version) {
            var pending = work;
            discard();
            if (pending == null || this.owner != owner || !key.equals(base.key())
                    || x != base.baseX() || z != base.baseZ() || span != base.span() || step != base.step()
                    || this.trees != trees || !this.version.equals(version)
                    || !java.util.Objects.equals(range, PredictionDecorationRange.current()))
                throw new java.util.concurrent.CancellationException("stale preview region");
            return pending;
        }
    }

    private static void checkPreview(BooleanSupplier current) {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean())
            throw new java.util.concurrent.CancellationException("far preview changed");
    }

    /**
     * Charge actual square blocks. An expired deadline or insufficient credit leaves
     * the next region untouched. Snow and publication belong to the caller, once.
     */
    PreviewSegment previewRegion(PredictionVoxySource.Tile base, ClientColumnSample[] ground,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean trees,
            LongPredicate captured, BooleanSupplier current, PreviewVersion version,
            PreviewState resume, int areaAllowance, long deadlineNanos) {
        long start = System.nanoTime();
        var work = resume == null ? new PredictionFarProjection.Regions(base.span())
                : resume.take(previewOwner, base, trees, version);
        checkPreview(current);
        int area = 0, side = PredictionFarProjection.Regions.SIDE;
        boolean templatesOnly = version.templatesOnly();
        var exclusions = PredictionCityGeometry.templateExclusions(cities,base,captured);
        boolean regenerate = templatesOnly || !base.approximateDecorations() || base.needsDecorationRefinement()
                || PredictionDecorationRange.partial(base);
        PredictionFarDecoration session = null;
        PredictionFarDecoration.Result scattered = null;
        var fallback = PredictionVegetation.Tile.EMPTY;
        PredictionWorkDeferred deferred = null;
        while (work.cursor < work.across * work.across) {
            int dx = work.cursor % work.across * side, dz = work.cursor / work.across * side;
            int cost = Math.min(side, base.span()-dx) * Math.min(side, base.span()-dz);
            if (areaAllowance - area < cost || deadlineNanos != Long.MAX_VALUE && System.nanoTime()-deadlineNanos >= 0) break;
            boolean placeStructures = templatesOnly && work.cursor + 1 == work.across * work.across
                    && PredictionTemplateStructures.eligible(base.span(), base.step());
            if (trees && regenerate || placeStructures) {
                if (session == null) {
                    session = models(current).session();
                    if (gpuPlants != null && work.cursor == 0 && trees && regenerate && base.span() == GpuPlantQueue.SPAN)
                        work.gpuCandidates = gpuPlants.consume(base, session.anchorGround);
                }
                try (var scope = session.enter(current, exclusions, base)) {
                    if (placeStructures) {
                        try {
                            fallback = structures().tile(base, captured, current);
                        } catch (PredictionWorkDeferred waiting) {
                            deferred = PredictionTileBuild.holdStructures(waiting);
                        }
                    }
                    if (trees && regenerate) {
                        previewGround(session, base, ground);
                        scattered = session.generateRegion(work);
                    } else work.cursor++;
                }
            } else work.cursor++;
            area += cost;
            checkPreview(current);
        }
        if (work.cursor < work.across * work.across) {
            checkPreview(current);
            var next = new PreviewState(previewOwner, base, trees, version, work);
            long elapsed = System.nanoTime()-start;
            if (templatesOnly) nanos.add(elapsed); else previewNanos.add(elapsed);
            return new PreviewSegment(area, elapsed, 160L + work.retainedBytes(), next, null);
        }
        PredictionVoxySource.Tile tile;
        if (scattered != null) session.levels = refreshable(base, exclusions, session.levels);
        if (scattered != null && base.features().isEmpty() && fallback == PredictionVegetation.Tile.EMPTY) {
            // There is no city prefix or exact suffix to splice. Keep the
            // just-packed pages instead of copying every fine box again.
            tile = new PredictionVoxySource.Tile(base.key(),base.baseX(),base.baseZ(),base.span(),base.axis(),
                    base.step(),base.columns(),scattered.boxes(),base.terrainBytes(),templatesOnly || base.surfaceComplete(),0,
                    null,true,base.step(),scattered.boxes().size(),session.levels);
            checkPreview(current);
            woodyAnchors.add(work.woody);
            scatteredBoxes.add(scattered.boxes().size());
            if (templatesOnly) builds.increment(); else previews.increment();
        } else {
            tile = assemble(base,cities,current,templatesOnly,regenerate,fallback,
                    scattered,work.woody,session == null ? null : session.levels,templatesOnly ? exclusions : null).tile();
        }
        long elapsed = System.nanoTime()-start;
        if (templatesOnly) nanos.add(elapsed); else previewNanos.add(elapsed);
        if (deferred != null) tile = asPreview(tile);
        return new PreviewSegment(area, elapsed, tile.bytes(), null, tile, deferred);
    }

    void invalidate(int x,int z) {
        var value=vegetation;
        if(value!=null)value.invalidate(x,z);
        var placed = structures;
        if (placed != null) placed.invalidate(x, z);
    }
    java.util.Map<String,Object> catalog() {
        var active = models;
        return active == null ? java.util.Map.of() : active.initialization();
    }
    java.util.Map<String,Object> performanceSnapshot() {
        var active=models;
        var placed = structures;
        return java.util.Map.ofEntries(
                java.util.Map.entry("structureBlocks", placed == null ? 0L : placed.structureBlocks.sum()),
                java.util.Map.entry("initialized", models != null),
                java.util.Map.entry("previewBuilds", previews.sum()),
                java.util.Map.entry("previewNanos", previewNanos.sum()),
                java.util.Map.entry("completionBuilds", builds.sum()),
                java.util.Map.entry("completionNanos", nanos.sum()),
                java.util.Map.entry("woodyAnchors", woodyAnchors.sum()),
                java.util.Map.entry("boxes", scatteredBoxes.sum()),
                java.util.Map.entry("selectionCache", active == null ? java.util.Map.of() : active.selections.statistics()),
                java.util.Map.entry("rotationCache", active == null ? java.util.Map.of() : active.rotations.statistics()),
                java.util.Map.entry("projectionCache", active == null ? java.util.Map.of() : active.projections.statistics()));
    }
    String diagnostics() {
        var details = new java.util.LinkedHashMap<>(performanceSnapshot());
        var placed = structures;
        details.put("structures", placed == null ? "uninitialized" : "{" + placed.diagnostics() + "}");
        return "farDecoration=" + details;
    }
}
