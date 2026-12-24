package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Box;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.SnowyDirtBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Snow of several layers from the samples to the voxels, with a generator that answers what each test says. */
class PredictionSnowLayersTest {
    private static final int AXIS = 64, GRID = AXIS + 2, GROUND = 64;
    private static final PredictionTileKey KEY = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
    private static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) -> (long) Block.getId(state) << 27;
    /** Never the same on two neighbours, and every depth. */
    private static final IntBinaryOperator UNEVEN = (x, z) -> 1 + Math.floorMod(x + 3 * z, 8);

    private static BlockState SNOW, GRASS;

    @BeforeAll static void bootstrap() {
        PredictionCanopyTest.bootstrap();
        SNOW = Blocks.SNOW.defaultBlockState();
        GRASS = Blocks.GRASS_BLOCK.defaultBlockState();
    }

    @AfterEach void awaitCacheClose() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test void theFinestMeshShowsTheDepthOfOpenSnowAndCoarserOnesStayAsTheyWere() {
        var sampler = new Sampler(UNEVEN, 0);
        for (boolean placed : new boolean[]{false, true}) {
            // Snow comes from the sample, or as one wide box from the freeze step.
            var boxes = placed ? List.of(new Box(0, GROUND, 0, AXIS, GROUND + 1, AXIS, SNOW)) : List.<Box>of();
            var view = new View(sampler, land(), boxes);
            for (int z = 0; z < AXIS; z++) for (int x = 0; x < AXIS; x++) {
                int layers = UNEVEN.applyAsInt(x, z);
                assertEquals(SNOW.setValue(SnowLayerBlock.LAYERS, layers), view.fine(x, GROUND, z), x + ", " + z + " placed=" + placed);
                assertSame(layers > 1 ? Blocks.DIRT : Blocks.GRASS_BLOCK, view.fine(x, GROUND - 1, z).getBlock(), x + ", " + z);
            }
            var flat = new View(new Sampler(null, 0), land(), boxes);
            for (int level = 1; level <= 3; level++) for (int y = 0; y < 3; y++) {
                long pos = VoxyPredictionBridge.position(level, 0, y, 0);
                assertArrayEquals(flat.source.section(pos, MAPPER), view.source.section(pos, MAPPER), "level " + level);
            }
        }
    }

    @Test void snowRunsOutTowardsTrunksAndCrownsOfItsChunkAndTowardsWaterOfAny() {
        var samples = land();
        // Open water from one chunk's edge on, and a tree and a flower inside others.
        for (int z = 0; z <= AXIS; z++) for (int x = 32; x < 40; x++) samples[at(x, z)] = water();
        var boxes = new ArrayList<Box>();
        boxes.add(new Box(15, GROUND, 8, 16, GROUND + 5, 9, Blocks.OAK_LOG.defaultBlockState()));
        boxes.add(new Box(55, GROUND, 8, 56, GROUND + 1, 9, Blocks.POPPY.defaultBlockState()));
        var view = new View(new Sampler((x, z) -> 8, 4), samples, boxes);
        assertSame(Blocks.OAK_LOG, view.fine(15, GROUND, 8).getBlock());
        for (int distance = 1; distance <= 4; distance++) {
            assertEquals(1 + 2 * (distance - 1), view.layers(15 - distance, 8), "towards the trunk");
            assertEquals(1 + 2 * (distance - 1), view.layers(32 - distance, 40), "towards water of the next chunk");
            assertEquals(1 + 2 * (distance - 1), view.layers(39 + distance, 40), "towards water of the same chunk");
        }
        assertEquals(1 + Math.round(2 * ((float) Math.sqrt(2) - 1)), view.layers(14, 9));
        assertEquals(8, view.layers(10, 8), "beyond the reach");
        assertEquals(8, view.layers(16, 8), "generation does not see the trees of the next chunk");
        assertEquals(8, view.layers(54, 8), "a flower keeps only its own gap");
        assertSame(Blocks.POPPY, view.fine(55, GROUND, 8).getBlock());
    }

    @Test void noSnowLiesUnderACrownAndTheSnowBesideItIsThin() {
        // The freeze step has put its snow on the crown and around it.
        var boxes = new ArrayList<Box>();
        var frozen = new HashMap<BlockPos, BlockState>();
        boxes.add(new Box(4, GROUND + 5, 4, 8, GROUND + 7, 8, Blocks.SPRUCE_LEAVES.defaultBlockState()));
        for (int z = 0; z < AXIS; z++) for (int x = 0; x < AXIS; x++) {
            boolean crown = x >= 4 && x < 8 && z >= 4 && z < 8;
            int y = crown ? GROUND + 7 : GROUND;
            boxes.add(new Box(x, y, z, x + 1, y + 1, z + 1, SNOW));
            frozen.put(new BlockPos(x, y, z), SNOW);
        }
        var plants = mock(PredictionVegetation.Tile.class);
        when(plants.weatherVerified(anyInt(), anyInt())).thenReturn(true);
        when(plants.blocks()).thenReturn(frozen);
        var view = new View(new Sampler((x, z) -> 6, 4), land(), boxes, plants);
        assertTrue(view.fine(5, GROUND, 5).isAir());
        assertEquals(SNOW, view.fine(5, GROUND + 7, 5), "snow on a crown stays one layer");
        int[] eastwards = {1, 3, 5, 6, 6};
        for (int i = 0; i < eastwards.length; i++) assertEquals(eastwards[i], view.layers(8 + i, 5), "column " + (8 + i));
    }

    @Test void snowThatSlidesOffLeavesGreenGroundAndForeignGroundKeepsOneLayer() {
        IntBinaryOperator depth = (x, z) -> x == 10 ? PredictionSnowDepth.SLIDES_OFF : x == 30 ? PredictionSnowDepth.OTHER_GROUND : 8;
        for (boolean placed : new boolean[]{false, true}) {
            var boxes = placed ? List.of(new Box(0, GROUND, 0, AXIS, GROUND + 1, AXIS, SNOW),
                    new Box(0, GROUND - 1, 0, AXIS, GROUND, AXIS, GRASS.setValue(SnowyDirtBlock.SNOWY, true))) : List.<Box>of();
            var view = new View(new Sampler(depth, 4), land(), boxes);
            assertTrue(view.fine(10, GROUND, 20).isAir());
            assertEquals(GRASS, view.fine(10, GROUND - 1, 20));
            assertEquals(1, view.layers(30, 20));
            int[][] beside = {{8, 3}, {9, 1}, {11, 1}, {12, 3}, {28, 3}, {29, 1}, {31, 1}, {32, 8}};
            for (int[] column : beside) assertEquals(column[1], view.layers(column[0], 20), "column " + column[0]);
        }
    }

    @Test void aWorldWithoutSnowLayersKeepsItsSamplesAndItsDisplay() {
        var sampler = new Sampler(null, 0);
        var samples = land();
        var before = samples.clone();
        sampler.finishSnow(samples, GRID, 0, 0, 1);
        for (int i = 0; i < samples.length; i++) assertSame(before[i], samples[i]);
        var raw = PredictionVoxySource.build(KEY, samples, GRID, 1, sampler, PredictionVegetation.Tile.EMPTY, null, true);
        assertSame(raw, PredictionSnowCover.preview(raw, crop(samples), sampler));
        assertEquals(ClientColumnSample.FLAG_CAPTURED | ClientColumnSample.FLAG_SNOW,
                capture(sampler, 5).flags() & (ClientColumnSample.FLAG_CAPTURED | ClientColumnSample.FLAG_SNOW | ClientColumnSample.SNOW_DEPTH_MASK));
        assertEquals(1, before[0].snowLayers(), "a record without a depth is one layer");
        assertFalse(before[0].snowSlides());
        // Nor do depths of a sample that a coarser grid takes over reach that grid.
        samples[100] = samples[100].withSnowDepth(5);
        sampler.finishSnow(samples, GRID, 0, 0, 2);
        assertEquals(before[100], samples[100]);
    }

    @Test void theGeneratorIsAskedOnceAndOnlyAboutFinishedColdLand() {
        var sampler = new Sampler(UNEVEN, 0);
        var samples = land();
        samples[at(3, 3)] = PredictionSurfaceRefinement.basic(samples[at(3, 3)]);
        samples[at(4, 3)] = water();
        samples[at(5, 3)] = captured(1);
        samples[at(6, 3)] = null;
        sampler.finishSnow(samples, GRID, 0, 0, 1);
        int shown = (AXIS + 1) * (AXIS + 1);
        assertEquals(shown - 4, sampler.asked);
        assertEquals(25, sampler.chunks, "each chunk is looked up once");
        assertFalse(samples[at(3, 3)].snowDepthKnown());
        assertTrue(samples[at(7, 3)].snowDepthKnown());
        sampler.finishSnow(samples, GRID, 0, 0, 1);
        assertEquals(shown - 4, sampler.asked, "kept samples have their answer");
        assertEquals(25, sampler.chunks);
    }

    @Test void realSnowKeepsItsLayersAndMeetsPredictedSnowWithoutAStep() {
        var sampler = new Sampler((x, z) -> 6, 4);
        assertEquals(6, capture(sampler, 6).snowLayers());
        var samples = land();
        for (int z = -1; z <= AXIS; z++) for (int x = -1; x < 32; x++) samples[at(x, z)] = captured(6);
        var view = new View(sampler, samples, List.of());
        for (int x = 0; x < AXIS; x++) assertEquals(6, view.layers(x, 20), "column " + x);
    }

    @Test void depthsNeitherChangeTheShapeOfATileNorItsKindOfGround() {
        var plain = crop(land());
        var deep = plain.clone();
        for (int i = 0; i < deep.length; i++) deep[i] = deep[i].withSnowDepth(1 + i % 8);
        assertEquals(PredictionRelief.of(tile(plain)), PredictionRelief.of(tile(deep)));
        int none = ClientColumnSample.NO_SPAN;
        var city = new ClientColumnSample(64, none, 0, 0, 0, 0, 0, 0, 0, ClientColumnSample.FLAG_SURFACE_ONLY, 0, 1, 1, none, none, none, none);
        assertTrue(city.cityGround() && city.withSnowDepth(4).cityGround());
        for (int layers = 1; layers <= 8; layers++) assertEquals(layers, plain[0].withSnowDepth(layers).snowLayers());
        assertEquals(plain[0], plain[0].withSnowDepth(7).withoutSnowDepth());
    }

    @Test void theRecordOfATileKeepsTheDepths(@TempDir Path directory) throws Exception {
        var samples = crop(land());
        for (int i = 0; i < samples.length; i++) samples[i] = samples[i].withSnowDepth(i % 9 == 0 ? PredictionSnowDepth.SLIDES_OFF : i % 9);
        var tile = tile(samples);
        var identity = new byte[32];
        var disk = PredictionDiskCache.Key.voxels(0, 0, 0);
        try (var cache = new PredictionDiskCache(directory, 77); var lease = cache.lease(disk)) {
            assertTrue(cache.writeVoxelsLater(lease, tile, 3, identity).get(15, TimeUnit.SECONDS));
        }
        try (var cache = new PredictionDiskCache(directory, 77); var lease = cache.lease(disk)) {
            var restored = cache.readVoxels(lease, KEY, 3, identity).restore(1, false);
            assertArrayEquals(samples, restored.samples());
            var sampler = new Sampler(UNEVEN, 4);
            var shown = PredictionSnowCover.fromColumns(restored.data().voxyTile, restored.samples(), sampler);
            assertArrayEquals(PredictionSnowCover.fromColumns(tile.data().voxyTile, samples, sampler).snowLayers(), shown.snowLayers());
            assertNotNull(shown.snowLayers());
            assertEquals(0, sampler.asked, "a restored tile asks the generator for no terrain");
        }
    }

    /** A tile as it is built, decorated and shown. */
    private static final class View {
        final PredictionVoxySource source = new PredictionVoxySource();

        View(ClientTerrainSampler sampler, ClientColumnSample[] samples, List<Box> placed) { this(sampler, samples, placed, null); }

        /** @param frozen what the freeze step answers for the samples; null before it has run */
        View(ClientTerrainSampler sampler, ClientColumnSample[] samples, List<Box> placed, PredictionVegetation.Tile frozen) {
            sampler.finishSnow(samples, GRID, 0, 0, 1);
            var raw = PredictionVoxySource.build(KEY, samples, GRID, 1, sampler, PredictionVegetation.Tile.EMPTY, null, true);
            raw = new Tile(KEY, 0, 0, AXIS, AXIS, 1, raw.columns(), placed, raw.terrainBytes(), true, 0);
            var checked = crop(samples);
            if (frozen != null) checked = PredictionSnowCover.withWeather(checked, raw, frozen, null);
            source.put(PredictionSnowCover.preview(raw, checked, sampler));
        }

        BlockState fine(int x, int y, int z) {
            var data = source.section(VoxyPredictionBridge.position(0, x >> 5, y >> 5, z >> 5), MAPPER);
            return Block.stateById((int) (data[(y & 31) << 10 | (z & 31) << 5 | x & 31] >>> 27 & 0xfffff));
        }

        int layers(int x, int z) { return fine(x, GROUND, z).getOptionalValue(SnowLayerBlock.LAYERS).orElse(0); }
    }

    /** Snowy plains whose generator lays the given depth; null lays one layer everywhere. */
    private static final class Sampler extends ClientTerrainSampler {
        private final PredictionSnowDepth depth;
        int asked, chunks;

        Sampler(IntBinaryOperator open, int reach) {
            super(42, PredictionDecorationQueryTest.PROFILE);
            depth = open == null ? null : new PredictionSnowDepth() {
                @Override public Chunk chunk(int chunkX, int chunkZ) {
                    chunks++;
                    return (x, surfaceY, z) -> {
                        assertEquals(GROUND, surfaceY);
                        assertTrue(x >> 4 == chunkX && z >> 4 == chunkZ);
                        asked++;
                        return open.applyAsInt(x, z);
                    };
                }
                @Override public int reachBlocks() { return reach; }
                @Override public int mostLayers(int squared) { return 1 + Math.round(2 * ((float) Math.sqrt(squared) - 1)); }
            };
        }

        @Override PredictionSnowDepth snowDepth() { return depth; }
        @Override List<String> cacheBiomes() { return List.of("minecraft:snowy_plains"); }
        @Override boolean snowAt(int index, BlockPos pos) { return true; }
        @Override public ClientColumnSample sample(int x, int z) { return PredictionVoxelFixtures.sample(GROUND); }
    }

    private static int at(int x, int z) { return (z + 1) * GRID + x + 1; }

    private static ClientColumnSample[] land() {
        var samples = new ClientColumnSample[GRID * GRID];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(GROUND).withFlags(ClientColumnSample.FLAG_SURFACE_ONLY | ClientColumnSample.FLAG_SNOW));
        return samples;
    }

    private static ClientColumnSample captured(int layers) {
        return PredictionVoxelFixtures.sample(GROUND).withFlags(ClientColumnSample.FLAG_CAPTURED | ClientColumnSample.FLAG_SNOW).withSnowDepth(layers);
    }

    private static ClientColumnSample water() {
        var s = PredictionVoxelFixtures.sample(GROUND - 6);
        return new ClientColumnSample(s.surfaceY(), GROUND, 0, s.topBlockIndex(), 0, 0, 0, 0, 1, s.flags(), 0,
                s.underBlockIndex(), s.deepBlockIndex(), s.surfaceBottom(), s.lowerTop(), s.lowerBottom(), s.spanFloor());
    }

    private static ClientColumnSample[] crop(ClientColumnSample[] samples) {
        var kept = new ClientColumnSample[(AXIS + 1) * (AXIS + 1)];
        for (int z = 0; z <= AXIS; z++) System.arraycopy(samples, at(0, z), kept, z * (AXIS + 1), AXIS + 1);
        return kept;
    }

    private static PredictionTile tile(ClientColumnSample[] samples) {
        var grid = land();
        for (int z = 0; z <= AXIS; z++) System.arraycopy(samples, z * (AXIS + 1), grid, at(0, z), AXIS + 1);
        var voxels = PredictionVoxySource.build(KEY, grid, GRID, 1, new Sampler(null, 0), PredictionVegetation.Tile.EMPTY, null, true);
        var heights = new int[samples.length];
        Arrays.fill(heights, GROUND);
        var data = PredictionVoxelData.forVoxy(voxels);
        data.retainedSampleObjects = 1;
        return new PredictionTile(KEY, heights, heights, samples, data, new PredictionDepthBound(-64, GROUND + 1), 0, 1, AXIS, 1);
    }

    /** What the view keeps of a real column with this snow. */
    private static ClientColumnSample capture(ClientTerrainSampler sampler, int layers) {
        var section = ClientCaptureExtractorTest.section();
        section.setBlockState(8, 0, 8, Blocks.DIRT.defaultBlockState());
        section.setBlockState(8, 1, 8, SNOW.setValue(SnowLayerBlock.LAYERS, layers));
        return ClientCaptureExtractor.extract(0, 0, new VoxelColumnData(new VoxelColumnData.SectionData[]{
                new VoxelColumnData.SectionData(4, section, null, null)}, 1L, true), sampler);
    }
}
