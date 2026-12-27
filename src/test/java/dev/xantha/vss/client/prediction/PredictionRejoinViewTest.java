package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("unchecked")
class PredictionRejoinViewTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }
    @TempDir Path directory;
    private static final PredictionDecorationRange FULL = new PredictionDecorationRange(true, 8192, 0, 0);

    private static PredictionTile fine(int lod) { return fine(-1, 2, lod); }

    private static PredictionTile fine(int x, int z, int lod) {
        var key = new PredictionTileKey(Level.OVERWORLD, x, z, lod);
        var tile = PredictionVoxelCacheTest.tile(key, 64, false);
        var raw = tile.data().voxyTile;
        tile.data().voxyTile = new Tile(key, raw.baseX(), raw.baseZ(), raw.span(), raw.axis(), raw.step(),
                raw.columns(), raw.features(), raw.terrainBytes(), false, 1, null, true, raw.step(), 1, null);
        return tile;
    }

    @Test void fineTemplatesKeepTheirSingleLayerAndClippedCopiesStayTerrainOnly() throws Exception {
        byte[] id = new byte[32];
        try (var disk = new PredictionDiskCache(directory, 77)) {
            for (int lod = 0; lod <= 1; lod++) {
                var tile = fine(lod);
                var saved = PredictionVoxelCache.persistable(tile, FULL);
                assertTrue(saved.data().voxyTile.approximateDecorations());
                var edge = new PredictionDecorationRange(true, 8, 0, 0);
                assertFalse(PredictionVoxelCache.persistable(tile, edge).data().voxyTile.hasVegetation());
                try (var lease = disk.lease(PredictionDiskCache.Key.voxels(-1, 2, lod))) {
                    assertTrue(disk.writeVoxelsLater(lease, saved, 3, id).get(10, TimeUnit.SECONDS));
                    var restored = disk.readVoxels(lease, tile.key(), 3, id).voxels();
                    assertEquals(tile.data().voxyTile.features(), restored.features());
                    assertEquals(1, restored.templateFeatures());
                    assertEquals(1 << lod, restored.decorationStep());
                    assertTrue(restored.approximateDecorations());
                    assertFalse(restored.surfaceComplete());
                    assertNull(restored.levels());
                }
            }
        }
    }

    private static PredictionTileManager manager(ClientTerrainSampler sampler, PredictionDiskCache disk) throws Exception {
        var manager = new PredictionTileManager(Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk);
        set(manager, "decorationRange", FULL);
        set(manager, "unifiedVoxy", true);
        return manager;
    }

    /** The saved view after a session that ended at the origin with these tiles in memory. */
    private Set<PredictionDiskCache.Key> remembered(List<PredictionTile> resident, Set<PredictionTileKey> demand) throws Exception {
        return remembered(resident, demand, Set.of());
    }

    private Set<PredictionDiskCache.Key> remembered(List<PredictionTile> resident, Set<PredictionTileKey> demand,
                                                    Set<PredictionTileKey> justAskedFor) throws Exception {
        var sampler = new ClientTerrainSampler(42L,
                new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77));
        var disk = new PredictionDiskCache(directory, 77);
        try (var manager = manager(sampler, disk)) {
            for (var tile : resident) ((Map<PredictionTileKey,PredictionTile>)get(manager,"ready")).put(tile.key(), tile);
            ((Set<PredictionTileKey>)get(manager,"desiredKeys")).addAll(demand);
            for (var key : justAskedFor) ((Map<PredictionTileKey,Long>)get(manager,"desiredGrace")).put(key, System.nanoTime());
        }
        PredictionCacheTestFiles.awaitBackgroundClose();
        try (var next = new PredictionDiskCache(directory, 77)) { return Set.copyOf(next.previousView(0, 0)); }
    }

    @Test void theSavedViewLeavesOutTilesFinerThanAnythingAskedForThatFarAway() throws Exception {
        var near = fine(-1, 2, 0); var beside = fine(3, 2, 0); var elsewhere = fine(60, 3, 0); var wide = fine(20, 3, 1);
        var edge = new PredictionTileKey(Level.OVERWORLD, 5, 2, 0);
        assertEquals(Set.of(PredictionDiskCache.Key.terrain(-1, 2, 0), PredictionDiskCache.Key.terrain(3, 2, 0),
                        PredictionDiskCache.Key.terrain(20, 3, 1)),
                remembered(List.of(near, beside, elsewhere, wide), Set.of(near.key(), edge)),
                "only the fine tile of the earlier place goes; nothing is known about the level without demand");
        assertEquals(4, remembered(List.of(near, beside, elsewhere, wide), Set.of()).size(),
                "without any demand every visible tile counts, as before");
        assertEquals(4, remembered(List.of(near, beside, elsewhere, wide), Set.of(near.key(), edge), Set.of(elsewhere.key())).size(),
                "in flight the demand trails the camera, so what was asked for a moment ago still counts");
    }

    @Test void aFullSavedViewLosesItsFarthestTiles() throws Exception {
        var resident = new ArrayList<PredictionTile>();
        for (int z = 0; z < 50; z++) for (int x = 0; x < 50; x++)
            resident.add(PredictionVoxelCacheTest.tile(new PredictionTileKey(Level.OVERWORLD, x, z, 0), 8, false));
        var kept = remembered(resident, Set.of());
        assertEquals(2048, kept.size());
        double farthestKept = kept.stream().mapToDouble(k -> Math.hypot(k.x(), k.z())).max().orElseThrow();
        double nearestLost = resident.stream().filter(t -> !kept.contains(PredictionDiskCache.Key.terrain(t.key().tileX(), t.key().tileZ(), 0)))
                .mapToDouble(t -> Math.hypot(t.key().tileX(), t.key().tileZ())).min().orElseThrow();
        assertTrue(farthestKept <= nearestLost, farthestKept + " kept, " + nearestLost + " lost");
    }

    @Test void lastViewRestoresBeforeNativeDemandEvenAfterStartupTimeout() throws Exception {
        rejoinFinePreview(false);
    }

    @Test void lastViewCannotPublishBeforePlacementSoilVersionMatches() throws Exception {
        rejoinFinePreview(true);
    }

    private void rejoinFinePreview(boolean priorSoil) throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77);
        var sampler = new ClientTerrainSampler(42L, profile) {
            @Override boolean supportsFarDecorations() { return true; }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) {
                throw new AssertionError("rejoin must not sample terrain");
            }
        };
        var tile = fine(0);
        var disk = new PredictionDiskCache(directory, 77);
        try (var first = manager(sampler, disk);
             var lease = disk.lease(PredictionDiskCache.Key.voxels(-1, 2, 0))) {
            int settings = (int)get(first, "surfaceSettings");
            assertEquals(7 << 24, settings & (7 << 24));
            if (priorSoil) settings &= ~(1 << 26);
            assertTrue(disk.writeVoxelsLater(lease, tile, settings,
                    PredictionVoxelCache.identity(sampler)).get(10, TimeUnit.SECONDS));
            ((Map<PredictionTileKey,PredictionTile>)get(first,"ready")).put(tile.key(), tile);
        }
        var next = new PredictionDiskCache(directory, 77);
        try (var second = manager(sampler, next)) {
            assertEquals(List.of(PredictionDiskCache.Key.terrain(-1, 2, 0)), next.previousView(0, 0));
            assertTrue(next.previousView(500, 500).isEmpty());
            set(second, "startupCacheState", "timeout");
            // Observe the cache handoff inside one planner batch. In headless
            // mode the completion callback can otherwise immediately promote
            // this near tile to exact placement before the assertion reads it.
            set(second, "admissionBatch", true);
            var queue = PredictionTileManager.class.getDeclaredMethod("queueLastView", double.class, double.class);
            queue.setAccessible(true);
            queue.invoke(second, 0., 0.);
            next.flush();
            assertTrue(((Set<?>)get(second, "desiredKeys")).isEmpty());
            var restore = PredictionTileManager.class.getDeclaredMethod("restoreCached", int.class, int.class);
            restore.setAccessible(true);
            for (int i = 0; i < 8 && !((Deque<?>)get(second,"rejoinCandidates")).isEmpty(); i++)
                restore.invoke(second, 0, 0);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (second.pendingCount() > 0 && System.nanoTime() < until) Thread.sleep(5);
            assertEquals(0, second.pendingCount());
            if (priorSoil) {
                assertTrue(next.startupSummary().contains("voxelIdentity={settings=1,"), next.startupSummary());
                assertTrue(second.readyTiles().isEmpty(), "a hint must never authorize stale templates");
                assertEquals(0L, ((java.util.concurrent.atomic.LongAdder)second.metrics.voxelRestores).sum());
                return;
            }
            assertEquals(1, second.readyTiles().size());
            var raw = second.readyTiles().iterator().next().data().voxyTile;
            assertEquals(1, raw.templateFeatures());
            assertEquals(tile.data().voxyTile.features(), raw.features());
        }
    }

    @Test void lastViewUnlocksOneSmallCoverWhileFineReadsArePending() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77);
        var sampler = new ClientTerrainSampler(42L, profile) {
            @Override boolean supportsFarDecorations() { return true; }
        };
        var parent = new PredictionTileKey(Level.OVERWORLD, -1, 0, 4);
        var child = fine(0);
        var disk = new PredictionDiskCache(directory, 77);
        try (var first = manager(sampler, disk);
             var lease = disk.lease(PredictionDiskCache.Key.voxels(-1, 0, 4))) {
            var cover = PredictionVoxelCacheTest.tile(parent, 64, false);
            assertTrue(disk.writeVoxelsLater(lease, cover, (int)get(first, "surfaceSettings"),
                    PredictionVoxelCache.identity(sampler)).get(10, TimeUnit.SECONDS));
            // The visible child is the only direct hint. Its sector still has a stored base.
            ((Map<PredictionTileKey,PredictionTile>)get(first,"ready")).put(child.key(), child);
        }
        var next = new PredictionDiskCache(directory, 77);
        try (var second = manager(sampler, next)) {
            set(second, "admissionBatch", true);
            set(second, "layout", VssLodLayout.of(8192, 6, true, false));
            next.startupOrigin(0, 0);
            var plan = PredictionTileManager.class.getDeclaredMethod("queueLastView", double.class, double.class);
            plan.setAccessible(true);
            plan.invoke(second, 0., 0.);
            next.flush();
            PredictionCacheTestFiles.awaitBackgroundClose();
            var order = (PredictionRejoinOrder)get(second,"rejoin");
            assertTrue(order.waitingForChildren(parent));
            // The header of the child is still on its way, so its read is pending as well.
            ((Map<PredictionDiskCache.Key, Long>)get(next, "pendingProbes"))
                    .put(PredictionDiskCache.Key.terrain(-1, 2, 0), System.nanoTime());
            var restore = PredictionTileManager.class.getDeclaredMethod("restoreCached", int.class, int.class);
            restore.setAccessible(true);
            restore.invoke(second, 0, 0);
            long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while (second.pendingCount()>0 && System.nanoTime()<until) Thread.sleep(5);
            assertTrue(second.readyTiles().stream().anyMatch(tile -> tile.key().equals(parent)),
                    "a small cover cannot wait for every unrelated descendant");
            assertTrue(order.waitingForChildren(parent), "early cover must not resolve the child frontier");
            assertEquals(1L, ((java.util.concurrent.atomic.LongAdder)second.metrics.voxelRestores).sum());
        }
    }

    @Test void interruptedHintsCannotGrantDemand() throws Exception {
        java.nio.file.Files.write(directory.resolve("last-view-v1.bin"), new byte[]{0x56,0x53,0x52,0x31});
        try (var disk = new PredictionDiskCache(directory, 77)) {
            assertTrue(disk.previousView(0, 0).isEmpty());
        }
    }
}
