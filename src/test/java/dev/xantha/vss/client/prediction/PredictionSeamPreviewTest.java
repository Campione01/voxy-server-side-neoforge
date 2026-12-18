package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("unchecked")
class PredictionSeamPreviewTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD, 0, 2, 0);
    private final DimensionProfile profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384,
            "noise", "minecraft:overworld", 123);
    private VSSClientConfig saved;

    @BeforeEach void setup() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionFarDecorations = true;
        VSSClientConfig.CONFIG.predictionExactDistanceBlocks = 1024;
    }
    @AfterEach void cleanup() throws Exception {
        VSSClientConfig.CONFIG = saved;
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    private PredictionTileManager manager(PredictionDiskCache disk) throws Exception {
        var sampler = new ClientTerrainSampler(profile.seed(), profile) {
            @Override boolean stagedSurface() { return true; }
            @Override boolean supportsFarDecorations() { return true; }
        };
        var m = new PredictionTileManager(Level.OVERWORLD, sampler, new PredictionMemoryBudget(
                512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk, PredictionCpuBudget.fixed(1));
        set(m, "unifiedVoxy", true);
        set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
        set(m, "seamPosition", new PredictionTileManager.SeamPosition(0, 0, 128));
        set(m, "seamCandidates", List.of(key));
        for (String name : List.of("desiredKeys", "voxyDetailTargets", "surfaceDesired"))
            ((Set<PredictionTileKey>)get(m, name)).add(key);
        var t = PredictionVoxelCacheTest.tile(key, 16, false);
        t.data().voxyTile = t.data().voxyTile.withVegetation(PredictionVegetation.Tile.EMPTY, null, false);
        t.data().surfacePending = true;
        ((Map<PredictionTileKey,PredictionTile>)get(m, "ready")).put(key, t);
        return m;
    }

    private String admit(PredictionTileManager m) throws Exception {
        var call = PredictionTileManager.class.getDeclaredMethod("admitSeam", int.class, int.class, long.class);
        call.setAccessible(true);
        return call.invoke(m, 0, 0, Long.MAX_VALUE).toString();
    }

    @Test void pendingSeamBorrowsOnlyCacheBeforeCoverage(@TempDir Path directory) throws Exception {
        try (var disk = new PredictionDiskCache(directory, 123); var m = manager(disk)) {
            synchronized (m) {
                assertEquals("QUEUED", admit(m));
                assertTrue(((Set<?>)get(m, "cachePending")).contains(key));
                assertTrue(((Set<?>)get(m, "surfacePending")).contains(key));
                assertEquals(0L, get(m, "generationEnqueues"));
                assertEquals("DEFERRED", admit(m));
                m.setPaused(true);
            }
        }
    }

    @Test void coldPreviewSharesExistingSurfaceAndSeamSlots() throws Exception {
        var release = new CountDownLatch(1);
        try (var m = manager(null)) {
            var pool = (ThreadPoolExecutor)get(m, "executor");
            pool.setCorePoolSize(1);
            pool.setMaximumPoolSize(1);
            var entered = new CountDownLatch(1);
            pool.execute(new PredictionTask(null, 0, 0D, () -> {
                entered.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            set(m, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
            assertEquals("QUEUED", admit(m));
            var task = (PredictionTask)pool.getQueue().remove();
            try {
                assertTrue((boolean)get(task, "surface"));
                assertEquals(1, ((AtomicInteger)get(m, "activeFarPreviews")).get());
                assertEquals(1, ((AtomicInteger)get(m, "activeSurfaceBuilds")).get());
                assertEquals(4L, get(m, "nextSeamTurn"));
                assertEquals(1, get(m, "nearGenerationAdmissions"));
                assertEquals("DEFERRED", admit(m));
            } finally {
                task.releaseAdmission();
                ((Set<?>)get(m, "pending")).remove(key);
                release.countDown();
            }
        } finally { release.countDown(); }
    }
}
