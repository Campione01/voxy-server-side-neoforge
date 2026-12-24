package dev.xantha.vss.client.prediction;

import dev.xantha.vss.config.VSSClientConfig;

/** One horizontal placement window; terrain and persisted world identities are independent of it. */
record PredictionDecorationRange(boolean enabled, int radius, int centerX, int centerZ) {
    private static final ThreadLocal<PredictionDecorationRange> ACTIVE = new ThreadLocal<>();
    static PredictionDecorationRange current() { return ACTIVE.get(); }

    static PredictionDecorationRange at(double x, double z) {
        var config = VSSClientConfig.CONFIG;
        int distance = config.predictionDecorationDistanceChunks == 0 ? config.predictionDistanceBlocks
                : config.predictionDecorationDistanceChunks * 16;
        return new PredictionDecorationRange(config.predictionDecorations, Math.min(distance, config.predictionDistanceBlocks),
                config.predictionDecorations ? Math.floorDiv((int)Math.floor(x), 16) * 16 + 8 : 0,
                config.predictionDecorations ? Math.floorDiv((int)Math.floor(z), 16) * 16 + 8 : 0);
    }

    boolean allows(int x, int z, int span) { return intersects(x, z, span, 0); }
    boolean covers(PredictionDecorationRange other) {
        return enabled && (!other.enabled || Math.hypot((double)centerX - other.centerX, (double)centerZ - other.centerZ)
                + other.radius <= radius);
    }
    boolean contains(int x, int z, int span) {
        double dx = Math.max(Math.abs((double)x - centerX), Math.abs((double)x + span - centerX));
        double dz = Math.max(Math.abs((double)z - centerZ), Math.abs((double)z + span - centerZ));
        return enabled && dx * dx + dz * dz <= (double)radius * radius;
    }
    private boolean intersects(int x, int z, int span, int margin) {
        double dx = Math.max(0, Math.max((double)x - centerX, (double)centerX - x - span));
        double dz = Math.max(0, Math.max((double)z - centerZ, (double)centerZ - z - span));
        double reach = (double)radius + margin;
        return enabled && dx * dx + dz * dz <= reach * reach;
    }

    /** A one-chunk halo retains features rooted just beyond the boundary, such as tree canopies. */
    static boolean placementChunk(int chunkX, int chunkZ) {
        var range = ACTIVE.get();
        return range == null || range.intersects(chunkX * 16, chunkZ * 16, 16, 16);
    }
    static boolean placementPoint(int x, int z) {
        var range = ACTIVE.get();
        return range == null || range.intersects(x, z, 1, 16);
    }
    static boolean partial(PredictionVoxySource.Tile tile) {
        var range = ACTIVE.get();
        return range != null && !range.contains(tile.baseX(), tile.baseZ(), tile.span());
    }

    Scope enter() {
        var previous = ACTIVE.get();
        ACTIVE.set(this);
        return new Scope(previous);
    }
    static final class Scope implements AutoCloseable {
        private final PredictionDecorationRange previous;
        Scope(PredictionDecorationRange previous) { this.previous = previous; }
        @Override public void close() { if (previous == null) ACTIVE.remove(); else ACTIVE.set(previous); }
    }

    private boolean includes(PredictionVoxySource.Tile tile, PredictionVoxyBoxes boxes, int i) {
        double x = (double)centerX - tile.baseX(), z = (double)centerZ - tile.baseZ();
        double dx = Math.max(0, Math.max(boxes.coordinate(i, 0) - x, x - boxes.coordinate(i, 3)));
        double dz = Math.max(0, Math.max(boxes.coordinate(i, 2) - z, z - boxes.coordinate(i, 5)));
        return dx * dx + dz * dz <= (double)radius * radius;
    }

    private PredictionVoxyBoxes clipLevel(PredictionVoxySource.Tile tile, PredictionVoxyBoxes source, int[] bounds) {
        var kept = new PredictionVoxyBoxes.Builder();
        for (int i = 0; i < source.size(); i++) {
            if (!includes(tile, source, i)) continue;
            kept.addRange(source, i, i + 1);
            bounds[0] = Math.min(bounds[0], source.coordinate(i, 1));
            bounds[1] = Math.max(bounds[1], source.coordinate(i, 4));
        }
        return kept.build();
    }

    /** Project only the display layer. Keep original snapshots intact for warm reactivation. */
    PredictionVoxySource.Tile display(PredictionVoxySource.Tile tile) {
        if (contains(tile.baseX(), tile.baseZ(), tile.span())) return tile;
        boolean outside = !allows(tile.baseX(), tile.baseZ(), tile.span());
        var boxes = new PredictionVoxyBoxes.Builder();
        int cities = 0, templates = 0;
        PredictionFarProjection.Levels levels = null;
        if (!outside) {
            var main = tile.boxes();
            for (int i = 0; i < main.size(); i++) {
                if (!includes(tile, main, i)) continue;
                boxes.addRange(main, i, i + 1);
                if (i < tile.cityFeatures()) cities++;
                else if (tile.template(i)) templates++;
            }
            // Each mesh step has its own occupancy votes. Even an empty reduction
            // must suppress the fine templates. The slope still uses the full grid.
            var raw = tile.levels();
            if (raw != null) {
                int[] bounds = {Integer.MAX_VALUE, Integer.MIN_VALUE};
                var eight = clipLevel(tile, raw.eight(), bounds);
                var sixteen = clipLevel(tile, raw.sixteen(), bounds);
                levels = new PredictionFarProjection.Levels(eight, sixteen, bounds[0], bounds[1], raw.surface());
            }
        }
        var kept = boxes.build();
        var columns = PredictionSnowCover.afterClip(tile, kept, cities + templates);
        return new PredictionVoxySource.Tile(tile.key(), tile.baseX(), tile.baseZ(), tile.span(), tile.axis(), tile.step(),
                columns, kept, tile.terrainBytes(), outside || tile.surfaceComplete(), cities,
                null, !outside && tile.approximateDecorations(), tile.decorationStep(), templates, levels, tile.snowLayers());
    }
}
