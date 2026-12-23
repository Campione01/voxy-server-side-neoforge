package dev.xantha.vss.client.prediction;

/** Whole-footprint distance test. The promotion band starts exact work before the inner boundary. */
final class PredictionFarPolicy {
    // Distinct from zero (templates disabled). Shared with asynchronous work snapshots.
    static final int TEMPLATES_ONLY = -1;
    static final int PROMOTION_BLOCKS=256;
    static final int DIRECT_BLOCKS=24*16;
    private static final int COVERAGE_LEAD=12*16;
    // Wide parents this close fill most of the view. Full grids wait for the terrain of all of them,
    // and for the first plants of those that firstRing puts in ring 1.
    static final int FIRST_RING_BLOCKS=1024;
    // Ring 1 begins here for a tile of 512 blocks. Finer levels bring the first plants of nearer ones.
    static final int FIRST_RING_INNER_BLOCKS=512;
    // When full grids need not wait for that ring, the level 3 tiles this close get theirs before any wider tile does.
    // One takes seconds, where a level 4 grid takes about a minute.
    static final int STAND_IN_BLOCKS=2048;

    static boolean preview(PredictionVoxySource.Tile tile,double cameraX,double cameraZ,int exactRadius,boolean scoped) {
        // Terrain may still be on its first 8x8 grid. Only LODs with a final step <=16 get templates.
        if(exactRadius==0 || tile==null || tile.span()>1024 || tile.step()>128) return false;
        double distance=distanceSquared(cameraX,cameraZ,tile.baseX(),tile.baseZ(),tile.span());
        if(exactRadius==TEMPLATES_ONLY || outside(distance,exactRadius)) return !tile.approximateDecorations()
                ? !tile.surfaceComplete() : tile.needsDecorationRefinement();
        // Restoring a fine grid can retain a much coarser template layer.
        // Reproject once on the final L2 grid while exact placement catches up.
        if (!scoped && distance > DIRECT_BLOCKS * DIRECT_BLOCKS && tile.key().lod() == 2
                && tile.step() == 4 && tile.decorationStep() > 16
                && tile.needsDecorationRefinement() && !tile.surfaceComplete()) return true;
        // Wide parents may be the only visible surface during bootstrap.
        // Admit their resident-column pass, not a full parent-wide world
        // sampler pass once the terrain reaches completion resolution.
        boolean residentPreview = tile.step() > 16;
        // The nearest centre of the initial 8x8 parent grid may already be
        // outside the direct band. Keep that half-cell allowance when the
        // resident grid refines before admission. Exact work still uses the edge.
        double direct = DIRECT_BLOCKS;
        if (tile.span() == 1024 && residentPreview)
            direct -= tile.span() * .5 / PredictionWorkOrder.initialCellAxis(tile.key().lod());
        return !scoped && distance>direct*direct
                && (tile.span() <= PredictionWorkOrder.MAX_SURFACE_TILE_BLOCKS || residentPreview)
                && !tile.surfaceComplete() && !tile.approximateDecorations() && !tile.hasVegetation();
    }

    // One loan buys a single 512 footprint. Only committed regions advance
    // the streak; retries and queue replacement must not consume a turn.
    static final int LARGE_BURST = 2;
    static final int MEDIUM_AREA = 512 * 512;

    // Zero keeps ordinary near-first ordering, including refinements and buffered demand.
    static int firstRing(PredictionVoxySource.Tile tile, int band, double distance) {
        return firstRing(tile, band, distance, false);
    }

    static int firstRing(PredictionVoxySource.Tile tile, int band, double distance, boolean visibleFarGap) {
        if (band != PredictionWorkView.VISIBLE || tile == null || tile.surfaceComplete()
                || tile.approximateDecorations() || tile.hasVegetation()) return 0;
        if (distance >= 2048*2048) return 3;
        if (distance >= FIRST_RING_BLOCKS*FIRST_RING_BLOCKS) return 2;
        // The wide parent is also the first cover for its far-side children.
        if (visibleFarGap && tile.span() == 512 && distance > DIRECT_BLOCKS * DIRECT_BLOCKS) return 1;
        return distance >= FIRST_RING_INNER_BLOCKS*FIRST_RING_INNER_BLOCKS || tile.span() == 1024 ? 1 : 0;
    }

