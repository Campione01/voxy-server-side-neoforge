package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSeamInFlightTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private final CountDownLatch release = new CountDownLatch(1);
    @AfterEach void releaseWorkers() { release.countDown(); }

    private static String admit(PredictionTileManager m, int chunkX) throws Exception {
        Method seam = PredictionTileManager.class.getDeclaredMethod("admitSeam", int.class, int.class, long.class);
        seam.setAccessible(true);
        return seam.invoke(m, chunkX, 0, Long.MAX_VALUE).toString();
    }

    private static void moveSeam(PredictionTileManager m, int chunkX, int chunkZ) throws Exception {
        var update = PredictionTileManager.class.getDeclaredMethod("updateSeam", int.class, int.class, int.class);
        update.setAccessible(true);
        update.invoke(m, chunkX, chunkZ, 128);
    }

    private static PredictionTileKey resident(PredictionTileManager m, int x, int z) throws Exception {
        var key = new PredictionTileKey(Level.OVERWORLD, x, z, 0);
        ((Set<PredictionTileKey>) get(m, "desiredKeys")).add(key);
        ((Set<PredictionTileKey>) get(m, "surfaceDesired")).add(key);
        ((Map<PredictionTileKey, PredictionTile>) get(m, "ready")).put(key, PredictionVoxelCacheTest.tile(key, 64, false));
        var bands = new HashMap<>((Map<PredictionTileKey, Integer>) get(m, "viewBands"));
        bands.put(key, 0);
        set(m, "viewBands", bands);
        return key;
    }

    /** Pacing is satisfied, so only the in-flight gate can refuse. */
    private static void turnDue(PredictionTileManager m) throws Exception {
        set(m, "nearGenerationAdmissions", 0);
        set(m, "generationEnqueues", (long) get(m, "nextSeamTurn"));
    }

    private static void occlude(PredictionTileManager m, PredictionTileKey key) throws Exception {
        set(m, "scheduledOccluded", Set.of(key));
    }

    /** Every worker is blocked, so admitted jobs stay pending. */
    private PredictionTileManager manager(int workers) throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 123);
        var sampler = new ClientTerrainSampler(42, profile) {
            @Override boolean stagedSurface() { return true; }
        };
        var m = new PredictionTileManager(Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(8));
        set(m, "unifiedVoxy", true);
        set(m, "generationReady", true);
        set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
        set(m, "viewBands", Map.of());
        moveSeam(m, 0, 0);
        var pool = (ThreadPoolExecutor) get(m, "executor");
        pool.setMaximumPoolSize(workers);
        pool.setCorePoolSize(workers);
        var running = new CountDownLatch(workers);
        for (int i = 0; i < workers; i++)
            pool.execute(new PredictionTask(null, 0, 0D, () -> {
                running.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }));
        assertTrue(running.await(5, TimeUnit.SECONDS));
        return m;
    }

    @Test void oldSeamJobDoesNotHoldTheNewSeamAfterATeleport() throws Exception {
        // Four busy workers keep a refinement slot free for the second job.
        try (var m = manager(4)) {
            var old = resident(m, 0, 2);
            var oldNeighbour = resident(m, 0, -2);
            // 768 blocks east, the same ring geometry around chunk 48.
            var fresh = resident(m, 12, 2);
            assertTrue(PredictionWorkOrder.intersectsSeam(old, m.layout(), 8, 8, 128));
            assertTrue(PredictionWorkOrder.intersectsSeam(fresh, m.layout(), 776, 8, 128));
            assertFalse(PredictionWorkOrder.intersectsSeam(old, m.layout(), 776, 8, 128));
            set(m, "seamCandidates", List.of(old));
            synchronized (m) {
                assertEquals("QUEUED", admit(m, 0));
                assertEquals(old, get(m, "seamInFlight"));
                assertTrue(((Set<?>) get(m, "pending")).contains(old));

                // Still a seam target: one seam job at a time.
                set(m, "seamCandidates", List.of(oldNeighbour));
                turnDue(m);
                assertEquals("DEFERRED", admit(m, 0), "a current seam job keeps the lane");
                turnDue(m);
                assertEquals("DEFERRED", admit(m, 0), "a current seam job keeps the lane");

                // The camera jumps; the old job is still queued behind long work.
                moveSeam(m, 48, 0);
                set(m, "decorationRange", PredictionDecorationRange.at(776, 8));
                set(m, "seamCandidates", List.of(fresh));
                turnDue(m);
                assertTrue(((Set<?>) get(m, "pending")).contains(old));
                assertEquals("QUEUED", admit(m, 48), "an old-position seam job must not hold the new seam");
                assertEquals(fresh, get(m, "seamInFlight"));
                turnDue(m);
                assertEquals("DEFERRED", admit(m, 48), "the new seam job keeps the lane");
            }
        }
    }

    @Test void anEarlierSeamJobThatIsATargetAgainStillHoldsTheLane() throws Exception {
        try (var m = manager(4)) {
            var first = resident(m, 0, 2);
            var second = resident(m, 0, -2);
            var third = resident(m, 2, 0);
            assertTrue(PredictionWorkOrder.intersectsSeam(third, m.layout(), 8, 8, 128));
            synchronized (m) {
                set(m, "seamCandidates", List.of(first));
                assertEquals("QUEUED", admit(m, 0));
                // The view turns away from the first tile; the lane may serve the seam elsewhere.
                occlude(m, first);
                set(m, "seamCandidates", List.of(second));
                turnDue(m);
                assertEquals("QUEUED", admit(m, 0));
                // The view turns back, then away from the second tile.
                occlude(m, second);
                set(m, "seamCandidates", List.of(third));
                turnDue(m);
                assertEquals("DEFERRED", admit(m, 0), "the first job is pending and a seam target again");
                assertFalse(((Set<?>) get(m, "pending")).contains(third));
            }
        }
    }

    @Test void anotherCandidatesRefusalKeepsTheQueuedPreviewKey() throws Exception {
        // One busy worker: a second refinement is refused while the first is queued.
        try (var m = manager(1)) {
            var queued = resident(m, 0, 2);
            var refused = resident(m, 0, -2);
            synchronized (m) {
                set(m, "seamCandidates", List.of(queued));
                assertEquals("QUEUED", admit(m, 0));
                assertTrue(((Set<?>) get(m, "surfacePending")).contains(queued));
                // As if the queued job were a template preview.
                set(m, "seamPreviewKey", queued);
                occlude(m, queued);
                set(m, "seamCandidates", List.of(refused));
                turnDue(m);
                assertEquals("DEFERRED", admit(m, 0));
                assertFalse(((Set<?>) get(m, "pending")).contains(refused), "the candidate was refused");
                assertEquals(queued, get(m, "seamPreviewKey"), "the refused attempt must not take the preview");
            }
        }
    }

    @Test void coldBaseWinsNextFreeSlotAndFirstPublicationRearmsTheEdge() throws Exception {
        try (var m=manager(4)) {
            // Native detail is classified from the live frustum, not viewBands.
            var warm=resident(m,-1,2);
            var cold=resident(m,0,2);
            var ready=(Map<PredictionTileKey,PredictionTile>)get(m,"ready");
            var first=ready.remove(cold);
            ((Set<PredictionTileKey>)get(m,"voxyDetailTargets")).add(cold);
            set(m,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
            set(m,"seamCandidates",List.of(warm,cold));
            var budget=(PredictionCpuBudget)get(m,"cpuBudget");
            var held=new java.util.ArrayList<PredictionCpuBudget.Lease>();
            for(int i=0;i<8;i++) held.add(budget.tryAcquire(true));
            try {
                // Probe across bounded batches, with every old worker occupied.
                String result="DEFERRED";
                for(int i=0;i<16 && result.equals("DEFERRED");i++) result=admit(m,0);
                assertEquals("CPU_BUSY",result);
                assertTrue(((Set<?>)get(m,"pending")).isEmpty());
                assertTrue(PredictionWorkOrder.intersectsSeam(cold,m.layout(),8,8,128));
                held.removeLast().close();
                assertEquals("QUEUED",admit(m,0));
                assertEquals(cold,get(m,"seamInFlight"));
                assertNotNull(ready.get(warm));
                set(m,"seamPreviewDue",false);
                var raw=first.data().voxyTile;
                first.data().voxyTile=raw.withVegetation(PredictionVegetation.Tile.EMPTY,null,false);
                PredictionTeleportSchedulingTest.invoke(m,"wakeSeamBase",first);
                assertEquals(true,get(m,"seamPreviewDue"));
                assertTrue(((java.util.Deque<?>)get(m,"seamFresh")).contains(cold));
                moveSeam(m,48,0);
                moveSeam(m,96,0);
                assertTrue(((java.util.Deque<?>)get(m,"seamFresh")).isEmpty());
                assertNull(get(m,"seamRetry"));
            } finally { for(var lease:held) lease.close(); }
        }
    }

    @Test void realCoverageAndCompletedSurfaceLeaveTheWarmTurnAlone() throws Exception {
        try (var m=manager(4)) {
            var warm=resident(m,0,2);
            var real=resident(m,0,-2);
            ((Map<?,?>)get(m,"ready")).remove(real);
            set(m,"voxyOwnedTiles",Set.of(real));
            set(m,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
            set(m,"seamCandidates",List.of(real,warm));
            PredictionTeleportSchedulingTest.invoke(m,"wakeSeamBase",PredictionVoxelCacheTest.tile(real,64,true));
            assertTrue(((java.util.Deque<?>)get(m,"seamFresh")).isEmpty());
            String result="DEFERRED";
            for(int i=0;i<16 && result.equals("DEFERRED");i++) result=admit(m,0);
            assertEquals("QUEUED",result);
            assertEquals(warm,get(m,"seamInFlight"));
        }
    }
}
