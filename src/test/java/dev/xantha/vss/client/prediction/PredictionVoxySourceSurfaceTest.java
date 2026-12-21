package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PredictionVoxySourceSurfaceTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    // The test registry does not include Terrain Slabs.
    private static BlockState grassSlab() {
        var slab = mock(BlockState.class);
        when(slab.getFluidState()).thenReturn(Fluids.EMPTY.defaultFluidState());
        when(slab.toString()).thenReturn("Block{terrain_slabs:grass_slab}[generated=true,type=bottom]");
        return slab;
    }

    private static Tile tile(Column first) {
        var columns = new Column[16*16];
        Arrays.fill(columns, new Column(List.of(), "minecraft:plains"));
        columns[0] = first;
        return new Tile(new PredictionTileKey(Level.OVERWORLD, 0, 0, 0),
                0, 0, 64, 16, 4, columns, List.of(), 512);
    }

    private static Column split(BlockState cap) {
        return new Column(List.of(new Run(24, 31, Blocks.DIRT.defaultBlockState()),
                new Run(31, 32, cap), new Run(0, 8, Blocks.STONE.defaultBlockState())), "minecraft:plains");
    }

    private static String display(Tile raw, Tile shown, ClientColumnSample[] samples) {
        var sampler = mock(ClientTerrainSampler.class);
        var config = VSSClientConfig.CONFIG;
        String previous = config.snowDiagnosticPoints;
        try (var log = mockStatic(VSSLogger.class)) {
            config.snowDiagnosticPoints = "0,0";
            assertSame(shown, PredictionSnowDiagnostics.display(raw, shown, sampler, samples));
            var line = ArgumentCaptor.forClass(String.class);
            log.verify(() -> VSSLogger.warn(line.capture()));
            return line.getValue();
        } finally {
            config.snowDiagnosticPoints = previous;
        }
    }

    @Test void splitAndContinuousColumnsKeepTheirSurfaceAtBothMeshSteps() {
        var slab = grassSlab();
        var grass = Blocks.GRASS_BLOCK.defaultBlockState();
        var solid = new Column(List.of(new Run(0, 31, Blocks.STONE.defaultBlockState()),
                new Run(31, 32, grass)), "minecraft:plains");
        VoxyPredictionBridge.Mapper mapper = (state, biome) ->
                (state == slab ? 4L : state == grass ? 3L : state.is(Blocks.DIRT) ? 2L : 1L) << 27;
        for (var column : List.of(solid, split(slab))) {
            var raw = tile(column);
            var original = List.copyOf(column.runs());
            var expected = column == solid ? grass : slab;
            try (var source = new PredictionVoxySource()) {
                source.put(raw);
                for (int lod : new int[]{1, 2}) {
                    var data = source.section(VoxyPredictionBridge.position(lod, 0, 0, 0), mapper);
                    int top = 32 >> lod;
                    assertEquals(mapper.map(expected, column.biome()), data[(top-1) << 10], "mesh " + (1 << lod));
                    assertEquals(0L, data[top << 10] & (0xfffffL << 27));
                    assertEquals(column == solid ? 1L << 27 : 0L, data[(12 >> lod) << 10] & (0xfffffL << 27));
                }
            }
            var line = display(raw, raw, null);
            assertTrue(line.contains(" groundY=32 "), line);
            assertTrue(line.contains(" groundTop=" + expected + " shownTop=" + expected + " "), line);
            assertEquals(original, column.runs());
        }
    }

    @Test void diagnosticsKeepSampleHeightAndResolveShownMaterialIndependently() {
        var slab = grassSlab();
        var raw = tile(split(slab));
        var shown = tile(new Column(List.of(new Run(32, 33, Blocks.SNOW.defaultBlockState()),
                new Run(0, 8, Blocks.STONE.defaultBlockState())), "minecraft:plains"));
        var line = display(raw, shown, new ClientColumnSample[]{PredictionVoxelFixtures.sample(32)});
        assertTrue(line.contains(" groundY=32 "), line);
        assertTrue(line.contains(" groundTop=" + slab + " shownTop=" + Blocks.SNOW.defaultBlockState()), line);
    }

    @Test void diagnosticsDistinguishEmptyColumnsFromWaterAboveLowerRock() {
        var empty = tile(new Column(List.of(), "minecraft:plains"));
        var air = tile(new Column(List.of(new Run(8, 16, Blocks.AIR.defaultBlockState())), "minecraft:plains"));
        var line = display(empty, air, null);
        assertTrue(line.contains(" groundY=0 "), line);
        assertTrue(line.contains(" groundTop=empty shownTop=empty "), line);

        var water = tile(split(Blocks.WATER.defaultBlockState()));
        var wet = display(water, water, new ClientColumnSample[]{PredictionVoxelFixtures.sample(31)});
        assertTrue(wet.contains(" groundY=31 "), wet);
        assertTrue(wet.contains(" groundTop=" + Blocks.WATER.defaultBlockState()), wet);
    }
}