    static double surfaceDistance(double distanceSquared,PredictionVoxySource.Tile tile,int exactRadius) {
        if(tile==null || !tile.approximateDecorations() || !tile.hasVegetation() || exactRadius<=0
                || distanceSquared<=DIRECT_BLOCKS*DIRECT_BLOCKS || outside(distanceSquared,exactRadius)) return distanceSquared;
        double delayed=Math.sqrt(distanceSquared)+COVERAGE_LEAD;
        return delayed*delayed;
    }

    static boolean outside(double cameraX,double cameraZ,int x,int z,int span,int exactRadius) {
        return outside(distanceSquared(cameraX,cameraZ,x,z,span),exactRadius);
    }
    private static boolean outside(double distanceSquared,int exactRadius) {
        double radius=(double)exactRadius+PROMOTION_BLOCKS;
        return distanceSquared>radius*radius;
    }
    private static double distanceSquared(double cameraX,double cameraZ,int x,int z,int span) {
        double dx=Math.max(Math.max(x-cameraX,cameraX-((double)x+span)),0);
        double dz=Math.max(Math.max(z-cameraZ,cameraZ-((double)z+span)),0);
        return dx*dx+dz*dz;
    }
    /**
     * Rotate visible first displays by footprint. One 1024 parent costs the
     * area of four 512 or sixteen 256 tiles. Keep distinct ring cursors so
     * a stream of small jobs cannot reset the destination of the next parent.
     * All state belongs to the admitting manager, never the planning worker.
     */
    static final class PreviewRotation {
        static final int SIZES = 3;
        private final long[] charged = new long[SIZES];
        private final int[] cursor = new int[SIZES];
        private int servedRings;

        static int size(int lod) { return lod <= 2 ? 0 : lod == 3 ? 1 : 2; }

        // Bucket zero is reserved for ordinary (non-ring) hints.
        static int bucket(int ring, int size) { return 1 + (ring - 1) * SIZES + size; }

        int choose(int available, int start) {
            if (available == 0) return 0;
            // Give each new ring a first cover before comparing accumulated costs.
            for (int i = 0; i < 3; i++) {
                int ring = 1 + (start - 1 + i) % 3;
                if ((servedRings & (1 << ring)) != 0) continue;
                for (int s = SIZES - 1; s >= 0; s--) {
                    int b = bucket(ring, s);
                    if ((available & (1 << b)) != 0) return b;
                }
            }
            int best = 0;
            long least = Long.MAX_VALUE;
            for (int s = 0; s < SIZES; s++) {
                if (charged[s] >= least) continue;
                int first = cursor[s] == 0 ? start : cursor[s];
                for (int i = 0; i < 3; i++) {
                    int b = bucket(1 + (first - 1 + i) % 3, s);
                    if ((available & (1 << b)) != 0) {
                        best = b;
                        least = charged[s];
                        break;
                    }
                }
            }
            return best;
        }

        void admitted(int lod, int ring) {
            int span = VssLodLayout.BASE_TILE_BLOCKS << lod;
            charge(lod, ring, span * span);
            published(ring);
        }

        void charge(int lod, int ring, int area) {
            if (ring == 0 || area <= 0) return;
            int size = size(lod);
            charged[size] += area;
            // No class can bank more than one wide tile while absent.
            long floor = charged[size] - 1024L * 1024;
            for (int i = 0; i < SIZES; i++) charged[i] = Math.max(floor, charged[i]);
            cursor[size] = ring % 3 + 1;
        }

        void published(int ring) {
            if (ring != 0) servedRings |= 1 << ring;
        }
    }

    private PredictionFarPolicy() { }
}
