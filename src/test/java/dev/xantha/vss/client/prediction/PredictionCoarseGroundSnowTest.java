package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionVegetationDisplayCache.Source;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PredictionCoarseGroundSnowTest {
    private static final int VERIFIED = 1 << 17;
    private static final int SPAN = 16;

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 8})
    void unevenGroundHandsSnowToComposedLeaves(int step) {
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.cacheBiomeIndices()).thenReturn(Map.of("minecraft:taiga", 0));
        when(sampler.snowAt(eq(0), any())).thenReturn(true);
        var snow = Blocks.SNOW.defaultBlockState();
        var leaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        int axis = SPAN / step;
        var columns = new Column[axis * axis];
        var grass = new Run(0,145,Blocks.GRASS_BLOCK.defaultBlockState());
        Arrays.fill(columns, new Column(List.of(grass), "minecraft:taiga"));
        columns[0] = new Column(List.of(grass, new Run(145,146,snow)), "minecraft:taiga");
        var samples = new ClientColumnSample[(axis+1)*(axis+1)];
        Arrays.fill(samples, sample(VERIFIED));
        samples[0] = sample(VERIFIED | ClientColumnSample.FLAG_SNOW);
        samples[axis+1] = sample(ClientColumnSample.FLAG_CAPTURED);
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,0,0);
        var base = new Tile(key,0,0,SPAN,axis,step,columns,List.of(),1024);

        // The first four positions share a terrain sample but freeze independently.
        var local = new Source(0, Map.of(
                new BlockPos(0,145,0), snow, new BlockPos(1,146,0), snow,
                new BlockPos(0,143,1), snow, new BlockPos(1,141,1), snow,
                new BlockPos(step+1,146,0), snow, new BlockPos(1,144,step), snow));
        var adjacent = new Source(PredictionVegetationDisplayCache.chunkKey(-1,0), Map.of(
                new BlockPos(0,150,0), leaf, new BlockPos(1,150,0), leaf,
                new BlockPos(0,149,1), leaf, new BlockPos(0,150,1), snow,
                new BlockPos(1,143,1), leaf,
                new BlockPos(step,150,0), leaf, new BlockPos(1,150,step), leaf));
        var raw = compose(base,List.of(local,adjacent),false);
        var shown = PredictionSnowCover.preview(raw,samples,sampler);
        assertAll("spacing " + step,
                () -> assertEquals(List.of(151), layers(shown,1,0), "upslope ground"),
                () -> assertEquals(List.of(150), layers(shown,0,1), "existing crown snow"),
                () -> assertEquals(List.of(144), layers(shown,1,1), "crown below the neighbouring sample"),
                () -> assertEquals(List.of(151), layers(shown,0,0), "sample point"),
                () -> assertEquals(List.of(151), layers(shown,step,0), "verified dry soil"),
                () -> assertEquals(List.of(146), layers(shown,step+1,0), "open snow next to dry soil"),
                () -> assertEquals(List.of(144,151), layers(shown,1,step), "captured ground"),
                () -> assertEquals(List.of(146), layers(raw,1,0), "raw placement"));
        assertFalse(snowRun(shown,0));
        assertFalse(snowRun(shown,1));

        // Cut only the incoming tree. The original verified ground placement is still available.
        var cut = PredictionSnowCover.preview(compose(base,List.of(local),false),samples,sampler);
        assertEquals(List.of(145), layers(cut,0,0));
        assertEquals(List.of(146), layers(cut,1,0));
        assertEquals(List.of(143), layers(cut,0,1));
        assertEquals(List.of(141), layers(cut,1,1));
        assertTrue(layers(cut,step,0).isEmpty());
        assertFalse(snowRun(cut,1));

        var off = new PredictionDecorationRange(false,0,0,0).display(shown);
        assertTrue(snowRun(off,0));
        assertFalse(snowRun(off,1));
        var edited = PredictionSnowCover.preview(compose(base,List.of(local,adjacent),true),samples,sampler);
        assertTrue(edited.features().isEmpty(), "edited chunk excludes predictions from both sources");
    }

    private static Tile compose(Tile base, List<Source> sources, boolean edited) {
        var plants = new PredictionVegetationDisplayCache().tile(0,0,SPAN,base.step(),true,sources,
                chunk -> edited && chunk == 0);
        return base.withVegetation(plants,null);
    }

    private static boolean snowRun(Tile tile, int cell) {
        return tile.columns()[cell].runs().getLast().state().is(Blocks.SNOW);
    }

    private static List<Integer> layers(Tile tile, int x, int z) {
        return tile.features().stream().filter(box -> box.state().is(Blocks.SNOW)
                && x >= box.minX() && x < box.maxX() && z >= box.minZ() && z < box.maxZ())
                .map(Box::minY).sorted().toList();
    }

    private static ClientColumnSample sample(int flags) {
        var s = PredictionVoxelFixtures.sample(145);
        return new ClientColumnSample(145,145,0,s.topBlockIndex(),0,0,0,0,0,flags,0,
                s.underBlockIndex(),s.deepBlockIndex(),s.surfaceBottom(),s.lowerTop(),s.lowerBottom(),s.spanFloor());
    }
}
