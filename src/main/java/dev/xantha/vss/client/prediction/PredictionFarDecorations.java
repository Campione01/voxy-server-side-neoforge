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
    private volatile PredictionFarDecoration models;
    private PredictionFarDecoration initializingModels;
    private final java.util.concurrent.atomic.LongAdder woodyAnchors=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder scatteredBoxes=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder builds=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder nanos=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder previews=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder previewNanos=new java.util.concurrent.atomic.LongAdder();
    PredictionFarDecorations(ClientTerrainSampler terrain) {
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
        return complete(base, cities, trees, captured, current).tile();
    }

    // The exact fallback also ran weather. Pass that proof to the mesh samples
    // without retaining the placement map in the published tile.
    record Completion(PredictionVoxySource.Tile tile, PredictionVegetation.Tile placement) { }

    Completion complete(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean trees,
            LongPredicate captured, BooleanSupplier current) {
        return build(base,cities,trees,captured,current,true,null);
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
    private Completion build(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current,boolean complete,ClientColumnSample[] ground) {
        long start=System.nanoTime();
        var session=models(current).session();
        try(var scope=session.enter(current,captured,base)) {
            boolean regenerate=!base.approximateDecorations() || base.needsDecorationRefinement()
                    // Recheck the live capture mask at completion. Shared world-space
                    // selection pages keep anchors stable across the two projections.
                    || complete && !base.surfaceComplete() && base.decorationStep() >= 4
                    || PredictionDecorationRange.partial(base);
            // A busy neighbouring chunk can defer the entire build. Resolve it before projecting crowns.
            var fallback=complete && !base.surfaceComplete() ? vegetation().tileForRendering(base.baseX(),base.baseZ(),base.span(),1,trees,captured,current)
                    : PredictionVegetation.Tile.EMPTY;
            // Only grids coarser than the far-completion limit are preview-only.
            // At steps 4..16 both passes must sample the same world anchor, not a
            // cell corner for preview and a different height/soil/biome on completion.
            if (trees && regenerate && !complete) {
                if (base.step() > 16) session.usePreviewGround(ground);
                else if (base.step() < 4 && ground != null && terrain instanceof RustTerrainSampler rust)
                    session.useAnchorGrid(rust, ground);
            }
            var scattered=trees && regenerate ? session.generateForMesh(base.baseX(),base.baseZ(),base.span(),Math.min(16,base.step())) : null;
            var retained=base.withVegetation(fallback,cities,complete);
            if(scattered!=null) {
                woodyAnchors.add(session.woodyCount);
                scatteredBoxes.add(scattered.boxes().size());
            }
            var boxes=new PredictionVoxyBoxes.Builder();
            // City box offsets retain their documented prefix; actual fallback edits win over scattered templates.
            boxes.addRange(retained.features(),0,retained.cityFeatures());
            if(scattered!=null) {
                boxes.addAll(scattered.boxes());
            } else if(!regenerate) boxes.addRange(base.features(),base.cityFeatures(),base.cityFeatures()+base.templateFeatures());
            int templateFeatures=boxes.size()-retained.cityFeatures();
            // A geometric upgrade replaces templates; completed fallback placement stays immutable.
            if(base.approximateDecorations() && (base.surfaceComplete() || !complete))
                boxes.addRange(base.features(),base.cityFeatures()+base.templateFeatures(),base.features().size());
            else if(!complete)boxes.addRange(base.features(),base.cityFeatures(),base.features().size());
            else boxes.addRange(retained.features(),retained.cityFeatures(),retained.features().size());
            if(!current.getAsBoolean())throw new java.util.concurrent.CancellationException("far decoration changed");
            if(complete)builds.increment();else previews.increment();
            var tile = new PredictionVoxySource.Tile(base.key(),base.baseX(),base.baseZ(),base.span(),base.axis(),base.step(),
                    base.columns(),boxes.build(),base.terrainBytes(),complete || base.surfaceComplete(),retained.cityFeatures(),null,true,
                    regenerate?base.step():base.decorationStep(),templateFeatures,
                    regenerate ? session.levels : base.levels());
            return new Completion(tile, fallback);
        } finally {
            long elapsed=System.nanoTime()-start;
            if(complete)nanos.add(elapsed);else previewNanos.add(elapsed);
        }
    }
    void invalidate(int x,int z) { var value=vegetation;if(value!=null)value.invalidate(x,z); }
    java.util.Map<String,Object> catalog() {
        var active = models;
        return active == null ? java.util.Map.of() : active.initialization();
    }
    java.util.Map<String,Object> performanceSnapshot() {
        var active=models;
        return java.util.Map.of("initialized",models!=null,"previewBuilds",previews.sum(),"previewNanos",previewNanos.sum(),
                "completionBuilds",builds.sum(),"completionNanos",nanos.sum(),"woodyAnchors",woodyAnchors.sum(),"boxes",scatteredBoxes.sum(),
                "selectionCache",active==null?java.util.Map.of():active.selections.statistics(),
                "rotationCache",active==null?java.util.Map.of():active.rotations.statistics(),
                "projectionCache",active==null?java.util.Map.of():active.projections.statistics());
    }
    String diagnostics() { return "farDecoration="+performanceSnapshot(); }
}
