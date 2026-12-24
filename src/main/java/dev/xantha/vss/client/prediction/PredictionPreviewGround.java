package dev.xantha.vss.client.prediction;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Temporary support for template scattering. Never shared with exact placement or other terrain revisions. */
final class PredictionPreviewGround {
    private final PredictionVoxySource.Tile tile;
    private final Map<String,Integer> biomes = new HashMap<>();
    private final ClientColumnSample[] samples;
    private final Surface surface;
    private final ClientColumnSample[] anchors;
    private final ClientTerrainSampler resident;
    private final java.util.function.BooleanSupplier current;
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ClientColumnSample[]> chunks;
    private static final ClientColumnSample[] MISSING = new ClientColumnSample[0];
    // A source chunk can contribute to more than one page. Once placement has
    // read a tile-local answer its dependent pages must stay in this session.
    private boolean tileDependent;

    boolean residentOnly() { return resident != null; }
    boolean tileDependent() { return tileDependent; }
    boolean interpolated(int x, int z, ClientColumnSample s) {
        return resident == null || samples[index(x,z)] == s;
    }

    PredictionPreviewGround(PredictionVoxySource.Tile tile, List<String> names) {
        this(tile, names, null);
    }

    PredictionPreviewGround(PredictionVoxySource.Tile tile, List<String> names, ClientColumnSample[] grid) {
        this(tile, names, grid, null, null);
    }

    PredictionPreviewGround(PredictionVoxySource.Tile tile, List<String> names, ClientColumnSample[] grid,
                            ClientTerrainSampler resident, java.util.function.BooleanSupplier current) {
        this.resident = resident;
        this.current = current;
        chunks = resident == null ? null : new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        this.tile = tile;
        surface = grid != null && grid.length == (tile.axis() + 1) * (tile.axis() + 1)
                ? new Surface(tile, grid) : null;
        anchors = surface == null ? null : grid;
        for (int i=0; i<names.size(); i++) biomes.putIfAbsent(names.get(i), i);
        samples = new ClientColumnSample[tile.columns().length];
    }

    Surface surface() { return surface; }

    // The manager retains a one-sample positive margin. Fit the preview's
    // dry cap and tree roots to the same slope. Never interpolate materials.
    static final class Surface {
        /** From {@link #anchor}: this column stays where it is. */
        static final int UNMOVED = Integer.MIN_VALUE;
        private final int step, stride;
        private final int[] heights;

        Surface(PredictionVoxySource.Tile tile, ClientColumnSample[] grid) {
            this(tile.axis(), tile.step(), grid);
        }

        Surface(int axis, int step, ClientColumnSample[] grid) {
            this.step = step;
            stride = axis + 1;
            heights = new int[grid.length];
            for (int i = 0; i < grid.length; i++) heights[i] = height(grid[i]);
        }

        private static int height(ClientColumnSample s) {
            return s != null && s.hasSurface() && !s.hasFluid() && !s.cityGround() && !s.captured()
                    ? s.surfaceY() : Integer.MIN_VALUE;
        }

        // A retained slope can come from earlier heights than the samples it is saved with.
        boolean derivedFrom(int axis, int step, ClientColumnSample[] grid) {
            if (this.step != step || stride != axis + 1 || grid == null || grid.length != heights.length) return false;
            for (int i = 0; i < grid.length; i++) if (heights[i] != height(grid[i])) return false;
            return true;
        }

        int offset(int dx, int dz, int base) {
            int i = dz / step * stride + dx / step;
            int a = heights[i], b = heights[i+1], c = heights[i+stride], d = heights[i+stride+1];
            if (a != base || b == Integer.MIN_VALUE || c == Integer.MIN_VALUE || d == Integer.MIN_VALUE) return 0;
            int u = dx % step, v = dz % step;
            int north = (step - u) * a + u * b;
            int south = (step - u) * c + u * d;
            return Math.floorDiv(north * (step - v) + south * v, step * step) - a;
        }

        /** The slope at a block of this tile, not rounded; NaN where a corner of its cell has no dry ground. */
        double height(int dx, int dz) {
            int i = dz / step * stride + dx / step;
            int a = heights[i], b = heights[i+1], c = heights[i+stride], d = heights[i+stride+1];
            if (a == Integer.MIN_VALUE || b == Integer.MIN_VALUE || c == Integer.MIN_VALUE || d == Integer.MIN_VALUE) return Double.NaN;
            double u = (double) (dx % step) / step, v = (double) (dz % step) / step;
            return (a * (1 - u) + b * u) * (1 - v) + (c * (1 - u) + d * u) * v;
        }

        int displayOffset(PredictionVoxySource.Tile tile, PredictionVoxySource.Column column, int x, int z) {
            int base = anchor(tile, column);
            return base == UNMOVED ? 0 : offset(x - tile.baseX(), z - tile.baseZ(), base);
        }

        /** The base that {@link #offset} needs for every block of this column. */
        int anchor(PredictionVoxySource.Tile tile, PredictionVoxySource.Column column) {
            var runs = column.runs();
            int count = runs.size();
            if (tile.step() != step || count == 0) return UNMOVED;
            int end = runs.getFirst().bottom();
            for (int i = 0; i < count; i++) {
                var run = runs.get(i);
                if (run.bottom() != end || !run.state().getFluidState().isEmpty() || run.state().isAir()) return UNMOVED;
                end = run.top();
            }
            var cap = runs.getLast();
            return cap.state().is(net.minecraft.world.level.block.Blocks.SNOW) ? cap.bottom() : cap.top();
        }

