package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;

class PredictionPackedCrownTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void clusteredPagesPreserveEveryRunAndOrderedIntersections() {
        var original=new ArrayList<PredictionVoxySource.Box>();
        for(int i=0;i<4096;i++) {
            int x=(i%13)-300,y=i%31-101,z=i%17+77;
            if(i%512==0) {x+=800;y+=128;z+=900;}
            original.add(new PredictionVoxySource.Box(x,y,z,x+1+i%4,y+1+i%3,z+1+i%2,
                    (i%3==0?Blocks.OAK_LEAVES:Blocks.SPRUCE_LEAVES).defaultBlockState()));
        }
        var pages=PredictionVoxyBoxes.of(original);
        assertEquals(original,pages);
        var index=pages.index();
        for(int i=0;i<6;i++) {
            int x=-300+i*2;
            int[] expected=java.util.stream.IntStream.range(0,original.size()).filter(k->{
                var r=original.get(k);
                return r.minX()<x+4 && r.maxX()>x && r.minY()<-82 && r.maxY()>-92 && r.minZ()<88 && r.maxZ()>79;
            }).toArray();
            assertArrayEquals(expected,index.intersect(x,-92,79,x+4,-82,88));
        }
        assertTrue(pages.bytes()+index.bytes()<6L*original.size(),"geometry and reserved index must fit");
    }
}
