package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.get;
import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.set;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class PredictionSameAxisRestoreTest {
    @TempDir Path directory;
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test @SuppressWarnings("unchecked")
    void visibleHolesPrecedeBoundedSameAxisRestores() throws Exception {
        var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"),
                42L, -64, 384, "noise", "minecraft:overworld", 123L);
        var sampler = new ClientTerrainSampler(profile.seed(), profile);
        int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION | PredictionVegetation.runtimeSettings(profile.dimension());
        var identity = PredictionVoxelCache.identity(sampler);
        var keys = new ArrayList<PredictionTileKey>();
        try (var writer = new PredictionDiskCache(directory, profile.fingerprint())) {
            for (int x = 1; x <= 11; x++) {
                var key = new PredictionTileKey(profile.levelKey(), x, 0, 0);
                keys.add(key);
                try (var lease = writer.lease(PredictionDiskCache.Key.voxels(x, 0, 0))) {
                    var tile = PredictionVoxelCacheTest.tile(key, 8, x != 4);
                    assertTrue(writer.writeVoxelsLater(lease, tile, settings, identity).get(5, TimeUnit.SECONDS));
                }
            }
        }

        // Reopen so the only initial evidence is the axis in each persisted header.
        var budget = new PredictionMemoryBudget(1024L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1);
        try (var cache = new PredictionDiskCache(directory, profile.fingerprint());
             var manager = new PredictionTileManager(profile.levelKey(), sampler, budget, cache)) {
            cache.probeTerrain(keys.stream().map(k -> PredictionDiskCache.Key.terrain(k.tileX(), 0, 0)).toList());
            cache.flush();
            ((Set<PredictionTileKey>) get(manager, "desiredKeys")).addAll(keys);
            var ready = (Map<PredictionTileKey, PredictionTile>) get(manager, "ready");
            var bands = new HashMap<PredictionTileKey, Integer>();
            for (var key : keys) {
                int x = key.tileX();
                bands.put(key, x == 6 ? PredictionWorkView.BUFFER : PredictionWorkView.VISIBLE);
                if (x <= 6) ready.put(key, PredictionVoxelCacheTest.tile(key, 8, x == 1 || x == 5));
            }
            set(manager, "viewBands", Map.copyOf(bands));
            // Even a decorated resident may still have unfinished terrain in its sampling halo.
            var staged = ready.get(keys.getFirst());
            staged.data().surfaceRefinement = new ClientColumnSample[10 * 10];
            Arrays.fill(staged.data().surfaceRefinement, PredictionSurfaceRefinement.basic(staged.samples()[0]));
            var equalQuality = ready.get(keys.get(3));
            var holes = keys.subList(6, 11);
            var expected = new ArrayList<>(holes);
            expected.addAll(keys.subList(0, 4));
            var candidates = (Deque<PredictionTileKey>) get(manager, "cacheCandidates");
            candidates.addAll(schedule(manager));
            assertEquals(expected, List.copyOf(candidates), "only visible incomplete residents need a quality check");

            var pool = (ThreadPoolExecutor) get(manager, "cacheExecutor");
            pool.setCorePoolSize(1);
            pool.setMaximumPoolSize(1);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var restore = PredictionTileManager.class.getDeclaredMethod("restoreCached", int.class, int.class);
            restore.setAccessible(true);
            try {
                pool.execute(() -> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (manager.pendingCount() < 8 && !candidates.isEmpty() && System.nanoTime() < deadline)
                    restore.invoke(manager, 0, 0);
                restore.invoke(manager, 0, 0);
                assertEquals(8, manager.pendingCount());
                assertEquals(1, candidates.size(), "the ninth candidate must wait for capacity");
                var queued = new ArrayList<PredictionTileKey>();
                for (var task : pool.getQueue()) queued.add((PredictionTileKey) get(task, "key"));
                assertEquals(holes, queued.subList(0, holes.size()), "a distant turn cannot skip a visible hole");
            } finally {
                release.countDown();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                synchronized (manager) {
                    if (candidates.isEmpty() && manager.pendingCount() == 0) break;
                    restore.invoke(manager, 0, 0);
                }
                Thread.sleep(2);
            }
            assertEquals(0, manager.pendingCount());
            assertEquals(0, manager.failedTileCount());
            assertEquals(8, ((LongAdder) get(manager, "voxelRestores")).sum());
            assertFalse(PredictionSurfaceRefinement.pending(ready.get(keys.getFirst())));
            assertTrue(ready.get(keys.get(1)).data().voxyTile.surfaceComplete());
            assertSame(equalQuality, ready.get(keys.get(3)), "equal quality must not replace the resident");
            assertEquals(8, cache.cachedTerrainAxis(PredictionDiskCache.Key.terrain(4, 0, 0)));
            assertTrue(schedule(manager).isEmpty(), "the same unchanged payload must not be decompressed again");
        }
    }

    private static List<PredictionTileKey> schedule(PredictionTileManager manager) throws Exception {
        var method = PredictionTileManager.class.getDeclaredMethod("schedulingInput", long.class);
        method.setAccessible(true);
        var input = (PredictionSchedulePreparation.Input) method.invoke(manager, System.nanoTime());
        return PredictionSchedulePreparation.build(input).cached();
    }
}
