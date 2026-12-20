package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("unchecked")
class PredictionFarFairnessTest {
    private static final VssLodLayout LAYOUT = VssLodLayout.of(8192, 6, true, false);
    private VSSClientConfig saved;
    private PredictionTileManager manager;
    private ThreadPoolExecutor executor;
    private final CountDownLatch release = new CountDownLatch(1);
    private final PredictionCpuBudget cpu = PredictionCpuBudget.fixed(1);

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void setup() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations = true;
        VSSClientConfig.CONFIG.predictionFarDecorations = true;
        VSSClientConfig.CONFIG.predictionExactDistanceBlocks = 1024;
    }

    @AfterEach void close() {
        try {
            if (manager != null) manager.close();
        } finally {
            release.countDown();
            VSSClientConfig.CONFIG = saved;
        }
    }

    private void start(double z) throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384,
                "noise", "minecraft:overworld", 123);
        var sampler = new ClientTerrainSampler(profile.seed(), profile) {
            @Override boolean stagedSurface() { return true; }
            @Override boolean supportsFarDecorations() { return true; }
        };
        manager = new PredictionTileManager(Level.OVERWORLD, sampler, new PredictionMemoryBudget(
                512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), null, cpu);
        set(manager, "unifiedVoxy", true);
        set(manager, "layout", LAYOUT);
        set(manager, "decorationRange", new PredictionDecorationRange(true, 8192, 8, 8));
        set(manager, "cameraBlockX", 8D);
        set(manager, "cameraBlockZ", z);
        set(manager, "workView", PredictionWorkView.of(8, 80, z, 0, 0, 1, 70, 1.6));
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
        // Hold the only worker so we can inspect and release the real queued reservation.
        executor = (ThreadPoolExecutor)get(manager, "executor");
        executor.setCorePoolSize(1);
        executor.setMaximumPoolSize(1);
        var entered = new CountDownLatch(1);
        executor.execute(new PredictionTask(null, 0, 0, () -> {
            entered.countDown();
            try { release.await(15, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
    }

    private static Tile raw(int lod, int z, int axis) {
        int span = LAYOUT.tileBlocks(lod);
        var key = new PredictionTileKey(Level.OVERWORLD, 0, z, lod);
        var columns = new Column[axis*axis];
        Arrays.fill(columns, new Column(List.of(), "minecraft:plains"));
        return new Tile(key, 0, z*span, span, axis, span/axis, columns, List.of(), 1024);
    }

    private Set<PredictionTileKey> keys(String field) throws Exception {
        return (Set<PredictionTileKey>)get(manager, field);
    }

    private PredictionTileKey resident(Tile raw, boolean nativeRequest) throws Exception {
        var tile = new PredictionTile(raw.key(), new int[0], new int[0], new ClientColumnSample[0],
                PredictionVoxelData.forVoxy(raw), new PredictionDepthBound(0, 80), 0, 1, raw.axis(), raw.step());
        tile.data().surfacePending = true;
        ((Map<PredictionTileKey,PredictionTile>)get(manager, "ready")).put(raw.key(), tile);
        keys("desiredKeys").add(raw.key());
        if (nativeRequest) keys("voxyDetailTargets").add(raw.key());
        return raw.key();
    }

    private void hint(PredictionTileKey key) throws Exception {
        var method = PredictionTileManager.class.getDeclaredMethod("queueSurfaceCompletion", PredictionTileKey.class);
        method.setAccessible(true);
        method.invoke(manager, key);
    }

    private boolean turn() throws Exception {
        var method = PredictionTileManager.class.getDeclaredMethod("serviceGenerationTurn", int.class, int.class, long.class);
        method.setAccessible(true);
        return (boolean)method.invoke(manager, 0, 0, Long.MAX_VALUE);
    }

    private PredictionTileKey takePreview() throws Exception {
        assertEquals(1, executor.getQueue().size());
        var task = (PredictionTask)executor.getQueue().remove();
        var key = (PredictionTileKey)get(task, "key");
        try {
            assertTrue((boolean)get(task, "surface"));
            assertEquals(1, ((AtomicInteger)get(manager, "activeFarPreviews")).get());
            assertEquals(1, ((AtomicInteger)get(manager, "activeSurfaceBuilds")).get());
            return key;
        } finally {
            task.releaseAdmission();
            keys("pending").remove(key);
            keys("surfacePending").remove(key);
            set(manager, "seamPreviewKey", null);
        }
    }

    @Test void pacedTurnsRotateAllRingsDespiteContinuousSeamDemand() throws Exception {
        start(8);
        var seam = resident(raw(0, 2, 16), true);
        set(manager, "seamPosition", new SeamPosition(0, 0, 128));
        set(manager, "seamCandidates", List.of(seam));
        var rings = List.of(resident(raw(3, 2, 8), true), resident(raw(4, 2, 8), true),
                resident(raw(4, 3, 8), true));
        for (int slot = 0; slot < 12; slot++) {
            // The three intervening generation admissions consumed the rest of the burst.
            set(manager, "generationEnqueues", slot * 4L);
            set(manager, "nearGenerationAdmissions", 0);
            for (var key : rings) hint(key);
            assertTrue(turn());
            assertEquals(slot % 4 == 3 ? rings.get(slot / 4) : seam, takePreview(), "slot " + slot);
            assertEquals(slot * 4L + 4, get(manager, "nextCanopyTurn"));
        }
        assertEquals(9L, get(manager, "seamAdmissions"));
        assertEquals(12L, get(manager, "canopyAdmissions"));
    }

    @Test void firstBareSeamBorrowsTheNextFreePreviewBeforeAnOverdueFarTurn() throws Exception {
        start(8);
        var seam = resident(raw(0, 2, 16), true);
        var wide = resident(raw(4, 3, 8), true);
        set(manager, "seamPosition", new SeamPosition(0, 0, 128));
        set(manager, "seamCandidates", List.of(seam));
        // A slow preview released its slot midway through a close burst.
        set(manager, "generationEnqueues", 40L);
        set(manager, "nearGenerationAdmissions", 2);
        hint(wide);
        assertTrue(turn());
        assertEquals(seam, takePreview());
        assertEquals(2, get(manager, "nearGenerationAdmissions"));
        assertEquals(12L, get(manager, "nextFarTurn"));
        set(manager, "generationEnqueues", 44L);
        assertTrue(turn());
        assertEquals(wide, takePreview(), "keep the unspent far turn");
    }

    @Test void retryKeepsTheReservationAndSkipsAnOccludedHead() throws Exception {
        start(8);
        var hidden = resident(raw(3, 2, 8), true);
        var visible = resident(raw(4, 3, 8), true);
        hint(hidden);
        hint(visible);
        set(manager, "scheduledOccluded", Set.of(hidden));
        set(manager, "generationEnqueues", 12L);
        try (var block = cpu.tryReserve(true)) {
            assertNotNull(block);
            assertFalse(turn());
            assertEquals(12L, get(manager, "generationEnqueues"));
            assertEquals(0L, get(manager, "canopyAdmissions"));
        }
        assertTrue(turn());
        assertEquals(visible, takePreview());
    }

    @Test void bootstrapParentWaitsForTerrainCoverageButNotForNativeDetail() throws Exception {
        start(703.5);
        var parent = resident(raw(4, 1, 8), false);
        set(manager, "ordinaryTargets", Map.of(parent, 32));
        set(manager, "generationEnqueues", 12L);
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, 8, 0, 0));
        hint(parent);
        assertFalse(turn());
        assertTrue(executor.getQueue().isEmpty());
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
        hint(parent);
        assertTrue(turn());
        assertEquals(parent, takePreview());
        assertTrue(keys("voxyDetailTargets").isEmpty());
    }

    @Test void halfCellAllowanceIsLimitedToCoarseWideParents() {
        var parent = raw(4, 1, 8);
        assertTrue(PredictionFarPolicy.preview(parent, 8, 703.5, 1024, false));
        assertTrue(PredictionFarPolicy.preview(raw(4, 1, 32), 8, 703.5, 1024, false));
        assertFalse(PredictionFarPolicy.preview(parent, 8, 704, 1024, false));
        assertFalse(PredictionFarPolicy.preview(parent, 8, 703.5, 1024, true));
        assertFalse(PredictionFarPolicy.preview(parent, 8, 703.5, 0, false));
        assertFalse(PredictionFarPolicy.preview(raw(4, 1, 64), 8, 703.5, 1024, false));
        assertFalse(PredictionFarPolicy.preview(raw(3, 2, 8), 8, 703.5, 1024, false));
        assertFalse(PredictionFarPolicy.preview(raw(2, 4, 8), 8, 703.5, 1024, false));
    }
}
