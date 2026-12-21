package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

class PredictionHorizonTurnTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static PredictionTileKey at(int z, int lod) {
        return new PredictionTileKey(Level.OVERWORLD,0,z,lod);
    }

    @Test void paidLargeRegionsGiveTheNextWideStartToCloserMediumCoverage() {
        var large=at(2,4);
        var medium=at(2,3);
        // Ring 2 is still unserved and would otherwise take another 16 turns.
        var another=at(1,4);
        var next=new PredictionVoxyWorkPreparation.Previews(k -> new PredictionSurfaceQueue.Priority(
                PredictionWorkView.VISIBLE, k.lod()==4 ? 1600D*1600 : 768D*768));
        next.charge(large,3,256*256);
        next.published(3);
        next=next.replaceWith(new PredictionVoxyWorkPreparation.Previews(null));
        next.add(another,tile(VssLodLayout.of(8192,6,true,false),another,8).data().voxyTile,false);
        next.add(medium,tile(VssLodLayout.of(8192,6,true,false),medium,8).data().voxyTile,false);
        assertEquals(medium,next.firstInRing(2));
        next.charge(medium,1,256*256);
        assertEquals(another,next.firstInRing(2));
    }

    @Test void ordinaryFirstLayerPrecedesCloserRefinementAndFartherFirstRing() {
        var nearer=at(2,3);
        var farther=at(3,4);
        var refined=at(3,2);
        var next=new PredictionVoxyWorkPreparation.Previews(k -> new PredictionSurfaceQueue.Priority(
                PredictionWorkView.VISIBLE, k.lod()==4 ? 3000D*3000 : k.lod()==3 ? 800D*800 : 600D*600));
        var layout=VssLodLayout.of(8192,6,true,false);
        next.add(farther,tile(layout,farther,8).data().voxyTile,false);
        next.add(nearer,tile(layout,nearer,8).data().voxyTile,false);
        next.add(refined,PredictionVoxelCacheTest.tile(refined,8,false).data().voxyTile,false);
        assertEquals(nearer,next.peekFirst());
        next.remove(nearer);
        assertEquals(farther,next.peekFirst());
        next.remove(farther);
        assertEquals(refined,next.peekFirst());
    }

    @Test void refinedRidgeCanReplaceItsCoarseTemplatesBeforeFormalPlacement() {
        var key=at(3,2);
        var raw=PredictionVoxelCacheTest.tile(key,64,false).data().voxyTile;
        var retained=new PredictionVoxySource.Tile(key,0,768,256,64,4,raw.columns(),raw.features(),
                raw.terrainBytes(),false,1,null,true,32,1);
        assertTrue(PredictionFarPolicy.preview(retained,8,8,1024,false));
        assertFalse(PredictionFarPolicy.preview(retained,8,640,1024,false));
        assertFalse(PredictionFarPolicy.preview(retained,8,8,1024,true));
    }

    private void repair(boolean capture) throws Exception {
        var key=capture ? at(1,3) : at(3,2);
        try (var m=manager(null,new AtomicInteger())) {
            set(m,"layout",VssLodLayout.of(8192,6,true,false));
            set(m,"unifiedVoxy",true);
            set(m,"workView",PredictionWorkView.of(8,120,8,0,0,1,70,1.6));
            set(m,"cameraBlockX",8D);
            set(m,"cameraBlockZ",8D);
            set(m,"decorationRange",new PredictionDecorationRange(true,8192,8,8));
            set(m,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
            set(m,"startupCacheState","timeout");
            set(m,"admissionBatch",true);
            var before=PredictionVoxelCacheTest.tile(key,capture?64:8,false);
            residents(m).put(key,before);
            if (capture) {
                var change=PredictionTileManager.class.getDeclaredMethod("capturedTerrainChanged",
                        it.unimi.dsi.fastutil.longs.LongSet.class,boolean.class);
                change.setAccessible(true);
                synchronized (m) {
                    change.invoke(m,it.unimi.dsi.fastutil.longs.LongSets.singleton(33L),true);
                }
                assertTrue(keys(m,"dirtyTiles").contains(key));
            } else {
                invoke(m,"restoredViewTile",before);
            }
            assertTrue(keys(m,"voxyDetailTargets").isEmpty());
            assertEquals(true,invoke(m,"serviceGenerationTurn",0,0,Long.MAX_VALUE),
                    "visible repair must not wait for new child demand");
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while (m.pendingCount()!=0 && System.nanoTime()<end) Thread.sleep(5);
            var after=residents(m).get(key);
            assertNotSame(before,after);
            assertFalse(keys(m,"dirtyTiles").contains(key));
            if (!capture) assertTrue(after.cellAxis()>before.cellAxis());
        }
    }

    @Test void restoredCoarseGridGetsARealUpgrade() throws Exception { repair(false); }
    @Test void invalidatedWideCoverGetsARealRefresh() throws Exception { repair(true); }
}
