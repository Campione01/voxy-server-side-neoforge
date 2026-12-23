package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A finished tile takes in a whole strip of new real terrain at once. Everything else is built without a wait. */
class PredictionCaptureStripTest {
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private final PredictionTileKey key = key(2, 0); // the chunk columns 8 to 11
    private PredictionTileManager manager;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @AfterEach void close() throws Exception {
        try { manager.close(); }
        finally { VSSClientConfig.CONFIG = saved; PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private void open(boolean plants, PredictionTile tile) throws Exception {
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations = plants;
        manager = PredictionTeleportSchedulingTest.manager(null, new AtomicInteger());
        set(manager, "unifiedVoxy", true);
        covered(true);
        set(manager, "decorationRange", new PredictionDecorationRange(true, 8192, 8, 8));
        if (plants) set(manager, "surfaceDesired", Set.of(key));
        residents(manager).put(key, tile);
        keys(manager, "desiredKeys").add(key);
        keys(manager, "voxyDetailTargets").add(key);
    }

    private void covered(boolean view) throws Exception {
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, view ? 9 : 8, 0, 0));
    }

    private void arrive(int chunkX) throws Exception {
        assertTrue(manager.captureExactColumn(chunkX, 0, new VoxelColumnData(new VoxelColumnData.SectionData[0], 1, true)));
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while (!((Set<?>) get(manager, "pendingCaptures")).isEmpty() && System.nanoTime() < deadline) {
            manager.serviceCaptures();
            Thread.sleep(2);
        }
        assertTrue(((Set<?>) get(manager, "pendingCaptures")).isEmpty());
        assertTrue(keys(manager, "dirtyTiles").contains(key));
    }

    private String offer() throws Exception { return invoke(manager, "enqueue", key, 0, 0, false, false).toString(); }

    /** The last column came long enough ago. */
    private void quiet() throws Exception {
        var refresh = (PredictionCaptureRefresh) get(manager, "captureRefresh");
        synchronized (manager) {
            refresh.settled(key);
            refresh.arrived(key, System.nanoTime()-PredictionCaptureRefresh.STRIP_QUIET_NANOS);
        }
    }

    private PredictionTile awaitNext(PredictionTile old) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while (residents(manager).get(key) == old && System.nanoTime() < deadline) Thread.sleep(2);
        var next = residents(manager).get(key);
        assertNotSame(old, next, manager.surfaceDiagnostics());
        return next;
    }

    @Test void aFinishedTileTakesInAStripOnce() throws Exception {
        var old = PredictionVoxelCacheTest.tile(key, 64, false);
        open(false, old);
        for (int chunkX = 8; chunkX < 12; chunkX++) {
            arrive(chunkX);
            assertEquals("DEFERRED", offer());
        }
        assertSame(old, residents(manager).get(key));
        quiet();
        assertEquals("QUEUED", offer());
        var next = awaitNext(old);
        for (int x : new int[]{0, 16, 32, 48}) assertTrue(next.samples()[x].captured(), "column at block "+x);
        assertFalse(keys(manager, "dirtyTiles").contains(key));
        assertEquals(1, ((java.util.concurrent.atomic.LongAdder) get(manager, "publishedTileCount")).sum());
    }

    @Test void aTileOnItsWayToItsLastGridDoesNotWait() throws Exception {
        open(false, tile(VssLodLayout.of(4096, 6, true, false), key, 16));
        arrive(8);
        assertEquals("QUEUED", offer());
    }

    @Test void aFinerGridThatIsDueDoesNotWaitForTheStrip() throws Exception {
        open(false, tile(VssLodLayout.of(4096, 6, true, false), key, 32));
        keys(manager, "voxyDetailTargets").remove(key);
        set(manager, "terrainTargets", Map.of(key, 32));
        arrive(8);
        assertEquals("DEFERRED", offer());
        keys(manager, "voxyDetailTargets").add(key); // The renderer looks at it now.
        assertEquals("QUEUED", offer());
    }

    @Test void anEditWaitsNoLongerThanItWouldWithoutTheStrip() throws Exception {
        open(false, PredictionVoxelCacheTest.tile(key, 64, false));
        arrive(8);
        assertEquals("DEFERRED", offer());
        manager.invalidate(8, 0);
        TimeUnit.NANOSECONDS.sleep(PredictionCaptureRefresh.QUIET_NANOS);
        assertEquals("QUEUED", offer());
    }

    @Test void aTileThatIsDirtyForAnotherReasonDoesNotWaitForTheStrip() throws Exception {
        open(false, PredictionVoxelCacheTest.tile(key, 64, false));
        invoke(manager, "markDirty", key, "structure");
        arrive(8);
        assertEquals("QUEUED", offer());
    }

    @Test void nothingWaitsBeforeTheViewHasItsCoverage() throws Exception {
        open(false, PredictionVoxelCacheTest.tile(key, 64, false));
        arrive(8);
        assertEquals("DEFERRED", offer());
        covered(false);
        assertEquals("QUEUED", offer());
    }

    @Test void firstPlantsDoNotWaitForTheStrip() throws Exception {
        open(true, PredictionVoxelCacheTest.tile(key, 64, false));
        arrive(8);
        assertEquals("QUEUED", offer());
    }

    @Test void plantsThatFollowRealTerrainWaitWithIt() throws Exception {
        var old = PredictionVoxelCacheTest.tile(key, 64, true);
        open(true, old);
        arrive(8);
        assertEquals("DEFERRED", offer());
        quiet();
        assertEquals("QUEUED", offer());
        // Its plants are not complete again until their own pass, yet they had been.
        assertTrue(awaitNext(old).data().plantsFollow);
        arrive(9);
        assertEquals("DEFERRED", offer());
    }

    @SuppressWarnings("unchecked")
    @Test void aWaitingTileTakesNoTurnAndHoldsNoSeat() throws Exception {
        open(false, PredictionVoxelCacheTest.tile(key, 64, false));
        var lane = (Deque<PredictionTileKey>) get(manager, "voxyDetailWork");
        arrive(8);
        lane.add(key);
        assertEquals(false, invoke(manager, "nearbyDetailWaiting"));
        var next = key(6, 0);
        keys(manager, "desiredKeys").add(next);
        keys(manager, "voxyDetailTargets").add(next);
        lane.add(next);
        assertEquals("QUEUED", invoke(manager, "serviceVoxyDetails", 0, 0, Long.MAX_VALUE).toString());
        assertEquals(List.of(key), List.copyOf(lane));
        covered(false);
        assertEquals(true, invoke(manager, "nearbyDetailWaiting"));
    }
}
