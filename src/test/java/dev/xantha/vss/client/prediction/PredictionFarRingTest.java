package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("unchecked")
class PredictionFarRingTest {
    private static final VssLodLayout LAYOUT = VssLodLayout.of(8192, 6, true, false);

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    private static PredictionTile tile(int lod, int x, int z, boolean preview, boolean complete) {
        int width = 64 << lod;
        int axis = complete ? 64 : 8;
        var key = new PredictionTileKey(Level.OVERWORLD, x, z, lod);
        var columns = new Column[axis*axis];
        Arrays.fill(columns, new Column(List.of(), "minecraft:plains"));
        var boxes = preview ? List.of(new Box(0, 70, 0, 4, 73, 4, Blocks.OAK_LEAVES.defaultBlockState()))
                : List.<Box>of();
        var raw = new Tile(key, x*width, z*width, width, axis, width/axis,
                columns, boxes, 1024, complete, 0, null, preview);
        return new PredictionTile(key, new int[0], new int[0], new ClientColumnSample[0],
                PredictionVoxelData.forVoxy(raw), new PredictionDepthBound(0, 80),
                System.nanoTime() - TimeUnit.MINUTES.toNanos(1), 1, axis, width/axis);
    }

    @Test void ringsSeparateExactEmptyMixedPreviewAndRunning() {
        var base = tile(0, -1, 0, false, false);
        var preview = tile(3, 1, 0, true, false);
        var exact = tile(2, 4, 0, false, true);
        var mixed = tile(4, 2, 0, true, true);
        var scan = new FarRings(LAYOUT, 0, 0, List.of(base, preview, exact, mixed));
        assertFalse(scan.advance(2));
        assertTrue(scan.advance(2));
        var raw = preview.data().voxyTile;
        long bytes = raw.boxes().bytes() + raw.featureIndex().bytes();
        assertEquals("VSS far rings: dimension=minecraft:overworld, terrain/preview/formal/mixed/queued/started"
                + ", <512=1/0/0/0/1/0, 512-1024=1/1/0/0/0/1, 1024-2048=1/0/1/0/0/0, >=2048=1/0/0/1/0/0"
                + ", retainedPreviews=1, wide=1, boxes=1, approxBytes=" + bytes + ", coveredRetired=2",
                scan.finish(Level.OVERWORLD, Set.of(base.key(), preview.key()), Set.of(preview.key()), 2));
    }

    @Test void replacementManagerSharesMinuteLimitOnlyWithinDimension() throws Exception {
        var field = FarRings.class.getDeclaredField("deadlines");
        field.setAccessible(true);
        var times = (Map<Object, Long>) field.get(null);
        synchronized (FarRings.class) {
            var saved = new HashMap<>(times);
            try {
                times.clear();
                long now = 101, next = now + TimeUnit.MINUTES.toNanos(1);
                assertEquals(now, FarRings.claim(Level.OVERWORLD, now));
                assertEquals(next, FarRings.claim(Level.OVERWORLD, now + 1));
                assertEquals(now + 1, FarRings.claim(Level.END, now + 1));
                assertEquals(next, FarRings.claim(Level.OVERWORLD, next));
                assertEquals(next + TimeUnit.MINUTES.toNanos(1), FarRings.claim(Level.OVERWORLD, next + 1));
            } finally {
                times.clear();
                times.putAll(saved);
            }
        }
    }

    private static PredictionTileManager manager() throws Exception {
        var manager = new PredictionTileManager(Level.OVERWORLD, PredictionFirstPreviewTest.sampler(),
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), null);
        set(manager, "unifiedVoxy", true);
        set(manager, "layout", LAYOUT);
        return manager;
    }

    @Test void onlyExactSizedInnerPreviewsProbePlacementChunks() throws Exception {
        var config = VSSClientConfig.CONFIG;
        boolean enabled = config.predictionFarDecorations;
        int radius = config.predictionExactDistanceBlocks;
        try {
            config.predictionFarDecorations = true;
            config.predictionExactDistanceBlocks = 1024;
            try (var m = manager()) {
                var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
                for (int lod : new int[]{2, 3, 4}) {
                    var first = tile(lod, lod == 2 ? 2 : 1, 0, false, false);
                    ready.put(first.key(), first);
                    assertEquals(lod == 2, m.probeSurfaceCache(first.key()), "lod " + lod);
                }
                var outer = tile(2, 8, 0, false, false);
                ready.put(outer.key(), outer);
                assertFalse(m.probeSurfaceCache(outer.key()));
            }
        } finally {
            config.predictionFarDecorations = enabled;
            config.predictionExactDistanceBlocks = radius;
        }
    }

    @Test void coldParentNeedsAllSixteenGrandchildrenAndNoLiveDemand() throws Exception {
        try (var m = manager()) {
            var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
            var done = (Set<PredictionTileKey>) get(m, "surfaceReady");
            var desired = (Set<PredictionTileKey>) get(m, "desiredKeys");
            var parent = tile(4, 0, 0, true, false);
            ready.put(parent.key(), parent);
            for (int i = 0; i < 16; i++) {
                assertFalse(m.redundantPreview(parent));
                var child = tile(2, i%4, i/4, false, true);
                ready.put(child.key(), child);
                done.add(child.key());
            }
            assertTrue(m.redundantPreview(parent));
            assertFalse(m.redundantPreview(tile(4, 0, 0, true, true)));
            desired.add(parent.key());
            assertFalse(m.redundantPreview(parent));
            desired.remove(parent.key());
            var last = new PredictionTileKey(Level.OVERWORLD, 3, 3, 2);
            set(m, "displayGoals", Map.of(last, new PredictionLoadingPreparation.DisplayGoal(1, 0, 0, 64, false, false)));
            assertFalse(m.redundantPreview(parent));
            set(m, "displayGoals", Map.of());
            var prune = PredictionTileManager.class.getDeclaredMethod("pruneReady", int.class, int.class);
            prune.setAccessible(true);
            set(m, "retirementScan", List.of(parent).iterator());
            prune.invoke(m, 0, 0);
            assertFalse(ready.containsKey(parent.key()));
            assertEquals(16, ready.size());
            assertEquals(1L, get(m, "coveredPreviewsRetired"));
        }
    }
}
