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
class PredictionGapRotationTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static Object instance(String name) throws Exception {
        var constructor = Class.forName("dev.xantha.vss.compat." + name).getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    @Test void restoredChildrenWithoutUploadsRotateTheirParentsOutstandingSections() throws Exception {
        var a = new PredictionTileKey(Level.OVERWORLD, -87, 26, 2);
        var b = new PredictionTileKey(Level.OVERWORLD, -85, 26, 2);
        try (var visibility = mockStatic(StrictLodVisibility.class);
             var manager = new PredictionTileManager(Level.OVERWORLD, PredictionFirstPreviewTest.sampler(),
                     new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),null)) {
            set(manager,"unifiedVoxy",true);
            set(manager,"layout",VssLodLayout.of(8192,6,true,false));
            set(manager,"workView",PredictionWorkView.of(-22185,300,6619,0,0,1,70,1.6));
            set(manager,"loadingPreparation",new PredictionClientPreparation<>(Runnable::run,PredictionLoadingPreparation::build));
            set(manager,"viewBands",Map.of(a,PredictionWorkView.VISIBLE,b,PredictionWorkView.VISIBLE));
            set(manager,"ordinaryTargets",Map.of(a,64,b,64));
            set(manager,"terrainTargets",Map.of(a,64,b,64));
            set(manager,"scheduledPlan",List.of(a,b));
            var ready = (Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            for (var key : List.of(a,b)) {
                ((Set<PredictionTileKey>)get(manager,"terrainLeaves")).add(key);
                ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(key);
                var parent = new PredictionTileKey(Level.OVERWORLD,key.tileX()>>1,13,3);
                ready.put(parent,PredictionVoxelCacheTest.tile(parent,32,true));
                ready.put(key,PredictionVoxelCacheTest.tile(key,64,true));
            }
            // Both children are resident. Requested siblings lie outside their bounds
            // but inside their respective visible parent footprints.
            var type = Class.forName(VoxyPredictionBridge.class.getName()+"$Context");
            var context = mock(type,CALLS_REAL_METHODS);
            var dirty = (Set<Long>)instance("VoxyPendingSections");
            var requested = (Map<Long,AtomicLong>)instance("VoxySectionVersions");
            long ordinary = VoxyPredictionBridge.position(0,0,0,0);
            long first = VoxyPredictionBridge.position(3,-88,-1,26);
            long second = VoxyPredictionBridge.position(3,-88,0,26);
            long other = VoxyPredictionBridge.position(3,-86,0,26);
            long retired = VoxyPredictionBridge.position(3,-86,-1,26);
            long clean = VoxyPredictionBridge.position(4,-44,0,13);
            dirty.addAll(List.of(ordinary,retired,first,second,other));
            for (long pos : List.of(ordinary,first,second,other,clean)) requested.put(pos,new AtomicLong(42));
            var source = get(manager,"voxySource");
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
                assertEquals(2,manager.loadingProgress().view().terrainReady());
                assertEquals(0,manager.loadingProgress().view().drawableReady());
                promote.invoke(context,Long.MAX_VALUE);
                assertEquals(5,dirty.size());
                long one = (long)poll.invoke(context), two = (long)poll.invoke(context);
                assertTrue(one == other || two == other, "one turn per uncovered region before a repeat");
                assertTrue(one == first || two == first, "promote the parent even when the child is resident");
                assertEquals(Set.of(ordinary,retired,second),dirty);
                assertFalse(requested.containsKey(retired));
                assertEquals(42L,requested.get(clean).get());
            } finally {
                active.set(null,previous);
                config.enablePrediction = enabled;
            }
        }
    }
}
