package dev.xantha.vss.client.prediction;

/** Whole-footprint distance test. The promotion band starts exact work before the inner boundary. */
final class PredictionFarPolicy {
    static final int PROMOTION_BLOCKS=256;
    static final int DIRECT_BLOCKS=24*16;
    private static final int COVERAGE_LEAD=12*16;

    static boolean preview(PredictionVoxySource.Tile tile,double cameraX,double cameraZ,int exactRadius,boolean scoped) {
        // Terrain may still be on its first 8x8 grid. Only LODs with a final step <=16 get templates.
        if(exactRadius<=0 || tile==null || tile.span()>1024 || tile.step()>128) return false;
        double distance=distanceSquared(cameraX,cameraZ,tile.baseX(),tile.baseZ(),tile.span());
        if(outside(distance,exactRadius)) return !tile.approximateDecorations()
                ? !tile.surfaceComplete() : tile.needsDecorationRefinement();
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

    // Zero keeps ordinary near-first ordering, including refinements and buffered demand.
    static int firstRing(PredictionVoxySource.Tile tile, int band, double distance) {
        if (band != PredictionWorkView.VISIBLE || tile == null || tile.surfaceComplete()
                || tile.approximateDecorations() || tile.hasVegetation()) return 0;
        if (distance >= 2048*2048) return 3;
        if (distance >= 1024*1024) return 2;
        // The wide parent is also the first cover for its far-side children.
        return distance >= 512*512 || tile.span() == 1024 ? 1 : 0;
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
    private PredictionFarPolicy() { }
}
