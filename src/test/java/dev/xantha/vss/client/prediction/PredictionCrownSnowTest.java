package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PredictionCrownSnowTest {
    @Test void composedTopUsesClimateAndDoesNotStackSnow() {
        PredictionCanopyTest.bootstrap();
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.cacheBiomeIndices()).thenReturn(Map.of("test:cold", 0, "test:warm", 1));
        when(sampler.snowAt(anyInt(), any())).thenAnswer(call ->
                (int)call.getArgument(0) == 0 && ((BlockPos)call.getArgument(1)).getY() >= 74);
        var grass = new Run(0, 64, Blocks.GRASS_BLOCK.defaultBlockState());
        var columns = new Column[16];
        Arrays.fill(columns, new Column(List.of(grass), "test:cold"));
        columns[1] = new Column(List.of(grass), "test:warm");
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var original = List.of(new Box(0, 67, 0, 4, 70, 1, leaf),
                new Box(0, 72, 0, 3, 74, 1, leaf), new Box(2, 74, 0, 3, 75, 1, Blocks.SNOW.defaultBlockState()),
                new Box(0, 70, 1, 1, 74, 2, leaf), new Box(0, 74, 1, 1, 77, 2, Blocks.OAK_LOG.defaultBlockState()),
                new Box(1, 70, 1, 2, 74, 2, leaf), new Box(1, 74, 1, 2, 75, 2, Blocks.FERN.defaultBlockState()));
        var tile = new Tile(new PredictionTileKey(Level.OVERWORLD,0,0,0),0,0,4,4,1,columns,original,1024,false,0);
        var samples = new ClientColumnSample[25];
        Arrays.fill(samples,PredictionVoxelFixtures.sample(64));
        var result = PredictionSnowCover.preview(tile,samples,sampler);
        var layers = new HashMap<BlockPos,Integer>();
        for (Box b : result.features()) if (b.state().is(Blocks.SNOW))
            for (int x=b.minX(); x<b.maxX(); x++) for (int z=b.minZ(); z<b.maxZ(); z++)
                layers.merge(new BlockPos(x,b.minY(),z), 1, Integer::sum);
        assertEquals(Map.of(new BlockPos(0,74,0),1,new BlockPos(2,74,0),1,new BlockPos(0,77,1),1),layers);
        assertEquals(result.features(),PredictionSnowCover.preview(result,samples,sampler).features());
        assertEquals(original,tile.features());
    }
}
