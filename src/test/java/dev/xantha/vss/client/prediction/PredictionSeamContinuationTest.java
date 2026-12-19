package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.get;
import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.set;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTask;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("unchecked")
class PredictionSeamContinuationTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    private final DimensionProfile profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384,
            "noise", "minecraft:overworld", 123);
    private final PredictionTileKey edge = new PredictionTileKey(Level.OVERWORLD, 0, 2, 0);
    private final PredictionTileKey other = new PredictionTileKey(Level.OVERWORLD, -1, 2, 0);
    private final PredictionTileKey finished = new PredictionTileKey(Level.OVERWORLD, 1, 2, 0);
    private final PredictionCpuBudget cpu = PredictionCpuBudget.fixed(1);

    private PredictionTileManager manager(ClientTerrainSampler sampler, PredictionDiskCache disk) throws Exception {
        var m = new PredictionTileManager(Level.OVERWORLD, sampler, new PredictionMemoryBudget(
                512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk, cpu);
        set(m, "unifiedVoxy", true);
        set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
        set(m, "seamPosition", new PredictionTileManager.SeamPosition(0, 0, 128));
        var keys = List.of(edge, other, finished);
        set(m, "seamCandidates", keys);
        ((Set<PredictionTileKey>) get(m, "desiredKeys")).addAll(keys);
        ((Set<PredictionTileKey>) get(m, "voxyDetailTargets")).addAll(keys);
        ((Set<PredictionTileKey>) get(m, "surfaceDesired")).addAll(keys);
        var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
        ready.put(other, PredictionVoxelCacheTest.tile(other, 64, false));
        ready.put(finished, PredictionVoxelCacheTest.tile(finished, 64, true));
        ((Set<PredictionTileKey>) get(m, "surfaceReady")).add(finished);
        return m;
    }

    private static String admit(PredictionTileManager m) throws Exception {
        var method = PredictionTileManager.class.getDeclaredMethod("admitSeam", int.class, int.class, long.class);
        method.setAccessible(true);
        return method.invoke(m, 0, 0, Long.MAX_VALUE).toString();
    }

    @Test void cacheProbeLeavesGenerationTurnAvailable(@TempDir Path directory) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sampler = new ClientTerrainSampler(profile.seed(), profile) {
            @Override boolean stagedSurface() { return true; }
            @Override SamplingScope terrainRequest() {
                entered.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new CancellationException();
            }
        };
        try (var disk = new PredictionDiskCache(directory, profile.fingerprint()); var m = manager(sampler, disk)) {
            ((Map<PredictionTileKey, PredictionTile>) get(m, "ready")).put(edge, PredictionVoxelCacheTest.tile(edge, 64, false));
            var summary = PredictionTileManager.class.getDeclaredMethod("seamSummary");
            summary.setAccessible(true);
            synchronized (m) {
                assertEquals("QUEUED", admit(m));
                assertTrue(((Set<?>) get(m, "cachePending")).contains(edge));
                assertEquals(0L, get(m, "nextSeamTurn"), "independent cache probes cannot debit the generation quota");
                assertEquals(0, get(m, "nearGenerationAdmissions"));
                assertEquals(0, get(m, "seamCursor"), "resume this tile if the probe misses");
                assertTrue(summary.invoke(m).toString().contains("queued=2, started=0, done=1"));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(summary.invoke(m).toString().contains("queued=1, started=1, done=1"));
            assertEquals("DEFERRED", admit(m), "only one priority job may be in flight");
        } finally { release.countDown(); }
    }

    @Test void requestedHoleKeepsItsTurnThroughMaterialsAndPlacement() throws Exception {
        var release = new CountDownLatch(1);
        try (var m = manager(new ClientTerrainSampler(profile.seed(), profile), null)) {
            var pool = (ThreadPoolExecutor) get(m, "executor");
            pool.setCorePoolSize(1);
            pool.setMaximumPoolSize(1);
            var entered = new CountDownLatch(1);
            pool.execute(new PredictionTask(null, 0, 0D, () -> {
                entered.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals("DEFERRED", admit(m), "preserve initial coverage on a non-staged sampler");
            set(m, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
            try (var held = cpu.tryAcquire(true)) {
                assertNotNull(held);
                assertEquals("CPU_BUSY", admit(m));
            }
            var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
            // Replay the worker handoffs without sampling a world. Each step
            // must earn a new turn, even for a continuation at the same axis.
            for (int step = 0; step < 3; step++) {
                set(m, "generationEnqueues", 4L * step);
                set(m, "nearGenerationAdmissions", 3);
                assertEquals("DEFERRED", admit(m), "never borrow the fair turn");
                set(m, "nearGenerationAdmissions", 0);
                assertEquals("QUEUED", admit(m));
                var task = (PredictionTask) pool.getQueue().remove();
                assertEquals(edge, get(task, "key"));
                assertEquals(step == 2, get(task, "surface"));
                assertEquals(PredictionWorkOrder.COVERED_SEAM_PRIORITY, get(task, "priority"));
                assertEquals(4L * (step + 1), get(m, "nextSeamTurn"));
                assertEquals(1, get(m, "nearGenerationAdmissions"));
                task.releaseAdmission();
                ((Set<?>) get(m, "pending")).remove(edge);
                var tile = PredictionVoxelCacheTest.tile(edge, 64, step == 2);
                tile.data().surfacePending = step == 0;
                ready.put(edge, tile);
            }
            assertEquals(3L, get(m, "seamAdmissions"));
        } finally { release.countDown(); }
    }
}
