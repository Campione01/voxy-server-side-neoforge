package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowyDirtBlock;
import org.junit.jupiter.api.Test;

class PredictionSnowAuthoredTest {
    @Test void snowyTextureDoesNotClaimCoarseTerrainButPlacedSoilDoes() {
        PredictionCanopyTest.bootstrap();
        var context = PredictionFormalFreezeTest.hill(true,true);
        var sampler = new ClientTerrainSampler(context.profile().seed(),context.profile()) {
            @Override ClientTerrainSampler decorationContext() { return context; }
            @Override public ClientColumnSample sampleSurface(int x, int z) {
                var s = context.sampleSurface(x,z);
                return new ClientColumnSample(145,145,0,s.topBlockIndex(),0,0,0,0,0,
                        s.flags() | ClientColumnSample.FLAG_SNOW,0,s.underBlockIndex(),s.deepBlockIndex(),
                        s.surfaceBottom(),s.lowerTop(),s.lowerBottom(),s.spanFloor());
            }
        };
        var p = new BlockPos(-22080,145,6706);
        var blocks = new PredictionVegetation(sampler,null,false).chunk(-1380,419);
        assertTrue(blocks.get(p).is(Blocks.SNOW));
        // Repeat this observed column over a single 2x2 probe footprint.
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        for (int dy = -1; dy <= 0; dy++) {
            var state = blocks.get(p.above(dy));
            if (state != null) boxes.add(new PredictionVoxySource.Box(0,16+dy,0,2,17+dy,2,state));
        }
        var cells = PredictionCanopyTest.volume(64,2,boxes,false,Blocks.GRASS_BLOCK.defaultBlockState());
        assertEquals(PredictionCanopyTest.MAPPER.map(Blocks.SNOW.defaultBlockState(),""),
                cells[7 << 10] & (0xfffffL << 27), "snow at the coarse terrain top");
        var edited = new PredictionDecorationLevel(sampler,context,RegistryAccess.EMPTY,-1380,419);
        edited.setBlock(p.below(),Blocks.PODZOL.defaultBlockState(),2);
        edited.beginFeature();
        edited.beginFreeze();
        edited.finishFreeze(new BlockPos(-22080,-80,6704));
        edited.endFeature(true);
        assertTrue(edited.placed().get(p.below()).is(Blocks.PODZOL));
        assertTrue(edited.placed().get(p.below()).getValue(SnowyDirtBlock.SNOWY));
    }
}
