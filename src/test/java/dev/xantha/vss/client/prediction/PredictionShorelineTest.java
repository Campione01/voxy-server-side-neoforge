package dev.xantha.vss.client.prediction;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PredictionShorelineTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final VoxyPredictionBridge.Mapper SKY = new VoxyPredictionBridge.Mapper() {
        @Override public boolean fullSkyFeatures() { return true; }
        @Override public long map(BlockState state, String biome) {
            return (15L << 56) | (state.isAir() ? 0L : state.is(Blocks.DIRT) ? 1L << 27 :
                    state.is(Blocks.FERN) ? 2L << 27 : 3L << 27);
        }
    };

    @Test void bothHalvesFollowRootEvenAcrossNegativeSectionBoundaries() {
        for (var plant : List.of(Blocks.TALL_GRASS, Blocks.LARGE_FERN, Blocks.SUNFLOWER, Blocks.PEONY)) {
            var lower = plant.defaultBlockState();
            var upper = lower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);
            for (int y : new int[]{-65, -64, -1, 0, 62, 63, 64}) {
                for (int step : new int[]{1, 2, 4, 8, 16}) {
                    boolean omit = step >= 4 || Math.floorDiv(y - 1, step) == Math.floorDiv(y, step);
                    assertEquals(omit, PredictionVegetationTraits.omitGroundCover(lower, y, step));
                    assertEquals(omit, PredictionVegetationTraits.omitGroundCover(upper, y + 1, step));
                }
            }
        }
    }

    @Test void leaveWaterPlantsTreesCropsAndUnknownBlocksAlone() {
        for (var block : List.of(Blocks.WATER, Blocks.KELP, Blocks.SEAGRASS, Blocks.TALL_SEAGRASS,
                Blocks.LILY_PAD, Blocks.OAK_LEAVES, Blocks.OAK_LOG, Blocks.WHEAT, Blocks.VINE, Blocks.STONE)) {
            for (int step : new int[]{1, 2, 4, 8, 16})
                assertFalse(PredictionVegetationTraits.omitGroundCover(block.defaultBlockState(), 63, step));
        }
        for (var block : List.of(Blocks.FERN, Blocks.DANDELION, Blocks.POPPY)) {
            assertFalse(PredictionVegetationTraits.omitGroundCover(block.defaultBlockState(), 64, 2));
            assertTrue(PredictionVegetationTraits.omitGroundCover(block.defaultBlockState(), 63, 2));
            assertTrue(PredictionVegetationTraits.omitGroundCover(block.defaultBlockState(), 64, 4));
        }
    }

    // The first column is open water under a retained dirt placement. The next has
    // actual dry ground at 62. Both write orders must keep the supporting block.
    private static PredictionVoxySource.Tile shore(int level, boolean foliage, boolean reversed) {
        int step = 1 << level;
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, level);
        var columns = new PredictionVoxySource.Column[1024];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(58, 63, Blocks.WATER.defaultBlockState())), "minecraft:plains"));
        columns[1] = new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(58, 62, Blocks.WATER.defaultBlockState()),
                new PredictionVoxySource.Run(62, 63, Blocks.DIRT.defaultBlockState())), "minecraft:plains");
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        for (int i = 0; i < 600; i++) {
            int x = (i & 31) * step, z = (i >> 5) * step;
            var ground = new PredictionVoxySource.Box(x,62,z,x+1,63,z+1,Blocks.DIRT.defaultBlockState());
            var fern = new PredictionVoxySource.Box(x,63,z,x+1,64,z+1,Blocks.FERN.defaultBlockState());
            if (reversed && foliage) boxes.add(fern);
            boxes.add(ground);
            if (!reversed && foliage) boxes.add(fern);
        }
        return new PredictionVoxySource.Tile(key,0,0,32*step,32,step,columns,boxes,4096,true,0,null,true,step,0);
    }

    @Test void shoreKeepsItsSupportOnDirectFacesAndCachedSections() {
        for (int level = 0; level <= 4; level++) {
            long pos = VoxyPredictionBridge.position(level,0,level == 0 ? 1 : 0,0);
            int y = (62 >> level) & 31;
            try (var reference = new PredictionVoxySource(); var direct = new PredictionVoxySource();
                 var cached = new PredictionVoxySource(); var reversed = new PredictionVoxySource()) {
                reference.put(shore(level, false, false));
                direct.put(shore(level, true, false));
                cached.put(shore(level, true, false));
                reversed.put(shore(level, true, true));
                long[] expected = reference.section(pos, SKY);
                long[] actual = direct.section(pos, SKY::map);
                assertEquals(1, (actual[y << 10] >>> 27) & 7);
                assertEquals(1, (actual[(y << 10) | 1] >>> 27) & 7);
                if (level == 0) {
                    assertEquals(0, (actual[31 << 10] >>> 27) & 7, "Retained dirt cannot plant a fern on open water");
                    assertEquals(2, (actual[(31 << 10) | 1] >>> 27) & 7, "The fern on dry ground must remain");
                } else assertArrayEquals(expected, actual);
                assertArrayEquals(actual, reversed.section(pos, SKY));
                assertArrayEquals(actual, cached.section(pos, SKY));
                if (level >= 2) assertEquals(1L, cached.diagnostics().get("projectionBuilds"));
                if (level > 0) for (int face = 0; face < 6; face++)
                    assertArrayEquals(reference.face(pos, SKY, face), direct.face(pos, SKY, face));
            }
        }
    }
}
