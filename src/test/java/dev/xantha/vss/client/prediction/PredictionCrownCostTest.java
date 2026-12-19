package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCrownCostTest {
    @Test void noEagerDistantSummaryOnPublishedTiles() {
        PredictionCanopyTest.bootstrap();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        var columns = new Column[64];
        Arrays.fill(columns, new Column(List.of(new Run(0,64,Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:plains"));
        var boxes = List.of(new Box(4,72,4,12,80,12,Blocks.OAK_LEAVES.defaultBlockState()));
        var placed = new Tile(key,0,0,64,8,8,columns,boxes,512,true,0);
        var retained = new Tile(key,0,0,64,8,8,columns,List.of(),512).retainFeatures(placed);
        for (var tile : List.of(placed, retained)) {
            assertEquals(1, tile.boxCount());
            assertEquals(tile.boxes().bytes(), tile.boxBytes());
            assertEquals(tile.featureIndex().bytes(), tile.indexBytes());
            assertTrue(Arrays.stream(tile.getClass().getRecordComponents())
                    .noneMatch(c -> c.getName().equals("distantView")));
        }
    }
}
