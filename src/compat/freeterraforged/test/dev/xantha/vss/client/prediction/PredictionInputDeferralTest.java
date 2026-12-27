package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

/** Terrain input that is not decided yet, such as river hydrology, gives the worker back and costs no finished work. */
@SuppressWarnings("unchecked")
class PredictionInputDeferralTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private interface Waits { Long nanos(int x, int z); }

    private static final class Rivers extends ClientTerrainSampler {
        final List<Long> gridReads = Collections.synchronizedList(new ArrayList<>());
        /** Null where the input of a column is decided, else how long it has been outstanding. */
        volatile Waits waits = (x, z) -> null;
        final List<PredictionProvisionalTerrainTest.News> news = Collections.synchronizedList(new ArrayList<>());
        /** Null where the climate over the snow is decided, else how long it has been outstanding. */
        volatile Long snowWaits;
        final AtomicInteger snowReads = new AtomicInteger();
        /** Another worker is making the terrain that every column needs. */
        volatile boolean busy;

        Rivers() { super(42, new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 77)); }

        private ClientColumnSample column(int x, int z) {
            if (busy) throw new PredictionWorkDeferred();
            Long waited = waits.nanos(x, z);
            if (waited != null) throw awaiting(waited);
            return PredictionVoxelFixtures.sample(64);
        }

        private PredictionWorkDeferred awaiting(long waited) {
            var wait = new PredictionProvisionalTerrainTest.News();
            news.add(wait);
            return PredictionWorkDeferred.awaiting(waited, wait);
        }

        /** What a tile that is put off keeps, from all that its reads were given. */
        PredictionProvisionalTerrainTest.News kept() {
            var open = news.stream().filter(wait -> !wait.closed).toList();
            assertEquals(1, open.size(), "one tile has one wait");
            return open.getFirst();
        }

        @Override public ClientColumnSample sample(int x, int z) { return column(x, z); }
        @Override public ClientColumnSample samplePreview(int x, int z, int step) { return column(x, z); }
        @Override boolean supportsLodGrid() { return true; }
        @Override boolean sampleLodGridRequest(int x, int z, int step, int size, ClientColumnSample[] target,
                                               boolean preview, BooleanSupplier valid) {
            return FreeTerraForgedGrid.sample(x, z, step, size, size, target, 0, size, valid, (bx, bz) -> {
                gridReads.add(PositionUtil.packPosition(bx, bz));
                return column(bx, bz);
            });
        }
        @Override List<String> cacheBiomes() { return List.of("minecraft:snowy_plains"); }
        @Override boolean snowAt(int index, BlockPos pos) {
            snowReads.incrementAndGet();
            Long waited = snowWaits;
            if (waited != null) throw awaiting(waited);
            return true;
        }
    }

    private final PredictionCpuBudget cpu = PredictionCpuBudget.fixed(1);
    private final PredictionMemoryBudget memory = new PredictionMemoryBudget(
            512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1);
    private final Rivers rivers = new Rivers();
    private VSSClientConfig saved;
    private PredictionTileManager manager;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void setup() throws Exception {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        manager = new PredictionTileManager(Level.OVERWORLD, rivers, memory, null, cpu);
        set(manager, "unifiedVoxy", true);
    }

    @AfterEach void cleanup() {
        manager.close();
        VSSClientConfig.CONFIG = saved;
    }

    private Object call(String name, Object... args) throws Exception {
        var method = Arrays.stream(PredictionTileManager.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(name) && m.getParameterCount() == args.length).findFirst().orElseThrow();
        method.setAccessible(true);
        return method.invoke(manager, args);
    }

    private PredictionTileKey demand() throws Exception {
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, manager.layout().levelCount() - 1);
        ((Set<PredictionTileKey>) get(manager, "desiredKeys")).add(key);
        ((Set<PredictionTileKey>) get(manager, "terrainLeaves")).add(key);
        set(manager, "terrainTargets", Map.of(key, 32));
        set(manager, "ordinaryTargets", Map.of(key, 32));
        return key;
    }

    private void awaitWorker() throws Exception {
        var workers = (ThreadPoolExecutor) get(manager, "executor");
        long deadline = System.nanoTime() + 15 * SECOND;
        while ((manager.pendingCount() != 0 || workers.getActiveCount() != 0 || !workers.getQueue().isEmpty())
                && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(0, manager.pendingCount(), manager.surfaceDiagnostics());
        assertEquals(0, workers.getActiveCount(), "a waiting tile must not hold a worker");
        assertEquals(0, manager.failedTileCount());
        assertEquals(0, memory.activeBuildCount());
        assertTrue(cpu.diagnostics().contains("active=0,"), cpu.diagnostics());
    }

    private long count(String name) throws Exception { return ((AtomicLong) get(manager.metrics, name)).get(); }

    @Test void retriesFollowTheWaitBetweenAQuarterAndTenSeconds() {
        assertEquals(SECOND / 4, PredictionWorkDeferred.awaiting(0).retryNanos);
        assertEquals(3 * SECOND, PredictionWorkDeferred.awaiting(3 * SECOND).retryNanos);
        assertEquals(10 * SECOND, PredictionWorkDeferred.awaiting(60 * SECOND).retryNanos);
        assertEquals(SECOND / 10, new PredictionWorkDeferred().retryNanos, "shared chunk work keeps its short retry");
    }

    @Test void gridFinishesTheOtherRegionsAndAsksAgainOnlyForTheMissingPoints() throws Exception {
        rivers.waits = (x, z) -> x >> 6 == 1 && z >> 6 == 2 ? Long.valueOf(0) : x >> 6 == 3 && z >> 6 == 0 ? 5 * SECOND : null;
        var target = new ClientColumnSample[18 * 18];
        // Points every 16 blocks from -16 to 256: a waiting region holds 16 of them.
        try (var scope = LegacyGridWait.install((cache, x, z, index, surrender) -> null)) {
            var deferred = assertThrows(PredictionWorkDeferred.class,
                    () -> rivers.sampleLodGridRequest(-16, -16, 16, 18, target, false, () -> true));
            assertEquals(SECOND / 4, deferred.retryNanos, "the tile has waited only since the last of its inputs was asked for");
            assertTrue(LegacyGridWait.active(), "the waiting column must be closed");
        }
        assertEquals(18 * 18 - 32, Arrays.stream(target).filter(Objects::nonNull).count());
        assertEquals(18 * 18 - 30, rivers.gridReads.size(), "one read is enough to learn that a region waits");
        rivers.gridReads.clear();
        rivers.waits = (x, z) -> null;
        assertTrue(rivers.sampleLodGridRequest(-16, -16, 16, 18, target, false, () -> true));
        assertEquals(32, rivers.gridReads.size());
        for (var sample : target) assertNotNull(sample);
    }

    @Test void coarseGridFindsOutOncePerInputSquare() {
        var target = new ClientColumnSample[18 * 18];
        rivers.waits = (x, z) -> x < 1024 && z < 1024 ? 60 * SECOND : null;
        // Points every 128 blocks from 0 to 2,176: four squares of 1,024 blocks have 64 points each.
        assertThrows(PredictionWorkDeferred.class, () -> rivers.sampleLodGridRequest(0, 0, 128, 18, target, false, () -> true));
        assertEquals(18 * 18 - 63, rivers.gridReads.size());
        assertEquals(18 * 18 - 64, Arrays.stream(target).filter(Objects::nonNull).count());
        rivers.gridReads.clear();
        rivers.waits = (x, z) -> null;
        assertTrue(rivers.sampleLodGridRequest(0, 0, 128, 18, target, false, () -> true));
        assertEquals(64, rivers.gridReads.size());
        for (var sample : target) assertNotNull(sample);
    }

    @Test void waitingTileGivesItsWorkerBackAndLaterReadsOnlyWhatWasMissing() throws Exception {
        var key = demand();
        int middle = manager.layout().tileBlocks(key.lod()) / 2;
        rivers.waits = (x, z) -> x >= middle ? 3 * SECOND : null;
        assertEquals("QUEUED", call("enqueue", key, 0, 0).toString());
        awaitWorker();
        assertFalse(manager.hasReadyTiles());
        assertEquals(1, count("inputDeferrals"));
        assertEquals(0, count("contentionDeferrals"));
        var retries = (Map<PredictionTileKey, Long>) get(manager, "deferredUntil");
        long left = retries.get(key) - System.nanoTime();
        assertTrue(left > SECOND && left <= 3 * SECOND, "retry in " + left);
        assertEquals(8 * SECOND, rivers.kept().forNanos, "the input is to be there for a worker that comes late");

        var finished = new HashSet<Long>();
        for (long point : rivers.gridReads) if (PositionUtil.unpackX(point) < middle) assertTrue(finished.add(point));
        assertFalse(finished.isEmpty());
        rivers.gridReads.clear();
        rivers.waits = (x, z) -> null;
        assertEquals("DEFERRED", call("enqueue", key, 0, 0).toString(), "the retry is not due");
        retries.clear();
        assertEquals("QUEUED", call("enqueue", key, 0, 0).toString());
        awaitWorker();
        var tile = manager.readyTiles().iterator().next();
        assertEquals(key, tile.key());
        assertFalse(rivers.gridReads.isEmpty());
        for (long point : rivers.gridReads) assertTrue(PositionUtil.unpackX(point) >= middle, "a finished point was read again");
        int grid = tile.cellAxis() + VssLodLayout.SAMPLE_MARGIN * 2;
        assertEquals(grid * grid, finished.size() + rivers.gridReads.size());
    }

    @Test void realChunksDoNotWaitForUndecidedInput() throws Exception {
        rivers.waits = (x, z) -> 60 * SECOND;
        var tile = demand();
        var barrier = (PredictionCaptureHandoff) get(manager, "captureHandoff");
        var kept = (Map<Long, VoxelColumnData>) get(manager, "latestCaptures");
        var data = PredictionEditedTerrainTest.craterData();
        int limit = (int) get(manager, "MAX_PENDING_CAPTURES");
        // The lane runs on this thread, where the static mock can see what it logs.
        set(manager, "captureDrainQueued", true);
        manager.awaitExactColumns(new long[]{PositionUtil.packPosition(0, 0)}, new long[]{1});
        assertTrue(barrier.blocked(tile));
        for (int x = 0; x < limit; x++) assertTrue(manager.captureExactColumn(x, 0, data));
        assertFalse(manager.captureExactColumn(limit, 0, data), "the queue is full");
        try (var log = mockStatic(VSSLogger.class)) {
            // A turn of the lane takes four chunks.
            for (int turn = 0; turn < limit; turn += 4) call("drainCaptures");
            log.verify(() -> VSSLogger.warn(anyString(), any()), never());
        }
        assertEquals(Set.of(), kept.keySet(), "real chunks still wait for the generator's rivers");
        assertEquals(Map.of(), get(manager, "captureRetryAfter"));
        assertEquals(0L, get(manager, "pendingCaptureBytes"));
        assertTrue(cpu.diagnostics().contains("active=0,"), cpu.diagnostics());
        assertFalse(barrier.blocked(tile), "the tiles over the changed chunk must build again");
        assertFalse(manager.requiresExactCapture(0, 0));
        var real = (PredictionCapturedTerrain) get(manager, "capturedTerrain");
        for (int x = 0; x < limit; x++) {
            var hole = real.exact(x * 16 + 8, 8);
            assertTrue(hole.captured());
            assertEquals(56, hole.surfaceY());
            assertEquals(64, real.exact(x * 16, 0).surfaceY());
            assertEquals(-1, hole.biomeIndex(), "unknown until a reader resolves it at the column's own place");
        }
        assertTrue(manager.captureExactColumn(limit, 0, data), "the queue must take further chunks");
    }

    @Test void captureThatNeedsOtherWorkersIsKeptAndRetriedWithoutAReport() throws Exception {
        rivers.busy = true;
        long column = PositionUtil.packPosition(0, 0);
        var kept = (Map<Long, VoxelColumnData>) get(manager, "latestCaptures");
        var retries = (Map<Long, Long>) get(manager, "captureRetryAfter");
        var data = PredictionEditedTerrainTest.craterData();
        set(manager, "captureDrainQueued", true);
        assertTrue(manager.captureExactColumn(0, 0, data));
        try (var log = mockStatic(VSSLogger.class)) {
            call("drainCaptures");
            log.verify(() -> VSSLogger.warn(anyString(), any()), never());
        }
        assertSame(data, kept.get(column));
        long left = retries.get(column) - System.nanoTime();
        assertTrue(left <= SECOND / 10, "retry in " + left);
        assertTrue(cpu.diagnostics().contains("active=0,"), cpu.diagnostics());

        rivers.busy = false;
        retries.clear();
        call("drainCaptures");
        assertTrue(kept.isEmpty());
        assertEquals(0L, get(manager, "pendingCaptureBytes"));
        assertEquals(56, ((PredictionCapturedTerrain) get(manager, "capturedTerrain")).exact(8, 8).surfaceY());
    }

    /** Neither the planner nor the snow worker may ask for the climate again before the wait it was told has passed. */
    private void assertSnowWaits(PredictionTileKey key, Map<PredictionTileKey, Long> retries) throws Exception {
        assertEquals(Set.of(key), get(manager, "restoredSnow"));
        long left = retries.get(key) - System.nanoTime();
        assertTrue(left > SECOND && left <= 3 * SECOND, "retry in " + left);
        assertEquals(8 * SECOND, rivers.news.getLast().forNanos);
        int reads = rivers.snowReads.get();
        call("offerRestoredSnow");
        awaitWorker();
        call("runRestoredSnow");
        assertEquals(reads, rivers.snowReads.get(), "the retry was not due");
    }

    @Test void terrainIsPublishedWhileItsSnowWaits() throws Exception {
        rivers.snowWaits = 3 * SECOND;
        var key = demand();
        call("enqueue", key, 0, 0);
        awaitWorker();
        var tile = manager.readyTiles().iterator().next();
        assertEquals(key, tile.key());
        assertSame(tile.data().voxyTile, tile.data().displayTerrain());
        var retries = (Map<PredictionTileKey, Long>) get(manager, "snowRetryAfter");
        assertSnowWaits(key, retries);
        int reads = rivers.snowReads.get();
        retries.put(key, System.nanoTime());
        call("runRestoredSnow");
        assertEquals(reads + 1, rivers.snowReads.get());
        assertSnowWaits(key, retries);

        rivers.snowWaits = null;
        retries.put(key, System.nanoTime());
        call("offerRestoredSnow");
        awaitWorker();
        assertEquals(Set.of(), get(manager, "restoredSnow"));
        assertEquals(Map.of(), retries);
        assertNotSame(tile.data().voxyTile, tile.data().displayTerrain());
    }
}
