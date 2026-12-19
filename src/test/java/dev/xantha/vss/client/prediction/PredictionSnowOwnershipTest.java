package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;

class PredictionSnowOwnershipTest {
    @Test void capturedGroundDoesNotOwnPredictedLeaves() {
        PredictionCanopyTest.bootstrap();
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.cacheBiomeIndices()).thenReturn(Map.of("minecraft:taiga", 0));
        when(sampler.snowAt(eq(0), any())).thenReturn(true);
        var ground = new Column(List.of(new Run(0,145,Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:taiga");
        var columns = new Column[4];
        Arrays.fill(columns, ground);
        var leaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var snow = Blocks.SNOW.defaultBlockState();
        var raw = new Tile(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,0,0),
                0,0,2,2,1,columns,List.of(new Box(0,150,0,1,154,1,leaf),
                new Box(1,150,0,2,154,1,Blocks.STONE.defaultBlockState()),
                new Box(0,150,1,2,154,2,leaf),new Box(0,154,1,1,155,2,snow)),512,true,0);
        var samples = new ClientColumnSample[9];
        Arrays.fill(samples, captured(0));
        samples[4] = captured(ClientColumnSample.FLAG_CAPTURE_MIP);
        var display = PredictionSnowCover.preview(raw, samples, sampler);
        assertSame(columns, display.columns());
        assertEquals(List.of(new Box(0,154,0,1,155,1,snow)),
                display.features().subList(raw.features().size(), display.features().size()));
    }

    private static ClientColumnSample captured(int extra) {
        var s = PredictionVoxelFixtures.sample(145);
        return new ClientColumnSample(145,145,0,s.topBlockIndex(),0,0,0,0,0,
                ClientColumnSample.FLAG_CAPTURED | extra,0,s.underBlockIndex(),s.deepBlockIndex(),
                s.surfaceBottom(),s.lowerTop(),s.lowerBottom(),s.spanFloor());
    }
}
