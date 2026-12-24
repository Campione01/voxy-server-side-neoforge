package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SpreadingSnowyDirtBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * Natural snow as its generator leaves it: gone from slopes on every grid, and in several layers on the finest one, where a sample
 * is one block column. The samples keep the depth of open snow. How it runs out towards ground without snow depends on the plants,
 * so only the display projection knows it.
 */
final class PredictionSnowLayers {
    /** A display tile's mark for a column that shows its snow as every other tile does: in one layer, or none at all. Any other value is a number of layers, 2 to 8. */
    static final byte AS_DRAWN = 0;
    private static final int CHUNK = 16;

    // What stands in the block above the ground.
    private static final byte EMPTY = 0, PLANT = 1, SNOW = 2;

    /**
     * Asks the generator for the open snow of each predicted column that can have any. The first sample stands one step, in blocks,
     * before baseX and baseZ; the array changes in place. No tile keeps that first row and column, so they are not asked for.
     */
    static void sample(ClientTerrainSampler sampler, ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        var source = sampler.decorationContext().snowDepth();
        var pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < samples.length; i++) {
            var sample = samples[i];
            if (sample == null || step == 1 && sample.captured()) continue;
            if (source == null || !land(sample)) {
                samples[i] = sample.withoutSnowDepth();
                continue;
            }
            // A stand-in where this sampler has no terrain yet. Whoever made it has asked its own generator.
            if (sample.terrainHint()) {
                samples[i] = sample.withSnowSlides(sample.snowSlides());
                continue;
            }
            boolean finished = finished(sample);
            if (finished && sample.snowDepthKnown()) {
                if (step > 1) samples[i] = sample.withSnowSlides(sample.snowSlides());
                continue;
            }
            int x = baseX + (i % grid - 1) * step, y = sample.surfaceY(), z = baseZ + (i / grid - 1) * step;
            if (x < baseX || z < baseZ || !cold(sampler, sample, pos.set(x, y, z))) samples[i] = sample.withoutSnowDepth();
            else if (finished && step == 1) samples[i] = sample.withSnowDepth(source.openLayers(x, y, z));
            else samples[i] = sample.withSnowSlides((finished || !PredictionGentleGround.at(samples, grid, step, i)) && source.slidesOff(x, y, z, finished));
        }
    }

    private static boolean land(ClientColumnSample sample) {
        return sample.hasSurface() && !sample.hasFluid() && !sample.cityGround() && !sample.captured()
                && (sample.flags() & (ClientColumnSample.FLAG_PARENT_LOD | ClientColumnSample.FLAG_CAPTURE_MIP)) == 0;
    }

    private static boolean finished(ClientColumnSample sample) {
        return !sample.approximate() && !sample.surfacePending() && (sample.flags() & ClientColumnSample.FLAG_DISPLAY) == 0;
    }

    private static boolean cold(ClientTerrainSampler sampler, ClientColumnSample sample, BlockPos ground) {
        return sample.snow() || sampler.snowAt(sample.biomeIndex(), ground);
    }

    /**
     * Takes the snow that decoration has placed off the ground of every cell whose sample lost its own. Snow on crowns stays.
     *
     * @return the same tile where no such snow lies
     */
    static Tile withoutSlidSnow(Tile tile, ClientColumnSample[] samples) {
        int axis = tile.axis(), stride = axis + 1, step = tile.step();
        if (samples == null || samples.length != stride * stride) return tile;
        var slid = new BitSet();
        for (int cell = 0; cell < axis * axis; cell++) {
            var sample = samples[cell / axis * stride + cell % axis];
            if (sample != null && sample.snowSlides()) slid.set(cell);
        }
        if (slid.isEmpty()) return tile;
        var boxes = tile.boxes();
        PredictionVoxyBoxes.Builder result = null;
        int[] crowns = null;
        int copied = 0;
        for (int i = tile.cityFeatures() + tile.templateFeatures(); i < boxes.size(); i++) {
            if ((i & 255) == 0) PredictionSnowCover.check();
            var state = boxes.state(i);
            boolean snow = state.is(Blocks.SNOW);
            if (!snow && !state.getOptionalValue(BlockStateProperties.SNOWY).orElse(false)) continue;
            int x0 = boxes.coordinate(i, 0), y0 = boxes.coordinate(i, 1), z0 = boxes.coordinate(i, 2);
            int x1 = boxes.coordinate(i, 3), y1 = boxes.coordinate(i, 4), z1 = boxes.coordinate(i, 5);
            if (y1 != y0 + 1) continue;
            int snowY = snow ? y0 : y1;
            if (crowns == null) crowns = crowns(tile);
            boolean split = false;
            for (int z = z0; z < z1; z++) for (int x = x0; x < x1; ) {
                boolean gone = slides(tile, samples, slid, crowns, x, snowY, z);
                int end = x + 1;
                while (end < x1 && slides(tile, samples, slid, crowns, end, snowY, z) == gone) end++;
                if (gone && !split) {
                    // The rows before this one, and what lies left of it, stay as they were.
                    if (result == null) result = new PredictionVoxyBoxes.Builder();
                    result.addRange(boxes, copied, i);
                    copied = i + 1;
                    if (z > z0) result.add(x0, y0, z0, x1, y1, z, state);
                    if (x > x0) result.add(x0, y0, z, x, y1, z + 1, state);
                    split = true;
                }
                if (split && !(gone && snow))
                    result.add(x, y0, z, end, y1, z + 1, gone ? state.setValue(BlockStateProperties.SNOWY, false) : state);
                x = end;
            }
        }
        if (result == null) return tile;
        result.addRange(boxes, copied, boxes.size());
        return new Tile(tile.key(), tile.baseX(), tile.baseZ(), tile.span(), axis, step, tile.columns(), result.build(), tile.terrainBytes(),
                tile.surfaceComplete(), tile.cityFeatures(), null, tile.approximateDecorations(), tile.decorationStep(),
                tile.templateFeatures(), tile.levels());
    }

    private static int cell(Tile tile, int x, int z) {
        return x < 0 || z < 0 || x >= tile.span() || z >= tile.span() ? tile.axis() * tile.axis() : z / tile.step() * tile.axis() + x / tile.step();
    }

    private static boolean slides(Tile tile, ClientColumnSample[] samples, BitSet slid, int[] crowns, int x, int snowY, int z) {
        int cell = cell(tile, x, z);
        if (!slid.get(cell)) return false;
        var sample = samples[cell / tile.axis() * (tile.axis() + 1) + cell % tile.axis()];
        // Only at the sample itself is the height of the ground known.
        if (x % tile.step() == 0 && z % tile.step() == 0 && finished(sample)) return snowY == sample.surfaceY();
        return snowY != crowns[z * tile.span() + x];
    }

    /** The top of the highest leaves or log of each block column, the least integer where there is none. */
    private static int[] crowns(Tile tile) {
        int span = tile.span();
        var tops = new int[span * span];
        Arrays.fill(tops, Integer.MIN_VALUE);
        var boxes = tile.boxes();
        for (int i = 0; i < boxes.size(); i++) {
            if ((i & 255) == 0) PredictionSnowCover.check();
            var state = boxes.state(i);
            if (!(state.getBlock() instanceof LeavesBlock) && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS)) continue;
            int top = boxes.coordinate(i, 4), endX = Math.min(span, boxes.coordinate(i, 3)), endZ = Math.min(span, boxes.coordinate(i, 5));
            for (int z = Math.max(0, boxes.coordinate(i, 2)); z < endZ; z++) for (int x = Math.max(0, boxes.coordinate(i, 0)); x < endX; x++)
                tops[z * span + x] = Math.max(tops[z * span + x], top);
        }
        return tops;
    }

    /**
     * Gives a tile that is ready for display the depth of its snow. Asks the generator for no terrain.
     *
     * @return the same tile where all of its snow stays as it is
     */
    static Tile lay(Tile tile, ClientColumnSample[] samples, ClientTerrainSampler sampler) {
        int axis = tile.axis(), stride = axis + 1;
        if (tile.step() != 1 || samples == null || samples.length != stride * stride) return tile;
        boolean uneven = false;
        for (var sample : samples) if (sample != null && sample.snowLayers() > 1) { uneven = true; break; }
        var source = uneven ? sampler.decorationContext().snowDepth() : null;
        if (source == null) return tile;
        var raised = new boolean[axis * axis];
        byte[] above = above(tile, samples, raised);
        var layers = new byte[axis * axis];
        var beyond = new byte[stride * stride];
        int[] most = most(source);
        int reach = source.reachBlocks();
        uneven = false;
        for (int z = 0; z < axis; z++) {
            PredictionSnowCover.check();
            for (int x = 0; x < axis; x++) {
                int cell = z * axis + x;
                var sample = samples[z * stride + x];
                if (above[cell] != SNOW || sample == null) continue;
                int laid = sample.snowLayers();
                if (!sample.captured()) {
                    // Snow that lies higher than the terrain is not the generator's to raise.
                    if (raised[cell]) laid = 1;
                    if (laid > 1 && reach > 0) laid = Math.min(laid, most[nearestBare(tile, samples, sampler, above, raised, beyond, reach, x, z)]);
                }
                if (laid == 1) continue;
                layers[cell] = (byte) laid;
                uneven = true;
            }
        }
        return uneven ? tile.withSnowLayers(layers) : tile;
    }

    /** By squared distance. The last entry is for no bare ground within reach. */
    private static int[] most(PredictionSnowDepth source) {
        int reach = source.reachBlocks();
        var most = new int[reach * reach + 2];
        for (int squared = 1; squared <= reach * reach; squared++) most[squared] = source.mostLayers(squared);
        most[reach * reach + 1] = 8;
        return most;
    }

    /** What the tile shows directly above each sample's ground. Marks in raised where something solid stands higher than the ground. */
    private static byte[] above(Tile tile, ClientColumnSample[] samples, boolean[] raised) {
        int axis = tile.axis(), stride = axis + 1;
        var above = new byte[axis * axis];
        for (int cell = 0; cell < above.length; cell++) {
            var sample = samples[cell / axis * stride + cell % axis];
            if (sample == null) continue;
            int y = sample.surfaceY();
            var runs = tile.columns()[cell].runs();
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.get(i);
                if (run.top() <= y || run.state().isAir()) continue;
                raised[cell] |= raises(run.state());
                if (run.bottom() <= y) above[cell] = run.state().is(Blocks.SNOW) ? SNOW : PLANT;
            }
        }
        var boxes = tile.boxes();
        for (int i = 0; i < boxes.size(); i++) {
            if ((i & 255) == 0) PredictionSnowCover.check();
            var state = boxes.state(i);
            if (state.isAir()) continue;
            boolean raises = raises(state);
            int bottom = boxes.coordinate(i, 1), top = boxes.coordinate(i, 4);
            int endX = Math.min(axis, boxes.coordinate(i, 3)), endZ = Math.min(axis, boxes.coordinate(i, 5));
            for (int z = Math.max(0, boxes.coordinate(i, 2)); z < endZ; z++) for (int x = Math.max(0, boxes.coordinate(i, 0)); x < endX; x++) {
                var sample = samples[z * stride + x];
                if (sample == null || top <= sample.surfaceY()) continue;
                raised[z * axis + x] |= raises;
                if (bottom <= sample.surfaceY()) above[z * axis + x] = state.is(Blocks.SNOW) ? SNOW : PLANT;
            }
        }
        return above;
    }

    /** As the heightmap that generation finds the ground with, MOTION_BLOCKING_NO_LEAVES. */
    private static boolean raises(BlockState state) {
        return (state.blocksMotion() || !state.getFluidState().isEmpty()) && !(state.getBlock() instanceof LeavesBlock);
    }

    /**
     * The squared distance to the nearest ground without snow, or one more than the square of the reach. Generation sees the
     * plants of its own chunk only: beyond it, the terrain and the climate alone tell where no snow will lie. The samples end one
     * column behind the tile, so nearer to its edge than the reach some bare ground of the next tile can go unseen.
     */
    private static int nearestBare(Tile tile, ClientColumnSample[] samples, ClientTerrainSampler sampler, byte[] above, boolean[] raised,
                                   byte[] beyond, int reach, int x, int z) {
        int axis = tile.axis(), nearest = reach * reach + 1;
        for (int nz = Math.max(0, z - reach); nz <= Math.min(axis, z + reach); nz++) {
            for (int nx = Math.max(0, x - reach); nx <= Math.min(axis, x + reach); nx++) {
                int squared = (nx - x) * (nx - x) + (nz - z) * (nz - z);
                if (squared == 0 || squared >= nearest) continue;
                boolean inside = nx / CHUNK == x / CHUNK && nz / CHUNK == z / CHUNK;
                if (inside ? bare(samples[nz * (axis + 1) + nx], above[nz * axis + nx], raised[nz * axis + nx])
                        : neverCovered(tile, samples, sampler, beyond, nx, nz)) nearest = squared;
            }
        }
        return nearest;
    }

    private static boolean bare(ClientColumnSample sample, byte above, boolean raised) {
        return sample != null && (raised || above == EMPTY || !sample.hasSurface() || sample.hasFluid()
                || !sample.captured() && sample.snowOnOtherGround());
    }

    private static boolean neverCovered(Tile tile, ClientColumnSample[] samples, ClientTerrainSampler sampler, byte[] known, int x, int z) {
        int at = z * (tile.axis() + 1) + x;
        if (known[at] == 0) {
            var sample = samples[at];
            boolean never = sample != null && (!sample.hasSurface() || sample.hasFluid() || sample.snowSlides() || refusesSnow(sample.topBlockIndex())
                    || !cold(sampler, sample, new BlockPos(tile.baseX() + x, sample.surfaceY(), tile.baseZ() + z)));
            known[at] = (byte) (never ? 1 : 2);
        }
        return known[at] == 1;
    }

    private static boolean refusesSnow(int block) {
        if (block < 0 || block == ClientColumnSample.NO_BLOCK) return false;
        var state = BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
        return state.is(BlockTags.SNOW_LAYER_CANNOT_SURVIVE_ON) || state.is(Blocks.POWDER_SNOW);
    }

    /** Whether {@link #shown} can ever answer with another block than this. */
    static boolean changes(BlockState state) {
        return state.is(Blocks.SNOW) || state.hasProperty(BlockStateProperties.SNOWY);
    }

    /** As the other, for a block of a world position in the column of a tile that owns the ground there. Null owns none. */
    static BlockState shown(BlockState state, Tile ground, int blockX, int y, int blockZ) {
        if (ground == null || ground.snowLayers() == null) return state;
        int cell = (blockZ - ground.baseZ()) * ground.axis() + blockX - ground.baseX();
        byte layers = ground.snowLayers()[cell];
        return layers == AS_DRAWN ? state : shown(state, y, ground.columns()[cell], layers);
    }

    /**
     * What the finest mesh shows for a block at height y of a column with this value of {@link Tile#snowLayers}: the generator
     * kills grass under more than one layer.
     */
    static BlockState shown(BlockState state, int y, Column column, byte layers) {
        if (!changes(state)) return state;
        var exposed = column.exposed();
        if (exposed == null) return state;
        int snowY = exposed.state().is(Blocks.SNOW) ? exposed.bottom() : exposed.top();
        if (state.is(Blocks.SNOW)) return y == snowY ? state.setValue(BlockStateProperties.LAYERS, (int) layers) : state;
        if (y != snowY - 1) return state;
        return state.getBlock() instanceof SpreadingSnowyDirtBlock ? Blocks.DIRT.defaultBlockState() : state;
    }

    private PredictionSnowLayers() { }
}
