package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Snowed ground in coarse cells: as the reduction of real chunks draws it, thin layers up to cells of 4 blocks and white sides
 * from 8 on. The comparisons need Voxy and the add-on with the top-surface pass on the class path.
 */
class PredictionSnowSideTest {
    /** Blocks along one side of the ground that is compared, and its height. */
    private static final int SIDE = 128, HEIGHT = 512;
    private static final String GROUND = "ground", THIN = "thin", FULL = "full";
    private static List<Block> grounds;

    @BeforeAll static void bootstrap() {
        PredictionCanopyTest.bootstrap();
        grounds = List.of(Blocks.COARSE_DIRT, Blocks.GRASS_BLOCK, Blocks.SNOW_BLOCK);
    }

    @Test @EnabledIfSystemProperty(named = "vss.terrainSlabLodJar", matches = ".+")
    void levelSnowIsDrawnLikeRealChunks() throws Exception {
        var voxy = new Voxy();
        for (Block ground : grounds) for (int step : new int[]{8, 16}) for (int height = 40; height < 40 + step; height++) for (int spacing = step / 4; spacing <= step; spacing *= 2) {
            int surface = height;
            String[][] real = voxy.real((x, z) -> surface, ground, step), drawn = predicted((x, z) -> surface, ground, step, spacing);
            int at = height / step, inCell = height % step;
            // Known difference: Voxy re-skins the cell below in the white block of a cell it drops, where the prediction keeps the layer.
            boolean skinned = ground == Blocks.SNOW_BLOCK && inCell + 1 < step / 2 && !(step == 16 && inCell == 0);
            for (int i = 0; i < real.length; i++) {
                String label = ground + ", step " + step + ", a column every " + spacing + ", snow at y=" + height + ", column " + i;
                if (skinned) {
                    assertEquals(FULL, real[i][at - 1], label);
                    assertNull(real[i][at], label);
                    assertEquals(inCell == 0 ? FULL : GROUND, drawn[i][at - 1], label);
                    assertEquals(THIN, drawn[i][at], label);
                    drawn[i][at - 1] = FULL;
                    drawn[i][at] = null;
                }
                assertArrayEquals(real[i], drawn[i], label);
            }
        }
    }

    /** Sampled columns stand for a whole cell, so on a slope the cells cannot all agree. */
    @Test @EnabledIfSystemProperty(named = "vss.terrainSlabLodJar", matches = ".+")
    void slopesLookLikeRealChunksAtEverySpacing() throws Exception {
        var voxy = new Voxy();
        List<String> wrong = new ArrayList<>(), sides = new ArrayList<>();
        for (Block ground : grounds) for (int step : new int[]{8, 16}) for (double slope : new double[]{-2, -1, -.25, .25, 1, 2}) {
            var fits = new Fit[]{new Fit(), new Fit(), new Fit()};
            for (int base = 0; base < 8; base++) {
                int lift = base;
                IntBinaryOperator hill = (x, z) -> (slope < 0 ? 300 : 40) + lift + (int) Math.floor(slope * x + .13 * z + 1.5 * Math.sin(x * .37 + z * .21));
                String[][] real = voxy.real(hill, ground, step);
                for (int i = 0; i < fits.length; i++) fits[i].add(real, predicted(hill, ground, step, step >> 2 - i), highest(hill, step, step >> 2 - i), step);
            }
            for (int i = 0; i < fits.length; i++) {
                var fit = fits[i];
                String ofWhat = String.format("%s, step %d, a column every %d, slope %.2f", BuiltInRegistries.BLOCK.getKey(ground).getPath(), step, step >> 2 - i, slope);
                System.out.println("SNOW " + ofWhat + ": " + fit);
                if (fit.high + fit.low > fit.thinHigh + fit.thinLow) wrong.add("more wrong heights than with thin layers: " + ofWhat + ": " + fit);
                if (fit.fullOverThin * 10 > fit.cells) wrong.add("full cells stand out of the ground: " + ofWhat + ": " + fit);
                if (Math.abs(fit.realWhite - fit.drawnWhite) > .1 * fit.pictures) sides.add(ofWhat);
            }
        }
        assertEquals(List.of(), wrong);
        // Known difference, by 0.101: Voxy re-skins some tops in the soil of the cell it drops above them. The prediction keeps those white.
        assertEquals(List.of("coarse_dirt, step 16, a column every 16, slope 1.00", "grass_block, step 16, a column every 16, slope 1.00"), sides);
    }

