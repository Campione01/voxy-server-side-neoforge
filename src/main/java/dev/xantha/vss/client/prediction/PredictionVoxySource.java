package dev.xantha.vss.client.prediction;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.compat.XaeroPredictionBridge;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.*;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Immutable column runs shared by Voxy's mesh workers. Air/unknown never become stored world data. */
final class PredictionVoxySource implements VoxyPredictionBridge.Source, XaeroPredictionBridge.Source, AutoCloseable {
    record Run(int bottom, int top, BlockState state) { }
    record Column(List<Run> runs, String biome, Column sampledSnow, boolean cityGround) {
        Column(List<Run> runs, String biome) { this(runs, biome, null, false); }
        Column(List<Run> runs, String biome, boolean cityGround) { this(runs, biome, null, cityGround); }
        Column(List<Run> runs, String biome, Column sampledSnow) {
            this(runs, biome, sampledSnow, sampledSnow != null && sampledSnow.cityGround());
        }

        // A lower span may follow the exterior. At equal heights the later
        // run supplies the sampled material over the generic rock profile.
        Run exposed() {
            Run highest = null;
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.get(i);
                if ((highest == null || run.top() >= highest.top()) && !run.state().isAir()) highest = run;
            }
            return highest;
        }
    }
    record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BlockState state) { }
    /** snowLayers has a value of {@link PredictionSnowLayers} for each column of a display tile; null where all snow is one layer. */
    record Tile(PredictionTileKey key, int baseX, int baseZ, int span, int axis, int step,
                Column[] columns, List<Box> features, long terrainBytes, boolean surfaceComplete, int cityFeatures,
                PredictionVoxyFeatures featureIndex,boolean approximateDecorations,int decorationStep,int templateFeatures,
                PredictionFarProjection.Levels levels,byte[] snowLayers) {
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures,PredictionVoxyFeatures featureIndex,
             boolean approximateDecorations,int decorationStep,int templateFeatures,PredictionFarProjection.Levels levels) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,
                    featureIndex,approximateDecorations,decorationStep,templateFeatures,levels,null);
        }
        Tile withSnowLayers(byte[] layers) {
            return layers==snowLayers ? this : new Tile(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,
                    cityFeatures,featureIndex,approximateDecorations,decorationStep,templateFeatures,levels,layers);
        }
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures,PredictionVoxyFeatures featureIndex,
             boolean approximateDecorations,int decorationStep,int templateFeatures) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,
                    featureIndex,approximateDecorations,decorationStep,templateFeatures,null);
        }
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures,PredictionVoxyFeatures featureIndex,boolean approximateDecorations) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,featureIndex,
                    approximateDecorations,approximateDecorations?step:1,approximateDecorations?features.size()-cityFeatures:0);
        }
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures,PredictionVoxyFeatures featureIndex) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,featureIndex,false);
        }
        Tile {
            features=PredictionVoxyBoxes.of(features);
            if(featureIndex==null)featureIndex=PredictionVoxyFeatures.of(features);
        }
        PredictionVoxyBoxes boxes() {return (PredictionVoxyBoxes)features;}
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,null);
        }
        long boxBytes() { return boxes().bytes() + (levels == null ? 0 : levels.boxBytes()); }
        long indexBytes() { return featureIndex.bytes() + (levels == null ? 0 : levels.indexBytes()); }
        int boxCount() { return features.size() + (levels == null ? 0 : levels.count()); }
        public long bytes() {return Math.max(256L+columns.length*4L,terrainBytes)+boxBytes()+indexBytes()+snowBytes();}
        long snowBytes() {return snowLayers==null ? 0 : 16L+snowLayers.length;}
        Tile(PredictionTileKey key, int baseX, int baseZ, int span, int axis, int step,
             Column[] columns, List<Box> features, long terrainBytes) {
            this(key, baseX, baseZ, span, axis, step, columns, features, terrainBytes, false, 0);
        }

        /** Terrain refinement does not prove that previously visible plants disappeared.
         * The caller excludes placement-invalidated records, independently of ground dirtiness. */
        Tile retainFeatures(Tile previous) {
            if (surfaceComplete || previous == null || !key.equals(previous.key)
                    || baseX != previous.baseX || baseZ != previous.baseZ || span != previous.span
                    || !previous.surfaceComplete && !previous.hasVegetation() && !previous.approximateDecorations) return this;
            if (refreshOnNewGrid(previous)) {
                var prior = previous.boxes();
                int first = previous.cityFeatures + previous.templateFeatures;
                var placements = first == prior.size() ? boxes()
                        : boxes().retainVegetation(cityFeatures, prior, first);
                return previous.levels.refresh().project(this, null, placements);
            }
            if (!previous.approximateDecorations && !previous.surfaceComplete && hasVegetation()) {
                var retained=boxes().retainVegetation(cityFeatures,previous.boxes(),previous.cityFeatures);
                if (retained==features) return this;
                return new Tile(key,baseX,baseZ,span,axis,step,columns,retained,terrainBytes,false,cityFeatures,null,approximateDecorations || previous.approximateDecorations);
            }
            var builder = new PredictionVoxyBoxes.Builder();
            builder.addRange(features,0,cityFeatures);
            copyTemplates(builder, previous);
            int keptTemplates = builder.size() - cityFeatures;
            builder.addRange(previous.features,previous.cityFeatures+previous.templateFeatures,previous.features.size());
            var retained=builder.build();
            return new Tile(key, baseX, baseZ, span, axis, step, columns, retained,
                    terrainBytes, previous.surfaceComplete, cityFeatures,null,previous.approximateDecorations,previous.decorationStep,keptTemplates,previous.levels);
        }

        // The terrain dependency halo is much wider than a single edited chunk.
        // Keep unaffected blocks as partial evidence until placement finishes.
        Tile afterLocalEdit(Tile old, java.util.function.LongPredicate edited) {
            if (surfaceComplete || approximateDecorations || old == null || !old.hasVegetation()
                    || !key.equals(old.key) || baseX != old.baseX || baseZ != old.baseZ || span != old.span) return this;
            if (old.approximateDecorations) return retainPreview(old, edited);
            var previous = old.boxes();
            var keep = new PredictionVoxyBoxes.Builder();
            long last = Long.MIN_VALUE;
            boolean excluded = false;
            for (int i=old.cityFeatures; i<previous.size(); i++) {
                int cx=(baseX+previous.coordinate(i,0))>>4, cz=(baseZ+previous.coordinate(i,2))>>4;
                long chunk=((long)cx<<32) | (cz & 0xffffffffL);
                if (chunk!=last) { last=chunk; excluded=edited.test(chunk); }
                if (excluded) continue;
                // Exact placement normally emits one column. Never carry a box across an edit boundary.
                if (((baseX+previous.coordinate(i,3)-1)>>4)!=cx || ((baseZ+previous.coordinate(i,5)-1)>>4)!=cz) continue;
                keep.addRange(previous,i,i+1);
            }
            if (keep.size()==0) return this;
            var retained = boxes().retainVegetation(cityFeatures, keep.build(), 0);
            return new Tile(key,baseX,baseZ,span,axis,step,columns,retained,terrainBytes,false,cityFeatures);
        }

        private boolean refreshOnNewGrid(Tile old) {
            return old.approximateDecorations && !old.surfaceComplete && old.decorationStep > 16
                    && step <= 16 && step < old.step && old.levels != null && old.levels.refresh() != null;
        }

        // A changed capture invalidates placement across the dependency halo. Only edited
        // chunks are authoritative. Keep the template prefix and both independent mesh views
        // as a preview, never as evidence that the new placement pass has finished.
        private Tile retainPreview(Tile old, java.util.function.LongPredicate edited) {
            int stride = (span + 15) >> 4;
            int[] before = new int[stride * stride], after = new int[before.length];
            boolean changed = false;
            for (int z = 0; z < span; z += 16) for (int x = 0; x < span; x += 16) {
                int i = (z >> 4) * stride + (x >> 4);
                if (edited.test(pack((baseX+x) >> 4, (baseZ+z) >> 4))) {
                    before[i] = Integer.MIN_VALUE;
                    changed = true;
                    continue;
                }
                // Use a single dry support per chunk so logs, leaves and their snow move
                // together. A slope survives only on a compatible terrain grid.
                var a = probeColumn(old, x+8, z+8);
                var b = probeColumn(this, x+8, z+8);
                var from = a.exposed();
                var to = b.exposed();
                if (from == null || to == null) continue;
                if (!from.state().getFluidState().isEmpty() || !to.state().getFluidState().isEmpty()) continue;
                before[i] = from.top() - 1;
                after[i] = to.top() - 1;
                if (step != old.step && old.slope() != null)
                    before[i] += old.previewOffset(a, baseX+x+8, baseZ+z+8, 1);
                changed |= before[i] != after[i];
            }
            if (refreshOnNewGrid(old)) {
                var exact = carry(old.boxes(), old.cityFeatures + old.templateFeatures, old.features.size(),
                        0, before, after, stride, null);
                return old.levels.refresh().project(this, edited, exact.isEmpty() ? boxes()
                        : boxes().retainVegetation(cityFeatures, exact, 0));
            }
            if (!changed && old.cityFeatures == 0 && features.isEmpty())
                return new Tile(key,baseX,baseZ,span,axis,step,columns,old.features,terrainBytes,false,0,
                        old.featureIndex,true,old.decorationStep,old.templateFeatures,old.levels);

            int end = old.cityFeatures + old.templateFeatures;
            var exact = carry(old.boxes(), end, old.features.size(), 0, before, after, stride, null);
            // Roads exclude the retained crown and both mesh views, but not the structure suffix.
            if (cityFeatures > 0) for (int z = 0; z < span; z += 16) for (int x = 0; x < span; x += 16) {
                if (cityGroundAt(baseX+x, baseZ+z)) {
                    before[(z >> 4) * stride + (x >> 4)] = Integer.MIN_VALUE;
                    changed = true;
                }
            }
            var layers = old.levels;
            if (layers != null && changed) {
                int[] bounds = {Integer.MAX_VALUE, Integer.MIN_VALUE};
                var eight = carry(layers.eight(), 0, layers.eight().size(), 8, before, after, stride, bounds);
                var sixteen = carry(layers.sixteen(), 0, layers.sixteen().size(), 16, before, after, stride, bounds);
                layers = new PredictionFarProjection.Levels(eight, sixteen, bounds[0], bounds[1], layers.surface(), layers.refresh());
            }
            var templates = carry(old.boxes(), old.cityFeatures, end, 1, before, after, stride, null);
            var placements = exact.isEmpty() ? boxes() : boxes().retainVegetation(cityFeatures, exact, 0);
            if (templates.isEmpty() && (layers == null || layers.count() == 0))
                return placements == features ? this : new Tile(key,baseX,baseZ,span,axis,step,columns,
                        placements,terrainBytes,false,cityFeatures);
            var retained = templates;
            if (!placements.isEmpty()) {
                var builder = new PredictionVoxyBoxes.Builder();
                builder.addRange(placements, 0, cityFeatures);
                builder.addAll(templates);
                builder.addRange(placements, cityFeatures, placements.size());
                retained = builder.build();
            }
            return new Tile(key,baseX,baseZ,span,axis,step,columns,retained,terrainBytes,false,cityFeatures,
                    null,true,old.decorationStep,templates.size(),layers);
        }

        private static PredictionVoxyBoxes carry(PredictionVoxyBoxes boxes, int start, int end, int size,
                                                 int[] before, int[] after, int stride, int[] bounds) {
            // An edited chunk may have been empty or clipped by an earlier refresh.
            // Keep shared pages until a run actually changes.
            var kept = new PredictionVoxyBoxes.Builder();
            int copy = start;
            for (int i = start; i < end; i++) {
                int x = boxes.coordinate(i,0), z = boxes.coordinate(i,2);
                int ex = boxes.coordinate(i,3), ez = boxes.coordinate(i,5);
                int index = (z >> 4) * stride + (x >> 4);
                boolean cut = x < 0 || z < 0 || ex > stride*16 || ez > stride*16
                        || (x >> 4) != ((ex-1) >> 4) || (z >> 4) != ((ez-1) >> 4)
                        || before[index] == Integer.MIN_VALUE;
                // Exact fallback stays in world space. V13 cells stay aligned to their mesh grid.
                int dy = cut || size == 0 ? 0 : (after[index] & -size) - (before[index] & -size);
                if (cut || dy != 0) {
                    if (i > copy) kept.addRange(boxes, copy, i);
                    copy = i+1;
                    if (cut) continue;
                    kept.add(x,boxes.coordinate(i,1)+dy,z,ex,boxes.coordinate(i,4)+dy,ez,boxes.state(i));
                }
                if (bounds != null) {
                    bounds[0] = Math.min(bounds[0], boxes.coordinate(i,1)+dy);
                    bounds[1] = Math.max(bounds[1], boxes.coordinate(i,4)+dy);
                }
            }
            if (copy == 0 && end == boxes.size()) return boxes;
            kept.addRange(boxes, copy, end);
            return kept.build();
        }

        PredictionPreviewGround.Surface slope() {
            return levels == null ? null : levels.surface();
        }

        int previewOffset(Column column, int x, int z, int meshStep) {
            return levels == null || levels.surface() == null || meshStep >= step
                    ? 0 : levels.surface().displayOffset(this, column, x, z);
        }

        // A refinement may acquire city ground after the preview was scattered.
        // Keep templates on the natural side of a boundary and leave the separate
        // structure suffix untouched. Terrain tiles are aligned to whole chunks.
        void copyTemplates(PredictionVoxyBoxes.Builder target, Tile from) {
            int end = from.cityFeatures + from.templateFeatures;
            if (cityFeatures == 0) {
                target.addRange(from.features, from.cityFeatures, end);
                return;
            }
            var source = from.boxes();
            for (int i = from.cityFeatures; i < end; i++) {
                int minX = Math.max(0, source.coordinate(i,0)), minZ = Math.max(0, source.coordinate(i,2));
                int maxX = Math.min(span, source.coordinate(i,3)), maxZ = Math.min(span, source.coordinate(i,5));
                for (int z = minZ; z < maxZ; z = (z | 15) + 1)
                    for (int x = minX; x < maxX; x = (x | 15) + 1) {
                        if (cityGroundAt(baseX+x, baseZ+z)) continue;
                        target.add(x, source.coordinate(i,1), z, Math.min(maxX,(x | 15)+1),
                                source.coordinate(i,4), Math.min(maxZ,(z | 15)+1), source.state(i));
                    }
            }
        }

        boolean cityGroundAt(int x, int z) {
            int dx = x - baseX, dz = z - baseZ;
            return dx >= 0 && dz >= 0 && dx < span && dz < span
                    && columns[(dz / step) * axis + dx / step].cityGround();
        }

        boolean needsDecorationRefinement() { return approximateDecorations && decorationStep > step; }
        // Retained crowns keep their original grid even when the ground has refined.
        int templatePriority() { return approximateDecorations ? Math.max(step, decorationStep) : step; }
        boolean templateFits(int voxelStep) {
            return !approximateDecorations || Math.min(16, decorationStep) <= 2 * voxelStep;
        }
        // Fine previews store their main boxes without precomputed levels.
        // A coarse display read must still use the same native reduction.
        boolean nativeCanopy() {
            return levels != null || approximateDecorations && templateFeatures > 0 && decorationStep < 4;
        }
        boolean template(int index) { return approximateDecorations && index>=cityFeatures && index<cityFeatures+templateFeatures; }
        boolean hasVegetation() { return features.size() > cityFeatures || levels != null && levels.count() > 0; }

        /** Content identity is decided before manager versions or parent dependencies change. */
        Tile reuseContent(Tile previous) {
            if (previous == null || !key.equals(previous.key) || baseX != previous.baseX || baseZ != previous.baseZ
                    || span != previous.span || axis != previous.axis || step != previous.step) return this;
            boolean ground = Arrays.equals(columns, previous.columns);
            boolean plants = decorationStep == previous.decorationStep && templateFeatures == previous.templateFeatures
                    && approximateDecorations == previous.approximateDecorations
                    && surfaceComplete == previous.surfaceComplete && cityFeatures == previous.cityFeatures
                    && features.equals(previous.features) && Objects.equals(levels, previous.levels);
            if (ground && plants && Arrays.equals(snowLayers, previous.snowLayers)) return previous;
            return new Tile(key,baseX,baseZ,span,axis,step,ground ? previous.columns : columns,
                    plants ? previous.features : features,ground ? previous.terrainBytes : terrainBytes,
                    surfaceComplete,cityFeatures,plants ? previous.featureIndex : featureIndex,approximateDecorations,decorationStep,templateFeatures,levels,snowLayers);
        }

        Tile withVegetation(PredictionVegetation.Tile plants, dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities) {
            return withVegetation(plants,cities,true);
        }
        Tile withVegetation(PredictionVegetation.Tile plants, dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean complete) {
            var builder = new PredictionVoxyBoxes.Builder();
            builder.addRange(features,0,cityFeatures);
            vegetation(builder, plants, cities, baseX, baseZ);
            var completed=builder.build();
            return new Tile(key, baseX, baseZ, span, axis, step, columns, completed,
                    terrainBytes, complete, cityFeatures);
        }
    }
    private final Map<PredictionTileKey, Tile> tiles = new HashMap<>();
    private final PredictionRetirementQueue<PredictionTileKey> retirements = new PredictionRetirementQueue<>();
    @Override public boolean compareNotificationFaces() { return true; }
    private final Map<Integer, Map<Long, Tile>> spatial = new HashMap<>();
    private long mapRevision;
    private long terrainRangeReductions;
    private long tileBytes;
    private long featureBytes,featureIndexBytes,featureCount;
    private final Map<PredictionTileKey, Long> mapVersions = new HashMap<>();

    @Override public synchronized long mapRevision() { return mapRevision; }
    @Override public synchronized List<XaeroPredictionBridge.Area> mapAreas() {
        return tiles.values().stream().sorted(Comparator.comparingInt(Tile::step)
                .thenComparingDouble(t -> Math.pow(t.baseX()+t.span()*.5-cameraX,2)
                        + Math.pow(t.baseZ()+t.span()*.5-cameraZ,2))).map(t ->
                new XaeroPredictionBridge.Area(t.key(), Math.floorDiv(t.baseX(),16), Math.floorDiv(t.baseZ(),16),
                        Math.floorDiv(t.baseX()+t.span()-1,16)+1, Math.floorDiv(t.baseZ()+t.span()-1,16)+1,
                        mapVersions.get(t.key()))).toList();
    }

    /** Snapshot under the source lock; projecting the surface never holds it or maps Voxy IDs. */
    @Override public XaeroPredictionBridge.Surface mapChunk(int chunkX, int chunkZ) {
        int bx=chunkX*16, bz=chunkZ*16;
        List<Tile> snapshot;
        synchronized (this) { if (closed) return null; snapshot=intersect(bx,bz,16); }
        if (snapshot.isEmpty()) return null;
        var templateTiles=snapshot.stream().filter(t -> t.approximateDecorations() || t.surfaceComplete())
                .sorted(TEMPLATE_ORDER).toList();
        var featureTiles=snapshot.stream().filter(Tile::surfaceComplete).toList();
        // Cull boxes once per chunk; do not walk an entire distant forest for each map pixel.
        record Feature(Box box, boolean city,boolean template) { }
        var boxes=new IdentityHashMap<Tile,List<Feature>>();
        for (Tile t:snapshot) {
            var selected=new ArrayList<Feature>();
            for (int i:t.featureIndex().intersect(bx-t.baseX(),Integer.MIN_VALUE,bz-t.baseZ(),
                    bx+16-t.baseX(),Integer.MAX_VALUE,bz+16-t.baseZ()))
                selected.add(new Feature(t.features().get(i),i<t.cityFeatures(),t.template(i)));
            boxes.put(t,selected);
        }
        var pixels=new XaeroPredictionBridge.Pixel[256];
        var terrainPixels=new IdentityHashMap<Column,XaeroPredictionBridge.Pixel>();
        int terrainStep=0, featureStep=0; boolean complete=true;
        for (int x=0;x<16;x++) for (int z=0;z<16;z++) {
            int wx=bx+x,wz=bz+z;
            Tile owner=null,plants=null,templates=null;
            for (Tile t:snapshot) if (covers(t,wx,wz)) { owner=t; break; }
            if (owner==null) return null; // never turn unknown portions of a chunk into saved air
            for (Tile t:featureTiles) if (covers(t,wx,wz)) { plants=t; break; }
            for(Tile t:templateTiles) if(covers(t,wx,wz)) {templates=t;break;}
            int cx=Math.floorDiv(wx-owner.baseX(),owner.step()), cz=Math.floorDiv(wz-owner.baseZ(),owner.step());
            Column column=owner.columns()[cz*owner.axis()+cx];
            if (column.cityGround()) templates=null;
            var base=terrainPixels.computeIfAbsent(column,c -> new XaeroPredictionBridge.Pixel(c.runs().stream()
                    .map(r -> new XaeroPredictionBridge.Run(r.bottom(),r.top(),r.state())).toList(),c.biome()));
            ArrayList<XaeroPredictionBridge.Run> runs=null;
            // Incomplete cache snapshots cannot establish absence. Merge their known
            // plants coarse-to-fine until a completed surface owns this column.
            int partialStep=Integer.MAX_VALUE;
            for (int i=snapshot.size()-1;i>=0;i--) {
            Tile t=snapshot.get(i);
            boolean fallback=!t.surfaceComplete() && t.hasVegetation() && vegetationVisible(t,plants,wx,wz);
            if(fallback)partialStep=Math.min(partialStep,t.step());
            for (Feature f:boxes.get(t)) {
                Box b=f.box();
                if (f.city() ? owner!=t : f.template() ? templates!=t : plants!=t && !fallback) continue;
                if (wx>=t.baseX()+b.minX() && wx<t.baseX()+b.maxX()
                        && wz>=t.baseZ()+b.minZ() && wz<t.baseZ()+b.maxZ()) {
                    // Map pixels use the original runs, without the finer mesh's slope offset.
                    if (!f.city() && PredictionPlantSupport.needsCheck(b.state(),f.template())
                            && PredictionPlantSupport.rejects(owner,t,wx,wz,b.state(),b.minY(),f.template(),owner.step())) continue;
                    if(runs==null) runs=new ArrayList<>(base.runs());
                    runs.add(new XaeroPredictionBridge.Run(b.minY(),b.maxY(),b.state()));
                }
            }
            }
            pixels[x*16+z]=runs==null ? base : new XaeroPredictionBridge.Pixel(List.copyOf(runs),column.biome());
            terrainStep=Math.max(terrainStep,owner.step());
            featureStep=Math.max(featureStep,plants!=null ? plants.step() : partialStep);
            complete &= plants!=null && plants.surfaceComplete();
        }
        return new XaeroPredictionBridge.Surface(pixels,
                new XaeroPredictionBridge.Quality(terrainStep,featureStep,complete), () -> {
                    synchronized (this) { return !closed && snapshot.equals(intersect(bx,bz,16)); }
                });
    }
    // Stable ties preserve terrain order. A ground-only upgrade cannot promote stale templates.
    private static final Comparator<Tile> TEMPLATE_ORDER = Comparator.comparingInt(Tile::templatePriority);
    private static boolean covers(Tile t,int x,int z) {
        return x>=t.baseX() && z>=t.baseZ() && x<(long)t.baseX()+t.span() && z<(long)t.baseZ()+t.span();
    }
    private static boolean vegetationVisible(Tile tile,Tile completed,int x,int z) {
        return completed==tile || !tile.surfaceComplete() && covers(tile,x,z)
                && (completed==null || (tile.approximateDecorations() || completed.approximateDecorations())
                    && (tile.step()<completed.step() || tile.step()==completed.step() && tile.key().lod()<completed.key().lod()));
    }
    record Detail(int x, int z, int lod) {
        @Override public int hashCode() { return PredictionKeyHash.hash(x,z,lod); }
    }
    // Requests come from the node thread, never call the manager while holding this lock.
    // Y requests share one horizontal sampling job. Keep detail until leaving the horizon.
    private final PredictionVoxyDetailQueue details = new PredictionVoxyDetailQueue(4096);
    private double cameraX, cameraZ;
    private int radius = VssLodLayout.MAX_DISTANCE_BLOCKS;
    private volatile PredictionVoxyHorizon horizon;
    private final Object windowUpdates=new Object();
    private PredictionWorkView detailView;
    private VssLodLayout detailLayout;
    private VssLodFocus detailFocus;
    private double detailMinY,detailMaxY;
    private double detailPriorityX=Double.NaN, detailPriorityZ=Double.NaN;
    // Mapped snapshots are disposable, bounded and scoped to the actual mapper identity.
    // Compact sections are governed by bytes; a low entry ceiling needlessly evicts tiny runs.
    private static final int MAX_MAPPED = 32768;
    private static final long MAX_MAPPED_BYTES = 128L * 1024 * 1024;
    private static final int MAX_SECTION_BUILDS = 32;
    private static final java.util.concurrent.ArrayBlockingQueue<long[]> SECTION_BUFFERS =
            new java.util.concurrent.ArrayBlockingQueue<>(4);
    private long mappedBytes;

    private record ColumnKey(Column[] columns,int axis,VoxyPredictionBridge.Mapper mapper,int step,int minX,int minZ,int maxX,int maxZ,boolean paged) {
        @Override public boolean equals(Object other) {
            return other instanceof ColumnKey k && columns==k.columns && axis==k.axis && mapper==k.mapper && step==k.step && minX==k.minX
                    && minZ==k.minZ && maxX==k.maxX && maxZ==k.maxZ && paged==k.paged;
        }
        @Override public int hashCode() {
            int footprint=PredictionKeyHash.hash(minX,minZ,step)
                    ^ Integer.rotateLeft(PredictionKeyHash.hash(maxX,maxZ,axis),13);
            return footprint ^ (System.identityHashCode(columns)*31+System.identityHashCode(mapper));
        }
    }
    private static final class CachedColumn {
        final ColumnKey key;
        final PredictionVoxyColumnRuns.Page runs;
        final VoxyPredictionBridge.Retention lease;
        CachedColumn previous,next;
        volatile boolean referenced;
        CachedColumn(ColumnKey key,PredictionVoxyColumnRuns.Page runs,VoxyPredictionBridge.Retention lease) {
            this.key=key;this.runs=runs;this.lease=lease;
        }
        long bytes() {return runs.bytes()+384L;}
    }
    private static final class ColumnProbe {
        Column[] columns;VoxyPredictionBridge.Mapper mapper;int axis,step,minX,minZ,maxX,maxZ;boolean paged;
        @Override public int hashCode() {
            return PredictionKeyHash.hash(minX,minZ,step)^Integer.rotateLeft(PredictionKeyHash.hash(maxX,maxZ,axis),13)
                    ^(System.identityHashCode(columns)*31+System.identityHashCode(mapper));
        }
        @Override public boolean equals(Object other) {
            return other instanceof ColumnKey k && columns==k.columns && mapper==k.mapper && axis==k.axis && step==k.step
                    && minX==k.minX && minZ==k.minZ && maxX==k.maxX && maxZ==k.maxZ && paged==k.paged;
        }
    }
    private static final ThreadLocal<ColumnProbe> COLUMN_PROBE=ThreadLocal.withInitial(ColumnProbe::new);
    private static final class ColumnScratch {
        boolean busy;
        final PredictionVoxyColumnRuns.Builder builder=new PredictionVoxyColumnRuns.Builder(15L<<56);
        final PredictionVoxyColumnRuns.Coverage coverage=new PredictionVoxyColumnRuns.Coverage();
    }
    private static final ThreadLocal<ColumnScratch> COLUMN_SCRATCH=ThreadLocal.withInitial(ColumnScratch::new);
    private static Column probeColumn(Tile tile, int localX, int localZ) {
        int x = Math.clamp(Math.floorDiv(localX, tile.step()), 0, tile.axis() - 1);
        int z = Math.clamp(Math.floorDiv(localZ, tile.step()), 0, tile.axis() - 1);
        return tile.columns()[z * tile.axis() + x];
    }

    // The highest placed block and the snow layer at a display column's probe within one voxel.
    private static final class ProbeHit {
        int top = Integer.MIN_VALUE, snow = Integer.MIN_VALUE;
        BlockState state, snowState;
        boolean nativeState, nativeSnow;
        String biome;
    }

    private static final class VolumeScratch {
        boolean busy;
        Tile[] owners=new Tile[1024],featureOwners=new Tile[1024],templateOwners=new Tile[1024];
        final it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<ProbeHit> canopy =
                new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
        int[] capTop=new int[1024],probes=new int[1024],probeTop=new int[1024],probeVoxel=new int[1024];
        BlockState[] probeState=new BlockState[1024];
        String[] probeBiome=new String[1024];
        final int[] snowNodes=new int[(SNOW_POINTS+1)*(SNOW_POINTS+1)];
        final double[] snowHeights=new double[SNOW_POINTS*SNOW_POINTS];
        final BitSet authored=new BitSet(), nativeTargets=new BitSet();
        final ArrayList<Tile> featureTiles=new ArrayList<>(),templateTiles=new ArrayList<>();
        PredictionFeatureProjection.Builder projector;
        final PredictionVoxyMaterials materials=new PredictionVoxyMaterials();
        final it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<Column> mappedColumns=
                new it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<>();
        long[] mappedRuns=new long[4096];
        int mappedRunCount, ownerArea, vegetationArea;
        final IdentityHashMap<Tile,Integer> featureContributors=new IdentityHashMap<>();
        final HashMap<ColumnKey,PredictionVoxyColumnRuns.Page> columnPages=new HashMap<>();
        final it.unimi.dsi.fastutil.ints.IntArrayList hits=new it.unimi.dsi.fastutil.ints.IntArrayList();
        private PredictionFarProjection.NativeMip mip; // links Voxy, so only once a crown needs it
        VolumeScratch() {mappedColumns.defaultReturnValue(-1);}
        PredictionFarProjection.NativeMip openMip(Object nativeMapper,long air) {
            if(mip==null)mip=new PredictionFarProjection.NativeMip(materials);
            return mip.open(nativeMapper,air);
        }
        int mapColumn(Column column) {
            int offset=mappedColumns.getInt(column);
            if(offset>=0)return offset;
            offset=mappedRunCount;int end=offset+column.runs().size();
            if(end>mappedRuns.length)mappedRuns=Arrays.copyOf(mappedRuns,Math.max(end,mappedRuns.length*2));
            for(int r=0;r<column.runs().size();r++)
                mappedRuns[offset+r]=materials.map(column.runs().get(r).state(),column.biome());
            mappedColumns.put(column,offset);mappedRunCount=end;return offset;
        }
        void clear() {
            int columns=mappedColumns.size();
            // Only the selected footprint can hold references (32 cells for a side face).
            Arrays.fill(owners,0,ownerArea,null);
            Arrays.fill(featureOwners,0,vegetationArea,null);
            Arrays.fill(templateOwners,0,vegetationArea,null);
            Arrays.fill(probeState,0,ownerArea,null);Arrays.fill(probeBiome,0,ownerArea,null);
            ownerArea=vegetationArea=0;
            featureTiles.clear();templateTiles.clear();mappedColumns.clear();featureContributors.clear();columnPages.clear();
            canopy.clear();authored.clear();nativeTargets.clear();
            materials.clear();mappedRunCount=0;
            if(mappedRuns.length>65536)mappedRuns=new long[4096];
            if(columns>4096)mappedColumns.trim(4096);
            hits.clear();if(hits.elements().length>65536)hits.trim(65536);
            if(mip!=null)mip.close();
            busy=false;
        }
    }
    private static final ThreadLocal<VolumeScratch> VOLUME_SCRATCH=ThreadLocal.withInitial(VolumeScratch::new);
    private final java.util.concurrent.ConcurrentHashMap<ColumnKey,CachedColumn> reducedColumns=new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<ColumnKey,java.util.concurrent.CompletableFuture<PredictionVoxyColumnRuns.Page>>
            reducingColumns=new java.util.concurrent.ConcurrentHashMap<>();
    // Admission/retirement owns the source lock; hits read immutable entries without it.
    private CachedColumn columnClock;
    private final IdentityHashMap<Column[],Set<ColumnKey>> tileColumns=new IdentityHashMap<>();
    private long columnBytes,columnCachedCount;
    private static final int MAX_FACES=32768;
    private static final java.util.concurrent.ArrayBlockingQueue<long[]> FACE_BUFFERS=
            new java.util.concurrent.ArrayBlockingQueue<>(8);
    private record FaceKey(long position,int face) { }
    private static final class FaceBuild {
        final java.util.concurrent.CompletableFuture<dev.xantha.vss.compat.VoxySectionData> result=new java.util.concurrent.CompletableFuture<>();
        VoxyPredictionBridge.Retention retention;
        long bytes;
    }
    private final LinkedHashMap<FaceKey,FaceBuild> mappedFaces=new LinkedHashMap<>(64,.75f,true);
    private long faceBytes,faceCacheHits,faceCacheEvictions;
    private final java.util.concurrent.atomic.LongAdder columnBuilds=new java.util.concurrent.atomic.LongAdder(),
            uniformColumnReuses=new java.util.concurrent.atomic.LongAdder(),
            columnHits=new java.util.concurrent.atomic.LongAdder(), columnPageBuilds=new java.util.concurrent.atomic.LongAdder(), faceBuilds=new java.util.concurrent.atomic.LongAdder(),
            directWrites=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder columnBuildNanos=new java.util.concurrent.atomic.LongAdder(),
            columnWaitNanos=new java.util.concurrent.atomic.LongAdder(), sectionBuildNanos=new java.util.concurrent.atomic.LongAdder(),
            sectionWaitNanos=new java.util.concurrent.atomic.LongAdder(), faceBuildNanos=new java.util.concurrent.atomic.LongAdder();
    private long invalidatedBuilds, mapperRetirements, columnEvictions, columnSecondChances;
    private long unchangedPublications, retainedColumnPublications;
    private final java.util.concurrent.atomic.LongAdder featureQueries=new java.util.concurrent.atomic.LongAdder(),
            skippedFeatureTiles=new java.util.concurrent.atomic.LongAdder();
    private static final dev.xantha.vss.compat.VoxySectionData DARK_EMPTY = dev.xantha.vss.compat.VoxySectionData.compact(new long[32768]);
    private static final dev.xantha.vss.compat.VoxySectionData EMPTY;
    static { long[] data = new long[32768]; Arrays.fill(data, 15L << 56);
        EMPTY = dev.xantha.vss.compat.VoxySectionData.compact(data); }
    private static final class SectionBuild {
        final java.util.concurrent.CompletableFuture<dev.xantha.vss.compat.VoxySectionData> result = new java.util.concurrent.CompletableFuture<>();
        final PredictionSectionInputs inputs;
        boolean promote;
        SectionBuild(PredictionSectionInputs inputs) { this.inputs = inputs; }
    }
    private static final class MappedSection {
        private final dev.xantha.vss.compat.VoxySectionData data;
        private final VoxyPredictionBridge.Retention retention;
        // Legacy readers may hold an immutable projected snapshot. Reuse it while alive,
        // without retaining a second dense array. Direct writes do not need this path.
        private PredictionVoxyHorizon projectionMask;
        private java.lang.ref.WeakReference<dev.xantha.vss.compat.VoxySectionData> projection;
        private final PredictionSectionInputs inputs;
        MappedSection(dev.xantha.vss.compat.VoxySectionData data,VoxyPredictionBridge.Retention retention,
                      PredictionSectionInputs inputs) {
            this.inputs = inputs;
            this.data=data; this.retention=retention;
        }
        dev.xantha.vss.compat.VoxySectionData data() { return data; }
        VoxyPredictionBridge.Retention retention() { return retention; }
        long bytes() { return cost(data, inputs); }
        static long cost(dev.xantha.vss.compat.VoxySectionData data, PredictionSectionInputs inputs) {
            return data.bytes() + (inputs == null ? 0 : inputs.bytes());
        }
    }
    private final Map<Long, SectionBuild> buildingSections = new HashMap<>();
    private int activeSectionBuilds;
    private final Map<Long, MappedSection> mapped = new HashMap<>();
    // Invalidated sections are never readable hits (including face reads). They retain their
    // original lease until eviction or handoff to a bounded, single-flight build.
    private final LinkedHashMap<Long, MappedSection> patchBases = new LinkedHashMap<>();
    private long patchBytes;
    private final java.util.concurrent.atomic.LongAdder patchBuilds = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder patchColumns = new java.util.concurrent.atomic.LongAdder();
    private final PredictionSectionIndex cachedPositions=new PredictionSectionIndex();
    // One-shot traversal/notification reads cannot evict the repeatedly consumed
    // center and border sections. Both segments share the existing byte limit.
    private final LinkedHashMap<Long, MappedSection> probation = new LinkedHashMap<>();
    private final LinkedHashMap<Long, MappedSection> protectedMapped = new LinkedHashMap<>(64,.75f,true);
    private long protectedBytes;
    private final int mappedLimit;
    private final long sectionLimit,columnLimit,faceLimit;
    private final PredictionFeatureProjection projections = new PredictionFeatureProjection();
    private final java.util.concurrent.atomic.LongAdder projectionBuilds = new java.util.concurrent.atomic.LongAdder();
    // Read-only access to the concurrent resident index, never a callback into the manager lock.
    private final Map<PredictionTileKey, PredictionTileManager.PredictionTile> visualResidents;
    PredictionVoxySource(Map<PredictionTileKey, PredictionTileManager.PredictionTile> residents) {
        this(MAX_MAPPED,MAX_MAPPED_BYTES,residents);
    }
    PredictionVoxySource() {this(MAX_MAPPED);}
    PredictionVoxySource(int mappedLimit) {this(mappedLimit,MAX_MAPPED_BYTES);}
    PredictionVoxySource(int mappedLimit,long cacheBytes) {this(mappedLimit,cacheBytes,Map.of());}
    private PredictionVoxySource(int mappedLimit,long cacheBytes,Map<PredictionTileKey, PredictionTileManager.PredictionTile> residents) {
        visualResidents = residents;
        if(mappedLimit<2 || mappedLimit>MAX_MAPPED)throw new IllegalArgumentException("mappedLimit");
        if(cacheBytes<256L*1024 || cacheBytes>MAX_MAPPED_BYTES)throw new IllegalArgumentException("cacheBytes");
        this.mappedLimit=mappedLimit;
        columnLimit=cacheBytes/8;faceLimit=cacheBytes/16;sectionLimit=cacheBytes-columnLimit-faceLimit;
    }
    private void touchMapped(long pos,MappedSection section) {
        if(protectedMapped.get(pos)!=null)return;
        probation.remove(pos);protectedMapped.put(pos,section);
        protectedBytes+=section.bytes();trimProtected();
    }
    private void trimProtected() {
        while(protectedMapped.size()>mappedLimit/2 || protectedBytes>sectionLimit*3/4) {
            var iterator=protectedMapped.entrySet().iterator();var oldest=iterator.next();iterator.remove();
            protectedBytes-=oldest.getValue().bytes();
            probation.put(oldest.getKey(),oldest.getValue());
        }
    }
    private MappedSection takeBase(long pos) {
        var base = patchBases.remove(pos);
        if (base != null) {
            patchBytes -= base.bytes();
            releaseMapped(base);
        }
        return base;
    }
    private void stageBase(long pos, MappedSection section) {
        long limit = Math.min(8L << 20, sectionLimit / 8);
        if (section.inputs == null || section.bytes() > limit) {
            releaseMapped(section);
            return;
        }
        while (patchBytes + section.bytes() > limit) takeBase(patchBases.keySet().iterator().next());
        patchBases.put(pos, section);
        patchBytes += section.bytes();
    }
    private void evictMapped() {
        if (!patchBases.isEmpty()) {
            takeBase(patchBases.keySet().iterator().next());
            mappedEvictions++;
            return;
        }
        var segment = probation.isEmpty() ? protectedMapped : probation;
        var iterator = segment.entrySet().iterator();
        var oldest = iterator.next();
        iterator.remove();
        if (segment == protectedMapped) protectedBytes -= oldest.getValue().bytes();
        mapped.remove(oldest.getKey());
        cachedPositions.remove(oldest.getKey());
        mappedEvictions++;
        releaseMapped(oldest.getValue());
    }
    private void cacheMapped(long pos, SectionBuild build, dev.xantha.vss.compat.VoxySectionData data) {
        long bytes = MappedSection.cost(data, build.inputs);
        if (bytes > sectionLimit) return;
        projections.trim(sectionLimit - bytes);
        while (!mipPages.isEmpty() && mappedBytes + mipBytes + projections.bytes() + bytes > sectionLimit)
            releaseMip(mipPages.pollFirstEntry().getValue());
        while (mapped.size() + patchBases.size() >= mappedLimit || mappedBytes + bytes + projections.bytes() > sectionLimit) evictMapped();
        var retention = retainSection(bytes);
        if (retention == null) { cacheDenied++; return; }
        cacheInserted++;
        var section = new MappedSection(data, retention, build.inputs);
        mapped.put(pos, section);
        cachedPositions.add(pos);
        probation.put(pos, section);
        mappedBytes += bytes;
        if (build.promote) touchMapped(pos, section);
    }
    private void removeMapped(long pos) {
        if (buildingSections.remove(pos) != null) cachedPositions.remove(pos);
        probation.remove(pos);
        var protectedSection = protectedMapped.remove(pos);
        if (protectedSection != null) protectedBytes -= protectedSection.bytes();
        var section = mapped.remove(pos);
        if (section != null) {
            cachedPositions.remove(pos);
            stageBase(pos, section);
        }
    }
    private record Extent(int terrainMin, int terrainMax, int featureMin, int featureMax, int lightMin, int lightMax) {
        int min() { return Math.min(terrainMin, featureMin); }
        int max() { return Math.max(terrainMax, featureMax); }
    }
    private final Map<PredictionTileKey, Extent> extents = new HashMap<>();
    private final java.util.concurrent.atomic.LongAdder cacheHits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder sectionBuilds = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder lightingBuilds = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder coalesced = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder emptyReads = new java.util.concurrent.atomic.LongAdder();
    private long mappedEvictions, mappedInvalidations;
    private final PredictionVoxyHorizon.Shadow horizonShadow = new PredictionVoxyHorizon.Shadow();
    private long horizonMoves, horizonRemoved, horizonAborted, cacheDenied, cacheInserted;
    private final java.util.concurrent.atomic.LongAdder horizonSectionCopies = new java.util.concurrent.atomic.LongAdder(),
            horizonFaceCopies = new java.util.concurrent.atomic.LongAdder(), horizonNotifications = new java.util.concurrent.atomic.LongAdder();
    private long meshDetailChecks, meshDetailMisses;
    // Mesh-only demand cannot rely on another subdivision/readback (especially native LOD 0).
    // Keep its horizontal identity through pending-queue pressure, until publication or horizon retirement.
    private final LinkedHashSet<Detail> meshDetails = new LinkedHashSet<>();
    private VoxyPredictionBridge.Mapper lastMapper;
    private boolean closed;
    private DetailInput observedView;
    private long viewSettledAt;
    private boolean settledViewDemand;
    private static final int VIEW_PREFETCH_LIMIT = 128;
    private List<PredictionTileKey> viewPrefetch = List.of();
    private int nextViewPrefetch;
    private int ordinaryPrefetchEnd;
    private static final int EXTRA_PREFETCH_LIMIT = 24;
    private final Map<PredictionTileKey, Long> arrivalWait = new LinkedHashMap<>();
    private long arrivalDeferred, arrivalSkipped, arrivalResumed;
    private final Set<Detail> pendingViewPrefetch = new HashSet<>();
    private final Map<Detail, Long> rendererDemand = new HashMap<>();
    private Map<Detail, Long> rendererDemandSnapshot = Map.of();
    private boolean rendererDemandChanged;
    private long viewDemandBuilds,viewDemandTargets,visualExtraSkipped;
    private volatile boolean detailLoading = true;
    void detailLoading(boolean allowed) { detailLoading = allowed; }
    private PredictionMemoryBudget budget;
    synchronized void budget(PredictionMemoryBudget value) { budget = value; }

    // Invalidate without taking the mesh worker's source monitor on the client thread.
    private volatile long navigation;
    private volatile VoxyPredictionBridge.FlightLead lead = VoxyPredictionBridge.FlightLead.NONE;
    @Override public VoxyPredictionBridge.FlightLead flightLead() { return lead; }
    void flightLead(VoxyPredictionBridge.FlightLead next) { lead = next; }
    void navigate(long generation) { navigation = generation; lead = VoxyPredictionBridge.FlightLead.NONE; }

    record DetailInput(double x,double z,VssLodLayout layout,PredictionWorkView view,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            VssLodFocus focus,double minY,double maxY,long navigation) {
        DetailInput(double x,double z,VssLodLayout layout,PredictionWorkView view,
                    net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
                    VssLodFocus focus,double minY,double maxY) {
            this(x,z,layout,view,dimension,focus,minY,maxY,0L);
        }
    }
    record DemandUpdate(Set<Detail> details, Map<Detail, Long> rendererDemand) { }

    DemandUpdate refreshDemand(DetailInput input) {
        refreshDetails(input);
        synchronized (this) {
            if (closed || input.navigation() != navigation) return null;
            if (rendererDemandChanged) {
                rendererDemandSnapshot = Map.copyOf(rendererDemand);
                rendererDemandChanged = false;
            }
            return new DemandUpdate(detailRequests(), rendererDemandSnapshot);
        }
    }

    /** Runs on the preparation worker. No caller holds the manager monitor while acquiring this source. */
    PredictionVoxyDetailQueue.Changes refreshDetails(DetailInput input) {
        return refreshDetails(input, System.nanoTime());
    }

    PredictionVoxyDetailQueue.Changes refreshDetails(DetailInput input, long now) {
        boolean changed, settled;
        List<PredictionTileKey> ordinary;
        synchronized(this) {
            if(closed || input.navigation()!=navigation)return new PredictionVoxyDetailQueue.Changes(List.of(),List.of());
            changed=detailLoading && (observedView==null || input.navigation()!=observedView.navigation()
                    || !input.layout().equals(observedView.layout())
                    || Math.floor(input.x()/64)!=Math.floor(observedView.x()/64)
                    || Math.floor(input.z()/64)!=Math.floor(observedView.z()/64)
                    || !Objects.equals(input.focus(),observedView.focus())
                    || input.minY()!=observedView.minY() || input.maxY()!=observedView.maxY()
                    || (input.view()==null ? observedView.view()!=null : input.view().changedFrom(observedView.view())));
            settled = detailLoading && input.layout().refineWhenIdle() && !changed && !settledViewDemand && input.view() != null
                    && input.view().hasProjection() && now - viewSettledAt >= PredictionIdleRefinement.SETTLE_NANOS;
            ordinary = viewPrefetch;
        }
        // Submit the normal view immediately, then a finer visible ring after
        // settling. Both use the same bounded Voxy demand queue.
        var visible = changed || settled ? PredictionVoxyViewDemand.build(input, settled) : List.<PredictionTileKey>of();
        // Do not restart the ordinary sweep or replace its unsampled parents with children.
        // The immutable lists can be merged outside the mesh worker monitor.
        if (settled) visible = PredictionVoxyViewDemand.appendExtra(ordinary, visible);
        window(input.x(),input.z(),input.layout().maxDistanceBlocks(),input.navigation());
        synchronized(this) {
            if(closed || input.navigation()!=navigation)return new PredictionVoxyDetailQueue.Changes(List.of(),List.of());
            if (!detailLoading) {
                observedView = null;
                arrivalWait.clear();
                viewPrefetch = List.of();
                nextViewPrefetch = 0;
            }
            if (changed || !detailLoading) {
                viewSettledAt = now;
                settledViewDemand = false;
            }
            detailPriority(input.view(),input.layout(),input.dimension(),input.focus(),input.minY(),input.maxY());
            if ((changed || settled) && detailLoading) {
                var oldFocus = observedView == null ? null : observedView.focus();
                boolean reduced = observedView != null
                        && (input.layout().pixelThreshold() > observedView.layout().pixelThreshold()
                            || !input.layout().refineWhenIdle() && observedView.layout().refineWhenIdle());
                observedView=input;viewDemandBuilds++;viewDemandTargets=visible.size();
                settledViewDemand = settled;
                if (changed) {
                    arrivalWait.clear();
                    pendingViewPrefetch.removeIf(key -> {
                        var tile = new PredictionTileKey(input.dimension(), key.x(), key.z(), key.lod());
                        // A released/retargeted zoom can leave the old patch inside the
                        // wider frustum. Withdraw only speculative work, never native requests.
                        if (rendererDemand.containsKey(key) || meshDetails.contains(key)) return false;
                        if (!reduced && key.lod() < input.layout().levelCount()
                                && (!PredictionWorkOrder.scoped(tile,input.layout(),oldFocus)
                                    || PredictionWorkOrder.scoped(tile,input.layout(),input.focus()))
                                && input.view() != null && input.view().band(tile, input.layout(), input.focus(),
                                    input.minY(), input.maxY()) <= PredictionWorkView.BUFFER) return false;
                        details.removePending(key);
                        return true;
                    });
                }
                viewPrefetch = visible;
                if (changed) {
                    ordinaryPrefetchEnd = visible.size();
                    nextViewPrefetch = 0;
                }
            }
            if (detailLoading) refillViewPrefetch(input, now);
            return detailChanges();
        }
    }

    // View guesses have a bounded admission window. Native renderer requests
    // can promote an existing guess and enter the shared queue independently.
    private boolean hasCoarseFallback(PredictionTileKey tile) {
        for (int lod = 0; lod <= 4; lod++) {
            var parent = tiles.get(lod == 0 ? tile : new PredictionTileKey(tile.dimension(),
                    tile.tileX() >> lod, tile.tileZ() >> lod, lod));
            if (parent != null) return parent.step() > 1;
        }
        return false;
    }

    private void refillViewPrefetch(DetailInput input, long now) {
        pendingViewPrefetch.removeIf(key -> {
            if (!details.waitingFor(key)) return true;
            // Free only a speculative window slot. A native request still checks actual spacing and
            // removes the prefetch marker, even if it races a previous screen-quality decision.
            if (rendererDemand.containsKey(key) || meshDetails.contains(key) || visualResidents.isEmpty()) return false;
            var tileKey = new PredictionTileKey(input.dimension(),key.x(),key.z(),key.lod());
            if (PredictionWorkOrder.scoped(tileKey, input.layout(), input.focus())) return false;
            var resident = visualResidents.get(tileKey);
            if (resident == null || resident.data() == null || !resident.data().visualHeld || !tiles.containsKey(tileKey)) return false;
            details.observe(key,true);
            return true;
        });
        // Never park native requests or first coverage. Retry independently of the
        // ordinary cursor, including after it reaches the end of a stationary view.
        var retry = arrivalWait.entrySet().iterator();
        while (retry.hasNext() && pendingViewPrefetch.size() < VIEW_PREFETCH_LIMIT) {
            var e = retry.next();
            var tile = e.getKey();
            int x = tile.tileX() * 4, z = tile.tileZ() * 4;
            var key = new Detail(tile.tileX(), tile.tileZ(), 0);
            if (details.waitingFor(key)) { retry.remove(); continue; }
            if (ClientPredictionState.hasSettledExactCoverageBox(input.dimension(), x, z, x+3, z+3)) {
                retry.remove(); arrivalSkipped++; continue;
            }
            if (now - e.getValue() < ExactCoverageGate.SETTLE_NANOS + 500_000_000L
                    && hasCoarseFallback(tile) && ClientPredictionState.arrivingFootprint(input.dimension(), x, z, now)) continue;
            retry.remove(); arrivalResumed++;
            admitPrefetch(input, tile, key);
        }
        for (int checked = 0; checked < VIEW_PREFETCH_LIMIT && nextViewPrefetch < viewPrefetch.size()
                && (pendingViewPrefetch.size() < VIEW_PREFETCH_LIMIT
                    || pendingViewPrefetch.size() < VIEW_PREFETCH_LIMIT + 9
                        && PredictionVoxyViewDemand.zoomRank(viewPrefetch.get(nextViewPrefetch),
                                input.layout(),input.focus()) < 0); checked++) {
            if (nextViewPrefetch >= ordinaryPrefetchEnd && pendingViewPrefetch.size() >= EXTRA_PREFETCH_LIMIT) break;
            var tile = viewPrefetch.get(nextViewPrefetch++);
            if (nextViewPrefetch > ordinaryPrefetchEnd && parentMeetsView(input,tile)) {
                visualExtraSkipped++;
                continue;
            }
            var key = new Detail(tile.tileX(), tile.tileZ(), tile.lod());
            if (details.waitingFor(key)) continue;
            int chunks = input.layout().tileBlocks(key.lod()) / 16;
            int x = key.x() * chunks, z = key.z() * chunks;
            if (ClientPredictionState.hasSettledExactCoverageBox(input.dimension(), x, z, x + chunks - 1, z + chunks - 1))
                continue;
            if (key.lod() == 0 && arrivalWait.size() < 32 && hasCoarseFallback(tile)
                    && ClientPredictionState.arrivingFootprint(input.dimension(), x, z, now)) {
                arrivalWait.put(tile, now); arrivalDeferred++; continue;
            }
            admitPrefetch(input, tile, key);
        }
    }

    // Only the optional, settled sweep may stop at its parent. A GPU request doesn't use
    // this path. Keep the ordinary sweep intact even if no terrain has been published yet.
    private boolean parentMeetsView(DetailInput input, PredictionTileKey child) {
        if (visualResidents.isEmpty() || child.lod()+1 >= input.layout().levelCount()) return false;
        var key = new PredictionTileKey(child.dimension(),child.tileX() >> 1,child.tileZ() >> 1,child.lod()+1);
        var parent = visualResidents.get(key);
        if (parent == null || parent.data() == null || !tiles.containsKey(key) || parent.scopeOnly()
                || PredictionWorkOrder.scoped(key,input.layout(),input.focus()) || PredictionVisualQuality.control(key)
                || PredictionVisualQuality.near(key,input.layout(),input.x(),input.z(),PredictionNearPreload.OFF)) return false;
        var data = parent.data();
        if (data.visualEvidence == null || !data.visualEvidence.visualSafe() || data.transientTerrain()
                || data.voxyTile.cityFeatures()!=0 || data.visualEvidence.coast() || data.visualEvidence.needsRefinement()) return false;
        double scale = PredictionVisualQuality.scale(input.view(),key,input.layout(),input.minY(),input.maxY()+64,0);
        return scale > 0 && scale * parent.spacingBlocks() <= input.layout().pixelThreshold()/VssLodLayout.TILE_QUADS;
    }

    private void admitPrefetch(DetailInput input, PredictionTileKey tile, Detail key) {
        boolean ready = requestDetail(key.lod() + 1, key.x(), key.z(),
                (cx, cz) -> ClientPredictionState.hasSettledExactCoverage(input.dimension(), cx, cz), false, true);
        if (ready && !tiles.containsKey(tile)) return;
        details.observe(key, ready);
        if (!ready) pendingViewPrefetch.add(key);
    }

    void window(double x, double z, int distance) {
        window(x,z,distance,navigation);
    }
    private void window(double x,double z,int distance,long generation) {
        synchronized(windowUpdates) {updateWindow(x,z,distance,generation);}
    }
    private void updateWindow(double x,double z,int distance,long generation) {
        var next=PredictionVoxyHorizon.of(x,z,distance);
        PredictionVoxyHorizon before;List<PredictionVoxyHorizon.Box> boxes;
        boolean sky;
        synchronized(this) {
            if(closed || generation!=navigation || horizon!=null && x==cameraX && z==cameraZ && distance==radius)return;
            before=horizon;
        }
        // Pure boundary traversal runs outside the source monitor, like view traversal.
        boxes=before==null ? List.of() : before.changes(next);
        synchronized(this) {
        // A teleport can race the pure traversal. Once committed, always deliver
        // its invalidations; the next window computes its delta from this one.
        if(closed || generation!=navigation)return;
        if (next.equals(before)) sky = false;
        else {
            sky = lastMapper != null && lastMapper.hasSkyLight();
            horizon=next;
            horizonMoves++;
            // Sky worlds store unmasked geometry. Only dark-world light propagation
            // depends on the clipped volume; its halo must still be rebuilt.
            if (lastMapper != null && !sky) {
                var changed=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                if(before!=null) {
                    for(var box:boxes) {
                        // Include the largest native voxel border for face readers.
                        int minX=box.x()-16,minZ=box.z()-16,maxX=box.x()+box.span()+16,maxZ=box.z()+box.span()+16;
                        for(long pos:cachedPositions.intersect(minX,Integer.MIN_VALUE,minZ,maxX,Integer.MAX_VALUE,maxZ))
                            if(before.affected(pos,next))changed.add(pos);
                    }
                } else {
                    // Initial attachment may already have cached startup sections.
                    for(long pos:cachedPositions.intersect(Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MIN_VALUE,
                            Integer.MAX_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE))if(next.clips(pos))changed.add(pos);
                }
                for(long pos:changed) {
                    for(int face=0;face<6;face++)removeFace(new FaceKey(pos,face));
                    if (mapped.containsKey(pos)) horizonRemoved++;
                    if (buildingSections.containsKey(pos)) horizonAborted++;
                    removeMapped(pos);
                }
            }
        }
        boolean boundaryChanged = distance != radius
                || Math.floor((x-distance)/64) != Math.floor((cameraX-radius)/64)
                || Math.floor((x+distance)/64) != Math.floor((cameraX+radius)/64)
                || Math.floor((z-distance)/64) != Math.floor((cameraZ-radius)/64)
                || Math.floor((z+distance)/64) != Math.floor((cameraZ+radius)/64);
        cameraX = x; cameraZ = z; radius = distance;
        if (boundaryChanged) {
            java.util.function.Predicate<Detail> expired=d -> outside((long)d.x()*(64L<<d.lod()),
                    (long)d.z()*(64L<<d.lod()),64L<<d.lod());
            details.removeIf(expired);
            meshDetails.removeIf(expired);
            rendererDemandChanged |= rendererDemand.keySet().removeIf(expired);
        }
        }
        // Bridge snapshot retention can acquire the source monitor. Never call
        // bridge invalidation while owning it, or mesh readers can deadlock.
        if(!next.equals(before)) {
            if(before==null)VoxyPredictionBridge.horizonChanged(this,Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MIN_VALUE,
                    Integer.MAX_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE,next::clips);
            else {
                var notified=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                for(var box:boxes)VoxyPredictionBridge.horizonChanged(this,box.x()-16,Integer.MIN_VALUE,box.z()-16,
                        box.x()+box.span()+16,Integer.MAX_VALUE,box.z()+box.span()+16,
                        pos->{
                            if (!before.affected(pos,next) || !notified.add(pos)) return false;
                            horizonNotifications.increment();
                            horizonShadow.observe(pos, before, next, sky);
                            return true; // Shadow only: even equal masks still notify.
                        });
            }
        }
    }

    synchronized void detailPriority(PredictionWorkView view,VssLodLayout layout,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            VssLodFocus focus,double minY,double maxY) {
        details.pollPriority();
        details.maintainResidency(key -> {
            var tile=tiles.get(new PredictionTileKey(dimension,key.x(),key.z(),key.lod()));
            return tile!=null && tile.step()<=(1<<key.lod());
        });
        double x=Math.floor(cameraX/64)*64,z=Math.floor(cameraZ/64)*64;
        if(x==detailPriorityX && z==detailPriorityZ
                && layout.equals(detailLayout) && Objects.equals(focus,detailFocus)
                && minY==detailMinY && maxY==detailMaxY
                && (view==null ? detailView==null : !view.changedFrom(detailView)))return;
        detailView=view;detailPriorityX=x;detailPriorityZ=z;
        detailLayout=layout;detailFocus=focus;detailMinY=minY;detailMaxY=maxY;
        details.priorityAsync(cameraX,cameraZ,key -> {
            var tile = new PredictionTileKey(dimension,key.x(),key.z(),key.lod());
            int rank = PredictionVoxyViewDemand.zoomRank(tile,layout,focus);
            return rank < 0 ? rank : view == null ? PredictionWorkView.VISIBLE
                    : view.band(tile,layout,focus,minY,maxY);
        });
    }

    synchronized Set<Detail> detailRequests() {
        return details.keys();
    }

    synchronized PredictionVoxyDetailQueue.Changes detailChanges() {
        // Retry a bounded round-robin slice even while stationary, without remeshing to get a retry.
        var batch=new ArrayList<Detail>(Math.min(32,meshDetails.size()));
        var iterator=meshDetails.iterator();
        while(iterator.hasNext() && batch.size()<32) {batch.add(iterator.next());iterator.remove();}
        for(var key:batch) {if(detailLoading) details.request(key,false);meshDetails.add(key);}
        return details.drainChanges();
    }

    private boolean outside(long bx, long bz, long span) {
        double dx=Math.max(0,Math.max(bx-cameraX,cameraX-(bx+span)));
        double dz=Math.max(0,Math.max(bz-cameraZ,cameraZ-(bz+span)));
        return dx*dx+dz*dz>(double)radius*radius;
    }

    @Override public synchronized boolean requestDetail(long position, VoxyPredictionBridge.RealColumn real) {
        int lod = VoxyPredictionBridge.level(position);
        if (lod < 1 || lod > 4) return true;
        return requestDetail(lod,VoxyPredictionBridge.x(position),VoxyPredictionBridge.z(position),real,false);
    }

    @Override public synchronized void requestMeshDetail(long position, VoxyPredictionBridge.RealColumn real) {
        int lod=VoxyPredictionBridge.level(position);
        if (closed || lod<0 || lod>4) return;
        meshDetailChecks++;
        // Two native sections per axis share a 64-cell prediction tile. Native leaves can
        // already exist before this overlay arrives, so subdivision is not the only demand source.
        if (!requestDetail(lod+1,VoxyPredictionBridge.x(position)>>1,VoxyPredictionBridge.z(position)>>1,real,true))
            meshDetailMisses++;
    }

    private boolean requestDetail(int lod,int sectionX,int sectionZ,VoxyPredictionBridge.RealColumn real,boolean meshRequest) {
        return requestDetail(lod,sectionX,sectionZ,real,meshRequest,false);
    }

    private boolean requestDetail(int lod,int sectionX,int sectionZ,VoxyPredictionBridge.RealColumn real,
                                  boolean meshRequest, boolean prefetch) {
        if (closed) return true;
        int span = 32 << lod, spacing = 1 << (lod - 1);
        long bx = (long)sectionX * span, bz = (long)sectionZ * span;
        if (outside(bx, bz, span)) return true;
        var key = new Detail(sectionX, sectionZ, lod - 1);
        if (!prefetch) pendingViewPrefetch.remove(key);
        var cells=spatial.get(span);
        Tile exact=cells==null ? null : cells.get(pack(sectionX,sectionZ));
        if (exact!=null && exact.step()<=spacing) {
            if (prefetch) return true;
            meshDetails.remove(key);
            rendererDemandChanged |= rendererDemand.remove(key) != null;
            details.request(key,true);
            return true;
        }
        var candidates = intersect(bx, bz, span);
        if (candidates.isEmpty() && observedView==null) return true;
        // Tile boundaries align to chunks. A complete precise tile is the common fast path.
        boolean ready = false;
        for (Tile t : candidates) if (t.step() <= spacing && t.baseX() <= bx && t.baseZ() <= bz
                && t.baseX() + (long)t.span() >= bx + span && t.baseZ() + (long)t.span() >= bz + span) {
            ready = true; break;
        }
        if (!ready) {
            ready = true;
            for (long z = bz; ready && z < bz + span; z += 16) for (long x = bx; x < bx + span; x += 16) {
                boolean covered = false;
                for (Tile t : candidates) if (t.step() <= spacing && x >= t.baseX() && z >= t.baseZ()
                        && x < t.baseX() + (long)t.span() && z < t.baseZ() + (long)t.span()) {
                    covered = true; break;
                }
                if (!covered && !real.contains((int)Math.floorDiv(x, 16), (int)Math.floorDiv(z, 16))) { ready = false; break; }
            }
        }
        if (prefetch) return ready;
        if (!ready && !detailLoading) {
            if (meshRequest) meshDetails.add(key);
            return false;
        }
        if (ready) {
            meshDetails.remove(key);
            rendererDemandChanged |= rendererDemand.remove(key) != null;
        } else {
            if (meshRequest) meshDetails.add(key);
            if (!rendererDemand.containsKey(key)) {
                rendererDemand.put(key, System.nanoTime());
                rendererDemandChanged = true;
            }
        }
        details.request(key,ready);
        return ready;
    }

    static Tile build(PredictionTileKey key, ClientColumnSample[] samples, int grid, int step,
                      ClientTerrainSampler sampler, PredictionVegetation.Tile plants,
                      dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities) {
        return build(key, samples, grid, step, sampler, plants, cities, false);
    }

    static Tile build(PredictionTileKey key, ClientColumnSample[] samples, int grid, int step,
                      ClientTerrainSampler sampler, PredictionVegetation.Tile plants,
                      dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean surfaceComplete) {
        return build(key,samples,grid,step,sampler,plants,cities,surfaceComplete,null,null);
    }
    static Tile build(PredictionTileKey key,ClientColumnSample[] samples,int grid,int step,
                      ClientTerrainSampler sampler,PredictionVegetation.Tile plants,
                      dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean surfaceComplete,
                      Tile previous,ClientColumnSample[] previousSamples) {
        int axis = grid - 2, span = axis * step, bx = key.tileX() * span, bz = key.tileZ() * span;
        Column[] columns = new Column[axis * axis];
        var features = new PredictionVoxyBoxes.Builder();
        var names = sampler.cacheBiomes();
        var resolvedBiomes = new HashMap<Holder<Biome>, String>();
        var palette = new PredictionVoxyColumns();
        // Cache before constructing runs. A hash only selects a candidate, and legacy
        // samples without a biome index still resolve their tint at each coordinate.
        var recentSamples = new ClientColumnSample[128];
        var recentColumns = new Column[128];
        var runs = new ArrayList<Run>(4);
        ClientColumnSample[] display = new ClientColumnSample[(axis+1)*(axis+1)];
        for (int z=0;z<=axis;z++) for(int x=0;x<=axis;x++) display[z*(axis+1)+x]=samples[(z+1)*grid+x+1];
        display = PredictionCityGeometry.ground(display,cities,bx,bz,step,axis+1,null).samples();
        PredictionCityGeometry city = cities == null ? null : new PredictionCityGeometry(cities, bx, bz, axis, step, display);
        boolean reuse=city==null && previous!=null && key.equals(previous.key()) && axis==previous.axis()
                && step==previous.step() && previousSamples!=null && previousSamples.length==display.length;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int cell = z * axis + x;
            var sample = display[z*(axis+1)+x];
            if(reuse && sample.equals(previousSamples[z*(axis+1)+x])) {
                columns[cell]=palette.retain(previous.columns()[cell]);continue;
            }
            if (city != null && !sample.captured()) {
                for (var face : city.faces(cell)) cityBox(features,face);
                for (var face : city.overlays(cell)) cityBox(features,face);
            }
            String biome = biome(sample, names, sampler, bx + x * step, bz + z * step, resolvedBiomes);
            int slot = (sample.surfaceY() + 31 * sample.topBlockIndex() + 17 * sample.biomeIndex()) & 127;
            if (sample.equals(recentSamples[slot]) && biome.equals(recentColumns[slot].biome())) {
                columns[cell] = recentColumns[slot];
                continue;
            }
            runs.clear();
            terrain(runs, sample, step, sampler.profile().minY());
            recentSamples[slot] = sample;
            columns[cell] = recentColumns[slot] = palette.column(runs, biome, (sample.flags() & ClientColumnSample.FLAG_CITY_GROUND) != 0);
        }
        int cityFeatures = features.size();
        vegetation(features, plants, cities, bx, bz);
        return new Tile(key, bx, bz, span, axis, step, columns, features.build(), palette.bytes(columns.length), surfaceComplete, cityFeatures);
    }

    private static String biome(ClientColumnSample sample, List<String> names, ClientTerrainSampler sampler,
                                int x, int z, Map<Holder<Biome>, String> resolved) {
        int index = sample.biomeIndex();
        if (index >= 0 && index < names.size() && !names.get(index).isEmpty()) return names.get(index);
        // Legacy or external records may lack a biome index. Resolve identity once on
        // the publication worker; Voxy's mapper/model applies the actual biome tint.
        int y = (sample.hasFluid() ? sample.fluidY() : sample.surfaceY()) - 1;
        var holder = sampler.decorationContext().noiseBiome(
                QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
        if (holder == null) return "minecraft:plains";
        return resolved.computeIfAbsent(holder, biome -> biome.unwrapKey()
                .map(key -> key.location().toString()).orElse("minecraft:plains"));
    }

    private static void vegetation(PredictionVoxyBoxes.Builder features, PredictionVegetation.Tile plants,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, int bx, int bz) {
        plants.forEachVoxel((x,y,z,size,height,state)->{
            if(cities==null || !PredictionCityGeometry.vegetationOwner(cities.atBlock(bx+x,bz+z)))
                features.add(x,y,z,x+size,y+height,z+size,state);
        });
    }

    static void terrain(List<Run> runs, ClientColumnSample s, int step, int minY) {
        if (s == null) return;
        // Local exterior air is valid only for the footprint that was actually probed.
        // Parent reductions can retain a finer column: stretching its cave across a
        // larger tile cell opens false seams. Full interior/floating volumes stay exact.
        if (s.volume() != null && (!PredictionExteriorColumns.profiled(s)
                || PredictionWallEvidence.hasInterior(s, step))) {
            for (int i = 0; i < s.volume().size(); i++) {
                int block = s.volume().block(i);
                runs.add(new Run(s.volume().bottom(i), s.volume().top(i), state(block)));
            }
            // Exterior occupancy columns contain generic rock. Keep the actual sampled cap material.
            if (PredictionExteriorColumns.profiled(s) && s.hasSurface())
                runs.add(new Run(s.surfaceY() - 1, s.surfaceY(), state(s.topBlockIndex())));
        } else if (s.hasSurface()) {
            int top = s.surfaceY();
            // SURFACE_ONLY describes sampling provenance, not air below the surface.
            // The exterior heightfield is closed, as in PredictionWallEvidence.intervals.
            // Only explicit spans/volumes prove an underside or an underground air gap.
            // This approximation belongs to the render overlay, never the real world store.
            int bottom = !PredictionExteriorColumns.profiled(s) && s.floating() ? s.surfaceBottom() : minY;
            add(runs, bottom, Math.max(bottom, top - 4), state(s.deepBlockIndex()));
            add(runs, Math.max(bottom, top - 4), top - 1, state(s.underBlockIndex()));
            add(runs, Math.max(bottom, top - 1), top, state(s.topBlockIndex()));
            if (!PredictionExteriorColumns.profiled(s) && s.hasLowerSpan())
                add(runs, s.lowerBottom(), s.lowerTop(), state(s.deepBlockIndex()));
        }
        if (s.hasFluid()) {
            add(runs, Math.max(minY, s.surfaceY()), s.fluidY(),
                    (s.fluid() == 2 ? Blocks.LAVA : Blocks.WATER).defaultBlockState());
            if (s.ice()) add(runs, s.fluidY() - 1, s.fluidY(), Blocks.ICE.defaultBlockState());
        }
        if (s.snow() && s.hasSurface()) add(runs, s.surfaceY(), s.surfaceY() + 1, Blocks.SNOW.defaultBlockState());
    }
    private static void add(List<Run> target, int bottom, int top, BlockState state) {
        if (top > bottom && state != null && !state.isAir()) target.add(new Run(bottom, top, state));
    }
    private static BlockState state(int id) {
        return id == ClientColumnSample.NO_BLOCK || id < 0 ? Blocks.STONE.defaultBlockState()
                : BuiltInRegistries.BLOCK.byId(id).defaultBlockState();
    }
    private static void cityBox(PredictionVoxyBoxes.Builder features, PredictionCityGeometry.Face face) {
        int bottom = face.y() - (face.direction() == 0 ? 1 : 0);
        int x = face.x() - (face.direction() == 4 ? 1 : 0), z = face.z() - (face.direction() == 2 ? 1 : 0);
        features.add(x,bottom,z,x+Math.max(1,face.dx()),bottom+Math.max(1,face.dy()),
                z+Math.max(1,face.dz()),Block.stateById(face.state()));
    }

    private static Extent extent(Tile tile, Tile old, Extent previous) {
        int terrainMin = Integer.MAX_VALUE, terrainMax = Integer.MIN_VALUE;
        if (old != null && previous != null && old.columns() == tile.columns()
                && Objects.equals(old.slope(), tile.slope())) {
            terrainMin = previous.terrainMin(); terrainMax = previous.terrainMax();
        } else for (Column column : tile.columns()) for (Run run : column.runs()) {
            terrainMin = Math.min(terrainMin, run.bottom()); terrainMax = Math.max(terrainMax, run.top());
        }
        if (tile.slope() != null) terrainMax = tile.slope().upperBound(tile.step(), terrainMax);
        int featureMin = Integer.MAX_VALUE, featureMax = Integer.MIN_VALUE;
        var boxes=tile.boxes();
        for (int i=0;i<boxes.size();i++) {featureMin=Math.min(featureMin,boxes.coordinate(i,1));featureMax=Math.max(featureMax,boxes.coordinate(i,4));}
        int lightMin = Integer.MAX_VALUE, lightMax = Integer.MIN_VALUE;
        // Summarize emitters once per publication, rather than scan all materials for every section.
        var seen = Collections.newSetFromMap(new IdentityHashMap<Column,Boolean>());
        for (Column column : tile.columns()) if (seen.add(column)) for (Run run : column.runs())
            if (run.state().getLightEmission() > 1) {
                lightMin = Math.min(lightMin,run.bottom()); lightMax = Math.max(lightMax,run.top());
            }
        for (int i=0;i<boxes.size();i++) if (boxes.state(i).getLightEmission()>1) {
            lightMin=Math.min(lightMin,boxes.coordinate(i,1));lightMax=Math.max(lightMax,boxes.coordinate(i,4));
        }
        if (tile.levels() != null) {
            featureMin = Math.min(featureMin, tile.levels().bottom());
            featureMax = Math.max(featureMax, tile.levels().top());
        }
        return new Extent(terrainMin, terrainMax, featureMin, featureMax, lightMin, lightMax);
    }
    // Ownership changes can reveal a coarser source, including its known air and taller plants.
    private int[] changeHeight(Tile tile, Extent before, Extent after, boolean featuresOnly) {
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (Tile candidate : intersect(tile.baseX(), tile.baseZ(), tile.span())) {
            Extent e = extents.get(candidate.key());
            min = Math.min(min, featuresOnly ? e.featureMin() : e.min());
            max = Math.max(max, featuresOnly ? e.featureMax() : e.max());
        }
        for (Extent e : new Extent[]{before, after}) if (e != null) {
            min = Math.min(min, featuresOnly ? e.featureMin() : e.min());
            max = Math.max(max, featuresOnly ? e.featureMax() : e.max());
        }
        return new int[]{min, max};
    }
    Tile put(Tile tile) { return put(tile, () -> true); }
    private record Footprint(int minX,int minZ,int maxX,int maxZ) {
        static Footprint of(Tile tile) {return new Footprint(tile.baseX(),tile.baseZ(),tile.baseX()+tile.span(),tile.baseZ()+tile.span());}
    }
    private static Footprint changedTerrain(Tile old,Tile tile) {
        int minX=tile.axis(),minZ=tile.axis(),maxX=-1,maxZ=-1;
        for(int i=0;i<tile.columns().length;i++)if(!old.columns()[i].equals(tile.columns()[i])) {
            // A changed anchor biome can recolor a feature beyond the terrain column's footprint.
            if(!old.columns()[i].biome().equals(tile.columns()[i].biome()) && tile.boxCount()!=0)return Footprint.of(tile);
            int x=i%tile.axis(),z=i/tile.axis();
            minX=Math.min(minX,x);minZ=Math.min(minZ,z);maxX=Math.max(maxX,x);maxZ=Math.max(maxZ,z);
        }
        // A coarse snow cell also reads the column next to it, on the east and south or, at the tile's last column, on the west and north.
        minX=Math.max(0,minX-1);minZ=Math.max(0,minZ-1);maxX=Math.min(tile.axis()-1,maxX+1);maxZ=Math.min(tile.axis()-1,maxZ+1);
        return new Footprint(tile.baseX()+minX*tile.step(),tile.baseZ()+minZ*tile.step(),
                tile.baseX()+(maxX+1)*tile.step(),tile.baseZ()+(maxZ+1)*tile.step());
    }
    /**
     * Adds the heights of the coarse snow cells that read a column of this area. They lie at the top of their own ground, which a
     * lower or higher neighbour changes from afar, and can whiten the cell below them.
     */
    private static void includeSnowCells(PredictionTerrainChange change,Tile old,Tile tile,Footprint area) {
        int cell=LAST_FULL_SNOW_STEP_BLOCKS,last=tile.axis()-1;
        int minX=Math.max(0,Math.floorDiv(Math.floorDiv(area.minX(),cell)*cell-tile.baseX(),tile.step()));
        int minZ=Math.max(0,Math.floorDiv(Math.floorDiv(area.minZ(),cell)*cell-tile.baseZ(),tile.step()));
        int maxX=Math.min(last,Math.floorDiv(Math.ceilDiv(area.maxX(),cell)*cell-1-tile.baseX(),tile.step()));
        int maxZ=Math.min(last,Math.floorDiv(Math.ceilDiv(area.maxZ(),cell)*cell-1-tile.baseZ(),tile.step()));
        // Placed snow can lie on ground whose columns have none.
        boolean snow=tile.boxCount()!=0;
        int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
        for(Tile side:new Tile[]{old,tile})for(int z=minZ;z<=maxZ;z++)for(int x=minX;x<=maxX;x++) {
            Column column=side.columns()[z*side.axis()+x];
            Run top=column.exposed();
            if(top==null)continue;
            snow|=snowed(column.runs());
            low=Math.min(low,top.top()-1);high=Math.max(high,top.top());
        }
        if(snow && low<high)change.include(low-cell,high);
    }
    private static boolean sameFeatureBiomes(Tile old,Tile tile) {
        if(tile.boxCount()==0)return true;
        for(int i=0;i<tile.columns().length;i++)
            if(!old.columns()[i].biome().equals(tile.columns()[i].biome()))return false;
        return true;
    }
    Tile put(Tile tile, java.util.function.BooleanSupplier current) {
        // Compare immutable input outside the lock. Equal republished samples must not cancel valid builds.
        for(;;) {
        Tile observed;Extent before;
        synchronized(this) {
            if(closed || !current.getAsBoolean())return null;
            observed=tiles.get(tile.key());if(observed==tile) {unchangedPublications++;return observed;}
            before=extents.get(tile.key());
        }
        boolean sameShape=observed!=null && observed.baseX()==tile.baseX() && observed.baseZ()==tile.baseZ()
                && observed.span()==tile.span() && observed.axis()==tile.axis() && observed.step()==tile.step();
        boolean sameColumns=sameShape && Arrays.equals(observed.columns(),tile.columns());
        // The source columns can be identical while every rendered height changes.
        boolean sameSnow = sameShape && Arrays.equals(observed.snowLayers(), tile.snowLayers());
        boolean sameTerrain = sameColumns && sameSnow && Objects.equals(observed.slope(), tile.slope());
        boolean sameLevels=sameShape && Objects.equals(observed.levels(), tile.levels());
        boolean sameFeatures=sameLevels && observed.decorationStep()==tile.decorationStep() && observed.templateFeatures()==tile.templateFeatures()
                && observed.approximateDecorations()==tile.approximateDecorations()
                && observed.surfaceComplete()==tile.surfaceComplete()
                && observed.cityFeatures()==tile.cityFeatures() && observed.features().equals(tile.features());
        boolean sameContent=sameColumns && sameFeatures && sameSnow;
        // The layers follow the ground and the plants, which rarely stay when they change: no narrower range for them.
        Footprint affected=!sameColumns && sameFeatures && sameSnow ? changedTerrain(observed,tile) : Footprint.of(tile);
        PredictionTerrainChange terrainChange=null;
        // Stable grids do not change ownership. Compare run intervals before
        // composing any native sections, rather than invalidating solid ground
        // from the dimension floor for a one-block surface edit.
        if(!sameColumns && sameFeatures && sameSnow && tile.slope()==null && sameFeatureBiomes(observed,tile)) {
            terrainChange=new PredictionTerrainChange();
            for(int i=0;i<tile.columns().length;i++) {
                // The ground can hide or reveal a retained plant in the section above it.
                var previous = observed.columns()[i];
                var next = tile.columns()[i];
                if (previous == next) continue;
                if (previous.cityGround() != next.cityGround()
                        || PredictionPlantSupport.blocked(previous) != PredictionPlantSupport.blocked(next)) {
                    terrainChange = null;
                    break;
                }
                terrainChange.compare(previous,next);
                // Dirt and bare rock both allow trunks, but only one can support
                // a two-block plant in the section above this one.
                var oldCap = previous.exposed();
                var newCap = next.exposed();
                if (oldCap != null && newCap != null && oldCap.top() == newCap.top() && oldCap.state() == newCap.state()) continue;
                if (oldCap != null) terrainChange.include(oldCap.top(),oldCap.top()+2);
                if (newCap != null) terrainChange.include(newCap.top(),newCap.top()+2);
            }
            if (terrainChange != null) includeSnowCells(terrainChange,observed,tile,affected);
        }
        int[] featureChanges=null;
        // Stable vegetation ownership permits a local update. Completion, first
        // coverage and city/vegetation ownership transitions still cover the tile.
        if(sameColumns && sameSnow && sameLevels && !sameFeatures && observed.surfaceComplete()==tile.surfaceComplete()
                && observed.approximateDecorations()==tile.approximateDecorations() && observed.decorationStep()==tile.decorationStep()
                && observed.templateFeatures()==tile.templateFeatures()
                && observed.cityFeatures()==tile.cityFeatures() && observed.hasVegetation()==tile.hasVegetation()) {
            featureChanges=tile.boxes().changedBounds(observed.boxes());
            if(featureChanges[0]<featureChanges[3])affected=new Footprint(tile.baseX()+featureChanges[0],tile.baseZ()+featureChanges[2],
                    tile.baseX()+featureChanges[3],tile.baseZ()+featureChanges[5]);
        }
        // Preserve reduced-column identities when only decoration/completion changed.
        if(sameColumns && observed.columns()!=tile.columns())tile=new Tile(tile.key(),tile.baseX(),tile.baseZ(),tile.span(),
                tile.axis(),tile.step(),observed.columns(),tile.features(),tile.terrainBytes,tile.surfaceComplete(),tile.cityFeatures(),tile.featureIndex(),tile.approximateDecorations(),tile.decorationStep(),tile.templateFeatures(),tile.levels(),tile.snowLayers());
        if(sameFeatures && observed.features()!=tile.features())tile=new Tile(tile.key(),tile.baseX(),tile.baseZ(),tile.span(),
                tile.axis(),tile.step(),tile.columns(),observed.features(),tile.terrainBytes,tile.surfaceComplete(),tile.cityFeatures(),observed.featureIndex(),tile.approximateDecorations(),tile.decorationStep(),tile.templateFeatures(),tile.levels(),tile.snowLayers());
        Extent prepared = sameContent ? before : extent(tile, observed, before);
        int[] height;ChangeInput input;boolean rangeReduced;
        synchronized(this) {
            if(closed || !current.getAsBoolean())return null;
            if(tiles.get(tile.key())!=observed)continue;
            if(sameContent) {unchangedPublications++;return observed;}
            height=changeHeight(tile,before,prepared,sameTerrain);
            rangeReduced=terrainChange!=null && lastMapper!=null && lastMapper.hasSkyLight()
                    && (terrainChange.bottom()>height[0] || terrainChange.top()<height[1]);
            if(terrainChange!=null && lastMapper!=null && lastMapper.hasSkyLight())
                height=new int[]{terrainChange.bottom(),terrainChange.top()};
            if(featureChanges!=null && featureChanges[0]<featureChanges[3]) {
                // Exact placements can supply the soil below an otherwise unchanged plant.
                int extra = PredictionPlantSupport.canReplaceSoil(tile) ? 2 : 0;
                height=new int[]{featureChanges[1],featureChanges[4]+extra};
            }
            input=changeInput(tile,affected,height);
        }
        var change=publicationChange(observed,tile,!sameTerrain,input);
        var invalidation=prepareInvalidation(input,change);
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return null;
            Tile old = tiles.get(tile.key()); if(old!=observed || !changeCurrent(input,tile))continue;
            if(sameColumns)retainedColumnPublications++;
            if(rangeReduced)terrainRangeReductions++;
            if(old!=null && old.columns()!=tile.columns())retireColumns(old);
            if (old != null && !sameFeatures) projections.retire(old.key());
            Extent after = prepared;
            tiles.put(tile.key(), tile); extents.put(tile.key(), after);
            // Publication is the completion event. Waiting for a later native retry keeps
            // finished work in the bounded pending queue and evicts useful new demand.
            int lod=tile.key().lod();
            if (tile.span()==(64L<<lod) && tile.step()<=(1<<lod)) {
                var detail = new Detail(tile.key().tileX(), tile.key().tileZ(), lod);
                meshDetails.remove(detail);
                rendererDemandChanged |= rendererDemand.remove(detail) != null;
                details.request(detail, true);
            }
            tileBytes += tile.bytes() - (old == null ? 0 : old.bytes());
            featureBytes+=tile.boxBytes()-(old==null?0:old.boxBytes());
            featureIndexBytes+=tile.indexBytes()-(old==null?0:old.indexBytes());
            featureCount+=tile.boxCount()-(old==null?0:old.boxCount());
            mapVersions.put(tile.key(), ++mapRevision);
            spatial.computeIfAbsent(tile.span(), ignored -> new HashMap<>()).put(pack(tile.key().tileX(),tile.key().tileZ()),tile);
            boolean localChange = terrainChange != null || featureChanges != null && featureChanges[0] < featureChanges[3];
            invalidate(affected, height[0], height[1], invalidation, localChange);
        }
        notifyChange(affected, height,change);
        return tile;
        }
    }
    void remove(PredictionTileKey key) {
        remove(key, () -> true);
    }
    void removeLater(PredictionTileKey key, java.util.function.BooleanSupplier current) {
        retirements.submit(key, () -> remove(key, current));
    }
    boolean retiring() { return retirements.active(); }
    void removeLater(PredictionTileKey key, java.util.function.BooleanSupplier current, Runnable released) {
        retirements.submit(key, () -> remove(key, current), released);
    }
    private void remove(PredictionTileKey key, java.util.function.BooleanSupplier current) {
        for(;;) {
        Tile old;int[] height;ChangeInput input;
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            old = tiles.get(key); if (old == null) return;
            height = changeHeight(old, extents.get(key), null, false);
            input=changeInput(old,Footprint.of(old),height);
        }
        var change=publicationChange(old,null,true,input);
        var invalidation=prepareInvalidation(input,change);
        synchronized(this) {
            if (closed || !current.getAsBoolean()) return;
            if(tiles.get(key)!=old || !changeCurrent(input,old))continue;
            retireColumns(old);
            projections.retire(key);
            tiles.remove(key); tileBytes -= old.bytes();
            featureBytes-=old.boxBytes();featureIndexBytes-=old.indexBytes();featureCount-=old.boxCount();
            extents.remove(key);
            invalidate(Footprint.of(old), height[0], height[1], invalidation, false);
            details.releaseResident(new Detail(key.tileX(),key.tileZ(),key.lod()));
            mapVersions.remove(key); ++mapRevision;
            var cells=spatial.get(old.span()); cells.remove(pack(key.tileX(),key.tileZ()));
            if(cells.isEmpty()) spatial.remove(old.span());
        }
        notifyChange(Footprint.of(old), height,change);
        return;
        }
    }
    private record ChangeInput(long revision,VoxyPredictionBridge.Mapper mapper,boolean precise,List<Tile> peers,
            it.unimi.dsi.fastutil.longs.LongArrayList positions) { }
    private ChangeInput changeInput(Tile tile,Footprint area,int[] height) {
        int reach=lastMapper!=null && !lastMapper.hasSkyLight()?PredictionVoxyLighting.REACH:0;
        return new ChangeInput(mapRevision,lastMapper,lastMapper!=null && lastMapper.hasSkyLight(),
                intersect(tile.baseX(),tile.baseZ(),tile.span()),cachedPositions.intersect((long)area.minX()-reach,
                (long)height[0]-reach,(long)area.minZ()-reach,(long)area.maxX()+reach,(long)height[1]+reach,(long)area.maxZ()+reach));
    }
    private boolean changeCurrent(ChangeInput input,Tile tile) {
        if(lastMapper!=input.mapper())return false;
        if(mapRevision==input.revision())return true;
        // Unrelated publications do not revoke local evidence or force it to rebuild.
        var peers=intersect(tile.baseX(),tile.baseZ(),tile.span());
        if(peers.size()!=input.peers().size())return false;
        // Hash bucket order can change when distant tiles arrive; membership
        // and immutable tile identity are the evidence, not iteration order.
        for(Tile peer:input.peers())if(tiles.get(peer.key())!=peer)return false;
        return true;
    }
    private java.util.function.LongPredicate publicationChange(Tile before,Tile after,boolean terrain,ChangeInput input) {
        // Darkness uses a propagated block-light halo; retain its complete
        // invalidation until the lighting owner can prove a narrower change.
        if(!input.precise())return pos->true;
        return new PredictionVoxyChange(before,after,input.peers(),terrain);
    }
    private static it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap prepareInvalidation(ChangeInput input,java.util.function.LongPredicate change) {
        var decisions=new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        decisions.defaultReturnValue(true);
        for(long pos:input.positions())decisions.put(pos,change.test(pos));
        return decisions;
    }
    private void notifyChange(Footprint area, int[] height,java.util.function.LongPredicate change) {
        if (height[0] < height[1]) VoxyPredictionBridge.surfaceChanged(this,
                area.minX() - 16, height[0] - 16, area.minZ() - 16,
                area.maxX() + 16, height[1] + 16, area.maxZ() + 16,change);
    }
    synchronized long bytes() { return tileBytes + mappedBytes + columnBytes + faceBytes + mipBytes + projections.bytes(); }
    synchronized Map<String, Object> diagnostics() {
        return Map.ofEntries(Map.entry("voxelTiles",tiles.size()),Map.entry("terrainBytes",tileBytes-featureBytes-featureIndexBytes),
                Map.entry("pendingRetirements",retirements.size()),
                Map.entry("featureBytes",featureBytes),Map.entry("featureIndexBytes",featureIndexBytes),Map.entry("featureCount",featureCount),
                Map.entry("terrainRangeReductions",terrainRangeReductions),
                Map.entry("horizonMoves",horizonMoves), Map.entry("horizonRemoved",horizonRemoved),
                Map.entry("horizonAborted",horizonAborted), Map.entry("cacheDenied",cacheDenied), Map.entry("cacheInserted",cacheInserted),
                Map.entry("horizonSectionCopies",horizonSectionCopies.sum()), Map.entry("horizonFaceCopies",horizonFaceCopies.sum()),
                Map.entry("horizonMaskShadow", horizonShadow.snapshot()),
                Map.entry("horizonNotifications",horizonNotifications.sum()), Map.entry("cachedSections", mapped.size()), Map.entry("cacheHits", cacheHits.sum()), Map.entry("sectionBuilds", sectionBuilds.sum()), Map.entry("lightingBuilds", lightingBuilds.sum()),
                Map.entry("coalescedReads", coalesced.sum()), Map.entry("emptyReads", emptyReads.sum()),
                Map.entry("inFlightSections", activeSectionBuilds),
                Map.entry("patchBuilds",patchBuilds.sum()), Map.entry("patchColumns",patchColumns.sum()),
                Map.entry("projectionBytes", projections.bytes()), Map.entry("projectionHits", projections.hits()),
                Map.entry("projectionBuilds", projectionBuilds.sum()),
                Map.entry("patchBytes",patchBytes), Map.entry("patchBases",patchBases.size()),
                Map.entry("mappedBytes", mappedBytes),Map.entry("mipBytes",mipBytes),Map.entry("mipHits",mipHits),Map.entry("sectionCacheLimit",sectionLimit),
                Map.entry("cachedColumns",columnCachedCount),Map.entry("columnCacheLimit",columnLimit),Map.entry("faceCacheLimit",faceLimit), Map.entry("cacheEvictions", mappedEvictions), Map.entry("cacheInvalidations", mappedInvalidations),
                Map.entry("uniformColumnReuses",uniformColumnReuses.sum()),
                Map.entry("columnSecondChances",columnSecondChances),Map.entry("columnCacheBytes",columnBytes),Map.entry("columnBuilds",columnBuilds.sum()),
                Map.entry("invalidationCandidates",cachedPositions.candidates()),Map.entry("indexedCachedPositions",cachedPositions.size()),
                Map.entry("columnCacheHits",columnHits.sum()),Map.entry("faceBuilds",faceBuilds.sum()),
                Map.entry("directSectionWrites",directWrites.sum()),
                Map.entry("columnBuildNanos",columnBuildNanos.sum()),Map.entry("columnWaitNanos",columnWaitNanos.sum()),
                Map.entry("sectionBuildNanos",sectionBuildNanos.sum()),Map.entry("sectionWaitNanos",sectionWaitNanos.sum()),
                Map.entry("faceBuildNanos",faceBuildNanos.sum()),Map.entry("invalidatedBuilds",invalidatedBuilds),
                Map.entry("mapperRetirements",mapperRetirements),Map.entry("columnEvictions",columnEvictions),
                Map.entry("featureQueries",featureQueries.sum()),Map.entry("skippedFeatureTiles",skippedFeatureTiles.sum()),
                Map.entry("columnCachePages",reducedColumns.size()),Map.entry("columnPageBuilds",columnPageBuilds.sum()),Map.entry("unchangedPublications",unchangedPublications),Map.entry("retainedColumnPublications",retainedColumnPublications),
                Map.entry("cachedFaces",mappedFaces.size()),Map.entry("faceCacheBytes",faceBytes),
                Map.entry("faceCacheHits",faceCacheHits),Map.entry("faceCacheEvictions",faceCacheEvictions),
                Map.entry("detailRequests", details.pending()+details.residents()), Map.entry("detailEvictions", details.evicted()),
                Map.entry("detailDeferred", details.deferred()), Map.entry("detailPending",details.pending()),
                Map.entry("viewDemandBuilds",viewDemandBuilds),Map.entry("viewDemandTargets",viewDemandTargets),
                Map.entry("detailWaiting",details.waiting()),
                Map.entry("viewPrefetchPending",pendingViewPrefetch.size()),
                Map.entry("arrivalDeferred",arrivalDeferred),Map.entry("arrivalSkipped",arrivalSkipped),
                Map.entry("arrivalResumed",arrivalResumed),Map.entry("arrivalWaiting",arrivalWait.size()),
                Map.entry("visualExtraSkipped",visualExtraSkipped),
                Map.entry("viewPrefetchRemaining",viewPrefetch.size()-nextViewPrefetch),
                Map.entry("detailResidents",details.residents()),Map.entry("detailDormant",details.dormant()),Map.entry("protectedSections",protectedMapped.size()),Map.entry("protectedBytes",protectedBytes),
                Map.entry("meshDetailChecks",meshDetailChecks),Map.entry("meshDetailMisses",meshDetailMisses),
                Map.entry("meshDetailPending",meshDetails.size()));
    }
    @Override public synchronized VoxyPredictionBridge.Retention retainSection(long bytes) {
        if (closed) return null;
        if (budget == null) return () -> { };
        var lease = budget.tryReserve(bytes);
        if (lease == null) return null;
        lease.retain(bytes); return lease::close;
    }
    private void invalidate(Footprint area, int minY, int maxY,
                            it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap decisions, boolean localChange) {
        int reach = lastMapper != null && !lastMapper.hasSkyLight() ? PredictionVoxyLighting.REACH : 0;
        // New builds can arrive during preparation. Retire uncaptured candidates
        // conservatively too; they must never cache pre-publication geometry.
        for(long pos:cachedPositions.intersect((long)area.minX()-reach,(long)minY-reach,(long)area.minZ()-reach,
                (long)area.maxX()+reach,(long)maxY+reach,(long)area.maxZ()+reach))if(decisions.get(pos)) {
            // Exact local edits can keep planes outside the changed voxel footprint.
            // Whole-tile transitions may change the section from present to absent.
            for (int face = 0; face < 6; face++) {
                if (!localChange || reach != 0 || faceIntersects(pos, face, area, minY, maxY)) {
                    removeFace(new FaceKey(pos, face));
                }
            }
            boolean building = buildingSections.containsKey(pos);
            if (building || mapped.containsKey(pos)) {
                if (building) invalidatedBuilds++;
                mappedInvalidations++;
                removeMapped(pos);
            }
        }
    }
    private static boolean faceIntersects(long pos, int face, Footprint area, int minY, int maxY) {
        int step = 1 << VoxyPredictionBridge.level(pos);
        int offset = (face & 1) * 31 * step;
        int span = 32 * step;
        return switch (face >> 1) {
            case 0 -> overlapsPlane((long) VoxyPredictionBridge.x(pos) * span + offset, step, area.minX(), area.maxX());
            case 1 -> overlapsPlane((long) VoxyPredictionBridge.y(pos) * span + offset, step, minY, maxY);
            default -> overlapsPlane((long) VoxyPredictionBridge.z(pos) * span + offset, step, area.minZ(), area.maxZ());
        };
    }

    private static boolean overlapsPlane(long plane, int step, int min, int max) {
        return plane < max && plane + step > min;
    }

    private static long pack(int x,int z) { return (long)x<<32 | z&0xffffffffL; }
    private void releaseMapped(MappedSection section) {
        mappedBytes -= section.bytes();
        section.retention().close();
    }
    private void clearMapped() { mapped.values().forEach(this::releaseMapped); mapped.clear(); probation.clear(); protectedMapped.clear();
        while (!mipPages.isEmpty()) releaseMip(mipPages.pollFirstEntry().getValue());
        patchBases.values().forEach(this::releaseMapped);
        patchBases.clear();
        patchBytes = 0;
        projections.trim(0);
        buildingSections.clear();
        notifyAll();
        protectedBytes=0;
        mappedFaces.values().forEach(this::releaseFace);mappedFaces.clear();cachedPositions.clear();
        while(columnClock!=null)removeColumn(columnClock.key); }
    private void releaseFace(FaceBuild face) {
        if(face.retention!=null) {face.retention.close();face.retention=null;faceBytes-=face.bytes;}
    }
    private void evictFace() {
        var iterator=mappedFaces.entrySet().iterator();var entry=iterator.next();iterator.remove();
        cachedPositions.remove(entry.getKey().position());releaseFace(entry.getValue());faceCacheEvictions++;
    }
    private void removeFace(FaceKey key) {
        var face=mappedFaces.remove(key);if(face!=null) {cachedPositions.remove(key.position());releaseFace(face);}
    }
    private void removeColumn(ColumnKey key) {
        var entry=reducedColumns.remove(key);
        if(entry!=null) {
            if(entry.next==entry)columnClock=null;
            else {entry.previous.next=entry.next;entry.next.previous=entry.previous;
                if(columnClock==entry)columnClock=entry.next;}
            entry.previous=null;entry.next=null;
            columnBytes-=entry.bytes();columnCachedCount-=entry.runs.columns;entry.lease.close();
        }
        var keys=tileColumns.get(key.columns);
        if(keys!=null) {keys.remove(key);if(keys.isEmpty())tileColumns.remove(key.columns);}
    }
    private void retireColumns(Tile tile) {
        var keys=tileColumns.get(tile.columns());
        if(keys!=null)for(var key:List.copyOf(keys))removeColumn(key);
    }
    private PredictionVoxyColumnRuns.Page reducedColumn(Tile tile,int step,int minX,int minZ,int maxX,int maxZ,
            VoxyPredictionBridge.Mapper mapper,PredictionVoxyMaterials materials,boolean paged,
            Map<ColumnKey,PredictionVoxyColumnRuns.Page> local) {
        var probe=COLUMN_PROBE.get();probe.columns=tile.columns();probe.axis=tile.axis();probe.mapper=mapper;
        probe.step=step;probe.minX=minX;probe.minZ=minZ;probe.maxX=maxX;probe.maxZ=maxZ;probe.paged=paged;
        CachedColumn hit;
        try {var page=local.get(probe);if(page!=null) {columnHits.increment();return page;}hit=reducedColumns.get(probe);}
        finally {probe.columns=null;probe.mapper=null;}
        if(hit!=null) {hit.referenced=true;columnHits.increment();return hit.runs;}
        var key=new ColumnKey(tile.columns(),tile.axis(),mapper,step,minX,minZ,maxX,maxZ,paged);
        var future=new java.util.concurrent.CompletableFuture<PredictionVoxyColumnRuns.Page>();
        var pending=reducingColumns.putIfAbsent(key,future);
        if(pending!=null) {columnHits.increment();long started=System.nanoTime();
            try {var result=pending.join();local.put(key,result);return result;}finally {columnWaitNanos.add(System.nanoTime()-started);} }
        long started=System.nanoTime();
        try {
            var result=reduceColumn(tile,key,mapper,materials);local.put(key,result);future.complete(result);return result;
        } catch(Throwable failure) {future.completeExceptionally(failure);throw failure;}
        finally {columnBuildNanos.add(System.nanoTime()-started);reducingColumns.remove(key,future);}
    }
    // Sample the vertical centre for exposed End terrain. Rounding both ends
    // outward makes a thin ledge occupy a full voxel even when its centre is air.
    private static int terrainSampleOffset(Tile tile, int step) {
        return tile.key().dimension().equals(net.minecraft.world.level.Level.END) ? step / 2 : 0;
    }

    private static final long SKY_MASK = 15L << 56;

    // Contiguous water can be split by kelp or a change in block state. Its cap is
    // world Y, even when the requested section or neighbor plane ends below it.
    private static int waterCap(List<Run> runs, int index) {
        int cap = runs.get(index).top();
        for (int i = index + 1; i < runs.size(); i++) {
            Run next = runs.get(i);
            if (next.bottom() != cap || !water(next)) break;
            cap = next.top();
        }
        return cap;
    }
    static boolean water(Run run) {
        var fluid = run.state().getFluidState().getType();
        return fluid == net.minecraft.world.level.material.Fluids.WATER
                || fluid == net.minecraft.world.level.material.Fluids.FLOWING_WATER;
    }
    // Voxy selects the highest occupied sample among equally opaque water cells.
    // run.top() and the voxel ceiling are exclusive, even on a clipped neighbor face.
    private static int waterDepth(Run run, int cap, int ceiling) {
        return cap - Math.min(run.top(), ceiling) + 1;
    }

    // Let the solid bed win mixed cells, except when that would erase the last water layer.
    private static int waterBottom(List<Run> runs, int index, int step, int bottom) {
        if (step == 1 || index == 0) return bottom;
        Run run = runs.get(index), bed = runs.get(index - 1);
        if (bed.top() != run.bottom() || !bed.state().canOcclude() || water(bed)) return bottom;
        return Math.min(Math.floorDiv(waterCap(runs, index) - 1, step), -Math.floorDiv(-run.bottom(), step));
    }

    // From this cell size on, the reduction of real chunks (the top-surface pass over Voxy's mips) turns the ground cell that
    // holds the snow into a full block of layers, so its sides are white as well. Below it, both lay a thin layer.
    private static final int FULL_SNOW_STEP_BLOCKS = 8;
    // Real chunks have no larger cells.
    private static final int LAST_FULL_SNOW_STEP_BLOCKS = 16;

    private static boolean fullSnow(int step) { return step >= FULL_SNOW_STEP_BLOCKS && step <= LAST_FULL_SNOW_STEP_BLOCKS; }
    /** What a cell of this size shows of a run that begins at this height: snow on the ground can make all of it white. */
    private static BlockState groundSnow(BlockState state, int bottom, int step) {
        return fullSnow(step) && state.is(Blocks.SNOW) && fillsWithSnow(Math.floorMod(bottom, step), step) ? fullLayers(state) : state;
    }
    private static BlockState fullLayers(BlockState snow) {
        return snow.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.LAYERS, 8);
    }
    /** Voxy's vote keeps a cell that the ground and the snow on it fill to a half. Of any other it leaves nothing but the layer. */
    private static boolean fillsWithSnow(int groundBlocks, int step) {
        return groundBlocks + 1 >= step / 2;
    }
    /**
     * The voxel that the highest of these columns ends below. Where a coarse cell has several columns, the ground of that one
     * covers the snow on the lower ones, so only snow that reaches as high is drawn.
     */
    private static int reach(Tile tile, int minX, int minZ, int maxX, int maxZ, int step, int sampleOffset) {
        int reach = Integer.MIN_VALUE;
        Column previous = null;
        for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
            Column column = tile.columns()[z * tile.axis() + x];
            if (column == previous) continue;
            previous = column;
            Run top = snowed(column.runs()) ? column.runs().getLast() : column.exposed();
            if (top != null) reach = Math.max(reach, -Math.floorDiv(sampleOffset - top.top(), step));
        }
        return reach;
    }

    private static boolean snowed(List<Run> runs) { return !runs.isEmpty() && runs.getLast().state().is(Blocks.SNOW); }
    /** A snowed column without its layer and without the block of snow that may be the top of its ground. */
    private static List<Run> withoutSnow(List<Run> runs) {
        int last = runs.size() - 2;
        if (last < 1 || !runs.get(last).state().is(Blocks.SNOW_BLOCK) || runs.get(last - 1).top() != runs.get(last).bottom()) return runs.subList(0, last + 1);
        var cut = new ArrayList<>(runs.subList(0, last));
        Run under = cut.getLast();
        cut.set(last - 1, new Run(under.bottom(), runs.get(last).top(), under.state()));
        return cut;
    }
    private static BlockState bareGround(Column column) {
        if (!snowed(column.runs())) return column.exposed().state();
        var runs = withoutSnow(column.runs());
        return runs.isEmpty() ? null : runs.getLast().state();
    }

    // LAYER: the snow lies in or over the cell, which it does not fill. LAYER_OVER_FULL: enough of it lies below to whiten that cell.
    // GROUND_UNDER_LAYER: the cell is full of ground, and most of its snow lies in the cell above.
    private static final int LAYER = 0, LAYER_OVER_FULL = 1, FULL = 2, GROUND_UNDER_LAYER = 3;
    // Real chunks are reduced section by section. Within one, any snow in a cell whitens it. Snow above the section only counts
    // against the cell's own: the greater part of the area wins, and a smaller part whitens as many cells as it is worth.
    private static final int REDUCED_SECTION_BLOCKS = 16;
    // Heights are looked at in so many places along each side of a cell, and at most as many columns are read for them.
    private static final int SNOW_POINTS = 4;
    // Lower than any ground: a column without a block fills nothing.
    private static final int NO_GROUND_Y = -4096;
    /**
     * What Voxy's vote leaves of the uppermost cell of snowed ground, at x and z within the tile and from floorY up. The cell stands
     * for all of its area, so one column that reaches into it does not decide: the ground between the sampled columns does.
     * It depends on more than one column's runs, so only the cap, which is looked at cell by cell, may ask.
     */
    private static int snowCap(Tile tile, int x, int z, int step, int floorY, int probe, VolumeScratch scratch) {
        int spacing = Math.max(tile.step(), step / SNOW_POINTS), side = Math.max(1, step / spacing) + 1, stride = spacing / tile.step();
        int firstX = Math.floorDiv(x, spacing), firstZ = Math.floorDiv(z, spacing), topY = floorY + step;
        int[] nodes = scratch.snowNodes;
        double[] heights = scratch.snowHeights;
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
        for (int nz = 0; nz < side; nz++) for (int nx = 0; nx < side; nx++) {
            int y = nodes[nz * side + nx] = snowY(tile, (firstX + nx) * stride, (firstZ + nz) * stride, stride);
            low = Math.min(low, y);
            high = Math.max(high, y);
        }
        // Gentle ground mostly lies in one half of the cell, and then every height gives the same answer.
        if (low >= floorY && high < topY) {
            if (fillsWithSnow(low - floorY, step)) return FULL;
            if (!fillsWithSnow(high - floorY, step)) return LAYER;
        }
        double left = x - firstX * spacing, near = z - firstZ * spacing;
        int below = 0, above = 0;
        for (int i = 0; i < heights.length; i++) {
            double height = heights[i] = between(nodes, side, (left + (i % SNOW_POINTS + .5) * step / SNOW_POINTS) / spacing,
                    (near + (i / SNOW_POINTS + .5) * step / SNOW_POINTS) / spacing);
            if (height < floorY) below++;
            if (height >= topY) above++;
        }
        double sampled = between(nodes, side, (left + (probe & 0xffff) + .5) / spacing, (near + (probe >>> 16) + .5) / spacing);
        if (!keeps(heights, floorY, step)) return snowShows(below, sampled < floorY, floorY) ? LAYER_OVER_FULL : LAYER;
        return above == 0 || keeps(heights, topY, step) || snowShows(heights.length - above, sampled < topY, topY) ? FULL : GROUND_UNDER_LAYER;
    }
    /** Whether a cell shows the snow that lies in it, or the snow in the cell above it from ceilingY on. */
    private static boolean snowShows(int points, boolean sampled, int ceilingY) {
        return Math.floorMod(ceilingY, REDUCED_SECTION_BLOCKS) != 0 ? points > 0 : sampled || points * 2 > SNOW_POINTS * SNOW_POINTS;
    }
    /** Voxy's vote on a cell that ground of these heights reaches into, from the same vote on its eight parts. */
    private static boolean keeps(double[] heights, int floorY, int step) {
        int half = step / 2, lower = 0, upper = 0;
        double filled = 0;
        for (int part = 0; part < 4; part++) {
            double low = 0, high = 0;
            for (int i = 0; i < 4; i++) {
                double height = heights[((part >> 1) * 2 + (i >> 1)) * SNOW_POINTS + (part & 1) * 2 + (i & 1)] + 1 - floorY;
                low += Math.clamp(height, 0, half);
                high += Math.clamp(height - half, 0, half);
            }
            // Voxy rounds down at every level, so a part that comes out at exactly a half is lost on the way.
            if (low > step) lower++;
            if (high > step) upper++;
            filled += low + high;
        }
        return lower + upper > 4 || lower + upper == 4 && upper > 0 || filled * 2 >= step * heights.length;
    }
    private static double between(int[] nodes, int side, double x, double z) {
        int left = (int) x, near = (int) z, at = near * side + left;
        x -= left;
        z -= near;
        return (nodes[at] * (1 - x) + nodes[at + 1] * x) * (1 - z) + (nodes[at + side] * (1 - x) + nodes[at + side + 1] * x) * z;
    }
    /** The height at which snow lies on this column. Past the tile's last column the ground goes on as it came. */
    private static int snowY(Tile tile, int x, int z, int stride) {
        int last = tile.axis() - 1;
        if (x > last) return 2 * snowY(tile, x - stride, z, stride) - snowY(tile, x - 2 * stride, z, stride);
        if (z > last) return 2 * snowY(tile, x, z - stride, stride) - snowY(tile, x, z - 2 * stride, stride);
        Column column = tile.columns()[z * tile.axis() + x];
        if (snowed(column.runs())) return column.runs().getLast().bottom();
        Run top = column.exposed();
        return top == null ? NO_GROUND_Y : top.top();
    }

    // Voxy's own reduction loses a sheet of ice that is still alone in its cell at this size, and shows the water below it.
    // One that shares a smaller cell with its water stays ice with water in it at every size.
    private static final int OPEN_ICE_STEP_BLOCKS = 4;
    // NOTHING: such a lost sheet lies on top of a cell full of water. Water in its place would stand one cell too high.
    private static final int AS_IT_IS = 0, OPEN_WATER = -1, NOTHING = -2;
    /** What a cell of this size shows of this run: a block of Voxy's for ice with water in the same cell, or one of the above. */
    static int iceOnWater(List<Run> runs, int index, int step, VoxyPredictionBridge.Mapper mapper) {
        if (step == 1 || index == 0 || !runs.get(index).state().is(Blocks.ICE)) return AS_IT_IS;
        Run under = runs.get(index - 1);
        int bottom = runs.get(index).bottom();
        if (!water(under) || under.top() < bottom) return AS_IT_IS;
        if (lostIce(under, bottom, step)) return NOTHING;
        int iced = Math.floorMod(bottom, Math.min(step, OPEN_ICE_STEP_BLOCKS)) == 0 ? 0 : mapper.icedWaterBlock();
        return iced != 0 ? iced : step < OPEN_ICE_STEP_BLOCKS ? AS_IT_IS : OPEN_WATER;
    }
    private static boolean lostIce(Run water, int bottom, int step) {
        return step >= OPEN_ICE_STEP_BLOCKS && Math.floorMod(bottom, OPEN_ICE_STEP_BLOCKS) == 0 && water.bottom() < bottom;
    }
    /** The runs of a column for this cell size. A water run reaches up through its ice; under a lost sheet it ends below it. */
    private static List<Run> runsAt(List<Run> runs, int step) {
        if (step < OPEN_ICE_STEP_BLOCKS) return runs;
        List<Run> cut = runs;
        for (int i = 1; i < runs.size(); i++) {
            Run ice = runs.get(i), under = runs.get(i - 1);
            int bottom = ice.bottom();
            if (under.top() < bottom || !ice.state().is(Blocks.ICE) || !water(under) || !lostIce(under, bottom, step)) continue;
            // A full volume and the surface fluid can both cover the same water.
            for (int j = i - 1; j >= 0 && water(runs.get(j)); j--) {
                Run water = runs.get(j);
                if (water.top() <= bottom) continue;
                if (cut == runs) cut = new ArrayList<>(runs);
                cut.set(j, new Run(water.bottom(), bottom, water.state()));
            }
        }
        return cut;
    }

    private static long underwaterSky(long value, int depth) {
        int sky = Math.min((int)(value >>> 56) & 15, Math.max(0, 15 - depth));
        return (value & ~SKY_MASK) | ((long) sky << 56);
    }

    private PredictionVoxyColumnRuns.Page reduceColumn(Tile tile,ColumnKey key,VoxyPredictionBridge.Mapper mapper,PredictionVoxyMaterials materials) {
        var already=reducedColumns.get(key);if(already!=null)return already.runs;
        int step=key.step;
        int sampleOffset = terrainSampleOffset(tile, step);
        int bottomBias = sampleOffset == 0 ? 0 : step - 1 - sampleOffset;
        var scratch=COLUMN_SCRATCH.get();if(scratch.busy)scratch=new ColumnScratch();scratch.busy=true;
        var builder=scratch.builder;
        try {
        int ratio=step/tile.step();
        // Exact grid-aligned pages use up to 8 x 8 output columns. A partial or
        // unaligned footprint is still reduced exactly as a one-column page.
        boolean paged=key.paged;
        int stride=paged ? ratio : Math.max(key.maxX-key.minX+1,key.maxZ-key.minZ+1);
        int across=paged ? (key.maxX-key.minX)/stride+1 : 1;
        int down=paged ? (key.maxZ-key.minZ)/stride+1 : 1;
        var page=new PredictionVoxyColumnRuns.PageBuilder(across*down);
        Column uniform = null;
        int reuses = 0;
        var coverage = scratch.coverage;
        Column[] columns = tile.columns();
        int axis = tile.axis();
        for(int z=0;z<down;z++)for(int x=0;x<across;x++) {
            int minX=key.minX+x*stride,minZ=key.minZ+z*stride;
            int maxX=paged ? Math.min(key.maxX,minX+stride-1) : key.maxX;
            int maxZ=paged ? Math.min(key.maxZ,minZ+stride-1) : key.maxZ;
            // The previous uniform footprint left exactly one source column in the
            // builder AND the coverage mask (including explicit air). It is a valid
            // starting point only when the highest-priority input is identical.
            Column first = columns[maxZ * axis + maxX];
            boolean reuse = first == uniform, several = fullSnow(step) && (minX < maxX || minZ < maxZ);
            int reach = Integer.MIN_VALUE;
            // The builder has this column with its snow, which a higher column of this footprint would cover.
            if (reuse && several && snowed(first.runs())) {
                reach = reach(tile, minX, minZ, maxX, maxZ, step, sampleOffset);
                reuse = -Math.floorDiv(sampleOffset - first.runs().getLast().top(), step) == reach;
            }
            if (!reuse) {
                builder.reset();
                coverage.reset();
            }
            Column previous = reuse ? first : null;
            uniform = first;
            // Preserve reverse raster order without a divide and remainder per cell.
            for (int row=maxZ*axis; row>=minZ*axis; row-=axis) for (int at=row+maxX; at>=row+minX; at--) {
                Column column = columns[at];
                if (column == previous) continue;
                if (column != first) uniform = null;
                previous = column;
                var runs=runsAt(column.runs(), step);
                if (several && snowed(runs)) {
                    if (reach == Integer.MIN_VALUE) reach = reach(tile, minX, minZ, maxX, maxZ, step, sampleOffset);
                    if (-Math.floorDiv(sampleOffset - runs.getLast().top(), step) < reach) runs = withoutSnow(runs);
                }
                for(int i=runs.size()-1;i>=0;i--) {
                    var run=runs.get(i);
                    int iced = iceOnWater(runs, i, step, materials);
                    if (iced == NOTHING) continue;
                    if (iced == OPEN_WATER) run = new Run(run.bottom(), run.top(), runs.get(i - 1).state());
                    int bottom = Math.floorDiv(run.bottom() + bottomBias, step);
                    int top = -Math.floorDiv(sampleOffset - run.top(), step);
                    if (sampleOffset == 0 && step > 1 && water(run)) bottom = waterBottom(runs, i, step, bottom);
                    if (coverage.covers(bottom,top)) continue;
                    long value=dev.xantha.vss.compat.VoxyFluidSurface.body(
                            materials.map(groundSnow(run.state(),run.bottom(),step),column.biome()),run.state(),step);
                    if (iced > 0) value = dev.xantha.vss.compat.VoxyFluidSurface.iced(value, iced);
                    long surface=dev.xantha.vss.compat.VoxyFluidSurface.top(value,run.state(),run.top(),step);
                    int cap=waterCap(runs,i);
                    if (water(run) && (value & SKY_MASK)!=0) {
                        // Only the first 14 blocks need distinct light levels. Keep
                        // the rest of a deep water column as one cached interval.
                        while (top>bottom && waterDepth(run, cap, top * step) < 15) {
                            int y=--top;
                            coverage.put(builder,y,y+1,underwaterSky(surface,waterDepth(run, cap, (y + 1) * step)));
                            surface=value;
                        }
                        value &= ~SKY_MASK;
                        surface &= ~SKY_MASK;
                    } else if (cap>run.top()) surface=underwaterSky(surface,cap-run.top());
                    if(surface==value)coverage.put(builder,bottom,top,value);
                    else if (bottom<top) {coverage.put(builder,top-1,top,surface);coverage.put(builder,bottom,top-1,value);}
                }
            }
            if (reuse && uniform != null) reuses++;
            page.append(builder);
        }
        if (reuses != 0) uniformColumnReuses.add(reuses);
        var result=page.build();columnBuilds.add(result.columns);columnPageBuilds.increment();

        synchronized(this) {
            var hit=reducedColumns.get(key);if(hit!=null)return hit.runs;
            Tile resident=tiles.get(tile.key());
            if(closed || lastMapper!=mapper || resident==null || resident.columns()!=key.columns)return result;
            long bytes=result.bytes()+384L;
            if(bytes<=columnLimit) {
                while(columnClock!=null && columnBytes+bytes>columnLimit)evictColumn();
                var lease=retainSection(bytes);
                if(lease!=null) {
                    var entry=new CachedColumn(key,result,lease);
                    if(columnClock==null) {entry.previous=entry;entry.next=entry;columnClock=entry;}
                    else {entry.next=columnClock;entry.previous=columnClock.previous;
                        columnClock.previous.next=entry;columnClock.previous=entry;}
                    reducedColumns.put(key,entry);columnBytes+=bytes;columnCachedCount+=result.columns;
                    tileColumns.computeIfAbsent(tile.columns(),ignored->new HashSet<>()).add(key);
                }
            }
        }
        return result;
        } finally {scratch.busy=false;}
    }
    @Override public synchronized void releaseMapper(VoxyPredictionBridge.Mapper mapper) {
        if (lastMapper != mapper) return;
        clearMapped(); lastMapper = null; mapperRetirements++;
    }
    private void evictColumn() {
        // Bound the scan even when concurrent readers keep refreshing every entry.
        int remaining=reducedColumns.size();
        while(remaining-->0) {
            var entry=columnClock;
            if(!entry.referenced) {columnEvictions++;removeColumn(entry.key);return;}
            entry.referenced=false;columnClock=entry.next;columnSecondChances++;
        }
        columnEvictions++;removeColumn(columnClock.key);
    }
    private dev.xantha.vss.compat.VoxySectionData awaitSection(SectionBuild build) {
        if(build.result.isDone())return build.result.join();
        long started=System.nanoTime();
        try {return build.result.join();}finally {sectionWaitNanos.add(System.nanoTime()-started);}
    }
    private void finishSectionBuild(long pos, SectionBuild build) {
        if (buildingSections.remove(pos, build)) cachedPositions.remove(pos);
        activeSectionBuilds--;
        notifyAll();
    }
    private List<Tile> intersect(long bx,long bz,int span) {
        var result = new ArrayList<Tile>();
        spatial.forEach((size,cells) -> {
            int minX=(int)Math.floorDiv(bx,size), minZ=(int)Math.floorDiv(bz,size);
            int maxX=(int)Math.floorDiv(bx+span-1,size), maxZ=(int)Math.floorDiv(bz+span-1,size);
            if((long)(maxX-minX+1)*(maxZ-minZ+1)>cells.size()) {
                for(Tile t:cells.values()) if(t.baseX()<bx+span && t.baseZ()<bz+span && t.baseX()+(long)size>bx && t.baseZ()+(long)size>bz) result.add(t);
            } else for(int z=minZ;z<=maxZ;z++) for(int x=minX;x<=maxX;x++) {
                Tile t=cells.get(pack(x,z)); if(t!=null)result.add(t);
            }
        });
        result.sort(Comparator.comparingInt(Tile::step).thenComparingInt(t -> t.key().lod()));
        return result;
    }

    @Override public synchronized boolean hasPublishedSections() { return !tiles.isEmpty(); }

    @Override public synchronized boolean mayHavePrediction(long pos, VoxyPredictionBridge.Mapper mapper) {
        if (closed) return false;
        int span = 32 << VoxyPredictionBridge.level(pos);
        long bx = (long)VoxyPredictionBridge.x(pos)*span, by = (long)VoxyPredictionBridge.y(pos)*span,
                bz = (long)VoxyPredictionBridge.z(pos)*span;
        int reach = mapper.hasSkyLight() ? 0 : PredictionVoxyLighting.REACH;
        if(horizon!=null && !horizon.intersects(bx-reach,bz-reach,span+2*reach))return false;
        for (Tile tile : intersect(bx-reach,bz-reach,span+2*reach)) {
            Extent e = extents.get(tile.key());
            if (by < (long)e.max()+reach && by+span > (long)e.min()-reach) return true;
            if (reach != 0 && by < (long)e.lightMax()+reach && by+span > (long)e.lightMin()-reach) return true;
        }
        return false;
    }

    public long[] section(long pos, VoxyPredictionBridge.Mapper mapper) {
        var data = mappedSection(pos, mapper); return data == null ? null : data.array();
    }

    @Override public dev.xantha.vss.compat.VoxySectionData mappedSection(long pos, VoxyPredictionBridge.Mapper mapper) {
        return mappedSection(pos,mapper,true);
    }
    @Override public dev.xantha.vss.compat.VoxySectionData mappedSection(long pos, VoxyPredictionBridge.Mapper mapper, boolean promote) {
        return mappedSection(pos,mapper,promote,null);
    }
    @Override public boolean copySection(long pos,VoxyPredictionBridge.Mapper mapper,boolean promote,
            java.util.function.Supplier<long[]> target) {
        return mappedSection(pos,mapper,promote,target)!=null;
    }
    private dev.xantha.vss.compat.VoxySectionData mappedSection(long pos,VoxyPredictionBridge.Mapper mapper,boolean promote,
            java.util.function.Supplier<long[]> target) {
        List<Tile> snapshot = null;
        dev.xantha.vss.compat.VoxySectionData available = null;
        SectionBuild build = null;
        MappedSection base = null;
        boolean illuminate = false;
        synchronized (this) {
            while (true) {
                if (closed || !mapper.isOpen()) return null;
                if (lastMapper != mapper) { if(lastMapper!=null)mapperRetirements++;clearMapped(); lastMapper = mapper; }
                var cached = mapped.get(pos);
                if (cached != null) {
                    if (promote) touchMapped(pos, cached);
                    cacheHits.increment();
                    available = cached.data();
                    break;
                }
                build = buildingSections.get(pos);
                if (build != null) {
                    build.promote |= promote;
                    cacheHits.increment();
                    coalesced.increment();
                    break;
                }
                int span = 32 << VoxyPredictionBridge.level(pos);
                long bx=(long)VoxyPredictionBridge.x(pos)*span, by=(long)VoxyPredictionBridge.y(pos)*span,
                        bz=(long)VoxyPredictionBridge.z(pos)*span;
                int reach = mapper.hasSkyLight() ? 0 : PredictionVoxyLighting.REACH;
                // Capture neighboring light sources with the geometry; the build never reads live world data.
                var candidates = intersect(bx-reach,bz-reach,span+2*reach);
                if (candidates.isEmpty() || reach != 0 && intersect(bx,bz,span).isEmpty()) return null;
                boolean occupied = false;
                illuminate = false;
                for (Tile tile : candidates) {
                    Extent e = extents.get(tile.key());
                    if (by < (long)e.max()+reach && by + span > (long)e.min()-reach) occupied = true;
                    if (reach != 0 && by < (long)e.lightMax()+reach && by+span > (long)e.lightMin()-reach)
                        illuminate = true;
                }
                if (!occupied) {
                    emptyReads.increment();
                    available = mapper.hasSkyLight() ? EMPTY : DARK_EMPTY;
                    break;
                }
                // Retired owners still hold scratch space until they finish. Waiting releases the
                // source monitor so those owners and cached or coalesced reads can make progress.
                if (activeSectionBuilds >= MAX_SECTION_BUILDS) {
                    try { wait(); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    continue;
                }
                snapshot = candidates;
                var inputs = reach == 0 ? PredictionSectionInputs.capture(candidates, mapVersions,
                        mapRevision, bx, bz, span / 32) : null;
                base = takeBase(pos);
                build = new SectionBuild(inputs);
                buildingSections.put(pos, build);
                cachedPositions.add(pos);
                activeSectionBuilds++;
                break;
            }
        }
        if (snapshot == null) {
            var result = available != null ? available : awaitSection(build);
            long[] destination = target == null ? null : target.get();
            if (destination != null) result.copyTo(destination);
            return projectSection(pos,mapper,result,destination);
        }
        long started=System.nanoTime();
        try {
            sectionBuilds.increment();
            long[] scratch = target==null ? SECTION_BUFFERS.poll() : target.get();
            if (scratch == null) scratch = new long[32768];
            dev.xantha.vss.compat.VoxySectionData result;
            try {
                result = dev.xantha.vss.compat.VoxySectionData.compactCopy(buildSection(pos,mapper,snapshot,scratch,illuminate,base,build.inputs));
                if(target!=null)directWrites.increment();
            } finally { if(target==null)SECTION_BUFFERS.offer(scratch); }
            synchronized (this) {
                if (buildingSections.get(pos) == build) cacheMapped(pos, build, result);
                build.result.complete(result);
                finishSectionBuild(pos, build);
            }
            return projectSection(pos,mapper,result,target == null ? null : scratch);
        } catch (Throwable failure) {
            synchronized (this) {
                if (build.result.completeExceptionally(failure)) finishSectionBuild(pos, build);
            }
            throw failure;
        } finally {sectionBuildNanos.add(System.nanoTime()-started);}
    }
    private long[] buildSection(long pos, VoxyPredictionBridge.Mapper mapper, List<Tile> snapshot, long[] result,
                                boolean illuminate, MappedSection base, PredictionSectionInputs inputs) {
        int lod = VoxyPredictionBridge.level(pos), step = 1 << lod, span = 32 << lod;
        int bx = VoxyPredictionBridge.x(pos) * span, by = VoxyPredictionBridge.y(pos) * span, bz = VoxyPredictionBridge.z(pos) * span;
        if (!illuminate) {
            var dirty = base == null ? null : base.inputs.changes(inputs);
            if (dirty == null || PredictionSnowDiagnostics.draw(bx,bz,step,32) != null) {
                buildVolume(bx,by,bz,step,32,mapper,snapshot,result,null);
            } else {
                base.data().copyTo(result);
                buildVolume(bx,by,bz,step,32,mapper,snapshot,result,null,-1,dirty);
                patchBuilds.increment();
                patchColumns.add(dirty.columns());
            }
            return result;
        }
        // One bounded halo avoids dark seams when a lamp is just across a section/tile border.
        int halo = (PredictionVoxyLighting.REACH + step - 1) / step, width = 32 + 2*halo;
        long[] volume = new long[width*width*width];
        var lighting = new PredictionVoxyLighting(width,step);
        buildVolume(bx-halo*step,by-halo*step,bz-halo*step,step,width,mapper,snapshot,volume,lighting);
        lighting.propagate(volume); lightingBuilds.increment();
        for(int y=0;y<32;y++) for(int z=0;z<32;z++)
            System.arraycopy(volume,((y+halo)*width+z+halo)*width+halo,result,(y*32+z)*32,32);
        return result;
    }
    @Override public long[] face(long pos,VoxyPredictionBridge.Mapper mapper,int face) {
        long[] target=new long[1024];return copyFace(pos,mapper,face,target)?target:null;
    }
    @Override public boolean copyFace(long pos,VoxyPredictionBridge.Mapper mapper,int face,long[] target) {
        var view=readFace(pos,mapper,face);if(view==null)return false;
        view.copyTo(target);
        var mask = horizon;
        if (mask != null && mapper.hasSkyLight() && mask.clips(pos)) {
            int step=1<<VoxyPredictionBridge.level(pos), span=32*step, plane=(face&1)*31;
            int x=(face>>1)==0 ? plane : 0, z=(face>>1)==2 ? plane : 0;
            clipHorizon(mask,VoxyPredictionBridge.x(pos)*span,VoxyPredictionBridge.z(pos)*span,step,
                    x,(face>>1)==0 ? x+1 : 32,z,(face>>1)==2 ? z+1 : 32,(face>>1)==1 ? 1 : 32,target,null,SKY_MASK);
            horizonFaceCopies.increment();
        }
        return true;
    }
    // The copySection path consumes the destination, not the returned (raw) presence marker.
    private dev.xantha.vss.compat.VoxySectionData projectSection(long pos,VoxyPredictionBridge.Mapper mapper,
            dev.xantha.vss.compat.VoxySectionData raw,long[] destination) {
        var mask=horizon;
        if (mask==null || !mapper.hasSkyLight() || !mask.clips(pos)) return raw;
        int step=1<<VoxyPredictionBridge.level(pos), span=32*step;
        int bx=VoxyPredictionBridge.x(pos)*span,bz=VoxyPredictionBridge.z(pos)*span;
        if (raw==EMPTY || !mask.intersects(bx,bz,span)) {
            if (destination!=null) Arrays.fill(destination,SKY_MASK);
            return EMPTY;
        }
        long[] output=destination;
        if (output==null) {
            synchronized(this) {
                var slot=mapped.get(pos);
                if (slot!=null && slot.data()==raw && mask.equals(slot.projectionMask)) {
                    var previous=slot.projection.get();
                    if (previous!=null) return previous;
                }
            }
            output=new long[32768]; raw.copyTo(output);
        }
        clipHorizon(mask,VoxyPredictionBridge.x(pos)*span,VoxyPredictionBridge.z(pos)*span,step,
                0,32,0,32,32,output,null,SKY_MASK);
        horizonSectionCopies.increment();
        if (destination!=null) return raw;
        var projected=dev.xantha.vss.compat.VoxySectionData.compact(output);
        synchronized(this) {
            var slot=mapped.get(pos);
            if (slot!=null && slot.data()==raw && mask.equals(horizon)) {
                slot.projection=new java.lang.ref.WeakReference<>(projected);
                slot.projectionMask=mask;
            }
        }
        return projected;
    }
    private record FaceView(dev.xantha.vss.compat.VoxySectionData data,int face) {
        void copyTo(long[] target) {if(face<0)data.copyTo(target);else data.copyFace(face,target);}
        Object identity() {return face<0?data.contentIdentity():data.faceIdentity(face);}
    }
    private record NotificationIdentity(Object center,Object x0,Object x1,Object y0,Object y1,Object z0,Object z1) { }
    private static final FaceView NOT_CACHED=new FaceView(null,-1);
    @Override public Object notificationIdentity(long pos,VoxyPredictionBridge.Mapper mapper) {
        FaceView[] inputs=new FaceView[7];
        synchronized(this) {
            if(closed || lastMapper!=mapper || !mapper.isOpen())return null;
            inputs[0]=cachedNotificationView(pos,mapper,-1);
            if(inputs[0]==NOT_CACHED)return null;
            int lod=VoxyPredictionBridge.level(pos),sx=VoxyPredictionBridge.x(pos),sy=VoxyPredictionBridge.y(pos),sz=VoxyPredictionBridge.z(pos);
            for(int direction=0;direction<6;direction++) {
                long neighbor=VoxyPredictionBridge.position(lod,sx+(direction==0?-1:direction==1?1:0),
                        sy+(direction==2?-1:direction==3?1:0),sz+(direction==4?-1:direction==5?1:0));
                inputs[direction+1]=cachedNotificationView(neighbor,mapper,direction^1);
                if(inputs[direction+1]==NOT_CACHED)return null;
            }
        }
        // Hash only immutable, already prepared inputs, outside the source monitor.
        // The bridge validates this section's change token; distant publications
        // must not discard evidence or make this read construct another volume.
        Object[] identities=new Object[7];
        for(int i=0;i<inputs.length;i++)identities[i]=inputs[i]==null?null:inputs[i].identity();
        return new NotificationIdentity(identities[0],identities[1],identities[2],identities[3],identities[4],identities[5],identities[6]);
    }
    /** Cache-only probe. Never waits for a build, maps materials or promotes a section. */
    private FaceView cachedNotificationView(long pos,VoxyPredictionBridge.Mapper mapper,int face) {
        // Never use raw content as proof that a projected center or neighbor is unchanged.
        if (horizon!=null && mapper.hasSkyLight() && horizon.clips(pos)) return NOT_CACHED;
        var section=mapped.get(pos);
        if (section != null) return new FaceView(section.data(), face);
        if (buildingSections.containsKey(pos)) return NOT_CACHED;
        if(face>=0 && mapper.hasSkyLight()) {
            var plane=mappedFaces.get(new FaceKey(pos,face));
            if(plane!=null) {
                if(!plane.result.isDone() || plane.result.isCompletedExceptionally())return NOT_CACHED;
                return new FaceView(plane.result.getNow(null),-1);
            }
        }
        // Empty reads intentionally have no volume-cache entry. Their extents
        // can prove absence cheaply, including the block-light halo in dark worlds.
        int span=32<<VoxyPredictionBridge.level(pos),reach=mapper.hasSkyLight()?0:PredictionVoxyLighting.REACH;
        long bx=(long)VoxyPredictionBridge.x(pos)*span,by=(long)VoxyPredictionBridge.y(pos)*span,
                bz=(long)VoxyPredictionBridge.z(pos)*span;
        var peers=intersect(bx-reach,bz-reach,span+2*reach);
        if(peers.isEmpty() || reach!=0 && intersect(bx,bz,span).isEmpty())return null;
        long minY=by-reach,maxY=by+span+reach;
        if(reach==0 && face>=0 && face>>1==1) {minY=by+(long)(face&1)*31*(span/32);maxY=minY+span/32;}
        for(var tile:peers) {
            var extent=extents.get(tile.key());
            if(minY<extent.max() && maxY>extent.min())return NOT_CACHED;
        }
        return new FaceView(mapper.hasSkyLight()?EMPTY:DARK_EMPTY,face);
    }
    private FaceView readFace(long pos,VoxyPredictionBridge.Mapper mapper,int face) {
        if(face<0 || face>=6)throw new IllegalArgumentException("face");
        // Block-light propagation needs its complete halo; retain the proven volume path there.
        if(!mapper.hasSkyLight()) {
            var data=mappedSection(pos,mapper,false);return data==null?null:new FaceView(data,face);
        }
        List<Tile> snapshot=null;MappedSection cached;FaceBuild faceBuild=null;boolean owner=false;
        SectionBuild pendingSection = null;
        var key=new FaceKey(pos,face);
        synchronized(this) {
            if(closed || !mapper.isOpen())return null;
            if(lastMapper!=mapper) {if(lastMapper!=null)mapperRetirements++;clearMapped();lastMapper=mapper;}
            cached=mapped.get(pos);
            if(cached!=null)touchMapped(pos,cached);
            else if ((pendingSection = buildingSections.get(pos)) != null) pendingSection.promote = true;
            else {
                faceBuild=mappedFaces.get(key);
                if(faceBuild!=null)faceCacheHits++;
                else {
                int span=32<<VoxyPredictionBridge.level(pos);
                snapshot=intersect((long)VoxyPredictionBridge.x(pos)*span,(long)VoxyPredictionBridge.z(pos)*span,span);
                if(snapshot.isEmpty())return null;
                long minY=(long)VoxyPredictionBridge.y(pos)*span,maxY=minY+span;
                if(face>>1==1) {minY+=(long)(face&1)*31*(span/32);maxY=minY+span/32;}
                boolean occupied=false;
                for(Tile tile:snapshot) {var extent=extents.get(tile.key());
                    if(minY<extent.max() && maxY>extent.min()) {occupied=true;break;} }
                if(!occupied) {emptyReads.increment();return new FaceView(EMPTY,face);}
                while(mappedFaces.size()>=MAX_FACES)evictFace();
                faceBuild=new FaceBuild();mappedFaces.put(key,faceBuild);cachedPositions.add(pos);owner=true;
                }
            }
        }
        if (cached != null || pendingSection != null) {
            var data = cached != null ? cached.data() : awaitSection(pendingSection);
            cacheHits.increment();
            return new FaceView(data, face);
        }
        if(!owner) return new FaceView(faceBuild.result.join(),-1);
        long[] result=FACE_BUFFERS.poll();if(result==null)result=new long[1024];
        int lod=VoxyPredictionBridge.level(pos),span=32<<lod;
        long started=System.nanoTime();
        try {
        buildVolume(VoxyPredictionBridge.x(pos)*span,VoxyPredictionBridge.y(pos)*span,VoxyPredictionBridge.z(pos)*span,
                1<<lod,32,mapper,snapshot,result,null,face);
        faceBuilds.increment();
        var compact=dev.xantha.vss.compat.VoxySectionData.compactFaceCopy(result);
        long bytes=compact.bytes()+256;
        synchronized(this) {
            if(mappedFaces.get(key)==faceBuild) {
                while(!mappedFaces.isEmpty() && faceBytes+bytes>faceLimit)evictFace();
                if(mappedFaces.get(key)==faceBuild && bytes<=faceLimit)
                    faceBuild.retention=retainSection(bytes);
                if(faceBuild.retention==null)removeFace(key);
                else {faceBuild.bytes=bytes;faceBytes+=bytes;}
            }
        }
        faceBuild.result.complete(compact);return new FaceView(compact,-1);
        } catch(Throwable failure) {
            synchronized(this) {if(mappedFaces.get(key)==faceBuild)removeFace(key);}
            faceBuild.result.completeExceptionally(failure);throw failure;
        } finally {FACE_BUFFERS.offer(result);faceBuildNanos.add(System.nanoTime()-started);}
    }
    private static void selectOwners(List<Tile> tiles,int bx,int bz,int step,int width,int x0,int x1,int z0,int z1,Tile[] result) {
        int stride=x1-x0;
        // Scratch is cleared in buildVolume's finally, including on mapper failure.
        int remaining=stride*(z1-z0);
        for(Tile tile:tiles) {
            // Match the original center-point ownership, including negative coordinates and odd steps.
            int minX=Math.max(x0,-Math.floorDiv(bx+step/2-tile.baseX(),step));
            int minZ=Math.max(z0,-Math.floorDiv(bz+step/2-tile.baseZ(),step));
            int maxX=Math.min(x1,-Math.floorDiv(bx+step/2-tile.baseX()-tile.span(),step));
            int maxZ=Math.min(z1,-Math.floorDiv(bz+step/2-tile.baseZ()-tile.span(),step));
            for(int z=minZ;z<maxZ;z++)for(int x=minX;x<maxX;x++)
                if(result[(z-z0)*stride+x-x0]==null) {
                    result[(z-z0)*stride+x-x0]=tile;
                    if(--remaining==0)return;
                }
        }
    }
    // A page holds only sparse canopy outputs, never the source tile, its
    // mapper or the fine scratch grid. Share the mapped-section byte budget.
    private record MipKey(PredictionTileKey tile,int x,int y,int z) {}
    private record CachedMip(long revision,PredictionFarProjection.NativeMip.Page page,
                             VoxyPredictionBridge.Retention retention) {}
    private final LinkedHashMap<MipKey,CachedMip> mipPages=new LinkedHashMap<>(16,.75f,true);
    private long mipBytes, mipHits;

    private void releaseMip(CachedMip entry) {
        mipBytes-=entry.page.bytes();
        entry.retention.close();
    }

    private synchronized PredictionFarProjection.NativeMip.Page lookupMip(
            VoxyPredictionBridge.Mapper mapper,Tile tile,MipKey key) {
        if (mapper!=lastMapper || tiles.get(key.tile)!=tile) return null;
        var entry=mipPages.get(key);
        if (entry==null || entry.revision!=mapVersions.get(key.tile)) return null;
        mipHits++;
        return entry.page;
    }

    private synchronized void rememberMip(VoxyPredictionBridge.Mapper mapper,Tile tile,MipKey key,
                                          PredictionFarProjection.NativeMip.Page page) {
        if (closed || mapper!=lastMapper || tiles.get(key.tile)!=tile) return;
        // Paired levels are opportunistic: never evict a rendered section to admit one.
        long limit=Math.min(64L<<10,sectionLimit-mappedBytes-projections.bytes());
        if (page.bytes()>limit) return;
        var old=mipPages.remove(key);
        if (old!=null) releaseMip(old);
        while (mipBytes+page.bytes()>limit) releaseMip(mipPages.pollFirstEntry().getValue());
        var lease=retainSection(page.bytes());
        if (lease!=null) {
            mipPages.put(key,new CachedMip(mapVersions.get(key.tile),page,lease));
            mipBytes+=page.bytes();
        }
    }

    private void reduceCanopy(VoxyPredictionBridge.Mapper mapper,Object nativeMapper, VolumeScratch scratch,
                              int bx,int by,int bz,int step,int width,int face,int x0,int x1,int y0,int y1,int z0,int z1,
                              long[] result,long air,PredictionVoxyLighting lighting,PredictionSnowDiagnostics.Draw trace) {
        final int side=PredictionFarProjection.NativeMip.PAGE;
        int stride=x1-x0, level=Integer.numberOfTrailingZeros(step);
        PredictionFarProjection.NativeMip mip=null;
        for (Tile tile:scratch.templateTiles) {
            if (!tile.nativeCanopy() || tile.features().isEmpty()) continue;
            int left=Math.max(tile.baseX(),bx+x0*step), right=Math.min(tile.baseX()+tile.span(),bx+x1*step);
            int near=Math.max(tile.baseZ(),bz+z0*step), far=Math.min(tile.baseZ()+tile.span(),bz+z1*step);
            if (left>=right || near>=far) continue;
            for(int pz=near&-side;pz<far;pz+=side) for(int px=left&-side;px<right;px+=side) {
                int minX=(Math.max(px,left)-bx)/step, maxX=(Math.min(px+side,right)-bx)/step;
                int minZ=(Math.max(pz,near)-bz)/step, maxZ=(Math.min(pz+side,far)-bz)/step;
                boolean owned=false;
                for(int z=minZ;z<maxZ && !owned;z++) for(int x=minX;x<maxX;x++)
                    if (scratch.templateOwners[(z-z0)*stride+x-x0]==tile) { owned=true; break; }
                if(!owned)continue;
                for (int py=(by+y0*step)&-side;py<by+y1*step;py+=side) {
                    var key=new MipKey(tile.key(),px,py,pz);
                    var page=lookupMip(mapper,tile,key);
                    if(mip==null)mip=scratch.openMip(nativeMapper,air);
                    if(page==null) {
                        // On a face or a lighting halo only visit complete 16-cubes
                        // intersecting this read. A partial page is never published.
                        int u0=Math.max(0,left-px)&-16, u1=Math.min(side,right-px+15)&-16;
                        int v0=Math.max(0,by+y0*step-py)&-16, v1=Math.min(side,by+y1*step-py+15)&-16;
                        int w0=Math.max(0,near-pz)&-16, w1=Math.min(side,far-pz+15)&-16;
                        page=mip.page(tile,px-tile.baseX(),py,pz-tile.baseZ(),u0,v0,w0,u1,v1,w1);
                        if(page==null) continue;
                        if(u1-u0==side && v1-v0==side && w1-w0==side)
                            rememberMip(mapper,tile,key,page);
                    }
                    for (int n=0;n<page.positions().length;n++) {
                        int at=page.positions()[n];
                        if ((at>>12&1)!=level-3) continue;
                        int x=(px+((at&15)<<3)-bx)>>level;
                        int z=(pz+((at>>4&15)<<3)-bz)>>level;
                        int y=(py+((at>>8&15)<<3)-by)>>level;
                        if (x<x0 || x>=x1 || z<z0 || z>=z1 || y<y0 || y>=y1) continue;
                        int i=(z-z0)*stride+x-x0;
                        if (scratch.templateOwners[i]!=tile) continue;
                        int index=outputIndex(width,face,x,y,z);
                        if (result[index]!=air && !scratch.nativeTargets.get(index)) continue;
                        long word=page.values()[n];
                        BlockState state=mip.state(word);
                        if ((at & PredictionFarProjection.NativeMip.STRUCTURE_LOG) == 0
                                && PredictionPlantSupport.trunk(state)
                                && PredictionPlantSupport.rejects(scratch.owners[i],tile,bx+x*step+step/2,bz+z*step+step/2,
                                        state,by+y*step,true,step)) continue;
                        result[index]=word;
                        if (lighting!=null) lighting.opacity[index]=lighting.opacity(state);
                        if (trace!=null) {
                            trace.winner(i,y,tile);
                            trace.write(i,y,state,word);
                        }
                    }
                }
            }
        }
    }

    private static boolean woody(BlockState state) {
        return PredictionVegetationTraits.leaves(state) || state.is(BlockTags.LOGS);
    }

    static boolean probed(BlockState state, int step) {
        return step > 1 && (woody(state) || step <= 16 && state.getFluidState().isEmpty()
                && (!state.blocksMotion() || state.is(Blocks.SNOW)));
    }

    private final PredictionSnowDiagnostics.CanopyLog canopyLog = new PredictionSnowDiagnostics.CanopyLog();

    private static void clipHorizon(PredictionVoxyHorizon window, int bx, int bz, int step,
                                    int x0, int x1, int z0, int z1, int layers,
                                    long[] result, PredictionVoxyLighting lighting, long air) {
        // All layouts pack the selected X/Z cells in scan order within each Y layer.
        // X and Z faces have a singleton horizontal axis; Y faces have just one layer.
        int stride = (x1 - x0) * (z1 - z0);
        int start = 0, cell = 0;
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++, cell++) {
            if (!window.intersects((double)bx + x * step, (double)bz + z * step, step)) continue;
            if (start < cell) clearSpan(result, lighting, air, start, cell, stride, layers);
            start = cell + 1;
        }
        if (start < stride) clearSpan(result, lighting, air, start, stride, stride, layers);
    }

    private static void clearSpan(long[] result, PredictionVoxyLighting lighting, long air,
                                  int from, int to, int stride, int layers) {
        for (int y = 0; y < layers; y++, from += stride, to += stride) {
            Arrays.fill(result, from, to, air);
            if (lighting != null) Arrays.fill(lighting.opacity, from, to, (byte)0);
        }
    }

    private void buildVolume(int bx, int by, int bz, int step, int width, VoxyPredictionBridge.Mapper mapper,
                             List<Tile> snapshot, long[] result, PredictionVoxyLighting lighting) {
        buildVolume(bx,by,bz,step,width,mapper,snapshot,result,lighting,-1);
    }
    private synchronized PredictionFeatureProjection.Frame projected(Tile tile, PredictionFeatureProjection.Key key,
                                                                     VoxyPredictionBridge.Mapper mapper) {
        // A worker can finish an old snapshot after its replacement has already been published.
        if (closed || lastMapper != mapper || tiles.get(tile.key()) != tile) return null;
        return projections.get(key);
    }

    private synchronized void cacheProjection(Tile tile, PredictionFeatureProjection.Key key,
                                              VoxyPredictionBridge.Mapper mapper, PredictionFeatureProjection.Frame frame) {
        if (closed || lastMapper != mapper || tiles.get(tile.key()) != tile) return;
        long limit = Math.min(PredictionFeatureProjection.MAX_BYTES, sectionLimit / 8);
        projections.put(key, frame, Math.min(limit, sectionLimit - mappedBytes - mipBytes), this);
    }

    private static void paintProjection(long[] cells, Tile tile, int contribution, int bx, int by, int bz,
                                        int step, int x0, int x1, int z0, int z1, Tile[] owners,
                                        Tile[] featureOwners, Tile[] templateOwners,
                                        VolumeScratch scratch, long[] result) {
        var boxes = tile.boxes();
        for (long entry : cells) {
            int index = (int) entry, x = index & 31, z = (index >> 5) & 31;
            if (x < x0 || x >= x1 || z < z0 || z >= z1) continue;
            int f = (int) (entry >>> 32);
            boolean city = f < tile.cityFeatures();
            if ((contribution & (city ? 1 : 2)) == 0) continue;
            int column = (z - z0) * (x1 - x0) + x - x0;
            if (city ? owners[column] != tile : tile.template(f) ? templateOwners[column] != tile
                    : !vegetationVisible(tile, featureOwners[column], bx + x * step + step / 2,
                            bz + z * step + step / 2)) continue;
            // Biome comes from the original box anchor, not the projected cell centre.
            int tx = Math.max(0, Math.min(tile.axis() - 1, Math.floorDiv(boxes.coordinate(f, 0), tile.step())));
            int tz = Math.max(0, Math.min(tile.axis() - 1, Math.floorDiv(boxes.coordinate(f, 2), tile.step())));
            BlockState state = boxes.state(f);
            if (!city && step > 1 && PredictionVegetationTraits.groundCover(state)) continue;
            if (!city && PredictionPlantSupport.needsCheck(state,tile.template(f))
                    && PredictionPlantSupport.rejects(owners[column],tile,bx+x*step+step/2,bz+z*step+step/2,
                            state,boxes.coordinate(f,1),tile.template(f),step)) continue;
            long value = scratch.materials.map(state, tile.columns()[tz * tile.axis() + tx].biome());
            long cell = dev.xantha.vss.compat.VoxyFluidSurface.body(value, state, step);
            int top = boxes.coordinate(f, 4);
            if ((index >> 10) == Math.floorDiv(top - 1 - by, step))
                cell = dev.xantha.vss.compat.VoxyFluidSurface.top(cell, state, top, step);
            // Every discarded write had full sky. Preserve only the previous terrain/water shadow.
            result[index] = (cell & ~SKY_MASK) | (result[index] & SKY_MASK);
            scratch.authored.set(index);
        }
    }

    private static int outputIndex(int width,int face,int x,int y,int z) {
        if(face<0)return (y*width+z)*width+x;
        return switch(face>>1) {case 0 -> y*32+z;case 1 -> z*32+x;default -> y*32+x;};
    }
    private void buildVolume(int bx, int by, int bz, int step, int width, VoxyPredictionBridge.Mapper mapper,
                             List<Tile> snapshot, long[] result, PredictionVoxyLighting lighting,int face) {
        buildVolume(bx,by,bz,step,width,mapper,snapshot,result,lighting,face,null);
    }
    private void buildVolume(int bx, int by, int bz, int step, int width, VoxyPredictionBridge.Mapper mapper,
                             List<Tile> snapshot, long[] result, PredictionVoxyLighting lighting, int face,
                             PredictionSectionInputs.Rect dirty) {
        boolean sky = mapper.hasSkyLight();
        long air = sky ? SKY_MASK : 0;
        if (dirty == null) Arrays.fill(result, air);
        // Sky data is cached before clipping. Never mutate a cached array or a
        // coalesced future: each reader projects its own destination below.
        var window=sky ? null : horizon;
        var scratch=VOLUME_SCRATCH.get();if(scratch.busy)scratch=new VolumeScratch();scratch.busy=true;
        try {
        var trace = face < 0 ? PredictionSnowDiagnostics.draw(bx,bz,step,width) : null;
        var cachedMapper = scratch.materials;cachedMapper.reset(mapper);
        boolean hasFeatures=false, hasVegetation=false;
        for (Tile tile : snapshot) {
            // A preview can keep plants in its coarse layers alone.
            if (tile.hasVegetation()) { hasFeatures=hasVegetation=true; break; }
            hasFeatures |= !tile.features().isEmpty();
        }
        int plane=(face&1)*31;
        int x0=face>=0 && face>>1==0 ? plane : 0,x1=face>=0 && face>>1==0 ? plane+1 : width;
        int z0=face>=0 && face>>1==2 ? plane : 0,z1=face>=0 && face>>1==2 ? plane+1 : width;
        int y0=face>=0 && face>>1==1 ? plane : 0,y1=face>=0 && face>>1==1 ? plane+1 : width;
        if (dirty != null) {
            // Rebuild entire vertical columns, including newly exposed air and inherited features.
            x0 = dirty.minX(); x1 = dirty.maxX(); z0 = dirty.minZ(); z1 = dirty.maxZ();
            for (int y=0; y<32; y++) for (int z=z0; z<z1; z++) {
                int row = (y*32 + z)*32;
                Arrays.fill(result, row+x0, row+x1, air);
            }
        }
        int area=(x1-x0)*(z1-z0);
        int baseY=Math.floorDiv(by,step);
        int layerStride=face<0 ? width*width : 32; // Y faces have only one layer.
        if(scratch.owners.length<area) {scratch.owners=new Tile[area];scratch.featureOwners=new Tile[area];scratch.templateOwners=new Tile[area];}
        if(scratch.capTop.length<area) {
            scratch.capTop=new int[area];scratch.probes=new int[area];scratch.probeTop=new int[area];scratch.probeVoxel=new int[area];
            scratch.probeState=new BlockState[area];scratch.probeBiome=new String[area];
        }
        if(step>1) {
            Arrays.fill(scratch.capTop,0,area,Integer.MIN_VALUE);
            Arrays.fill(scratch.probeTop,0,area,Integer.MIN_VALUE);
            for(int i=0;i<area;i++)scratch.probes[i]=PredictionFarDecoration.probe(Math.floorDiv(bx,step)+x0+i%(x1-x0),
                    Math.floorDiv(bz,step)+z0+i/(x1-x0),step);
        }
        Tile[] owners=scratch.owners,featureOwners=scratch.featureOwners,templateOwners=scratch.templateOwners;
        scratch.ownerArea=area;
        selectOwners(snapshot,bx,bz,step,width,x0,x1,z0,z1,owners);
        if (hasVegetation) {
            // A complete tile with no boxes still owns known air over inherited vegetation.
            for (Tile tile : snapshot) {
                if(tile.surfaceComplete())scratch.featureTiles.add(tile);
                if(tile.surfaceComplete() || tile.approximateDecorations())scratch.templateTiles.add(tile);
            }
            scratch.vegetationArea=area;
            if (scratch.featureTiles.size()==snapshot.size()) featureOwners=owners;
            else selectOwners(scratch.featureTiles,bx,bz,step,width,x0,x1,z0,z1,featureOwners);
            // Templates have their own priority, even when every tile qualifies.
            // A coarse template can now contain compact crown patches. Use them
            // only where no normally eligible template or completed tile owns the column.
            if (scratch.templateTiles.size() > 1) scratch.templateTiles.sort(
                    Comparator.comparing((Tile t) -> !t.templateFits(step)).thenComparing(TEMPLATE_ORDER));
            selectOwners(scratch.templateTiles,bx,bz,step,width,x0,x1,z0,z1,templateOwners);
        }
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
            Tile tile=owners[(z-z0)*(x1-x0)+x-x0];
            if(tile!=null) {
                // Reduce the complete voxel footprint so narrow peaks survive native coarse LODs.
                int firstX=Math.max(0,Math.floorDiv(bx+x*step-tile.baseX(),tile.step()));
                int firstZ=Math.max(0,Math.floorDiv(bz+z*step-tile.baseZ(),tile.step()));
                int lastX=Math.min(tile.axis()-1,Math.floorDiv(bx+(x+1)*step-1-tile.baseX(),tile.step()));
                int lastZ=Math.min(tile.axis()-1,Math.floorDiv(bz+(z+1)*step-1-tile.baseZ(),tile.step()));
                if(lighting==null && sky && (firstX!=lastX || firstZ!=lastZ)) {
                    int minX=firstX,minZ=firstZ,maxX=lastX,maxZ=lastZ,index=0;
                    int ratio=step/tile.step();
                    boolean aligned=ratio>0 && step%tile.step()==0
                            && Math.floorMod(bx-tile.baseX(),step)==0 && Math.floorMod(bz-tile.baseZ(),step)==0;
                    if(aligned) {
                        int pageStep=ratio*8;
                        minX=firstX/pageStep*pageStep;minZ=firstZ/pageStep*pageStep;
                        maxX=Math.min(tile.axis()-1,minX+pageStep-1);maxZ=Math.min(tile.axis()-1,minZ+pageStep-1);
                        index=(firstZ-minZ)/ratio*((maxX-minX)/ratio+1)+(firstX-minX)/ratio;
                    }
                    var runs=reducedColumn(tile,step,minX,minZ,maxX,maxZ,mapper,cachedMapper,aligned,scratch.columnPages);
                    runs.write(index,result,x,z,baseY,width,face);
                    if(step>1)scratch.capTop[(z-z0)*(x1-x0)+x-x0]=runs.top(index);
                    // Consume consecutive output cells from this page. Stop at an owner
                    // change (a finer tile) or a partial final cell, which needs its own footprint.
                    if(aligned) {
                        int next=Math.min(x1,x+1+(maxX-lastX)/ratio);
                        int start=x;
                        while(x+1<next && owners[(z-z0)*(x1-x0)+x+1-x0]==tile) {
                            x++;
                            runs.write(++index,result,x,z,baseY,width,face);
                            if(step>1)scratch.capTop[(z-z0)*(x1-x0)+x-x0]=runs.top(index);
                        }
                        if(x!=start)columnHits.add(x-start);
                    }
                } else {
                int sampleOffset = terrainSampleOffset(tile, step);
                int bottomBias = sampleOffset == 0 ? 0 : step - 1 - sampleOffset;
                int ownerRow=(z-z0)*(x1-x0)-x0;
                int endX=x+1, capTop=Integer.MIN_VALUE, reach=Integer.MIN_VALUE;
                boolean several=fullSnow(step) && (firstX<lastX || firstZ<lastZ);
                for(int cz=firstZ;cz<=lastZ;cz++) for(int cx=firstX;cx<=lastX;cx++) {
                Column column = tile.columns()[cz * tile.axis() + cx];
                int shift = tile.previewOffset(column, bx + x * step, bz + z * step, step);
                // A coarser voxel would stretch the layers with it, so all of its snow keeps to one.
                var laid = step == 1 ? tile.snowLayers() : null;
                byte layers = laid == null ? PredictionSnowLayers.AS_DRAWN : laid[cz * tile.axis() + cx];
                // X is contiguous in volumes and Y/Z faces (X faces have only one X).
                // A shared source column can still have a different height on a finer mesh.
                if(firstX==lastX && firstZ==lastZ && endX<x1) {
                    int row=firstZ*tile.axis();
                    Column identity=tile.columns()[row+firstX];
                    boolean sloped=step<tile.step() && tile.slope()!=null;
                    while(endX<x1 && owners[ownerRow+endX]==tile) {
                        int left=bx+endX*step-tile.baseX();
                        int next=Math.floorDiv(left,tile.step());
                        if(next<0 || next>=tile.axis() || tile.columns()[row+next]!=identity
                                || laid!=null && laid[row+next]!=layers
                                || left+step-1 >= (next+1)*tile.step()
                                || sloped && tile.previewOffset(column,bx+endX*step,bz+z*step,step)!=shift) break;
                        endX++;
                    }
                }
                int materialOffset=-1;
                List<Run> spans = runsAt(column.runs(), step);
                if (several && snowed(spans)) {
                    if (reach == Integer.MIN_VALUE) reach = reach(tile, firstX, firstZ, lastX, lastZ, step, sampleOffset);
                    if (-Math.floorDiv(sampleOffset - spans.getLast().top(), step) < reach) spans = withoutSnow(spans);
                }
                for (int r = 0; r < spans.size(); r++) {
                    Run run = spans.get(r);
                    int material = r;
                    int iced = iceOnWater(spans, r, step, scratch.materials);
                    if (iced == NOTHING) continue;
                    if (iced == OPEN_WATER) run = new Run(run.bottom(), run.top(), spans.get(material = r - 1).state());
                    int first = Math.floorDiv(run.bottom() + (r == 0 ? 0 : shift) + bottomBias, step);
                    if (sampleOffset == 0 && step > 1 && water(run)) first = waterBottom(spans, r, step, first);
                    // Keep the whole column's top even when this face or section clips it.
                    int whole = -Math.floorDiv(sampleOffset - run.top() - shift, step);
                    if (step > 1 && whole > first) capTop = Math.max(capTop, whole);
                    int bottom = Math.max(y0, first - baseY);
                    int endY = whole - baseY;
                    int top = Math.min(y1, endY);
                    if (bottom >= top) continue;
                    // Columns outside this section or face need no material mapping.
                    if (materialOffset < 0) materialOffset=scratch.mapColumn(column);
                    BlockState drawn = groundSnow(run.state(), run.bottom() + shift, step);
                    long value = dev.xantha.vss.compat.VoxyFluidSurface.body(drawn == run.state() ? scratch.mappedRuns[materialOffset+material]
                            : scratch.materials.map(drawn, column.biome()),run.state(),step);
                    if (iced > 0) value = dev.xantha.vss.compat.VoxyFluidSurface.iced(value, iced);
                    int surfaceY=endY-1;
                    long surface=dev.xantha.vss.compat.VoxyFluidSurface.top(value,run.state(),run.top(),step);
                    int cap=lighting==null ? waterCap(spans,r) : run.top();
                    boolean wet=lighting==null && water(run) && (value & SKY_MASK)!=0;
                    if(!wet && cap>run.top()) surface=underwaterSky(surface,cap-run.top());
                    byte opacity = lighting == null ? 0 : lighting.opacity(drawn);
                    if (layers != PredictionSnowLayers.AS_DRAWN && top == endY) {
                        // Only the uppermost block of a run can change: the layer itself, or the ground right below it.
                        BlockState shown = PredictionSnowLayers.shown(run.state(), run.top() - 1, column, layers);
                        if (shown != run.state()) {
                            int index = outputIndex(width,face,x,--top,z);
                            Arrays.fill(result,index,index+(endX-x),scratch.materials.map(shown,column.biome()));
                            if (lighting != null) Arrays.fill(lighting.opacity,index,index+(endX-x),lighting.opacity(shown));
                        }
                    }
                    int index = outputIndex(width,face,x,bottom,z);
                    for (int y = bottom; y < top; y++, index += layerStride) {
                        long cell = y==surfaceY ? surface : value;
                        if (wet) cell = underwaterSky(cell,waterDepth(run, cap, by + (y + 1) * step));
                        if (endX == x+1) {
                            result[index] = cell;
                            if (lighting != null) lighting.opacity[index] = opacity;
                        } else {
                            int limit=index+(endX-x);
                            Arrays.fill(result,index,limit,cell);
                            if (lighting != null) Arrays.fill(lighting.opacity,index,limit,opacity);
                        }
                    }
                }
                }
                if (step > 1) Arrays.fill(scratch.capTop, ownerRow+x, ownerRow+endX, capTop);
                x=endX-1;
                }
            }
        }
        if (hasFeatures || step > 1) overlayFeatures(bx, by, bz, step, width, face, x0, x1, y0, y1, z0, z1,
                dirty == null, hasFeatures, mapper, snapshot, result, lighting, scratch, featureOwners, air, trace);
        // Ancestors cover much larger squares than the requested circle. Clip
        // their terrain and features together, including border-only reads.
        if(window!=null && !window.contains(bx,bz,(double)width*step))
            clipHorizon(window,bx,bz,step,x0,x1,z0,z1,y1-y0,result,lighting,air);
        if(trace!=null)trace.finish(canopyLog,bx,by,bz,step,width,result,air,
                owners,templateOwners,featureOwners,snapshot,scratch.probes);
        } finally {scratch.clear();}
    }

    // Coarse terrain still needs its sampled snow cap when there are no placements.
    private void overlayFeatures(int bx, int by, int bz, int step, int width, int face,
                                 int x0, int x1, int y0, int y1, int z0, int z1, boolean complete,
                                 boolean hasFeatures, VoxyPredictionBridge.Mapper mapper, List<Tile> snapshot,
                                 long[] result, PredictionVoxyLighting lighting, VolumeScratch scratch,
                                 Tile[] featureOwners, long air, PredictionSnowDiagnostics.Draw trace) {
        int area = (x1 - x0) * (z1 - z0);
        int baseY = Math.floorDiv(by, step);
        Tile[] owners = scratch.owners, templateOwners = scratch.templateOwners;
        var cachedMapper = scratch.materials;
        // Establish contribution before querying/decompressing a forest inherited by
        // a parent that no longer owns any of this section's sample columns.
        var contributors=scratch.featureContributors;
        if (hasFeatures) for(int i=0;i<area;i++) {
            var terrain=owners[i];var plants=featureOwners[i];
            if(terrain!=null && terrain.cityFeatures()>0)contributors.merge(terrain,1,(a,b)->a|b);
            if(plants!=null && plants.features().size()>plants.cityFeatures()+plants.templateFeatures())contributors.merge(plants,2,(a,b)->a|b);
            // A refined road owns the ground even while its own decorations
            // are pending. Block inherited templates in both projection paths.
            if (terrain != null && terrain.cityFeatures() > 0 && templateOwners[i] != null
                    && terrain.cityGroundAt(bx + (x0 + i % (x1-x0))*step + step/2,
                                            bz + (z0 + i / (x1-x0))*step + step/2))
                templateOwners[i] = null;
            Tile templates=templateOwners[i];
            if(templates!=null && templates.hasVegetation())contributors.merge(templates,2,(a,b)->a|b);
        }
        for(Tile tile:snapshot)if(!tile.surfaceComplete() && tile.features().size()>tile.cityFeatures()+tile.templateFeatures()) {
            int minX=Math.max(x0,-Math.floorDiv(bx+step/2-tile.baseX(),step));
            int minZ=Math.max(z0,-Math.floorDiv(bz+step/2-tile.baseZ(),step));
            int maxX=Math.min(x1,-Math.floorDiv(bx+step/2-tile.baseX()-tile.span(),step));
            int maxZ=Math.min(z1,-Math.floorDiv(bz+step/2-tile.baseZ()-tile.span(),step));
            boolean contributes=false;
            for(int z=minZ;z<maxZ && !contributes;z++)for(int x=minX;x<maxX;x++)
                if(vegetationVisible(tile,featureOwners[(z-z0)*(x1-x0)+x-x0],bx+x*step+step/2,bz+z*step+step/2)) {contributes=true;break;}
            if(contributes)contributors.merge(tile,2,(a,b)->a|b);
        }
        Object nativeMapper = step == 8 || step == 16 ? mapper.nativeMapper() : null;
        int level = Integer.numberOfTrailingZeros(step);
        int queryBottom = by + y0 * step, queryTop = by + y1 * step;
        boolean project = face < 0 && width == 32 && lighting == null && trace == null && mapper.hasSkyLight()
                && (step == 4 || step == 8 || step == 16) && mapper.fullSkyFeatures();
        // Clip vegetation to the actual footprint before reducing it to a material.
        // Finer partial blocks override overlapping coarse blocks, never their unknown air.
        for (int tileIndex=snapshot.size()-1;tileIndex>=0;tileIndex--) {
            Tile tile=snapshot.get(tileIndex);
            int contribution=contributors.getOrDefault(tile,0);
            if(contribution==0) {if(!tile.features().isEmpty())skippedFeatureTiles.increment();continue;}
            var view = (step == 8 || step == 16) && tile.levels() != null ? tile.levels().forStep(step) : null;
            PredictionFeatureProjection.Key key = project && view == null && tile.templateFits(step)
                    && tile.features().size() >= PredictionFeatureProjection.MIN_BOXES
                    ? new PredictionFeatureProjection.Key(tile.key(), bx, by, bz, step) : null;
            var frame = key == null ? null : projected(tile, key, mapper);
            if (frame == null) featureQueries.increment();
            for (int pass = 0; pass < (view == null ? 1 : 2); pass++) {
            boolean projected = view != null && pass == 0;
            var features = projected ? view : tile.boxes();
            if (!projected && view != null && tile.templateFeatures() == features.size()) continue;
            if (frame == null) {
                var indexTree = projected ? PredictionVoxyFeatures.of(view) : tile.featureIndex();
                indexTree.intersect(
                    bx+x0*step-tile.baseX(),queryBottom,bz+z0*step-tile.baseZ(),
                    bx+x1*step-tile.baseX(),queryTop+(step>1 ? 1 : 0),bz+z1*step-tile.baseZ(),scratch.hits);
                if (key != null && scratch.hits.size() >= PredictionFeatureProjection.MIN_BOXES) {
                    if (scratch.projector == null) scratch.projector = new PredictionFeatureProjection.Builder();
                    frame = scratch.projector.frame(tile, scratch.hits, bx, by, bz, step, x0, x1, z0, z1);
                    if (frame != null) {
                        projectionBuilds.increment();
                        // A patch may consume a full projection, never publish its clipped subset.
                        if (complete) cacheProjection(tile, key, mapper, frame);
                    }
                }
            }
            if (frame != null) paintProjection(frame.cells(), tile, contribution, bx, by, bz, step, x0, x1, z0, z1,
                    owners, featureOwners, templateOwners, scratch, result);
            int[] hits = frame == null ? scratch.hits.elements() : frame.probes();
            int hitCount = frame == null ? scratch.hits.size() : hits.length;
            for(int selected=0;selected<hitCount;selected++) {
            int featureIndex=hits[selected];
            if (!projected && view != null && tile.template(featureIndex)) continue;
            boolean city = !projected && featureIndex < tile.cityFeatures();
            if ((contribution & (city ? 1 : 2)) == 0) continue;
            int fx=features.coordinate(featureIndex,0), fz=features.coordinate(featureIndex,2);
            int ex=features.coordinate(featureIndex,3), ez=features.coordinate(featureIndex,5);
            BlockState state=features.state(featureIndex);
            // The legacy pass still owns snow and terrain tint. A single-column
            // placement that misses its probe cannot affect either. Reject it
            // before vertical clipping, biome lookup or material mapping.
            if(nativeMapper!=null && !city && !projected && ex==fx+1 && ez==fz+1) {
                int dx=tile.baseX()+fx-bx, dz=tile.baseZ()+fz-bz;
                if (!complete && ((dx>>level)<x0 || (dx>>level)>=x1 || (dz>>level)<z0 || (dz>>level)>=z1)) continue;
                int col=((dz>>level)-z0)*(x1-x0)+(dx>>level)-x0;
                int local=(dx&(step-1))|((dz&(step-1))<<16);
                if(scratch.probes[col]!=local && probed(state,step)) continue;
            }
            int fy=features.coordinate(featureIndex,1),ey=features.coordinate(featureIndex,4);
            boolean template = projected || tile.template(featureIndex);
            boolean snowOnly = !city && step > 1 && (template ? PredictionVegetationTraits.groundCover(state)
                    : PredictionVegetationTraits.omitGroundCover(state,fy,step));
            boolean checkSoil = !city && PredictionPlantSupport.needsCheck(state,template);
            boolean compactPreview = template && !tile.templateFits(step);
            if (compactPreview) {
                // Only the reduced woody patches fit a finer mesh. A full
                // template cell would recreate the wall during refinement.
                if (ex - fx > 4 || ez - fz > 4 || !woody(state)) continue;
            }
            Tile[] selectedOwners = city ? owners : template ? templateOwners : featureOwners;
            int minX=Math.max(x0,Math.floorDiv(tile.baseX()+fx-bx,step));
            int minZ=Math.max(z0,Math.floorDiv(tile.baseZ()+fz-bz,step));
            int maxX=Math.min(x1,-Math.floorDiv(bx-tile.baseX()-ex,step));
            int maxZ=Math.min(z1,-Math.floorDiv(bz-tile.baseZ()-ez,step));
            int minY=Math.max(y0,Math.floorDiv(fy-by,step)), maxY=Math.min(y1,-Math.floorDiv(by-ey,step));
            boolean woody=step>1 && !city && woody(state);
            // Sample other non-solid placements at the same point, so a
            // flower or a layer anywhere in the footprint cannot own the whole voxel. Liquids keep their surface.
            boolean probed = !city && probed(state,step);
            if (snowOnly && !probed) continue;
            // A snow layer colours the voxel of the block it rests on, the exposed top it belongs to.
            boolean layer=probed && ey-fy==1 && state.is(Blocks.SNOW);
            if (layer) {
                minY=Math.floorDiv(fy-1-by,step);
                maxY=minY<y0 || minY>=y1 ? minY : minY+1;
            }
            if(minX>=maxX || minZ>=maxZ || minY>=maxY) continue;
            int tx=Math.max(0,Math.min(tile.axis()-1,Math.floorDiv(fx,tile.step())));
            int tz=Math.max(0,Math.min(tile.axis()-1,Math.floorDiv(fz,tile.step())));
            String biome=tile.columns()[tz*tile.axis()+tx].biome();
            long value=woody ? 0 : dev.xantha.vss.compat.VoxyFluidSurface.body(cachedMapper.map(state,biome),state,step);
            int surfaceY=Math.floorDiv(ey-1-by,step);
            long surface=dev.xantha.vss.compat.VoxyFluidSurface.top(value,state,ey,step);
            byte opacity = lighting == null ? 0 : lighting.opacity(state);
            boolean snowy = step == 1 && PredictionSnowLayers.changes(state);
            for(int z=minZ;z<maxZ;z++) for(int x=minX;x<maxX;x++) {
                int columnIndex=(z-z0)*(x1-x0)+x-x0;
                Tile selectedOwner=selectedOwners[columnIndex];
                if(city || template ? selectedOwner!=tile : !vegetationVisible(tile,selectedOwner,
                        bx+x*step+step/2,bz+z*step+step/2))continue;
                Tile ground = owners[columnIndex];
                if (checkSoil && (!snowOnly || step == 2) && PredictionPlantSupport.rejects(ground,tile,
                        bx+x*step+step/2,bz+z*step+step/2,state,fy,template,step)) continue;
                // Dry aligned 2x2 plants keep their anchor. Plants replacing snow share its probe.
                int qx=fx,qz=fz;
                boolean aligned = step == 2 && checkSoil && !template && !snowOnly;
                if (probed && (!aligned || PredictionPlantSupport.support(probeColumn(ground,
                        tile.baseX()+fx-ground.baseX(),tile.baseZ()+fz-ground.baseZ()), true) != null)) {
                    // Only boxes containing the column's probe draw it: a sparse crown keeps its share of the area.
                    int probe=scratch.probes[columnIndex];
                    qx=bx+x*step+(probe&0xffff)-tile.baseX();qz=bz+z*step+(probe>>>16)-tile.baseZ();
                    if (qx<fx || qx>=ex || qz<fz || qz>=ez) continue;
                    if (snowOnly) {
                        if (ground == null) continue;
                        var soil = PredictionPlantSupport.support(probeColumn(ground,
                                tile.baseX()+qx-ground.baseX(),tile.baseZ()+qz-ground.baseZ()), true);
                        if (soil == null || soil.top() != PredictionVegetationTraits.rootY(state,fy)) continue;
                    }
                }
                for(int y=minY;y<maxY;y++) {
                    int index=outputIndex(width,face,x,y,z);
                    if (compactPreview && step == 1 && result[index] != air) continue;
                    if (probed) {
                        // Non-native oversized reads need only the sampled cap.
                        if (step > 16) {
                            if (ey > scratch.probeTop[columnIndex]) {
                                scratch.probeTop[columnIndex] = ey;
                                scratch.probeState[columnIndex] = state;
                                scratch.probeBiome[columnIndex] = biome;
                            }
                            continue;
                        }
                        var hit = scratch.canopy.get(index);
                        if (hit == null) scratch.canopy.put(index, hit = new ProbeHit());
                        int top = layer ? fy + 1 : Math.min(ey, by + (y + 1) * step);
                        if (layer) {
                            if (fy <= hit.snow) continue;
                            hit.snow = fy;
                            hit.snowState = state;
                            hit.nativeSnow = tile == templateOwners[columnIndex];
                        } else {
                            if (top < hit.top || top == hit.top && hit.state != null
                                    && Block.getId(hit.state) <= Block.getId(state)) continue;
                            hit.top = top;
                            hit.state = state;
                            hit.nativeState = tile == templateOwners[columnIndex];
                            if(trace!=null)trace.winner(columnIndex,y,tile);
                        }
                        String at = probeColumn(tile, qx, qz).biome();
                        if (hit.biome == null || !layer) hit.biome = at;
                        if (top > scratch.probeTop[columnIndex] || top == scratch.probeTop[columnIndex]
                                && Block.getId(state) < Block.getId(scratch.probeState[columnIndex])) {
                            scratch.probeTop[columnIndex] = top;
                            scratch.probeVoxel[columnIndex] = Math.floorDiv((layer ? fy : top) - 1, step);
                            scratch.probeState[columnIndex] = state;
                            scratch.probeBiome[columnIndex] = at;
                        }
                        continue;
                    }
                    BlockState shown=snowy ? PredictionSnowLayers.shown(state,owners[columnIndex],bx+x,by+y,bz+z) : state;
                    long cell=shown!=state ? cachedMapper.map(shown,biome) : y==surfaceY ? surface : value;
                    // Placement replaces the material, not the water column's light.
                    if(lighting==null && (result[index]&SKY_MASK)<(cell&SKY_MASK))
                        cell=(cell&~SKY_MASK)|(result[index]&SKY_MASK);
                    result[index]=cell;
                    if(trace!=null){trace.winner(columnIndex,y,tile);trace.write(columnIndex,y,shown,cell);}
                    if(step>1)scratch.authored.set(index);
                    if(lighting!=null) lighting.opacity[index]=shown!=state ? lighting.opacity(shown) : opacity;
                }
            }
        }
        }
        }
        // Terrain, structures and other placed blocks own their cells.
        if (step <= 16) for (var entry : scratch.canopy.int2ObjectEntrySet()) {
            int index = entry.getIntKey();
            if (result[index] != air) continue;
            var hit = entry.getValue();
            boolean layer = hit.snowState != null && hit.snow >= hit.top;
            var state = layer ? hit.snowState : hit.state;
            if (state == null) continue;
            if (nativeMapper!=null && woody(state)) {
                int column = complete ? index % area : ((index >> 5 & 31) - z0) * (x1 - x0) + (index & 31) - x0;
                Tile owner=templateOwners[column];
                if (owner!=null && owner.nativeCanopy()) continue;
            }
            // A snow sample from this same preview has already participated
            // in the fine reduction. Only use it if the mip has no winner.
            if (nativeMapper!=null && state.is(Blocks.SNOW) && (layer ? hit.nativeSnow : hit.nativeState))
                scratch.nativeTargets.set(index);
            result[index] = cachedMapper.map(state, hit.biome);
            if(trace!=null)trace.write(index%area,index/area,state,result[index]);
            if (lighting != null) lighting.opacity[index] = lighting.opacity(state);
        }
        // The exposed terrain voxel shows what its probe column shows on top: a crown or a layer at or
        // below the voxel, otherwise the probe's own ground. Expected top areas then follow the fine columns.
        if (step > 1) for (int i = 0; i < area; i++) {
            Tile ground = owners[i];
            if (ground == null || scratch.capTop[i] == Integer.MIN_VALUE) continue;
            int x = x0 + i % (x1 - x0), z = z0 + i / (x1 - x0), y = scratch.capTop[i] - 1 - baseY;
            // The cell below a layer can be white even where the layer itself is in the next section.
            if (y == y1 && fullSnow(step)) {
                int wx = bx + x * step + (scratch.probes[i] & 0xffff), wz = bz + z * step + (scratch.probes[i] >>> 16);
                var column = probeColumn(ground, wx - ground.baseX(), wz - ground.baseZ());
                var run = column.exposed();
                if (run != null && run.state().is(Blocks.SNOW) && scratch.probeTop[i] <= run.top()
                        && snowCap(ground, bx + x * step - ground.baseX(), bz + z * step - ground.baseZ(), step, by + y * step, scratch.probes[i], scratch) == LAYER_OVER_FULL)
                    whiten(outputIndex(width, face, x, y - 1, z), fullLayers(run.state()), column.biome(), result, lighting, scratch, air);
            }
            if (y < y0 || y >= y1) continue;
            int index = outputIndex(width, face, x, y, z);
            // Liquid cells keep their surface encoding.
            if (result[index] == air || (result[index] & 16) != 0 || scratch.authored.get(index)) continue;
            // Ground and canopy were reduced together. The old cap must
            // neither veto the winner nor introduce a second, sampled tree.
            // A different terrain owner has not been through that reduction.
            boolean nativeCap = nativeMapper!=null && ground==templateOwners[i] && ground.nativeCanopy();
            if (nativeCap) scratch.nativeTargets.set(index);
            int top = scratch.probeTop[i];
            if (step <= 16 && top != Integer.MIN_VALUE && scratch.probeVoxel[i] > scratch.capTop[i] - 1) continue;
            int probe = scratch.probes[i];
            int wx = bx + x * step + (probe & 0xffff), wz = bz + z * step + (probe >>> 16);
            var column = probeColumn(ground, wx - ground.baseX(), wz - ground.baseZ());
            var run = column.exposed();
            if (run == null) continue;
            BlockState state;
            String biome;
            int surfaceTop = run.top() + ground.previewOffset(column, wx, wz, step);
            // A flower or grass already occupying the snow position wins at step 1.
            // Match that order on the sampled column, without exposing buried wood.
            boolean occupiedSnow = top == surfaceTop && run.state().is(Blocks.SNOW)
                    && scratch.probeState[i] != null && !scratch.probeState[i].blocksMotion();
            boolean useProbe = top != Integer.MIN_VALUE && (top > surfaceTop || occupiedSnow);
            if (useProbe) {
                state = scratch.probeState[i];
                biome = scratch.probeBiome[i];
            } else {
                state = run.state();
                biome = column.biome();
            }
            int iced = useProbe || !state.is(Blocks.ICE) ? AS_IT_IS : iceOnWater(column.runs(), column.runs().indexOf(run), step, cachedMapper);
            if (state.isAir() || !state.getFluidState().isEmpty() || iced < 0) continue;
            if (nativeCap && useProbe) {
                var hit = scratch.canopy.get(index);
                boolean own = hit != null && (state == hit.state && hit.nativeState
                        || state == hit.snowState && hit.nativeSnow);
                if (own && woody(state)) continue;
                // Keep other placements, including snow from another source.
                if (!own || !state.is(Blocks.SNOW)) scratch.nativeTargets.clear(index);
            } else if (nativeMapper!=null && templateOwners[i]!=null && templateOwners[i].nativeCanopy() && woody(state)) {
                scratch.nativeTargets.set(index);
            }
            if (fullSnow(step) && state.is(Blocks.SNOW)) {
                int snowBottom = (useProbe ? top : surfaceTop) - 1, groundTop = run.state().is(Blocks.SNOW) ? surfaceTop - 1 : surfaceTop;
                // Snow on a crown keeps its layer.
                int cap = snowBottom != groundTop ? LAYER : snowCap(ground, bx + x * step - ground.baseX(), bz + z * step - ground.baseZ(),
                        step, (scratch.capTop[i] - 1) * step, probe, scratch);
                if (cap == LAYER_OVER_FULL && y > y0) whiten(outputIndex(width, face, x, y - 1, z), fullLayers(state), biome, result, lighting, scratch, air);
                // Ground without its layer would be bare, so the cell stays white where the layer cannot be laid.
                BlockState under = cap != GROUND_UNDER_LAYER || y + 1 == y1 || result[outputIndex(width, face, x, y + 1, z)] != air ? null : bareGround(column);
                if (under != null) {
                    int over = outputIndex(width, face, x, y + 1, z);
                    result[over] = cachedMapper.map(state, biome);
                    if (lighting != null) lighting.opacity[over] = lighting.opacity(state);
                    if (nativeMapper != null) scratch.nativeTargets.set(over);
                    state = under;
                } else if (cap >= FULL) state = fullLayers(state);
            }
            long cell = cachedMapper.map(state, biome);
            if (iced > 0) cell = dev.xantha.vss.compat.VoxyFluidSurface.iced(cell, iced);
            if (lighting == null && (result[index] & SKY_MASK) < (cell & SKY_MASK))
                cell = (cell & ~SKY_MASK) | (result[index] & SKY_MASK);
            result[index] = cell;
            if(trace!=null)trace.write(i,y,state,cell);
            if (lighting != null) lighting.opacity[index] = lighting.opacity(state);
        }
        if(nativeMapper!=null && !scratch.templateTiles.isEmpty())
            reduceCanopy(mapper,nativeMapper,scratch,bx,by,bz,step,width,face,x0,x1,y0,y1,z0,z1,result,air,lighting,trace);
    }
    private static void whiten(int index, BlockState snow, String biome, long[] result, PredictionVoxyLighting lighting, VolumeScratch scratch, long air) {
        if (result[index] == air || (result[index] & 16) != 0 || scratch.authored.get(index)) return;
        long cell = scratch.materials.map(snow, biome);
        if (lighting == null && (result[index] & SKY_MASK) < (cell & SKY_MASK)) cell = (cell & ~SKY_MASK) | (result[index] & SKY_MASK);
        result[index] = cell;
        if (lighting != null) lighting.opacity[index] = lighting.opacity(snow);
    }
    public void close() {
        synchronized (this) { closed = true; tiles.clear(); tileBytes = 0;featureBytes=0;featureIndexBytes=0;featureCount=0; spatial.clear(); extents.clear(); details.clear(); meshDetails.clear(); viewPrefetch=List.of(); nextViewPrefetch=0; pendingViewPrefetch.clear(); arrivalWait.clear();
            rendererDemand.clear(); rendererDemandSnapshot = Map.of(); rendererDemandChanged = false;
            clearMapped(); lastMapper = null;
            mapVersions.clear(); ++mapRevision; }
        retirements.close();
        VoxyPredictionBridge.detach(this);
        XaeroPredictionBridge.detach(this);
    }
}
