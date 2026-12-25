package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionDiskCache.TerrainHint;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** The order in which a rejoin hands saved tiles to the restore workers. Each case leaves one free slot. */
@SuppressWarnings("unchecked")
class PredictionRejoinOrderTest {
    private static final int FREE = 1, SLOTS = 8;
    private static final TerrainHint SAVED = new TerrainHint(64, TerrainHint.UNCHECKED);
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }
    @TempDir Path directory;

    private static PredictionTileKey tile(int x, int z, int lod) { return new PredictionTileKey(Level.OVERWORLD, x, z, lod); }

    private static PredictionDiskCache.Key header(PredictionTileKey key) {
        return PredictionDiskCache.Key.terrain(key.tileX(), key.tileZ(), key.lod());
    }

    // Finest tiles around the camera, a sibling area without records, and the wide tiles above and beside them.
    private final PredictionTileKey near = tile(2, 2, 0), next = tile(6, 2, 0), lost = tile(1, 1, 0), other = tile(20, 3, 0);
    private final PredictionTileKey above = tile(0, 0, 5), beside = tile(1, 0, 5), horizon = tile(1, 1, 6);

    /** A manager that has just met the saved view of an earlier session, with the workers held. */
    private final class Rejoin implements AutoCloseable {
        final PredictionDiskCache disk;
        final PredictionTileManager manager;
        final Set<PredictionTileKey> pending, cachePending;
        final CountDownLatch release = new CountDownLatch(1);

        Rejoin(List<PredictionTileKey> view, Map<PredictionTileKey, TerrainHint> headers) throws Exception {
            try (var earlier = new PredictionDiskCache(directory, 77)) {
                earlier.rememberView(0, 0, view.stream().map(PredictionRejoinOrderTest::header).toList());
                earlier.flush();
            }
            disk = new PredictionDiskCache(directory, 77);
            var sampler = new ClientTerrainSampler(42L,
                    new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77));
            manager = new PredictionTileManager(Level.OVERWORLD, sampler,
                    new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk);
            set(manager, "decorationRange", new PredictionDecorationRange(true, 8192, 0, 0));
            set(manager, "unifiedVoxy", true);
            set(manager, "admissionBatch", true);
            var workers = (ThreadPoolExecutor) get(manager, "cacheExecutor");
            for (int i = 0; i < workers.getCorePoolSize(); i++) workers.execute(() -> {
                try { release.await(); } catch (InterruptedException closed) { Thread.currentThread().interrupt(); }
            });
            pending = (Set<PredictionTileKey>) get(manager, "pending");
            cachePending = (Set<PredictionTileKey>) get(manager, "cachePending");
            for (int i = 0; i < SLOTS - FREE; i++) {
                pending.add(tile(100 + i, 100, 0));
                cachePending.add(tile(100 + i, 100, 0));
            }
            var remember = PredictionDiskCache.class.getDeclaredMethod("rememberTerrain", PredictionDiskCache.Key.class, TerrainHint.class);
            remember.setAccessible(true);
            for (var entry : headers.entrySet()) remember.invoke(disk, header(entry.getKey()), entry.getValue());
            var queue = PredictionTileManager.class.getDeclaredMethod("queueLastView", double.class, double.class);
            queue.setAccessible(true);
            queue.invoke(manager, 0., 0.);
            disk.flush();
        }

        /** What a published schedule hands over, nearest first. All of it is in view. */
        void schedule(PredictionTileKey... cached) throws Exception {
            var bands = new HashMap<PredictionTileKey, Integer>();
            for (var key : cached) bands.put(key, PredictionWorkView.VISIBLE);
            set(manager, "viewBands", bands);
            ((Set<PredictionTileKey>) get(manager, "desiredKeys")).addAll(List.of(cached));
            var clear = PredictionTileManager.class.getDeclaredMethod("clearRestoreQueue");
            clear.setAccessible(true);
            clear.invoke(manager);
            var restores = PredictionTileManager.class.getDeclaredMethod("queueRestores", List.class);
            restores.setAccessible(true);
            restores.invoke(manager, List.of(cached));
        }

        void pass() throws Exception {
            ((PredictionDispatch.Waits<?>) get(manager, "waits")).nextTurn();
            var run = PredictionTileManager.class.getDeclaredMethod("restoreCached", int.class, int.class);
            run.setAccessible(true);
            run.invoke(manager, 0, 0);
        }

        /** The key that got the free slot, or null when nothing did after several passes. */
        PredictionTileKey admitted() throws Exception {
            for (int i = 0; i < 40; i++) {
                pass();
                for (var key : List.copyOf(cachePending)) if (key.tileZ() != 100) return key;
            }
            return null;
        }

        /** The slot is free again and the tile is on screen. */
        void arrived(PredictionTileKey key) throws Exception {
            cachePending.remove(key);
            pending.remove(key);
            ((Set<PredictionTileKey>) get(manager, "desiredKeys")).remove(key);
            var order = (PredictionRejoinOrder) get(manager, "rejoin");
            if (order != null) order.published(key, true);
        }

        void flySpeed(double blocksPerSecond) throws Exception { set(get(manager, "flight"), "speed", blocksPerSecond); }

        boolean waiting() throws Exception { return (boolean) get(manager, "lastViewWaiting"); }

        @Override public void close() throws Exception { release.countDown(); manager.close(); }
    }

    @Test void keysWithoutARecordTakeNoTurnFromTheSavedView() throws Exception {
        try (var m = new Rejoin(List.of(lost, near), Map.of(near, SAVED, other, SAVED))) {
            m.schedule(other);
            assertEquals(near, m.admitted(), "the missing nearest key and its siblings must not hand the turn to a tile beside the view");
            m.arrived(near);
            assertEquals(other, m.admitted());
        }
    }

    @Test void aParentThatWaitsDoesNotHoldBackAReadableKeyBehindIt() throws Exception {
        var parent = tile(0, 0, 2);
        try (var m = new Rejoin(List.of(parent, near, next), Map.of(parent, SAVED, near, SAVED, next, SAVED))) {
            m.pending.add(near);
            assertEquals(next, m.admitted());
            m.arrived(next);
            assertNull(m.admitted(), "the parent still waits for the tile that is on its way");
            m.arrived(near);
            assertEquals(parent, m.admitted());
        }
    }

    @Test void aParentDoesNotWaitForFartherTilesBeforeItsMissingRecordsAreKnown() throws Exception {
        var far = tile(60, 3, 0);
        try (var m = new Rejoin(List.of(near, far), Map.of(near, SAVED, far, SAVED))) {
            assertEquals(near, m.admitted(), "the nearest tile still comes first");
            var order = (PredictionRejoinOrder) get(m.manager, "rejoin");
            assertTrue(order.waitingForChildren(tile(0, 0, 3)), "its saved detail is on its way");
            m.arrived(near);
            assertEquals(far, m.admitted());
            assertFalse(order.waitingForChildren(tile(0, 0, 3)), "nothing below it is left to read");
            assertTrue(order.waitingForChildren(tile(7, 0, 3)));
        }
    }

    @Test void aParentFollowsItsOwnDetailAndNotTheWholeList() throws Exception {
        var parent = tile(0, 0, 2);
        var far = tile(60, 3, 0);
        try (var m = new Rejoin(List.of(near, far, parent), Map.of(near, SAVED, far, SAVED, parent, SAVED))) {
            var order = new ArrayList<PredictionTileKey>();
            for (int i = 0; i < 3; i++) {
                order.add(m.admitted());
                m.arrived(order.getLast());
            }
            assertEquals(List.of(near, parent, far), order);
        }
    }

    @Test void aSavedSiblingIsReadWithItsNeighboursAndNotBehindTheFarthestHint() throws Exception {
        var far = tile(60, 3, 0);
        try (var m = new Rejoin(List.of(near, far), Map.of(near, SAVED, next, SAVED, far, SAVED))) {
            var order = new ArrayList<PredictionTileKey>();
            for (int i = 0; i < 3; i++) {
                order.add(m.admitted());
                m.arrived(order.getLast());
            }
            assertEquals(List.of(near, next, far), order);
        }
    }

    @Test void whatWasOnScreenComesFirstWithinARing() throws Exception {
        var shown = tile(10, 2, 0);
        try (var m = new Rejoin(List.of(near, shown), Map.of(near, SAVED, next, SAVED, shown, SAVED))) {
            var order = new ArrayList<PredictionTileKey>();
            for (int i = 0; i < 3; i++) {
                order.add(m.admitted());
                m.arrived(order.getLast());
            }
            assertEquals(List.of(near, shown, next), order, "the sibling is nearer but was not on screen");
        }
    }

    @Test void aStalledChildHoldsItsParentOnlyForAWhile() {
        var order = new PredictionRejoinOrder(1, 5, 0);
        var parent = tile(0, 0, 2);
        order.plan(List.of(near), VssLodLayout.of(8192, 6, true, false), 0, 0, 8192);
        order.park(parent);
        assertEquals(List.of(), order.stalled(1_000_000_000L));
        assertEquals(List.of(parent), order.stalled(30_000_000_000L));
        assertEquals(List.of(), order.stalled(30_000_000_000L));
        assertNull(order.nextFreed(), "its detail is still missing");
    }

    @Test void aHeaderThatIsNotReadYetKeepsItsPlaceAndTheOpeningOpen() throws Exception {
        try (var m = new Rejoin(List.of(near, next), Map.of(near, SAVED, next, SAVED))) {
            var probes = (Map<PredictionDiskCache.Key, Long>) get(m.disk, "pendingProbes");
            probes.put(header(near), System.nanoTime());
            assertNull(m.admitted());
            assertTrue(m.waiting(), "generation must not start while headers of the saved view are on their way");
            var opening = PredictionTileManager.class.getDeclaredMethod("updateStartupCache", long.class);
            opening.setAccessible(true);
            for (var key : List.copyOf(m.cachePending)) m.cachePending.remove(key);
            probes.clear();
            set(m.manager, "startupCacheStarted", System.nanoTime());
            set(m.manager, "startupCacheState", "restoring");
            set(m.manager, "scheduledProbeRevision", m.disk.readyProbeRevision());
            opening.invoke(m.manager, System.nanoTime());
            assertEquals("restoring", get(m.manager, "startupCacheState"));
            for (int i = 0; i < SLOTS - FREE; i++) m.cachePending.add(tile(100 + i, 100, 0));
            assertEquals(near, m.admitted());
        }
    }

    @Test void theHorizonComesFirstExceptAboveTheFinestTiles() throws Exception {
        try (var m = new Rejoin(List.of(near), Map.of(near, SAVED, above, SAVED, beside, SAVED, horizon, SAVED))) {
            m.schedule(above, horizon, beside);
            var order = new ArrayList<PredictionTileKey>();
            for (int i = 0; i < 3; i++) {
                order.add(m.admitted());
                m.arrived(order.getLast());
            }
            assertEquals(List.of(beside, horizon, near), order);
            assertNull(m.admitted());
            m.schedule(above);
            assertEquals(above, m.admitted(), "a later schedule brings back the tile that had to wait");
        }
    }

    @Test void aWideTileThatFailedToReadWaitsForItsRetryAndTakesNoTurn() throws Exception {
        try (var m = new Rejoin(List.of(near), Map.of(near, SAVED, beside, SAVED))) {
            ((Map<PredictionTileKey, Long>) get(m.manager, "cacheMissUntil")).put(beside, System.nanoTime() + 60_000_000_000L);
            m.schedule(beside);
            assertEquals(near, m.admitted());
        }
    }

    @Test void inFlightOrWithoutASavedViewTheOrdinaryOrderStays() throws Exception {
        try (var m = new Rejoin(List.of(near), Map.of(near, SAVED, beside, SAVED, other, SAVED))) {
            m.schedule(beside);
            m.flySpeed(200);
            m.schedule(other, near, beside);
            assertEquals(List.of(other, near, beside), List.copyOf((Collection<PredictionTileKey>) get(m.manager, "cacheCandidates")));
            assertTrue(((Collection<?>) get(m.manager, "farCovers")).isEmpty());
        }
        try (var m = new Rejoin(List.of(tile(4000, 0, 0)), Map.of(beside, SAVED, other, SAVED))) {
            assertNull(get(m.manager, "rejoin"));
            m.schedule(other, beside);
            assertEquals(List.of(other, beside), List.copyOf((Collection<PredictionTileKey>) get(m.manager, "cacheCandidates")));
            assertFalse(m.waiting());
            assertEquals(other, m.admitted());
        }
    }
}