        // Interpolated heights cannot exceed their four corners. Include
        // the retained positive margin and the possible one-block snow cap.
        int upperBound(int tileStep, int unshifted) {
            if (step != tileStep) return unshifted;
            int top = unshifted;
            for (int h : heights) if (h != Integer.MIN_VALUE) top = Math.max(top, h + 1);
            return top;
        }

        long bytes() { return 48L + 4L * heights.length; }
        @Override public boolean equals(Object other) {
            return other instanceof Surface s && step == s.step && java.util.Arrays.equals(heights, s.heights);
        }
        @Override public int hashCode() { return 31 * step + java.util.Arrays.hashCode(heights); }
    }

    int anchorY(int x, int z, int fallback) {
        if (surface == null) return fallback;
        int dx = Math.clamp(x - tile.baseX(), 0, tile.span() - 1);
        int dz = Math.clamp(z - tile.baseZ(), 0, tile.span() - 1);
        return fallback + surface.offset(dx, dz, fallback);
    }

    double height(int x, int z) {
        return surface == null ? Double.NaN : surface.height(Math.clamp(x - tile.baseX(), 0, tile.span() - 1),
                Math.clamp(z - tile.baseZ(), 0, tile.span() - 1));
    }

    // Biome IDs are categorical. Pick the nearest known grid point,
    // including the positive halo, rather than shifting borders a full cell.
    int biomeAt(int x, int z, int fallback) {
        if (anchors == null) return fallback;
        int cx = Math.clamp((x - tile.baseX() + tile.step()/2) / tile.step(), 0, tile.axis());
        int cz = Math.clamp((z - tile.baseZ() + tile.step()/2) / tile.step(), 0, tile.axis());
        var sample = anchors[cz * (tile.axis() + 1) + cx];
        return sample == null || sample.biomeIndex() < 0 || sample.captured() ? fallback : sample.biomeIndex();
    }

    private int index(int x, int z) {
        // Only the canopy halo extends outside this tile. Its boxes are clipped at the tile edge.
        int cx = Math.max(0,Math.min(tile.axis()-1,(x-tile.baseX())/tile.step()));
        int cz = Math.max(0,Math.min(tile.axis()-1,(z-tile.baseZ())/tile.step()));
        return cz*tile.axis()+cx;
    }

    BlockState blockAt(int x, int y, int z) {
        // Later runs can override generic rock. Preserve explicit gaps.
        var runs = tile.columns()[index(x,z)].runs();
        for (int i=runs.size()-1; i>=0; i--) {
            var run = runs.get(i);
            if (run.bottom()<=y && y<run.top()) return run.state();
        }
        return Blocks.AIR.defaultBlockState();
    }

    // reuseSurfaceGrid reads completed, biome-resolved columns only. Its grid
    // origin excludes the leading sample margin. Never start a chunk for a root.
    private ClientColumnSample ready(int x, int z) {
        long key = (long)(x >> 4) << 32 | (z >> 4) & 0xffffffffL;
        var chunk = chunks.get(key);
        if (chunk == null) {
            chunk = new ClientColumnSample[256];
            int margin = VssLodLayout.SAMPLE_MARGIN;
            resident.reuseSurfaceGrid((x & ~15) + margin, (z & ~15) + margin, 1, 16, chunk, current);
            boolean empty = true;
            for (var column : chunk) if (column != null) { empty = false; break; }
            if (empty) chunk = MISSING;
            chunks.put(key, chunk);
        }
        return chunk == MISSING ? null : chunk[(z & 15) * 16 + (x & 15)];
    }

    ClientColumnSample sample(int x, int z) {
        if (resident != null) {
            var column = ready(x,z);
            if (column != null) return column;
            tileDependent = true;
            int dx = x - tile.baseX(), dz = z - tile.baseZ(), step = tile.step();
            if (anchors != null && dx >= 0 && dz >= 0 && dx <= tile.span() && dz <= tile.span()
                    && dx % step == 0 && dz % step == 0) {
                var local = anchors[dz / step * (tile.axis() + 1) + dx / step];
                if (local != null && local.reusableFor(false) && !local.terrainHint()) return local;
            }
        }
        int index = index(x,z);
        if (samples[index]!=null) return samples[index];
        var column = tile.columns()[index];
        int biome = biomes.getOrDefault(column.biome(),-1);
        int top = Integer.MIN_VALUE, water = Integer.MIN_VALUE, block = ClientColumnSample.NO_BLOCK;
        for (var run : column.runs()) {
            if (run.state().isAir()) continue;
            // The ice of a frozen sea is no ground to plant on: the column stays water down to its bed.
            if (!run.state().getFluidState().isEmpty() || run.state().is(Blocks.ICE) && water >= run.bottom())
                water = Math.max(water,run.top());
            else if (run.top()>=top) {
                top=run.top();
                block=BuiltInRegistries.BLOCK.getId(run.state().getBlock());
            }
        }
        int flags = top==Integer.MIN_VALUE ? ClientColumnSample.FLAG_NO_SURFACE : 0;
        return samples[index] = new ClientColumnSample(top,water,biome,block,0,0,0,0,water>top?1:0,flags,0,0,0,0,0,0,0);
    }
}
