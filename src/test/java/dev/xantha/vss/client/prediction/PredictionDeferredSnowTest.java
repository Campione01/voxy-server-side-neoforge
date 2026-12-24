package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;

@SuppressWarnings("unchecked")
class PredictionDeferredSnowTest {
    private final DimensionProfile profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","overworld",77);
    // Wide enough to be restored without its snow.
    private final PredictionTileKey key=new PredictionTileKey(Level.OVERWORLD,-1,0,4);
    private final AtomicReference<Thread> observed=new AtomicReference<>();
    private final PredictionMemoryBudget budget=new PredictionMemoryBudget(1024L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,2);
    private boolean snowyCrown;
    private Executable duringCrown;
    private final ClientTerrainSampler sampler=new ClientTerrainSampler(42,profile) {
        @Override List<String> cacheBiomes() {
            return snowyCrown ? List.of("minecraft:plains") : super.cacheBiomes();
        }
        @Override boolean snowAt(int index,BlockPos pos) {
            if(!snowyCrown)return super.snowAt(index,pos);
            if(pos.getY()!=76)return false;
            var action=duringCrown;
            duringCrown=null;
            if(action!=null)assertDoesNotThrow(action);
            return true;
        }
        @Override ClientTerrainSampler decorationContext() {
            observed.compareAndSet(null,Thread.currentThread());
            return this;
        }
    };
    private VSSClientConfig saved;
    private PredictionTileManager manager;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void setup() throws Exception {
        saved=VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG=new VSSClientConfig();
        manager=new PredictionTileManager(Level.OVERWORLD,sampler,budget,null,PredictionCpuBudget.fixed(2));
        set(manager,"unifiedVoxy",true);
        ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(key);
        observed.set(null);
    }
    @AfterEach void cleanup() {
        if(manager!=null)manager.close();
        VSSClientConfig.CONFIG=saved;
    }

    private void restore(PredictionTile tile) throws Exception {
        var publish=PredictionTileManager.class.getDeclaredMethod("publishTile",PredictionTile.class,
                PredictionMemoryBudget.Reservation.class,long.class,long.class,boolean.class,boolean.class,
                boolean.class,PredictionRelief.class);
        publish.setAccessible(true);
        var revision=((AtomicLong)get(manager,"meshRevision")).get();
        var reservation=budget.tryReserveRestore();
        assertNotNull(reservation);
        assertEquals(true,publish.invoke(manager,tile,reservation,revision,0L,false,false,true,PredictionRelief.of(tile)));
        reservation.completeBuild(tile.retainedHeapBytes(),0,false);
    }

    @Test void restoredGeometryPrecedesAnyCrownClimateAccess() throws Exception {
        var tile=PredictionVoxelCacheTest.tile(key,8,true);
        restore(tile);
        assertNull(observed.get(),"restore may not enter the biome context");
        assertSame(tile,manager.readyTiles().iterator().next());
        assertTrue(tile.data().voxyTile.hasVegetation());
        assertEquals(Set.of(key),get(manager,"restoredSnow"));
        var offer=PredictionTileManager.class.getDeclaredMethod("offerRestoredSnow");
        offer.setAccessible(true);
        Thread current=Thread.currentThread();
        offer.invoke(manager);
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(observed.get()==null && System.nanoTime()<until)Thread.sleep(5);
        assertNotNull(observed.get());
        assertNotSame(current,observed.get());
    }

    private void invalidate() throws Exception {
        var mark=PredictionTileManager.class.getDeclaredMethod("markDirty",PredictionTileKey.class);
        mark.setAccessible(true);
        synchronized(manager) { mark.invoke(manager,key); }
    }

    private void runSnow() throws Exception {
        var run=PredictionTileManager.class.getDeclaredMethod("runRestoredSnow");
        run.setAccessible(true);
        run.invoke(manager);
    }

