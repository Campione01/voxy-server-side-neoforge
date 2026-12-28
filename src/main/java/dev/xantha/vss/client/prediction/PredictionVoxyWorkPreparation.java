package dev.xantha.vss.client.prediction;

import java.util.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTileManager.RenderSnapshot;
import dev.xantha.vss.client.prediction.PredictionFarPolicy.PreviewRotation;

/** Pure candidate ranking. Completed resident demand stays pinned, but never enters the sort. */
final class PredictionVoxyWorkPreparation {
    record Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending,
                 Set<PredictionTileKey> ordinary, Map<PredictionTileKey, Long> smallSince, PredictionNearPreload preload,
                 Map<PredictionTileKey, Long> terrainPublished) {
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending,
                 Set<PredictionTileKey> ordinary, Map<PredictionTileKey, Long> smallSince, PredictionNearPreload preload) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,
                    refinable,range,pending,ordinary,smallSince,preload,Map.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending,
                 Set<PredictionTileKey> ordinary, Map<PredictionTileKey, Long> smallSince) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,
                    refinable,range,pending,ordinary,smallSince,PredictionNearPreload.OFF);
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending, PredictionNearPreload preload) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,
                    refinable,range,pending,Set.of(),Map.of(),preload);
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending,
                 Set<PredictionTileKey> ordinary) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,
                    refinable,range,pending,ordinary,Map.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,
                    refinable,range,pending,Set.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,Set.of(),null,Set.of(),PredictionNearPreload.OFF);
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
              double x, double y, double z, double pixels, double minY, double maxY,
              int surfaceRadius, long revision, long navigation, Set<PredictionTileKey> targets,
              Set<PredictionTileKey> surfaces, Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
              RenderSnapshot residents, Map<PredictionTileKey, Integer> bands, int farRadius, boolean coverageEstablished,
              Map<PredictionVoxySource.Detail, Long> rendererDemand) {
            this(layout, focus, view, x, y, z, pixels, minY, maxY, surfaceRadius, revision, navigation,
                    targets, surfaces, surfaceReady, dirty, residents, bands, farRadius, coverageEstablished, rendererDemand, Map.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
              double x, double y, double z, double pixels, double minY, double maxY,
              int surfaceRadius, long revision, long navigation, Set<PredictionTileKey> targets,
              Set<PredictionTileKey> surfaces, Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
              RenderSnapshot residents, Map<PredictionTileKey, Integer> bands, int farRadius, boolean coverageEstablished) {
            this(layout, focus, view, x, y, z, pixels, minY, maxY, surfaceRadius, revision, navigation,
                    targets, surfaces, surfaceReady, dirty, residents, bands, farRadius, coverageEstablished, Map.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
              double x, double y, double z, double pixels, double minY, double maxY,
              int surfaceRadius, long revision, long navigation, Set<PredictionTileKey> targets,
              Set<PredictionTileKey> surfaces, Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
              RenderSnapshot residents, Map<PredictionTileKey, Integer> bands, int farRadius) {
            this(layout, focus, view, x, y, z, pixels, minY, maxY, surfaceRadius, revision,
                    navigation, targets, surfaces, surfaceReady, dirty, residents, bands, farRadius, false);
        }
        int band(PredictionTileKey key) {
            // Native requests outlive a planning snapshot. Rank against the current projection.
            return view == null ? PredictionWorkView.VISIBLE
                    : view.band(key,layout,focus,minY,maxY);
        }
    }
    private record Ranked(PredictionTileKey key, int band, int priority, double distance,
                          boolean nearby, boolean reserved, boolean grid, int ring, Long requested) { }
    private static final int MAX_DETAIL_LOD = 3;
    private static final Comparator<Ranked> TERRAIN_ORDER = Comparator.comparingInt(Ranked::band)
            .thenComparingInt(Ranked::priority).thenComparingDouble(Ranked::distance)
            .thenComparingInt(r -> r.key().lod()).thenComparingInt(r -> r.key().tileX())
            .thenComparingInt(r -> r.key().tileZ());
    private static final Comparator<Ranked> DETAIL_ORDER = Comparator.comparingInt(Ranked::ring)
            .thenComparingInt(r -> r.key().lod()).thenComparingInt(r -> r.requested() == null ? 1 : 0)
            .thenComparingDouble(Ranked::distance)
            .thenComparingLong(r -> r.requested() == null ? Long.MAX_VALUE : r.requested());
    record RendererTurn(PredictionTileKey key, long since) { }

    // Only the planner builds the lists. A new request shares the last immutable
    // age table, not a tile, its grid timestamp or a mutable manager queue.
    static final class SmallWork {
        private final long now = System.nanoTime();
        private Map<PredictionTileKey,Long> since = new HashMap<>();
        final List<RendererTurn> middle = new ArrayList<>(), local = new ArrayList<>(), terrain = new ArrayList<>();

        Map<PredictionTileKey,Long> ages() { return since; }

        void keep(Input input, PredictionTileKey key) {
            // Cache probes and upgrades temporarily hide a ready key from planning.
            var age = input.smallSince().get(key);
            if (age != null) since.put(key, age);
        }

        void offer(Input input, PredictionTileKey key, double distance, boolean preview, boolean refinement) {
            long start = input.smallSince().getOrDefault(key, now);
            since.put(key,start);
            var items = refinement ? terrain
                    : preview && distance >= 512D*512 && distance < 1024D*1024 ? middle : local;
            items.add(new RendererTurn(key,start));
        }

        void finish(Input input) {
            since = Map.copyOf(since);
            var order = Comparator.comparingLong(RendererTurn::since)
                    .thenComparingDouble(t -> PredictionWorkOrder.distanceSquared(t.key(),input.layout(),input.x(),input.z()))
                    .thenComparingInt(t -> t.key().lod()).thenComparingInt(t -> t.key().tileX()).thenComparingInt(t -> t.key().tileZ());
            middle.sort(order);
            local.sort(order);
            terrain.sort(order);
        }
    }

    /** Partition the existing hints. A key belongs to exactly one queue, so a
     * reserved turn can find its ring without walking past every nearer tile. */
    static final class Previews {
        private final List<PredictionSurfaceQueue<PredictionTileKey>> queues = new ArrayList<>(1 + 3 * PreviewRotation.SIZES);
        private PreviewRotation rotation = new PreviewRotation();
        private boolean mediumDue;
        // Score only from an immutable planning snapshot. One edge is a shared 256-block side.
        record MediumGap(int open, int edges, long since) {
            String rejection(MediumGap head) {
                if (head == null) return "UNKNOWN_HEAD";
                if (open < head.open) return "SMALLER_GAP";
                if (edges == 0 || edges < head.edges) return "EDGE";
                long younger = since - head.since;
                if (younger > 60_000_000_000L || edges == head.edges && younger > -5_000_000_000L)
                    return "AGE";
                return null;
            }
        }
        interface MediumWatch { void observe(PredictionTileKey key, MediumGap gap, String reason); }
        interface MediumReady { boolean test(PredictionTileKey key, int ring); }
        private final Map<PredictionTileKey,MediumGap> mediumGaps = new HashMap<>();
        private final PredictionTileKey[] owed = new PredictionTileKey[4];
        private PredictionTileKey promoted, displaced;

        private List<PredictionTileKey> parents = List.of();
        // Missing terrain below a drawable ancestor. Count open 128-block
        // quadrants so that clipped/partly covered L2s have distinct weights.
        record GridGap(PredictionTileKey key, int open, int edges) {}
        final List<GridGap> grids = new ArrayList<>();
        final List<PredictionTileKey> uncovered = new ArrayList<>();

        List<PredictionTileKey> parents() { return parents; }
        private java.util.function.Function<PredictionTileKey, PredictionSurfaceQueue.Priority> rank;

        Previews(java.util.function.Function<PredictionTileKey, PredictionSurfaceQueue.Priority> rank) {
            this.rank = rank;
            for (int i = 0; i <= 3 * PreviewRotation.SIZES; i++) queues.add(PredictionSurfaceQueue.preparing());
        }
        Previews replaceWith(Previews prepared) {
            prepared.rank = rank;
            prepared.rotation = rotation;
            prepared.mediumDue = mediumDue;
            System.arraycopy(owed,0,prepared.owed,0,owed.length);
            return prepared;
        }
        void add(PredictionTileKey key, PredictionVoxySource.Tile tile, boolean blocked) {
            if (contains(key)) return;
            var p = rank.apply(key);
            int ring = PredictionFarPolicy.firstRing(tile, p.band(), p.distance(), parents.contains(key));
            // Move local refusals behind the scan window. CPU refusals retain their rank.
            if (blocked && ring != 0) p = new PredictionSurfaceQueue.Priority(p.band(), Double.MAX_VALUE);
            insert(key, ring, p);
        }
        private void insert(PredictionTileKey key, int ring, PredictionSurfaceQueue.Priority priority) {
            int bucket = ring == 0 ? 0 : PreviewRotation.bucket(ring, PreviewRotation.size(key.lod()));
            queues.get(bucket).insert(key, priority);
        }
        void charge(PredictionTileKey key, int ring, int area) {
            rotation.charge(key.lod(), ring, area);
            if (area > 0 && key.lod() >= 3) mediumDue = key.lod() == 4;
        }
        void published(int ring) { rotation.published(ring); }
        boolean hasSmallerVisible(int lod) {
            int size = PreviewRotation.size(lod);
            if (size == 0) return false;
            var ordinary = queues.get(0).peekFirst();
            if (ordinary != null && PreviewRotation.size(ordinary.lod()) < size && rank != null
                    && rank.apply(ordinary).band() == PredictionWorkView.VISIBLE) return true;
            for (int ring = 1; ring <= 3; ring++)
                for (int s = 0; s < size; s++)
                    if (!queues.get(PreviewRotation.bucket(ring, s)).isEmpty()) return true;
            return false;
        }
        boolean contains(PredictionTileKey key) {
            for (var queue : queues) if (queue.contains(key)) return true;
            return false;
        }
        void remove(PredictionTileKey key) {
            for (var queue : queues) if (queue.remove(key)) return;
        }
        int size() {
            int size = 0;
            for (var queue : queues) size += queue.size();
            return size;
        }
        boolean isEmpty() { return size() == 0; }
        SmallWork small = new SmallWork();
        void clear() {
            small = new SmallWork();
            for (var queue : queues) queue.clear();
            rotation = new PreviewRotation();
            mediumDue = false;
            mediumGaps.clear();
            grids.clear();
            uncovered.clear();
            Arrays.fill(owed,null);
            promoted=displaced=null;
        }
        void candidates(java.util.function.Consumer<PredictionTileKey> sink) {
            for (var queue : queues) queue.forEach(sink);
        }

        void candidates(int left, java.util.function.Consumer<PredictionTileKey> sink) {
            for (var queue : queues) for (var key : queue) {
                if (left-- == 0) return;
                sink.accept(key);
            }
        }
        void removeIf(java.util.function.Predicate<PredictionTileKey> filter) {
            for (var queue : queues) queue.removeIf(filter);
        }
        // Charge a displacement on actual submission, never on a probe or CPU refusal.
        void mediumAdmitted(PredictionTileKey key, int ring) {
            if (key.lod()!=3 || ring==0) return;
            if (key.equals(owed[ring])) owed[ring]=null;
            else if (key.equals(promoted)) owed[ring]=displaced;
            promoted=displaced=null;
        }

        boolean protectedMedium(PredictionTileKey key, int ring) {
            return key.equals(promoted) || key.equals(owed[ring]);
        }

        PredictionTileKey closestMedium(java.util.function.Predicate<PredictionTileKey> ready) {
            return closestMedium((key, ring) -> ready.test(key),null);
        }

        PredictionTileKey closestMedium(MediumReady ready, MediumWatch watch) {
            for (int ring=1;ring<=3;ring++) {
                var picked = mediumInRing(ring,ready,watch);
                if (picked != null) return picked;
            }
            return null;
        }

        // Preserve the first visible L3 and ring rotation. Once a neighbour has content,
        // close a connected gap without repeatedly passing over the nearest ready head.
        PredictionTileKey mediumInRing(int ring, MediumReady ready, MediumWatch watch) {
            if (ring<=0) return null;
            var candidates = queues.get(PreviewRotation.bucket(ring,1));
            promoted=displaced=null;
            var debt = owed[ring];
            if (debt!=null && candidates.contains(debt) && ready.test(debt,ring)) {
                if (watch!=null) watch.observe(debt,mediumGaps.get(debt),"REPAID");
                return debt;
            }
            int checked=0;
            PredictionTileKey head=null, best=null;
            MediumGap bestGap=null;
            for (var key : candidates) {
                if (++checked>16) break;
                var gap=mediumGaps.get(key);
                if (best!=null) {
                    String reason = gap==null ? "NO_GAP" : gap.rejection(bestGap);
                    if (reason!=null) {
                        if (watch!=null) watch.observe(key,gap,reason);
                        continue;
                    }
                }
                if (!ready.test(key,ring)) {
                    if (watch!=null) watch.observe(key,gap,"NOT_READY");
                    continue;
                }
                if (head==null) head=key;
                else if (watch!=null) watch.observe(best,bestGap,"PEER");
                best=key;
                bestGap=gap;
            }
            if (best!=head) {
                promoted=best;
                displaced=head;
            }
            if (watch!=null && best!=null) watch.observe(best,bestGap,best==head ? "NEAREST" : "CONNECTED");
            return best;
        }

        PredictionTileKey firstInRing(int start) {
            int available = 0;
            for (int b = 1; b < queues.size(); b++) if (!queues.get(b).isEmpty()) available |= 1 << b;
            int selected = rotation.choose(available, start);
            // The manager resumes an open region first. At the next fresh
            // wide start, avoid chaining sixteen more L4 slices ahead of
            // a visible four-slice L3 in the same or a closer ring.
            if (mediumDue && selected != 0 && (selected-1) % PreviewRotation.SIZES == 2) {
                int ring = 1 + (selected-1) / PreviewRotation.SIZES;
                for (int r=1; r<=ring; r++) {
                    var medium = queues.get(PreviewRotation.bucket(r,1)).peekFirst();
                    if (medium != null) return medium;
                }
            }
            return selected == 0 ? null : queues.get(selected).peekFirst();
        }
        // The reserved far turn still rotates rings by paid area. On an
        // ordinary turn, serve visible first layers from the inside out.
        PredictionTileKey closestFirst() {
            for (int ring=1; ring<=3; ring++) {
                var medium=queues.get(PreviewRotation.bucket(ring,1)).peekFirst();
                if (medium!=null) return medium;
                var smallHead=queues.get(PreviewRotation.bucket(ring,0)).peekFirst();
                if (smallHead!=null) return smallHead;
                var large=queues.get(PreviewRotation.bucket(ring,2)).peekFirst();
                if (large!=null) return large;
            }
            return null;
        }
        PredictionTileKey peekFirst() {
            var first=closestFirst();
            return first!=null ? first : queues.get(0).peekFirst();
        }
    }

    record Result(Input input, ArrayDeque<PredictionTileKey> terrainQueue, PredictionSurfaceQueue<PredictionTileKey> plants,
                  Previews previews, List<PredictionTileKey> promotions,
                  ArrayDeque<PredictionTileKey> nearbyQueue, ArrayDeque<PredictionTileKey> gridQueue,
                  List<RendererTurn> rendererTurns, ArrayDeque<PredictionTileKey> expansionQueue,
                  ArrayDeque<PredictionTileKey> materialQueue) {
        List<PredictionTileKey> terrain() { return List.copyOf(terrainQueue); }
        List<PredictionTileKey> nearbyRendererTerrain() { return List.copyOf(nearbyQueue); }
        List<PredictionTileKey> nearbyRendererGrids() { return List.copyOf(gridQueue); }
        List<PredictionTileKey> surfaces() { return List.copyOf(plants); }
    }
    // Rank off-thread using only current demand and immutable publications.
    // A formal empty result is evidence too; never seed over it.
    private static boolean covered(Input in, PredictionTileKey k) {
        if (in.residents().voxyOwned().contains(k)) return true;
        var resident = in.residents().tiles().get(k);
        if (resident != null && !resident.scopeOnly() && !in.dirty().contains(k)) {
            var raw = resident.data().voxyTile;
            if (raw != null && (raw.surfaceComplete() || raw.approximateDecorations() || raw.hasVegetation())) return true;
        }
        if (k.lod() == 0) return false;
        for (int i=0; i<4; i++)
            if (!covered(in, child(k,i))) return false;
        return true;
    }

    private static PredictionTileKey child(PredictionTileKey k, int i) {
        return new PredictionTileKey(k.dimension(), k.tileX()*2+(i&1), k.tileZ()*2+(i>>1), k.lod()-1);
    }

    private record Gap(PredictionTileKey key, double score) {
        int x() { return key.tileX(); }
        int z() { return key.tileZ(); }
    }

    private static boolean handedOff(Input in, PredictionTileKey key) {
        if (in.residents().voxyOwned().contains(key)) return true;
        var tile = in.residents().tiles().get(key);
        if (tile==null || tile.scopeOnly() || in.dirty().contains(key)) return false;
        var raw=tile.data().voxyTile;
        return raw!=null && raw.hasVegetation();
    }

    private static boolean connected(Input in, int x, int z) {
        return handedOff(in,new PredictionTileKey(in.residents().dimension(),x,z,2))
                || handedOff(in,new PredictionTileKey(in.residents().dimension(),x>>1,z>>1,3));
    }

    private static List<PredictionTileKey> visibleParents(Input in, Previews previews) {
        if (!in.coverageEstablished() || in.view()==null || in.farRadius()==0
                || !in.layout().trees() || in.layout().levelCount()<=3) return List.of();
        long now=System.nanoTime();
        var oldest=new HashMap<PredictionTileKey,Long>();
        for (var demand : List.of(in.targets(),in.surfaces(),in.ordinary())) for (var k : demand) {
            if (k.lod()<0 || k.lod()>3 || in.band(k)!=PredictionWorkView.VISIBLE) continue;
            int shift=3-k.lod();
            var parent = shift==0 ? k : new PredictionTileKey(k.dimension(),k.tileX()>>shift,k.tileZ()>>shift,3);
            // Every target has a planning age. Only a native request makes its parent more urgent.
            long since=in.rendererDemand().getOrDefault(detail(k),now);
            oldest.merge(parent,since,Math::min);
        }
        var gaps=new ArrayList<Gap>();
        for (var entry : oldest.entrySet()) {
            var k=entry.getKey();
            double distance=PredictionWorkOrder.distanceSquared(k,in.layout(),in.x(),in.z());
            int extent = Math.min(2048,in.layout().maxDistanceBlocks());
            if (distance>extent*extent
                    || in.residents().voxyOwned().contains(k)
                    || PredictionWorkOrder.scoped(k,in.layout(),in.focus())
                    || in.range()!=null && !in.range().allows(k.tileX()*512,k.tileZ()*512,512)) continue;
            var tile=in.residents().tiles().get(k);
            var raw=tile==null ? null : tile.data().voxyTile;
            if (tile!=null && (tile.scopeOnly() || raw==null || !raw.approximateDecorations()
                    && (raw.surfaceComplete() || raw.hasVegetation()))) continue;
            // A coarse preview (even template-only complete) or a retained
            // dirty display can still cover a missing, independently requested grid.
            boolean childOnly=tile!=null && (raw.approximateDecorations() || in.dirty().contains(k));
            if (tile==null && in.dirty().contains(k)) continue;
            // A near parent edge or an already refined grid can rule out a
            // parent template, but its far-side child may still lack terrain.
            boolean parentPreview=(tile==null || tile.data().provisional==null && !raw.approximateDecorations())
                    && (!in.dirty().contains(k) || tile.spacingBlocks()>16)
                    && distance>PredictionFarPolicy.DIRECT_BLOCKS*PredictionFarPolicy.DIRECT_BLOCKS
                    && (tile==null || PredictionFarPolicy.preview(raw,in.x(),in.z(),in.farRadius(),false));
            int missing=0, edges=0, area=0;
            for (int i=0;i<4;i++) {
                var part=child(k,i);
                double dx=part.tileX()*256D+128-in.x(), dz=part.tileZ()*256D+128-in.z();
                if (dx*dx+dz*dz<512*512 || in.band(part)!=PredictionWorkView.VISIBLE || covered(in,part)) continue;
                missing++;
                int adjacent=0;
                if (connected(in,part.tileX()+((i&1)==0?-1:1),part.tileZ())) adjacent++;
                if (connected(in,part.tileX(),part.tileZ()+((i&2)==0?-1:1))) adjacent++;
                edges+=adjacent;
                int open=0;
                for (int j=0; j<4; j++) {
                    var quadrant=child(part,j);
                    if (in.band(quadrant)==PredictionWorkView.VISIBLE && !covered(in,quadrant)) open++;
                }
                area+=open;
                if (open>0 && (tile!=null || in.targets().contains(part))
                        && (!childOnly || in.targets().contains(part) || in.ordinary().contains(part))
                        && !in.residents().tiles().containsKey(part)
                        && !in.dirty().contains(part) && !PredictionWorkOrder.scoped(part,in.layout(),in.focus())
                        && (in.range()==null || in.range().allows(part.tileX()*256,part.tileZ()*256,256)))
                    previews.grids.add(new Previews.GridGap(part,open,adjacent));
            }
            if (area>0 && tile==null && in.band(k)==PredictionWorkView.VISIBLE)
                previews.grids.add(new Previews.GridGap(k,area,edges));
            if (!parentPreview) continue;
            if (tile!=null && !in.dirty().contains(k)) {
                long since=tile.generatedAtNanos();
                Long requested=in.rendererDemand().get(detail(k));
                if (requested!=null) since=Math.max(since,requested);
                previews.mediumGaps.put(k,new Previews.MediumGap(missing,edges,since));
            }
            if (missing==0 || distance<512*512 && missing<2) continue;
            double size=PredictionScreenDetail.projected(in.view(),k,in.layout(),in.x(),in.y(),in.z(),
                    in.pixels(),in.minY(),in.maxY());
            double age=Math.clamp((now-entry.getValue())/60e9,0.,2.);
            gaps.add(new Gap(k,size*size*(missing/4.)*(1+age)));
        }
        gaps.sort(Comparator.comparingDouble(Gap::score).reversed()
                .thenComparingInt(Gap::x).thenComparingInt(Gap::z));
        return gaps.stream().limit(3).map(Gap::key).toList();
    }

    static Result build(Input input) {
        var terrain = new ArrayList<Ranked>();
        var plants = PredictionSurfaceQueue.<PredictionTileKey>preparing();
        var previews = new Previews(null);
        previews.parents=visibleParents(input,previews);
        var promotions = new ArrayList<PredictionTileKey>();
        long now=System.nanoTime();
        // Walk the shared snapshots directly. Older resident previews can enter the exact band
        // even after the native renderer stopped requesting their LOD.
        var groups = List.of(input.targets(), input.surfaces(), input.refinable(), input.ordinary());
        for (int group=0; group<groups.size(); group++) for (var key : groups.get(group)) {
            if (group>0 && input.targets().contains(key) || group>1 && input.surfaces().contains(key)
                    || group>2 && input.refinable().contains(key)) continue;
            if (key.lod()<0 || key.lod()>=input.layout().levelCount()) continue;
            var tile=input.residents().tiles().get(key);
            boolean dirty=input.dirty().contains(key), detail=group==0;
            var raw=tile==null ? null : tile.data().voxyTile;
            // Protect all visible holes, including those outside the admission scan window.
            if (tile==null && !previews.grids.isEmpty() && (detail || group==3)
                    && input.band(key)==PredictionWorkView.VISIBLE
                    && !PredictionTileResidencyPolicy.coveredByAncestor(input.residents().tiles().keySet(),input.layout(),key))
                previews.uncovered.add(key);
            boolean previewOnly = input.preload().covers(key, input.layout());
            boolean pending = input.pending().contains(key);
            var look = tile == null || !detail || previewOnly ? null : tile.data().provisional;
            if (look != null) look.wanted(PredictionWorkOrder.scoped(key,input.layout(),input.focus()), input.band(key), input.x(), input.z());
            boolean allowed=!previewOnly && raw!=null && tile.data().provisional==null
                    && (input.range()==null || input.range().allows(raw.baseX(),raw.baseZ(),raw.span()));
            boolean small = key.lod() <= 2 && allowed && !dirty && !tile.scopeOnly()
                    && input.coverageEstablished() && input.view() != null
                    && !raw.surfaceComplete() && !raw.approximateDecorations();
            if (small && pending) previews.small.keep(input,key);
            // Coverage-only leaves can lend one first preview, never extra
            // promotion, completion or refinement work to the ordinary lanes.
            if (group==3) {
                if (allowed && !dirty && !tile.scopeOnly() && !pending
                        && input.coverageEstablished() && input.view()!=null && input.layout().trees()
                        && !PredictionWorkOrder.scoped(key,input.layout(),input.focus())
                        && PredictionFarPolicy.preview(raw,input.x(),input.z(),input.farRadius(),false)) {
                    int band=input.band(key);
                    double distance=PredictionWorkOrder.distanceSquared(key,input.layout(),input.x(),input.z());
                    int ring=PredictionFarPolicy.firstRing(raw,band,distance,previews.parents.contains(key));
                    if(ring!=0)previews.insert(key,ring,new PredictionSurfaceQueue.Priority(band,distance));
                    if (small && ring != 0) previews.small.offer(input,key,distance,true,false);
                }
                continue;
            }
            if ((pending || dirty && !detail) && (raw == null || !raw.approximateDecorations())) continue;
            boolean outside=allowed && (input.farRadius()==PredictionFarPolicy.TEMPLATES_ONLY || input.farRadius()>0 && input.layout().maxDistanceBlocks()>input.farRadius()
                    && PredictionFarPolicy.outside(input.x(),input.z(),raw.baseX(),raw.baseZ(),raw.span(),input.farRadius()));
            boolean promote=allowed && !outside && raw.approximateDecorations()
                    && PredictionWorkOrder.surfaceTile(key,input.layout());
            boolean farDemand=outside && tile.spacingBlocks()<=16 && (!raw.surfaceComplete() || raw.needsDecorationRefinement());
            boolean ready = allowed && input.surfaceReady().contains(key);
            if (promote && ready) promotions.add(key);
            if (pending) continue;
            boolean checkSurface = allowed && !dirty && (promote || !ready) && tile.data().structuresDue();
            if (!detail && !checkSurface) continue;
            boolean needsFinerGrid = tile == null || tile.cellAxis() < (previewOnly
                    ? PredictionNearPreload.AXIS : input.layout().cellAxis(key.lod()));
            boolean checkTerrain = detail && !needsFinerGrid && !dirty && !previewOnly;
            boolean refining = (checkTerrain || checkSurface) && PredictionProvisionalTerrain.unfinished(tile, now);
            boolean needsTerrain = detail && (needsFinerGrid || dirty || !previewOnly && refining);
            if (!needsTerrain && !checkSurface) continue;
            boolean scoped=input.focus()!=null && PredictionWorkOrder.scoped(key,input.layout(),input.focus());
            boolean farPreview=checkSurface && input.layout().trees() && PredictionFarPolicy.preview(raw,
                    input.x(),input.z(),input.farRadius(),scoped);
            boolean needsSurface=checkSurface && (!refining || farPreview)
                    // The exact-placement footprint limit does not apply to coarse templates.
                    && (promote || farDemand || farPreview || input.surfaces().contains(key) || detail && PredictionWorkOrder.surfaceEligible(key,
                        input.layout(),input.view(),input.focus(),input.x(),input.y(),input.z(),
                        input.surfaceRadius(),input.pixels(),input.minY(),input.maxY()));
            Long nativeRequest = needsTerrain && !input.rendererDemand().isEmpty() ? input.rendererDemand().get(detail(key)) : null;
            if (needsTerrain && nativeRequest == null && !dirty && !scoped && !previewOnly && !promote
                    && !input.surfaces().contains(key) && (!allowed || ready || farPreview)
                    && PredictionVisualQuality.stillSatisfied(tile,input.view(),input.layout(),input.minY(),input.maxY(),
                            input.pixels(),input.x(),input.z(),input.preload())) needsTerrain = false;
            if (!needsTerrain && !needsSurface) continue;
            int band=input.band(key);
            double distance=PredictionWorkOrder.distanceSquared(key,input.layout(),input.x(),input.z());
            if (small && !scoped && band == PredictionWorkView.VISIBLE) {
                if (needsSurface) previews.small.offer(input,key,distance,farPreview,false);
                else if (needsTerrain && refining)
                    previews.small.offer(input,key,distance,false,true);
            }
            if (needsTerrain) {
                boolean nearby = PredictionWorkOrder.nearbyVisibleDetail(key, input.layout(), distance, band);
                int priority = PredictionWorkOrder.coveragePriority(distance, tile == null ? 0 : tile.cellAxis(),
                        false, 0, nearby, input.coverageEstablished() || key.dimension().equals(net.minecraft.world.level.Level.END));
                boolean visibleDetail = visibleDetailTurn(key, band);
                // Preload admission uses a smaller grid; the renderer still needs the full layout grid.
                boolean grid = visibleDetail && (previewOnly
                        ? tile == null || tile.cellAxis() < input.layout().cellAxis(key.lod()) : needsFinerGrid);
                Long requested = band <= PredictionWorkView.BUFFER ? nativeRequest : null;
                // Keep covered peripheral guesses in the ordinary queue for eventual completion.
                // Never displace first coverage, repairs, or renderer/ancestor demand from reserved turns.
                boolean reserved = visibleDetail && (tile == null || dirty || nearby || scoped || previewOnly
                        || requested != null
                        || !input.coverageEstablished() || input.view() == null || !input.view().hasProjection()
                        || input.view().refinementFocus(key, input.layout(), input.minY(), input.maxY())
                        || tile.cellAxis() < PredictionScreenDetail.targetAxis(input.view().projectedSize(key,
                                input.layout(), input.minY(), input.maxY(), input.pixels()), input.layout()));
                terrain.add(new Ranked(key, band, priority, distance, nearby, reserved, grid,
                        reserved ? (int) (Math.sqrt(distance) / 128) : 0, requested));
            }
            if(needsSurface && band<=PredictionWorkView.BUFFER) {
                boolean completion=farDemand && raw.approximateDecorations() && !raw.surfaceComplete() && !raw.needsDecorationRefinement();
                plants.insert(key,new PredictionSurfaceQueue.Priority(band*2+(completion?1:0),scoped ? distance
                        : PredictionFarPolicy.surfaceDistance(distance,raw,input.farRadius())));
                if (farPreview) {
                    int ring = PredictionFarPolicy.firstRing(raw, band, distance, previews.parents.contains(key));
                    if (detail || ring != 0 && input.coverageEstablished() && input.view() != null
                            && (input.ordinary().contains(key) || input.surfaces().contains(key)))
                        previews.insert(key, ring, new PredictionSurfaceQueue.Priority(band, distance));
                }
            }
        }
        previews.small.finish(input);
        terrain.sort(TERRAIN_ORDER);
        var ordered = new ArrayDeque<PredictionTileKey>(terrain.size());
        var details = new ArrayList<Ranked>();
        // Keep original native request times across replans. Check the age at admission
        // so a stationary view needs no timer or fresh sort to become eligible.
        var turns = new ArrayList<RendererTurn>();
        for (var candidate : terrain) {
            var key = candidate.key();
            ordered.addLast(key);
            if (candidate.reserved()) details.add(candidate);
            if (candidate.band() > PredictionWorkView.BUFFER || candidate.nearby()) continue;
            Long since = candidate.requested();
            // Age is a tie breaker for useful work, not evidence of visual demand.
            // A covered peripheral guess must not take a reserved turn just by waiting.
            if (since == null && candidate.band() == PredictionWorkView.VISIBLE
                    && (key.lod() > MAX_DETAIL_LOD || candidate.reserved() && middleTurn(key, candidate.distance())))
                since = input.parentSince().get(key);
            if (since != null) turns.add(new RendererTurn(key, since));
        }
        turns.sort(Comparator.comparingLong(RendererTurn::since));
        // Reserve a turn for visible fine terrain even if the renderer is
        // still drawing an ancestor and has not requested this exact tile.
        details.sort(DETAIL_ORDER);
        var nearbyRenderer = new ArrayDeque<PredictionTileKey>(details.size());
        // Stable LOD buckets retain detail order within each level without another sort.
        var grids = new ArrayList<List<PredictionTileKey>>(MAX_DETAIL_LOD + 1);
        for (int lod = 0; lod <= MAX_DETAIL_LOD; lod++) grids.add(new ArrayList<>());
        for (var candidate : details) {
            nearbyRenderer.addLast(candidate.key());
            if (candidate.grid()) grids.get(candidate.key().lod()).add(candidate.key());
        }
        var gridQueue = new ArrayDeque<PredictionTileKey>(details.size());
        for (var level : grids) gridQueue.addAll(level);
        // Bounded turns consume these queues, not an extra pool. Rebuild order from the
        // last terrain publication so frequent replans cannot keep returning the same head.
        var expansion = new ArrayList<PredictionTileKey>();
        var material = new ArrayList<PredictionTileKey>();
        for (var candidate : details) {
            var key = candidate.key();
            if (candidate.grid()) {
                if (candidate.distance() > (double) PredictionWorkOrder.SCOPED_RADIUS_BLOCKS
                        * PredictionWorkOrder.SCOPED_RADIUS_BLOCKS) expansion.add(key);
            } else if (!input.dirty().contains(key) && !input.preload().covers(key,input.layout())
                    && (candidate.nearby() || candidate.requested() != null)) material.add(key);
        }
        Comparator<PredictionTileKey> oldest = Comparator.comparingLong(k -> input.terrainPublished().getOrDefault(
                k, input.parentSince().getOrDefault(k, Long.MAX_VALUE)));
        expansion.sort(oldest);
        material.sort(oldest);
        return new Result(input, ordered, plants, previews, promotions, nearbyRenderer, gridQueue,
                List.copyOf(turns), new ArrayDeque<>(expansion), new ArrayDeque<>(material));
    }

    static boolean middleTurn(PredictionTileKey key, double distanceSquared) {
        return key.lod() <= MAX_DETAIL_LOD && distanceSquared <= PredictionWorkOrder.LOCAL_COVERAGE_SQUARED;
    }

    static boolean visibleDetailTurn(PredictionTileKey key, int band) {
        return key.lod() <= MAX_DETAIL_LOD && band == PredictionWorkView.VISIBLE;
    }

    static PredictionVoxySource.Detail detail(PredictionTileKey key) {
        return new PredictionVoxySource.Detail(key.tileX(), key.tileZ(), key.lod());
    }
}
