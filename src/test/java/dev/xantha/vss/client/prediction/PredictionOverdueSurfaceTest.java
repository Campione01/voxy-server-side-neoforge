package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionOverdueSurfaceTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static PredictionTileKey put(PredictionTileManager manager, int z, int lod) throws Exception {
        var key = new PredictionTileKey(Level.OVERWORLD, 0, z, lod);
        var tile = PredictionVoxelCacheTest.tile(key, 16, false);
        tile.data().voxyTile = PredictionVoxelFixtures.flat(key,16,tile.spacingBlocks(),64).voxyTile;
        tile.data().surfacePending = true;
        ((Map<PredictionTileKey,PredictionTile>)get(manager,"ready")).put(key,tile);
        ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(key);
        ((Set<PredictionTileKey>)get(manager,"voxyDetailTargets")).add(key);
        return key;
    }

    @Test void visibleFirstCoverUsesOrdinaryCapacityAndPreservesWideAndSeamTurns() throws Exception {
        var saved = VSSClientConfig.CONFIG;
        var config = new VSSClientConfig();
        config.predictionDecorations = config.predictionFarDecorations = true;
        config.predictionExactDistanceBlocks = 1024;
        config.predictionRefinementWorkers = 4;
        VSSClientConfig.CONFIG = config;
        var release = new CountDownLatch(1);
        var profile = PredictionTeleportLoadingTest.PROFILE;
        var sampler = new ClientTerrainSampler(profile.seed(), profile) {
            @Override boolean stagedSurface() { return true; }
            @Override boolean supportsFarDecorations() { return true; }
        };
        try (var manager = new PredictionTileManager(Level.OVERWORLD,sampler,new PredictionMemoryBudget(
                512L * PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,4),
                null, PredictionCpuBudget.fixed(4))) {
            var view = PredictionWorkView.of(8,80,8,0,0,1,70,1.6);
            var range = new PredictionDecorationRange(true,8192,8,8);
            set(manager,"layout",VssLodLayout.of(8192,6,true,false));
            set(manager,"workView",view);
            set(manager,"cameraBlockX",8D);
            set(manager,"cameraBlockZ",8D);
            set(manager,"decorationRange",range);
            set(manager,"unifiedVoxy",true);
            set(manager,"admissionBatch",true);
            set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));

            // Freeze workers to inspect actual queued tasks and release their reservations.
            var executor = (ThreadPoolExecutor)get(manager,"executor");
            executor.setMaximumPoolSize(4);
            executor.setCorePoolSize(4);
            var entered = new CountDownLatch(4);
            for (int i=0; i<4; i++) executor.execute(new PredictionTask(null,0,0,() -> {
                entered.countDown();
                try { release.await(20,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var wide = put(manager,3,4);
            var reserve = PredictionTileManager.class.getDeclaredMethod("tryReserveBuildSlots",
                    PredictionTileKey.class,boolean.class,boolean.class);
            reserve.setAccessible(true);
            try (var hold = (AutoCloseable)reserve.invoke(manager,wide,true,false)) {
                assertNotNull(hold);
                var near = put(manager,7,0);
                var middle = put(manager,12,0);
                var pipeline = new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
                set(manager,"planning",pipeline);
                var input = new PredictionVoxyWorkPreparation.Input(manager.layout(),null,view,
                        8,80,8,1000,-64,384,768,0,0,Set.of(near,middle),Set.of(),Set.of(),Set.of(),
                        new RenderSnapshot(Level.OVERWORLD,manager.layout(),
                                Map.copyOf((Map<PredictionTileKey,PredictionTile>)get(manager,"ready")),Map.of()),
                        Map.of(),1024,true,Map.of(),Map.of(),Set.of(),range,Set.of(),Set.of());
                assertTrue(pipeline.details.request(input));
                var publish = PredictionTileManager.class.getDeclaredMethod("publishVoxyWork");
                publish.setAccessible(true);
                publish.invoke(manager);
                TimeUnit.MILLISECONDS.sleep(2050);
                put(manager,12,0); // A newer terrain revision must not erase the old claim.
                set(manager,"generationEnqueues",4L);
                var turn = PredictionTileManager.class.getDeclaredMethod("serviceGenerationTurn",
                        int.class,int.class,long.class);
                turn.setAccessible(true);
                assertEquals(true,turn.invoke(manager,0,0,Long.MAX_VALUE));
                var task = (PredictionTask)executor.getQueue().remove();
                try {
                    assertEquals(middle,get(task,"key"),"the overdue middle tile can share a long wide segment");
                    assertEquals(true,get(task,"surface"));
                    assertEquals(1,((AtomicInteger)get(manager,"activeWidePreviews")).get());
                    assertEquals(2,((AtomicInteger)get(manager,"activeSurfaceBuilds")).get());
                    var seam = PredictionTileManager.class.getDeclaredMethod("seamPreviewPermit");
                    seam.setAccessible(true);
                    assertEquals(true,seam.invoke(manager));
                    assertEquals(0L,get(manager,"nextCanopyTurn"));
                    assertEquals(12L,get(manager,"nextFarTurn"));
                    assertEquals(1,get(manager,"nearGenerationAdmissions"));
                } finally {
                    task.releaseAdmission();
                }
                assertEquals(1,((AtomicInteger)get(manager,"activeSurfaceBuilds")).get());
            } finally { release.countDown(); }
        } finally {
            release.countDown();
            VSSClientConfig.CONFIG = saved;
        }
    }
}
