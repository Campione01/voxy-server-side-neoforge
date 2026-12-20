package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PredictionOverhangSnowTest {
    @Test void hillAfterNeighbourCompositionAndRestore(@TempDir Path directory) throws Exception {
        PredictionCanopyTest.bootstrap();
        var sampler = PredictionFormalFreezeTest.hill(false, true);
        var vegetation = new PredictionVegetation(sampler, null, false);
        var north = vegetation.chunk(-1381,418);
        var east = vegetation.chunk(-1380,419);
        assertNull(north.get(new BlockPos(-22085,145,6703)));
        assertTrue(east.get(new BlockPos(-22080,145,6706)).is(Blocks.SNOW));
        var south = vegetation.chunk(-1381,419);
        int settings = PredictionVegetation.runtimeSettings();
        try (var disk = new PredictionDiskCache(directory, 20261216L)) {
            for (var p : List.of(new BlockPos(-22085,150,6703), new BlockPos(-22080,153,6706))) {
                assertTrue(south.get(p.below()).is(Blocks.SPRUCE_LEAVES));
                assertFalse(south.containsKey(p));
                int x = p.getX() & -64, z = p.getZ() & -64;
                var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,x >> 6,z >> 6,0);
                var columns = new Column[64*64];
                Arrays.fill(columns,new Column(List.of(new Run(0,145,Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:taiga"));
                var samples = new ClientColumnSample[65*65];
                Arrays.fill(samples,PredictionVoxelFixtures.sample(145));
                var plants = vegetation.cachedDisplayForRendering(x,z,64,1,k -> false);
                var raw = new Tile(key,x,z,64,64,1,columns,List.of(),65536).withVegetation(plants,null);
                var checked = PredictionSnowCover.withWeather(samples,raw,plants,null);
                int index = (p.getZ()-z)*65+p.getX()-x;
                assertTrue(PredictionSnowCover.verified(checked[index]));
                var shown = PredictionSnowCover.preview(raw,checked,sampler);
                assertSnow(shown,p);
                System.out.println("OVERHANG " + p + " verifiedGround=145");
                assertSnow(PredictionSnowCover.preview(shown,checked,sampler),p);
                int cell = (p.getZ()-z)*64+p.getX()-x;
                var off = new PredictionDecorationRange(false,0,0,0).display(shown);
                assertEquals(p.getX()==-22080,off.columns()[cell].runs().getLast().state().is(Blocks.SNOW));

                var heights = new int[checked.length];
                Arrays.fill(heights,145);
                var resident = new PredictionTileManager.PredictionTile(key,heights,heights,checked,
                        PredictionVoxelData.forVoxy(raw),new PredictionDepthBound(0,155),0,1,64,1);
                var identity = PredictionVoxelCache.identity(sampler);
                try (var lease = disk.lease(PredictionDiskCache.Key.voxels(key.tileX(),key.tileZ(),0))) {
                    assertTrue(disk.writeVoxelsLater(lease,resident,settings,identity).get(10,TimeUnit.SECONDS));
                    var restored = disk.readVoxels(lease,key,settings,identity).restore(2,false);
                    assertSnow(PredictionSnowCover.preview(restored.data().voxyTile,restored.samples(),sampler),p);
                }
                var edited = vegetation.cachedDisplayForRendering(x,z,64,1,
                        k -> k == PredictionVegetationDisplayCache.chunkKey(p.getX() >> 4,p.getZ() >> 4));
                assertFalse(edited.blocks().containsKey(p.below()));
            }
        } finally {
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
        assertNotEquals(0,settings & (1 << 25), "reject pre-bridge tree and voxel records");
    }

    private static void assertSnow(Tile view, BlockPos p) {
        int x = p.getX()-view.baseX(), z = p.getZ()-view.baseZ();
        var layers = view.features().stream().filter(b -> b.state().is(Blocks.SNOW)
                && x>=b.minX() && x<b.maxX() && z>=b.minZ() && z<b.maxZ()).map(Box::minY).toList();
        assertEquals(List.of(p.getY()),layers,p.toString());
        assertFalse(view.columns()[z*64+x].runs().getLast().state().is(Blocks.SNOW));
    }
}