    /** The cell that holds the snow of the highest sampled column under each cell of the ground. */
    private static int[] highest(IntBinaryOperator surface, int step, int spacing) {
        int side = SIDE / step;
        var cells = new int[side * side];
        for (int z = 0; z < SIDE; z += spacing) for (int x = 0; x < SIDE; x += spacing) {
            int cell = z / step * side + x / step;
            cells[cell] = Math.max(cells[cell], surface.applyAsInt(x, z) / step);
        }
        return cells;
    }

    /** How the drawn ground differs from the real one. A top is wrong when it lies more than half a cell too high or too low. */
    private static final class Fit {
        int cells, high, low, sameCell, sameForm, thinHigh, thinLow, fullOverThin, pictures;
        double realWhite, drawnWhite;

        void add(String[][] real, String[][] drawn, int[] thinAt, int step) {
            pictures++;
            realWhite += whiteSides(real, step);
            drawnWhite += whiteSides(drawn, step);
            for (int i = 0; i < real.length; i++) {
                cells++;
                int at = top(drawn[i]);
                double off = topBlocks(drawn[i], step) - topBlocks(real[i], step);
                // A thin layer over the highest sampled column is what was drawn before any cell became white.
                double thin = thinAt[i] * step + step / 8.0 - topBlocks(real[i], step);
                if (off > step / 2.0) high++;
                if (off < -step / 2.0) low++;
                if (thin > step / 2.0) thinHigh++;
                if (thin < -step / 2.0) thinLow++;
                if (off > step / 2.0 && drawn[i][at].equals(FULL)) fullOverThin++;
                if (at != top(real[i])) continue;
                sameCell++;
                if (real[i][at].equals(drawn[i][at])) sameForm++;
            }
        }

        @Override public String toString() {
            return String.format("high %.1f%% low %.1f%% (thin layers only: %.1f%% %.1f%%), full above the real top %.1f%%, same top cell %.1f%%, same form there %.1f%%, white sides %.3f, real %.3f",
                    100. * high / cells, 100. * low / cells, 100. * thinHigh / cells, 100. * thinLow / cells, 100. * fullOverThin / cells,
                    100. * sameCell / cells, 100. * sameForm / Math.max(1, sameCell), drawnWhite / pictures, realWhite / pictures);
        }
    }

    @Test void finerCellsAndBareGroundKeepTheirBlocks() {
        for (Block ground : grounds) for (int step : new int[]{1, 2, 4}) for (int height = 40; height < 44; height++) {
            int surface = height;
            for (String[] column : predicted((x, z) -> surface, ground, step)) {
                int at = Math.floorDiv(surface, step);
                assertEquals(at, top(column));
                assertEquals(THIN, column[at], "step " + step + " at y=" + surface);
                // The cell below shows its topmost block, which is the ground itself only where the snow starts a cell.
                assertEquals(ground == Blocks.SNOW_BLOCK && surface % step == 0 ? FULL : GROUND, column[at - 1], ground + ", step " + step + " at y=" + surface);
            }
        }
        for (int step : new int[]{8, 16}) for (int height : new int[]{40, 47, 55}) {
            // What the snow slides off has no such flag, whatever its biome.
            var column = column(height, Blocks.COARSE_DIRT, 0);
            for (String[] cells : cells(tile(step, (x, z) -> column, List.of(), false), step)) {
                assertEquals(Math.ceilDiv(height, step) - 1, top(cells));
                assertFalse(Arrays.asList(cells).contains(FULL) || Arrays.asList(cells).contains(THIN));
            }
        }
    }

    /** However deep the captured snow, it is one cell high, in the cell that holds its lowest block. */
    @Test void deepSnowFillsOneCell() {
        for (int step : new int[]{8, 16}) for (int layers = 1; layers <= 8; layers++) {
            var column = new Column(List.of(new Run(0, 45, Blocks.DIRT.defaultBlockState()),
                    new Run(45, 46, Blocks.SNOW.defaultBlockState().setValue(BlockStateProperties.LAYERS, layers))), "minecraft:taiga");
            int expected = 45 / step;
            for (String[] cells : cells(tile(step, (x, z) -> column, List.of(), false), step)) {
                assertEquals(expected, top(cells));
                assertEquals(45 % step + 1 >= step / 2 ? FULL : layers == 8 ? FULL : THIN, cells[expected], step + " blocks, " + layers + " layers");
                assertEquals(GROUND, cells[expected - 1]);
            }
        }
    }