    private PredictionTile restoreCrown() throws Exception {
        snowyCrown=true;
        var tile=PredictionVoxelCacheTest.tile(key,8,true);
        restore(tile);
        assertSame(tile.data().voxyTile,tile.data().displayTerrain());
        return tile;
    }

    private void assertRefreshed(PredictionTile old,PredictionTile replacement) throws Exception {
        assertSame(replacement,manager.readyTiles().iterator().next());
        assertSame(old.data().voxyTile,replacement.data().voxyTile,"equivalent terrain must reuse the raw tile");
        assertSame(old.data().voxyTile,old.data().displayTerrain(),"stale work cannot update the invalidated tile");
        runSnow();
        var display=replacement.data().displayTerrain();
        assertTrue(display.features().stream().anyMatch(b->b.minY()==76 && b.state().is(Blocks.SNOW)),
                "the replacement must display snow above the restored leaves");
        assertTrue(replacement.data().voxyTile.features().stream().noneMatch(b->b.state().is(Blocks.SNOW)));
        assertEquals(Set.of(),get(manager,"restoredSnow"));
    }

    @Test void queuedSnowSurvivesDirtyTurnAndEquivalentReplacement() throws Exception {
        var old=restoreCrown();
        invalidate();
        runSnow();
        assertNull(observed.get(),"dirty terrain must wait for replacement");
        var replacement=PredictionVoxelCacheTest.tile(key,8,true);
        restore(replacement);
        assertRefreshed(old,replacement);
    }

    @Test void inFlightSnowSurvivesInvalidationUntilEquivalentReplacement() throws Exception {
        var old=restoreCrown();
        duringCrown=this::invalidate;
        runSnow();
        assertNull(duringCrown,"the first preview must reach the crown");
        var replacement=PredictionVoxelCacheTest.tile(key,8,true);
        restore(replacement);
        assertRefreshed(old,replacement);
    }

    @Test void equivalentReplacementDuringSnowPreviewGetsItsOwnRefresh() throws Exception {
        var old=restoreCrown();
        var replacement=PredictionVoxelCacheTest.tile(key,8,true);
        // Publish between dequeue and commit without racing a wall-clock timeout.
        duringCrown=()->{
            invalidate();
            restore(replacement);
        };
        runSnow();
        assertNull(duringCrown,"the first preview must reach the crown");
        assertRefreshed(old,replacement);
    }

    @Test void lifecycleTracksTheWatchedKeyAndBothSidesOnlyWhenEnabled() throws Exception {
        var config=VSSClientConfig.CONFIG;
        config.snowDiagnosticPoints="-2,1;-1,2";
        var mark=PredictionTileManager.class.getDeclaredMethod("markDirty",PredictionTileKey.class);
        var retire=PredictionTileManager.class.getDeclaredMethod("removeTile",PredictionTileKey.class);
        mark.setAccessible(true);
        retire.setAccessible(true);
        try (var log=mockStatic(VSSLogger.class)) {
            restore(PredictionVoxelCacheTest.tile(key,8,false));
            log.verifyNoInteractions();
            config.farDiagnostics=true;
            restore(PredictionVoxelCacheTest.tile(key,16,true));
            synchronized(manager) { mark.invoke(manager,key); }
            retire.invoke(manager,key);
            restore(PredictionVoxelCacheTest.tile(key,8,false));
            var events=ArgumentCaptor.forClass(String.class);
            log.verify(()->VSSLogger.warn(events.capture()),times(4));
            var lines=events.getAllValues();
            assertTrue(lines.get(0).contains("event=replace reason=restore"));
            assertTrue(lines.get(0).contains("from=-1/0/4:partial@128"));
            assertTrue(lines.get(0).contains("to=-1/0/4:exact@64"));
            assertTrue(lines.get(1).contains("event=invalidate"));
            assertTrue(lines.get(2).contains("event=retire"));
            assertTrue(lines.get(3).contains("event=publish"));
        }
    }
}
