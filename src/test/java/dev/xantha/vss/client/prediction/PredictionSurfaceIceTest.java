package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The staged chunk is what the game has before its freeze step; a sample must carry the ice that step adds. */
class PredictionSurfaceIceTest {
    private static final int BED = 50, SEA = 63;

    @BeforeAll static void bootstrap() { PredictionNetherDecorationTest.bootstrap(); }
    @AfterAll static void restore() { PredictionNetherDecorationTest.restore(); }

    /** Snowy plains west of x = 8, plains east of it. */
    private static ClientTerrainSampler coast() {
        var context = spy(PredictionNetherDecorationTest.sampler(Biomes.PLAINS, false));
        doAnswer(call -> PredictionNetherDecorationTest.biomes.getHolderOrThrow(
                call.<Integer>getArgument(0) < 2 ? Biomes.SNOWY_PLAINS : Biomes.PLAINS)).when(context).noiseBiome(anyInt(), anyInt(), anyInt());
        return context;
    }

    /** Rows 0 to 7 are sea. Row 8 is land, row 9 the generator's own ice, row 10 lava. */
    private static PredictionSurfaceStage stage(ClientTerrainSampler context) {
        return new PredictionSurfaceStage(context, (pos, chunk) -> {
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = 0; y < SEA; y++) {
                BlockState block = y < BED || z == 8 ? Blocks.STONE.defaultBlockState()
                        : z == 9 && y == SEA - 1 ? Blocks.ICE.defaultBlockState()
                        : z == 10 ? Blocks.LAVA.defaultBlockState() : Blocks.WATER.defaultBlockState();
                chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x, y & 15, z, block);
            }
        });
    }

    private static boolean freezes(ClientTerrainSampler context, int x, int z) {
        var water = new BlockPos(x, SEA - 1, z);
        return new BiomeManager(context::noiseBiome, BiomeManager.obfuscateSeed(context.profile().seed()))
                .getBiome(water.above()).value().coldEnoughToSnow(water);
    }

    @Test void seaFreezesWhereTheGameFreezesIt() {
        var context = coast();
        try (var stage = stage(context)) {
            var samples = new ClientColumnSample[18 * 18];
            stage.refineChunk(0, 0, 1, 18, samples, 1, 17, 1, 17, () -> true);
            assertEquals(0, stage.failures());
            int frozen = 0;
            for (int z = 0; z < 8; z++) for (int x = 0; x < 16; x++) {
                var sample = samples[(z + 1) * 18 + x + 1];
                assertEquals(BED, sample.surfaceY());
                assertEquals(SEA, sample.fluidY());
                assertEquals(1, sample.fluid());
                assertEquals(freezes(context, x, z), sample.ice(), x + ", " + z);
                if (sample.ice()) frozen++;
            }
            assertTrue(frozen > 0 && frozen < 128, "columns with ice " + frozen);
            for (int z = 8; z < 11; z++) assertFalse(samples[(z + 1) * 18 + 1].ice(), "row " + z);
        } finally { context.close(); }
    }

    /** The step's biome filter asks the biome at the chunk's lowest corner. A crimson forest does not list the step. */
    @Test void aChunkOverABiomeWithoutTheFreezeStepStaysOpen() throws Exception {
        var context = spy(PredictionNetherDecorationTest.sampler(Biomes.SNOWY_PLAINS, false));
        doAnswer(call -> PredictionNetherDecorationTest.biomes.getHolderOrThrow(call.<Integer>getArgument(1) < 4
                && call.<Integer>getArgument(0) >= 2 ? Biomes.CRIMSON_FOREST : Biomes.SNOWY_PLAINS))
                .when(context).noiseBiome(anyInt(), anyInt(), anyInt());
        try (var stage = stage(context)) {
            for (int x : new int[]{0, 15, 16, 31}) {
                assertEquals(x < 16, stage.sample(x, 0).ice(), "whole chunk at " + x);
                assertEquals(x < 16, single(stage, x, 0).ice(), "single column at " + x);
            }
        } finally { context.close(); }
    }

    /** The sample of one column in a result as the prediction add-on makes it. */
    private static ClientColumnSample single(PredictionSurfaceStage stage, int x, int z) throws Exception {
        var columns = new PredictionColumnVolume[256];
        columns[(z & 15) * 16 + (x & 15)] = stage.column(x, z);
        var type = Class.forName(PredictionSurfaceStage.class.getName() + "$Result");
        var create = type.getDeclaredConstructor(PredictionColumnVolume[].class, int[].class, long.class);
        var sample = PredictionSurfaceStage.class.getDeclaredMethod("sample", type, int.class, int.class, ClientColumnSample.class);
        create.setAccessible(true);
        sample.setAccessible(true);
        return (ClientColumnSample) sample.invoke(stage, create.newInstance(columns, null, 0L), x, z, null);
    }

    /** The prediction add-on builds a result of single columns with this constructor and has VSS sample it. */
    @Test void aResultOfSingleColumnsFreezesAlike() throws Exception {
        var context = coast();
        try (var stage = stage(context)) {
            for (int slot = 0; slot < 256; slot++)
                assertEquals(stage.sample(slot & 15, slot >> 4), single(stage, slot & 15, slot >> 4));
        } finally { context.close(); }
    }

    @Test void aGeneratorThatDecidesItsOwnIceKeepsItsWaterOpen() {
        var context = coast();
        doAnswer(call -> call.<Integer>getArgument(1) < 4).when(context).decidesIce(anyInt(), anyInt());
        try (var stage = stage(context)) {
            for (int z = 0; z < 8; z++) assertEquals(z >= 4, stage.sample(0, z).ice(), "row " + z);
        } finally { context.close(); }
    }
}
