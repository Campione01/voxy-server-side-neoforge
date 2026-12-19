package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCanopyAppearanceTest {
    @BeforeAll static void setup() { PredictionCanopyTest.bootstrap(); }

    /** Subdivision waits for terrain at the requested spacing; a published crown and slope do not stand in for it. */
    @Test void publishedChildCrownDoesNotAllowSubdivisionBeforeTerrainIsReady() {
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 3);
        var columns = new Column[64];
        Arrays.fill(columns, new Column(List.of(new Run(0, 64, Blocks.GRASS_BLOCK.defaultBlockState())),
                "minecraft:plains"));
        var base = new Tile(key, 0, 0, 512, 8, 64, columns, List.of(), 512);
        var samples = new ClientColumnSample[81];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(64));
        var box = new Box(4, 72, 4, 8, 76, 8, Blocks.CHERRY_LEAVES.defaultBlockState());
        var coarse = PredictionVoxyBoxes.of(List.of(new Box(0,72,0,8,80,8,box.state())));
        for (boolean complete : new boolean[]{true,false}) {
            if (!complete) samples[0] = null;
            var levels = new PredictionFarProjection.Levels(coarse,coarse,72,80,
                    new PredictionPreviewGround.Surface(base,samples));
            var tile = new Tile(key,0,0,512,8,64,columns,List.of(box),512,false,0,null,true,64,1,levels);
            try (var source = new PredictionVoxySource()) {
                source.put(tile);
                assertFalse(source.requestDetail(VoxyPredictionBridge.position(4,0,0,0),(x,z)->false));
                assertFalse(source.requestDetail(VoxyPredictionBridge.position(3,0,0,0),(x,z)->false));
                assertTrue(source.detailRequests().contains(new Detail(0,0,2)));
                assertFalse(source.requestDetail(VoxyPredictionBridge.position(2,0,0,0),(x,z)->false));
            }
        }
    }

    @Test void mixedCrownsKeepMinorityLeavesAndSparseArea() {
        var pink = Blocks.CHERRY_LEAVES.defaultBlockState();
        var blue = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var boxes = new ArrayList<Box>();
        for (int z=0;z<128;z+=8) for(int x=0;x<128;x+=8) {
            boxes.add(new Box(x,32,z,x+6,36,z+8,pink));
            boxes.add(new Box(x+6,32,z,x+8,36,z+8,blue));
            boxes.add(new Box(x,48,z,x+4,52,z+4,pink));
        }
        var data = PredictionCanopyTest.volume(128,8,boxes,false,Blocks.SNOW_BLOCK.defaultBlockState());
        Collections.reverse(boxes);
        assertArrayEquals(data,PredictionCanopyTest.volume(128,8,boxes,false,Blocks.SNOW_BLOCK.defaultBlockState()));
        int minority=0,open=0;
        for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            int i=z*32+x;
            if((data[4*1024+i]&(0xfffffL<<27))==PredictionCanopyTest.MAPPER.map(blue,"")) minority++;
            if((data[6*1024+i]&(0xfffffL<<27))==0) open++;
        }
        assertTrue(minority>0 && minority<128,"mixed stands must keep their less frequent leaf material");
        assertEquals(192,open,"a 4x4 footprint in each 8x8 cell covers one quarter of the layer");
    }

    @Test void aVerticalCrownUsesOneRepresentativeColumnAtEveryHeight() {
        var leaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        for (int step : new int[]{8, 16}) {
            var votes = new PredictionFarDecoration.Votes(step);
            for (int z = 0; z < step / 2; z++) for (int x = 0; x < step; x++)
                votes.add(leaf, x, z, 1, 4);
            int count = 0;
            for (int x = -8; x < 8; x++) for (int z = -8; z < 8; z++) {
                var low = votes.meshWinner(net.minecraft.core.BlockPos.asLong(x*step, 64, z*step));
                var high = votes.meshWinner(net.minecraft.core.BlockPos.asLong(x*step, 96, z*step));
                assertSame(low, high);
                if (low == leaf) count++;
            }
            assertEquals(128, count, "the same half-covered layer is not expanded or independently thinned");
        }
    }
}
