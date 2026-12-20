package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.xantha.vss.client.prediction.PredictionCanopyTest.MAPPER;
import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.get;
import static org.junit.jupiter.api.Assertions.*;

class PredictionRegionalHandoffTest {
    @BeforeAll static void prepare() { PredictionCanopyTest.bootstrap(); }

    // S29 lines 236/346 give the grid and cap transition, not a tree at the logged point.
    // The cache lacks (-22,6). These two spruce fragments and their independent reductions
    // are V13 local coordinates from L4(-22,8), using the vanilla default leaf state.
    private static Tile preview() {
        var key = new PredictionTileKey(Level.OVERWORLD, -22, 6, 4);
        var ground = PredictionVoxelFixtures.flat(key, 32, 32, 136).voxyTile;
        var leaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var samples = new ClientColumnSample[33 * 33];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(136));
        var levels = new PredictionFarProjection.Levels(
                PredictionVoxyBoxes.of(List.of(new Box(64,152,568,72,160,576,leaf), new Box(200,144,800,208,152,808,leaf))),
                PredictionVoxyBoxes.of(List.of(new Box(64,144,560,80,160,576,leaf), new Box(192,144,800,208,160,816,leaf))),
                144, 160, new PredictionPreviewGround.Surface(ground, samples));
        return new Tile(key, ground.baseX(), ground.baseZ(), 1024, 32, 32, ground.columns(),
                List.of(new Box(68,155,574,69,156,575,leaf), new Box(202,144,809,203,145,810,leaf)),
                ground.terrainBytes(), false, 0, null, true, 32, 2, levels);
    }

    private static int[] visible(PredictionVoxySource source, Tile tile) {
        source.put(tile);
        int[] counts = new int[3];
        long leaf = MAPPER.map(Blocks.SPRUCE_LEAVES.defaultBlockState(), "");
        for (int lod = 2; lod <= 4; lod++) {
            for (int i = 0; i < 2; i++) {
                int x = tile.baseX() + (i == 0 ? 68 : 202);
                int z = tile.baseZ() + (i == 0 ? 574 : lod == 3 ? 804 : 809);
                var data = source.section(VoxyPredictionBridge.position(lod, x >> (5+lod), 144 >> (5+lod), z >> (5+lod)), MAPPER);
                int column = ((z >> lod) & 31) << 5 | ((x >> lod) & 31);
                for (int y = 0; y < 32; y++) if ((data[y << 10 | column] & (0xfffffL << 27)) == leaf) {
                    counts[lod - 2]++;
                    break;
                }
            }
        }
        return counts;
    }

    @Test @SuppressWarnings("unchecked")
    void captureRefreshKeepsRegionalCrownsUntilReplacement() throws Exception {
        var old = preview();
        var key = old.key();
        var fresh = PredictionVoxelFixtures.flat(key, 64, 16, 134).voxyTile;
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 1352960, -64, 384, "noise", "minecraft:overworld", 77);
        var budget = new PredictionMemoryBudget(256L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1);
        int distance = VSSClientConfig.CONFIG.predictionDistanceBlocks;
        VSSClientConfig.CONFIG.predictionDistanceBlocks = 32768;
        try (var manager = new PredictionTileManager(Level.OVERWORLD, new ClientTerrainSampler(1352960, profile), budget, null);
             var source = new PredictionVoxySource()) {
            ((Set<PredictionTileKey>)get(manager, "pending")).add(key);
            var edited = (Set<Long>)get(manager, "editedCells");
            var changed = PredictionTileManager.class.getDeclaredMethod("capturedTerrainChanged", LongSet.class, boolean.class);
            changed.setAccessible(true);
            // Changed ground invalidates placement, without recording a player edit.
            synchronized (manager) {
                changed.invoke(manager, LongSets.singleton((long)(-22173 >> 4) << 32 | (6638 >> 4)), true);
            }
            assertTrue(((Set<?>)get(manager, "invalidatedSurfaces")).contains(key));
            assertTrue(((Set<?>)get(manager, "localSurfaceEdits")).contains(key));
            assertTrue(edited.isEmpty());
            var retained = fresh.afterLocalEdit(old, edited::contains);
            var before = visible(source, old);
            var after = visible(source, retained);
            System.out.println("S29 L4(-22,6) 32->16 proxy=(-22,8) visible step4/8/16 "
                    + Arrays.toString(before) + " -> " + Arrays.toString(after));
            assertArrayEquals(new int[]{2,2,2}, before);
            assertArrayEquals(before, after);
            assertSame(fresh.columns(), retained.columns());
            assertSame(old.slope(), retained.slope());
            assertFalse(retained.surfaceComplete());
            assertTrue(retained.needsDecorationRefinement());
            manager.invalidate((old.baseX()+68) >> 4, (old.baseZ()+574) >> 4);
            var cut = fresh.afterLocalEdit(retained, edited::contains);
            assertEquals(1, cut.templateFeatures());
            assertArrayEquals(new int[]{1,1,1}, visible(source, cut));
            var empty = fresh.withVegetation(PredictionVegetation.Tile.EMPTY, null);
            assertSame(empty, empty.afterLocalEdit(cut, edited::contains));
            assertArrayEquals(new int[3], visible(source, empty));
        } finally {
            VSSClientConfig.CONFIG.predictionDistanceBlocks = distance;
        }
    }

    @Test void risingGroundKeepsTheTemporaryCanopyAboveTheCap() {
        var old = preview();
        var high = PredictionVoxelFixtures.flat(old.key(), 64, 16, 168).voxyTile;
        var city = new Box(0,168,0,8,182,8, Blocks.BRICKS.defaultBlockState());
        var fresh = new Tile(high.key(), high.baseX(), high.baseZ(), 1024, 64, 16, high.columns(),
                List.of(city), high.terrainBytes(), false, 1);
        var raised = fresh.afterLocalEdit(old, k -> false);
        assertEquals(city, raised.features().getFirst());
        try (var source = new PredictionVoxySource()) {
            assertArrayEquals(new int[]{2,2,2}, visible(source, raised));
        }
    }
}
