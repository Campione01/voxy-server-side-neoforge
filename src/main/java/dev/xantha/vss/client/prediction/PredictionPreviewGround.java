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

    PredictionPreviewGround(PredictionVoxySource.Tile tile, List<String> names) {
        this(tile, names, null);
    }

    PredictionPreviewGround(PredictionVoxySource.Tile tile, List<String> names, ClientColumnSample[] grid) {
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

        int displayOffset(PredictionVoxySource.Tile tile, PredictionVoxySource.Column column, int x, int z) {
            if (tile.step() != step || column.runs().isEmpty()) return 0;
            var cap = column.runs().getLast();
            int end = column.runs().getFirst().bottom();
            for (var run : column.runs()) {
                if (run.bottom() != end || !run.state().getFluidState().isEmpty() || run.state().isAir()) return 0;
                end = run.top();
            }
            return offset(x - tile.baseX(), z - tile.baseZ(), cap.state().is(net.minecraft.world.level.block.Blocks.SNOW)
                    ? cap.bottom() : cap.top());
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

    // Biome IDs are categorical. Pick the nearest known grid point,
    // including the positive halo, rather than shifting borders a full cell.
    int biomeAt(int x, int z, int fallback) {
        if (anchors == null) return fallback;
        int cx = Math.clamp((x - tile.baseX() + tile.step()/2) / tile.step(), 0, tile.axis());
        int cz = Math.clamp((z - tile.baseZ() + tile.step()/2) / tile.step(), 0, tile.axis());
        var sample = anchors[cz * (tile.axis() + 1) + cx];
        return sample == null || sample.biomeIndex() < 0 || sample.captured() ? fallback : sample.biomeIndex();
    }

    // The interpolated height belongs to the whole cell, but the soil at
    // the north-west corner can be on the other side of a biome boundary.
    // Use only existing samples: a root may not trigger a new terrain job.
    int plantingBlock(int x, int z, ClientColumnSample ground, PredictionFarPlanting planting) {
        int original = ground.topBlockIndex(), step = tile.step();
        if (anchors == null || step <= 16 || ground.hasFluid() || !ground.hasSurface()) return original;
        int dx = x - tile.baseX(), dz = z - tile.baseZ();
        if (dx < 0 || dz < 0 || dx >= tile.span() || dz >= tile.span()) return original;
        int stride = tile.axis() + 1, at = (dz / step) * stride + dx / step;
        var origin = anchors[at];
        if (!natural(origin) || origin.topBlockIndex() != original) return original;
        int biome = origin.biomeIndex();
        if (!different(anchors[at+1],biome) && !different(anchors[at+stride],biome)
                && !different(anchors[at+stride+1],biome)) return original;
        int local = planting.biomeAt(x,z,ground);
        if (local == biome || local < 0) return original;

        int best = Integer.MAX_VALUE, block = original;
        // Equal distances prefer the northern, then western corner.
        for (int i = 1; i < 4; i++) {
            int east = i & 1, south = i >> 1;
            var candidate = anchors[at + east + south*stride];
            if (!natural(candidate) || candidate.biomeIndex() != local) continue;
            int u = dx % step - east*step, v = dz % step - south*step;
            int distance = u*u + v*v;
            if (distance < best) {
                best = distance;
                block = candidate.topBlockIndex();
            }
        }
        return block;
    }

    private static boolean natural(ClientColumnSample s) {
        return s != null && s.hasSurface() && !s.hasFluid() && !s.cityGround() && !s.captured()
                && (s.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) == 0
                && s.topBlockIndex() != ClientColumnSample.NO_BLOCK
                && BuiltInRegistries.BLOCK.byId(s.topBlockIndex()) != Blocks.SNOW;
    }

    private static boolean different(ClientColumnSample s, int biome) {
        return s != null && s.biomeIndex() != biome;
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

    ClientColumnSample sample(int x, int z) {
        int index = index(x,z);
        if (samples[index]!=null) return samples[index];
        var column = tile.columns()[index];
        int biome = biomes.getOrDefault(column.biome(),-1);
        int top = Integer.MIN_VALUE, water = Integer.MIN_VALUE, block = ClientColumnSample.NO_BLOCK;
        for (var run : column.runs()) {
            if (run.state().isAir()) continue;
            if (!run.state().getFluidState().isEmpty()) water = Math.max(water,run.top());
            else if (run.top()>=top) {
                top=run.top();
                block=BuiltInRegistries.BLOCK.getId(run.state().getBlock());
            }
        }
        int flags = top==Integer.MIN_VALUE ? ClientColumnSample.FLAG_NO_SURFACE : 0;
        return samples[index] = new ClientColumnSample(top,water,biome,block,0,0,0,0,water>top?1:0,flags,0,0,0,0,0,0,0);
    }
}