    /** The columns from a section border on change. The cells before it read them too, and must not keep what they showed. */
    @Test void partialUpdatesLeaveNoOldSnowBesideThem() {
        VoxyPredictionBridge.Mapper mapper = (state, biome) -> 15L << 56 | (long) Block.getId(state) + 1 << 27;
        var wrong = new ArrayList<String>();
        for (int step : new int[]{8, 16}) for (boolean alongX : new boolean[]{true, false}) {
            int edge = 32 * step, lod = Integer.numberOfTrailingZeros(step), level = 96;
            // Snow on the unchanged side, the changed side before and after, every other row on both sides, and the section that the
            // cells beside the change are in: across the border sideways, below it, and above it.
            int[][] cases = {
                    {level + step / 4, level + step / 4, level + step * 5 / 8, level + step / 4, 0},
                    {edge + step / 8, edge + step / 8, edge + step * 3 / 4, edge - step / 4, 0},
                    {edge + step - 1, edge - 3 * step, edge - 1, edge + step - 1, 1}};
            for (int c = 0; c < cases.length; c++) {
                int[] at = cases[c];
                var tiles = new Tile[2];
                for (int i = 0; i < 2; i++) {
                    int changed = at[1 + i];
                    tiles[i] = tile(step, (x, z) -> {
                        boolean past = (alongX ? x : z) >= edge, other = (alongX ? z : x) / step % 2 == 1;
                        int snow = other && at[3] != at[0] ? at[3] : past ? changed : at[0];
                        return new Column(List.of(new Run(0, snow, Blocks.DIRT.defaultBlockState()), new Run(snow, snow + 1, Blocks.SNOW.defaultBlockState())), "minecraft:taiga");
                    }, List.of(), false);
                }
                String label = "step " + step + (alongX ? ", x" : ", z") + ", case " + c;
                try (var source = new PredictionVoxySource(); var before = new PredictionVoxySource(); var fresh = new PredictionVoxySource()) {
                    source.put(tiles[0]);
                    before.put(tiles[0]);
                    fresh.put(tiles[1]);
                    for (int pass = 0; pass < 2; pass++) {
                        for (int y = 0; y < 2; y++) for (int z = 0; z < 2; z++) for (int x = 0; x < 2; x++) {
                            long pos = VoxyPredictionBridge.position(lod, x, y, z);
                            long[] now = source.section(pos, mapper);
                            if (pass == 1 && !Arrays.equals(fresh.section(pos, mapper), now)) wrong.add(label + ", section " + x + " " + y + " " + z);
                            for (int face = 0; face < 6; face++) {
                                long[] side = source.face(pos, mapper, face);
                                if (pass == 1 && !Arrays.equals(fresh.face(pos, mapper, face), side)) wrong.add(label + ", face " + face + " of " + x + " " + y + " " + z);
                            }
                        }
                        if (pass == 0) source.put(tiles[1]);
                    }
                    assertEquals(1L, source.diagnostics().get("terrainRangeReductions"), label + " is not a partial update");
                    long beside = VoxyPredictionBridge.position(lod, 0, at[4], 0);
                    assertFalse(Arrays.equals(before.section(beside, mapper), fresh.section(beside, mapper)), label + " changes nothing beside it");
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    /** A planted tile has its ground snow among the plants. Snow on a crown is not ground, and a crown hides what is under it. */
    @Test void plantsLeaveNoSnowOverThem() {
        var snow = Blocks.SNOW.defaultBlockState();
        var leaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        for (int step : new int[]{8, 16}) {
            int ground = 5 * step - 2, wide = 4 * step;
            var bare = column(ground, Blocks.GRASS_BLOCK, 0);
            var boxes = List.of(
                    new Box(0, ground, 0, wide, ground + 1, step, snow),
                    new Box(0, ground, step, wide, ground + step, 2 * step, leaf), new Box(0, ground + step, step, wide, ground + step + 1, 2 * step, snow),
                    new Box(0, ground, 2 * step, wide, ground + 2, 3 * step, leaf), new Box(0, ground + 2, 2 * step, wide, ground + 3, 3 * step, snow));
            var cells = cells(tile(step, (x, z) -> bare, boxes, true), step);
            int side = SIDE / step, cap = (ground - 1) / step;
            for (int x = 0; x < 4; x++) {
                String[] open = cells[x], tall = cells[side + x], low = cells[2 * side + x];
                assertEquals(FULL, open[cap], "snow between the trees");
                assertEquals(cap, top(open));
                assertEquals(GROUND, tall[cap], "ground below a tall crown");
                assertFalse(Arrays.asList(tall).contains(FULL), "a tall crown");
                assertFalse(Arrays.asList(low).contains(FULL), "a low crown");
            }
        }
    }

    // ---------------------------------------------------------------- both sides as cells of ground, thin and full snow

    private static Column column(int surface, Block ground, int flags) {
        var runs = new ArrayList<Run>();
        PredictionVoxySource.terrain(runs, new ClientColumnSample(surface, surface, 0, BuiltInRegistries.BLOCK.getId(ground), 0, 0, 0, 0, 0,
                flags | ClientColumnSample.FLAG_SURFACE_ONLY, 0, PredictionMaterialPalette.dirtIndex(), PredictionMaterialPalette.stoneIndex(),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN), 1, 0);
        return new Column(List.copyOf(runs), "minecraft:taiga");
    }

    private static String[][] predicted(IntBinaryOperator surface, Block ground, int step) {
        return predicted(surface, ground, step, step);
    }

    /** Cells of step blocks, drawn from a tile that has a column every so many blocks. */
    private static String[][] predicted(IntBinaryOperator surface, Block ground, int step, int spacing) {
        return cells(tile(spacing, (x, z) -> column(surface.applyAsInt(x, z), ground, ClientColumnSample.FLAG_SNOW), List.of(), false), step);
    }

    private interface Columns { Column at(int x, int z); }

    private static Tile tile(int step, Columns columns, List<Box> features, boolean planted) {
        int axis = 64, lod = Integer.numberOfTrailingZeros(step), span = axis * step;
        var made = new Column[axis * axis];
        for (int i = 0; i < made.length; i++) made[i] = columns.at(i % axis * step, i / axis * step);
        return new Tile(new PredictionTileKey(Level.OVERWORLD, 0, 0, lod), 0, 0, span, axis, step, made, features, 1024, planted, 0);
    }

    private static String[][] cells(Tile tile, int step) {
        var states = new ArrayList<BlockState>();
        var ids = new HashMap<BlockState, Integer>();
        VoxyPredictionBridge.Mapper mapper = (state, biome) -> 15L << 56 | (long) ids.computeIfAbsent(state, added -> {
            states.add(added);
            return states.size();
        }) << 27;
        int side = Math.min(32, SIDE / step), across = SIDE / step, lod = Integer.numberOfTrailingZeros(step);
        var cells = new String[across * across][Math.ceilDiv(HEIGHT, step)];
        try (var source = new PredictionVoxySource()) {
            source.put(tile);
            for (int y0 = 0; y0 * 32 * step < HEIGHT; y0++) for (int z0 = 0; z0 * side < Math.min(across, 64); z0++) for (int x0 = 0; x0 * side < Math.min(across, 64); x0++) {
                long[] data = source.section(VoxyPredictionBridge.position(lod, x0, y0, z0), mapper);
                if (data == null) continue;
                for (int i = 0; i < data.length; i++) {
                    int x = x0 * 32 + (i & 31), y = y0 * 32 + (i >> 10), z = z0 * 32 + (i >> 5 & 31), id = (int) (data[i] >>> 27 & 0xfffff);
                    if (id != 0 && x < across && z < across && y < cells[0].length) cells[z * across + x][y] = name(states.get(id - 1));
                }
            }
        }
        // A tile of single blocks is smaller than the ground that is compared.
        return tile.span() >= SIDE ? cells : Arrays.stream(cells).filter(column -> column[0] != null).toArray(String[][]::new);
    }

    private static String name(BlockState state) {
        return state.is(Blocks.SNOW_BLOCK) ? FULL : !state.is(Blocks.SNOW) ? GROUND : state.getValue(BlockStateProperties.LAYERS) == 8 ? FULL : THIN;
    }

    private static int top(String[] column) {
        int at = column.length - 1;
        while (column[at] == null) at--;
        return at;
    }

    private static double topBlocks(String[] column, int step) {
        int at = top(column);
        return at * step + (column[at].equals(THIN) ? step / 8.0 : step);
    }

    /** The white share of the sides that show between neighbouring columns. */
    private static double whiteSides(String[][] cells, int step) {
        int side = SIDE / step;
        double white = 0, all = 0;
        for (int z = 0; z < side; z++) for (int x = 0; x < side; x++) for (int axis = 0; axis < 2; axis++) {
            if ((axis == 0 ? x : z) + 1 == side) continue;
            String[] a = cells[z * side + x], b = cells[z * side + x + (axis == 0 ? 1 : side)];
            String[] high = topBlocks(a, step) >= topBlocks(b, step) ? a : b;
            double from = topBlocks(high == a ? b : a, step), to = topBlocks(high, step);
            for (int y = 0; y < high.length; y++) {
                if (high[y] == null) continue;
                double bottom = y * step, end = bottom + (high[y].equals(THIN) ? step / 8.0 : step);
                double shown = Math.max(0, Math.min(end, to) - Math.max(bottom, from));
                all += shown;
                if (!high[y].equals(GROUND)) white += shown;
            }
        }
        return white / all;
    }

    /** Real chunks: Voxy's own mips, then the pass that the game weaves in behind them. */
    private static final class Voxy {
        private final Object engine;
        private final Class<?> section = Class.forName("me.cortex.voxy.common.voxelization.VoxelizedSection");
        private final Method mip, tops, get, state, block, id, compose, carries, carried, opacity;

        Voxy() throws Exception {
            Class<?> storage = Class.forName("me.cortex.voxy.common.config.IMappingStorage"), type = Class.forName("me.cortex.voxy.common.world.other.Mapper");
            Object memory = Proxy.newProxyInstance(storage.getClassLoader(), new Class<?>[]{storage},
                    (p, m, a) -> m.getName().equals("getIdMappingsData") ? new Int2ObjectOpenHashMap<>() : null);
            engine = type.getConstructor(storage).newInstance(memory);
            mip = Class.forName("me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper").getMethod("mipSection", section, type);
            tops = Class.forName("com.localcompat.voxyterrainslablod.TopSurface").getMethod("apply", section, type);
            get = section.getMethod("get", int.class, int.class, int.class, int.class);
            state = type.getMethod("getBlockStateFromBlockId", int.class);
            block = type.getMethod("getBlockId", long.class);
            id = type.getMethod("getIdForBlockState", BlockState.class);
            compose = type.getMethod("composeMappingId", byte.class, int.class, int.class);
            carries = type.getMethod("isSurfaceCarrier", long.class);
            carried = type.getMethod("getCarriedBlockId", long.class);
            opacity = type.getMethod("getBlockStateOpacity", int.class);
        }

        private long voxel(Block of, int light) throws Exception {
            return (long) compose.invoke(null, (byte) light, id.invoke(engine, of.defaultBlockState()), 3);
        }

        String[][] real(IntBinaryOperator surface, Block ground, int step) throws Exception {
            long cap = voxel(ground, 0), dirt = voxel(Blocks.DIRT, 0), stone = voxel(Blocks.STONE, 0), snow = voxel(Blocks.SNOW, 15);
            int level = Integer.numberOfTrailingZeros(step), edge = 16 >> level, side = SIDE / step;
            var cells = new String[side * side][HEIGHT / step];
            var skins = new String[side * side][HEIGHT / step];
            var heights = new int[SIDE * SIDE];
            for (int i = 0; i < heights.length; i++) heights[i] = surface.applyAsInt(i % SIDE, i / SIDE);
            for (int sy = 0; sy < HEIGHT; sy += 16) for (int sz = 0; sz < SIDE; sz += 16) for (int sx = 0; sx < SIDE; sx += 16) {
                Object made = section.getMethod("createEmpty").invoke(null);
                long[] raw = (long[]) section.getField("section").get(made);
                int count = 0;
                for (int i = 0; i < 4096; i++) {
                    int y = sy + (i >> 8), s = heights[(sz + (i >> 4 & 15)) * SIDE + sx + (i & 15)];
                    raw[i] = y > s ? 15L << 56 : y == s ? snow : y == s - 1 ? cap : y >= s - 4 ? dirt : stone;
                    if (y <= s) count++;
                }
                if (count == 0) continue;
                section.getField("lvl0NonAirCount").setInt(made, count);
                section.getMethod("setPosition", int.class, int.class, int.class).invoke(made, sx >> 4, sy >> 4, sz >> 4);
                mip.invoke(null, made, engine);
                tops.invoke(null, made, engine);
                for (int y = 0; y < edge; y++) for (int z = 0; z < edge; z++) for (int x = 0; x < edge; x++) {
                    long voxel = (long) get.invoke(made, level, x, y, z);
                    int found = (int) block.invoke(null, voxel), column = (sz / step + z) * side + sx / step + x;
                    if (found != 0) cells[column][sy / step + y] = name((BlockState) state.invoke(engine, found));
                    else if ((boolean) carries.invoke(null, voxel)) {
                        int top = (int) carried.invoke(null, voxel);
                        if ((int) opacity.invoke(engine, top) >= 15) skins[column][sy / step + y] = name((BlockState) state.invoke(engine, top));
                    }
                }
            }
            // The renderer draws the cell below in the block that an empty cell carries for it.
            for (int column = 0; column < cells.length; column++) for (int y = 1; y < cells[column].length; y++)
                if (skins[column][y] != null) cells[column][cells[column][y - 1] != null ? y - 1 : y] = skins[column][y];
            return cells;
        }
    }
}
