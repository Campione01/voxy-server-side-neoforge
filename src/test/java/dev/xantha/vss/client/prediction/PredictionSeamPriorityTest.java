package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSeamPriorityTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static PredictionTileKey key(int z, int lod) {
        return new PredictionTileKey(Level.OVERWORLD, 0, z, lod);
    }

    private static PredictionTileManager manager() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",123);
        var sampler = new ClientTerrainSampler(42, profile) {
            @Override boolean stagedSurface() { return true; }
        };
        var m = new PredictionTileManager(Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),
                null, PredictionCpuBudget.fixed(8));
        set(m,"unifiedVoxy",true);
        set(m,"workView",PredictionWorkView.of(8,80,8,0,0,1,70,1.6));
        var update = PredictionTileManager.class.getDeclaredMethod("updateSeam",int.class,int.class,int.class);
        update.setAccessible(true);
        update.invoke(m,0,0,128);
        return m;
    }

    @Test void visibleEdgePrecedesDistantPromotionWithinNearBudget() throws Exception {
        var edge = key(2,0);
        var distant = key(9,0);
        var release = new CountDownLatch(1);
        try (var m = manager()) {
            assertTrue(PredictionWorkOrder.intersectsSeam(edge,m.layout(),8,8,128));
            assertFalse(PredictionWorkOrder.intersectsSeam(key(0,0),m.layout(),8,8,128));
            assertFalse(PredictionWorkOrder.intersectsSeam(key(3,0),m.layout(),8,8,128));
            var pool = (ThreadPoolExecutor)get(m,"executor");
            pool.setCorePoolSize(1);
            pool.setMaximumPoolSize(1);
            var running = new CountDownLatch(1);
            pool.execute(new PredictionTask(null,0,0D,()->{
                running.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }));
            assertTrue(running.await(5,TimeUnit.SECONDS));
            try {
                var ready = (Map<PredictionTileKey,PredictionTile>)get(m,"ready");
                var surfaces = (PredictionSurfaceQueue<PredictionTileKey>)get(m,"visibleSurfaceWork");
                for (var key : List.of(distant,edge)) {
                    ((Set<PredictionTileKey>)get(m,"desiredKeys")).add(key);
                    ((Set<PredictionTileKey>)get(m,"surfaceDesired")).add(key);
                    ready.put(key, PredictionVoxelCacheTest.tile(key,64,false));
                }
                set(m,"viewBands",Map.of(edge,0,distant,0));
                assertTrue(((List<?>)get(m,"seamCandidates")).contains(edge));
                set(m,"seamCandidates",List.of(edge));
                surfaces.add(distant);
                var turn = PredictionTileManager.class.getDeclaredMethod("serviceGenerationTurn",int.class,int.class,long.class);
                turn.setAccessible(true);
                synchronized (m) {
                    assertEquals(true,turn.invoke(m,0,0,Long.MAX_VALUE));
                    assertTrue(((Set<?>)get(m,"surfacePending")).contains(edge));
                    assertEquals(1,get(m,"nearGenerationAdmissions"));
                    assertEquals(16L,get(m,"nextSeamTurn"));
                    assertEquals(edge,get(m,"seamInFlight"));
                    assertEquals(1,m.pendingCount());
                    var next = PredictionTileManager.class.getDeclaredMethod("admitSeam",int.class,int.class,long.class);
                    next.setAccessible(true);
                    var other = key(-2,0);
                    ready.put(other, PredictionVoxelCacheTest.tile(other,64,false));
                    ((Set<PredictionTileKey>)get(m,"desiredKeys")).add(other);
                    ((Set<PredictionTileKey>)get(m,"surfaceDesired")).add(other);
                    set(m,"viewBands",Map.of(other,0));
                    set(m,"seamCandidates",List.of(other));
                    set(m,"nearGenerationAdmissions",0);
                    set(m,"generationEnqueues",15L);
                    set(m,"seamInFlight",null);
                    assertEquals("DEFERRED",next.invoke(m,0,0,Long.MAX_VALUE).toString());
                    assertEquals(1,m.pendingCount());
                }
            } finally { release.countDown(); }
        } finally { release.countDown(); }
    }

    @Test void parentWaitsForCurrentDrawableChild() throws Exception {
        try (var m = manager()) {
            var parent = key(1,1);
            var child = key(2,0);
            var ready = (Map<PredictionTileKey,PredictionTile>)get(m,"ready");
            ready.put(parent, PredictionVoxelCacheTest.tile(parent,64,true));
            ((Set<PredictionTileKey>)get(m,"terrainLeaves")).add(child);
            ((Set<PredictionTileKey>)get(m,"surfaceDesired")).add(child);
            set(m,"viewBands",Map.of(child,0));
            assertTrue(m.holdsSeamCover(parent));
            var tile = PredictionVoxelCacheTest.tile(child,64,true);
            ready.put(child,tile);
            ((Set<PredictionTileKey>)get(m,"surfaceReady")).add(child);
            long revision = ((AtomicLong)get(m,"meshRevision")).get();
            set(m,"displayGoals",Map.of(child,new PredictionLoadingPreparation.DisplayGoal(
                    tile.revision(),0,revision,64,false,false)));
            assertTrue(m.holdsSeamCover(parent),"resident child is not an uploaded replacement");
            set(m,"displayGoals",Map.of(child,new PredictionLoadingPreparation.DisplayGoal(
                    tile.revision(),0,revision,64,false,true)));
            assertFalse(m.holdsSeamCover(parent));
            ((Map<PredictionTileKey,Long>)get(m,"captureEpochs")).put(child,1L);
            assertTrue(m.holdsSeamCover(parent),"stale uploads cannot release the only cover");
        }
    }
}
