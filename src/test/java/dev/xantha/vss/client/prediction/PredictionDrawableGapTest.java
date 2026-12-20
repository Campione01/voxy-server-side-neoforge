package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.compat.StrictLodVisibility;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionDrawableGapTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void visibleTerrainKeepsParentUntilUpload() throws Exception {
        var child = new PredictionTileKey(Level.OVERWORLD,-87,26,2);
        var parent = new PredictionTileKey(Level.OVERWORLD,-44,13,3);
        var tile = PredictionVoxelCacheTest.tile(child,64,true);
        try (var visibility = mockStatic(StrictLodVisibility.class);
             var manager = new PredictionTileManager(Level.OVERWORLD,PredictionFirstPreviewTest.sampler(),
                     new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),null)) {
            set(manager,"unifiedVoxy",true);
            set(manager,"layout",VssLodLayout.of(8192,6,true,false));
            set(manager,"workView",PredictionWorkView.of(-22185,300,6619,0,0,1,70,1.6));
            set(manager,"loadingPreparation",new PredictionClientPreparation<>(Runnable::run,PredictionLoadingPreparation::build));
            set(manager,"viewBands",Map.of(child,PredictionWorkView.VISIBLE));
            set(manager,"ordinaryTargets",Map.of(child,64));
            set(manager,"terrainTargets",Map.of(child,64));
            set(manager,"scheduledPlan",List.of(child));
            ((Set<PredictionTileKey>)get(manager,"terrainLeaves")).add(child);
            ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(child);
            var ready = (Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            ready.put(parent,PredictionVoxelCacheTest.tile(parent,32,true));
            ready.put(child,tile);
            var source = (PredictionVoxySource)get(manager,"voxySource");
            assertNotNull(source.put(tile.data().voxyTile));
            PredictionDemandTestSupport.loading(manager,System.nanoTime());
            assertEquals(1,manager.loadingProgress().view().terrainReady());
            assertEquals(0,manager.loadingProgress().view().drawableReady());
            assertTrue(manager.holdsSeamCover(parent),"a CPU resident away from the seam must not retire its only cover");

            checkBatch(manager,source);
            visibility.when(() -> StrictLodVisibility.overlayUploaded(Level.OVERWORLD,-1392,-64,416,-1377,76,431))
                    .thenReturn(true);
            PredictionDemandTestSupport.loading(manager,System.nanoTime());
            assertEquals(1,manager.loadingProgress().view().drawableReady());
            assertFalse(manager.holdsSeamCover(parent));
            // A previously uploaded goal needs fresh residency, even if the CPU tile never changed.
            PredictionDemandTestSupport.loading(manager,System.nanoTime());
            assertTrue(manager.holdsSeamCover(parent));
            ((Set<PredictionTileKey>)get(manager,"dirtyTiles")).add(parent);
            assertFalse(manager.holdsSeamCover(parent),"a real edit must revoke the stale parent");
        }
    }

    private static Object instance(String name) throws Exception {
        var constructor = Class.forName("dev.xantha.vss.compat."+name).getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private static void checkBatch(PredictionTileManager manager, PredictionVoxySource source) throws Exception {
        var type = Class.forName(VoxyPredictionBridge.class.getName()+"$Context");
        var context = mock(type,CALLS_REAL_METHODS);
        var dirty = (Set<Long>)instance("VoxyPendingSections");
        var requested = (Map<Long,AtomicLong>)instance("VoxySectionVersions");
        long near = VoxyPredictionBridge.position(0,0,0,0);
        long parent = VoxyPredictionBridge.position(4,-44,-1,13);
        long child = VoxyPredictionBridge.position(2,-174,0,52);
        long retired = VoxyPredictionBridge.position(3,-87,-1,26);
        long clean = VoxyPredictionBridge.position(2,-173,0,52);
        dirty.addAll(List.of(near,retired,child,parent));
        for (long pos : List.of(near,child,parent,clean)) requested.put(pos,new AtomicLong(42));
        var fields = Map.of("dirty",dirty,"requested",requested,"source",source,
                "gaps",new LinkedHashMap<>(),"gapOwner",new java.lang.ref.WeakReference<>(source));
        for (var entry : fields.entrySet()) {
            var field = type.getDeclaredField(entry.getKey());
            field.setAccessible(true);
            field.set(context,entry.getValue());
        }
        var active = VoxyPredictionBridge.class.getDeclaredField("current");
        active.setAccessible(true);
        Object previous = active.get(null);
        var config = VSSClientConfig.CONFIG;
        boolean enabled = config.enablePrediction;
        var promote = type.getDeclaredMethod("promoteGaps",long.class);
        var poll = type.getDeclaredMethod("nextNotification");
        promote.setAccessible(true);
        poll.setAccessible(true);
        try {
            config.enablePrediction = true;
            active.set(null,context);
            PredictionDemandTestSupport.loading(manager,System.nanoTime());
            promote.invoke(context,Long.MAX_VALUE);
            assertEquals(4,dirty.size());
            assertEquals(parent,poll.invoke(context),"native cover first, including negative section Y");
            assertEquals(child,poll.invoke(context),"visible gap before unrelated nearer work");
            assertEquals(Set.of(near,retired),dirty);
            assertFalse(requested.containsKey(retired));
            assertEquals(42L,requested.get(child).get());
        } finally {
            active.set(null,previous);
            config.enablePrediction = enabled;
        }
    }
}
