package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionLoadingPreparation.DisplayGoal;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionFirstWaitsTest {
    private static final long MS = 1_000_000L;
    private static final VssLodLayout LAYOUT = VssLodLayout.of(8192, 6, true, false);

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void nearestRanksCountFirstEventsOnlyAndKeepClocksAcrossMinutes() {
        var waits = new PredictionFirstWaits(LAYOUT);
        for (int i = 20; i > 0; i--) {
            var key = key(i, 2);
            waits.demand(key, 0, false, i <= 5);
            waits.demand(key, MS, true, true);
            waits.queued(key, i * MS);
            waits.queued(key, 1000 * MS);
        }
        var tile = PredictionVoxelCacheTest.tile(key(1, 3), 8, true);
        waits.demand(tile.key(), 4 * MS, false, true);
        var first = waits.drain();
        assertTrue(first.contains("L2{demand(coverage/refinement/resident)=15/5/0 queue=20/10/19/20"), first);
        assertTrue(first.contains("L3{demand(coverage/refinement/resident)=0/1/0 queue=0/-/-/-"), first);

        var goal = new DisplayGoal(tile.revision(), 2, 3, 8, false, true);
        waits.goal(tile, new DisplayGoal(tile.revision(), 2, 3, 8, false, false), 2, 3, 5 * MS);
        waits.goal(tile, new DisplayGoal(tile.revision(), 2, 3, 8, true, true), 2, 3, 6 * MS);
        waits.goal(tile, new DisplayGoal(tile.revision() + 1, 2, 3, 8, false, true), 2, 3, 7 * MS);
        waits.goal(tile, goal, 1, 3, 8 * MS);
        waits.goal(tile, goal, 2, 4, 9 * MS);
        waits.vegetation(tile(LAYOUT, tile.key(), 8).data().voxyTile, 10 * MS);
        waits.queued(tile.key(), 60_004 * MS);
        waits.vegetation(tile.data().voxyTile, 60_005 * MS);
        waits.goal(tile, goal, 2, 3, 60_006 * MS);
        waits.goal(tile, goal, 2, 3, 60_007 * MS);
        waits.vegetation(tile.data().voxyTile, 60_008 * MS);
        var second = waits.drain();
        assertTrue(second.contains("L3{demand(coverage/refinement/resident)=0/0/0 queue=1/60000/60000/60000"
                + " visible=1/60002/60002/60002 vegetation=1/60001/60001/60001"), second);
        waits.queued(tile.key(), 60_009 * MS);
        assertTrue(waits.drain().contains("L3{demand(coverage/refinement/resident)=0/0/0 queue=0/-/-/-"));
    }

    @Test void withdrawalStartsANewClockAndBoundsDoNotLoseTheLongestWait() {
        var waits = new PredictionFirstWaits(LAYOUT);
        var first = key(0, 2);
        var second = key(1, 2);
        for (int i = 0; i <= PredictionFirstWaits.MAX_TRACKED; i++) {
            waits.demand(key(i, 2), 0, false, false);
        }
        assertTrue(waits.drain().contains("active=" + PredictionFirstWaits.MAX_TRACKED + ",skippedStarts=1"));
        waits.retain(Set.of(first, second), Set.of(), Set.of(), Set.of(first));
        assertFalse(waits.tracking(first));
        assertTrue(waits.tracking(second));
        assertFalse(waits.tracking(key(2, 2)));
        waits.queued(first, 900 * MS);
        waits.queued(second, 500 * MS);
        for (int i = 0; i < PredictionFirstWaits.MAX_SAMPLES; i++) {
            waits.demand(first, 1000 * MS, false, false);
            waits.queued(first, 1003 * MS);
            waits.withdraw(first);
        }
        var summary = waits.drain();
        assertTrue(summary.contains("active=1,skippedStarts=0"), summary);
        assertTrue(summary.contains("queue=" + (PredictionFirstWaits.MAX_SAMPLES + 1) + "/3/3/500"), summary);
    }

    @Test void firstCoarseHandoffIsNotAnUploadAndOnlyTheCurrentGenerationCanConfirmIt() {
        var waits = new PredictionFirstWaits(LAYOUT);
        var parent = PredictionVoxelCacheTest.tile(key(0, 3), 8, true);
        waits.demand(parent.key(), 10 * MS, false, false);
        waits.accepted(parent, parent.data().voxyTile, 7, 8, 14 * MS, true);
        waits.observe((k,r,c,m) -> false, 16 * MS);
        assertTrue(waits.drain().contains("visible=0/-/-/- vegetation=1/4/4/4"));
        waits.accepted(parent, parent.data().voxyTile, 9, 10, 17 * MS, true);
        waits.observe((k,r,c,m) -> k.equals(parent.key()) && r==parent.revision() && c==9 && m==10, 20 * MS);
        waits.observe((k,r,c,m) -> fail("not pending"), 22 * MS);
        assertTrue(waits.drain().contains("visible=1/10/10/10 vegetation=0/-/-/-"));
    }

    @Test void liveToggleSeedsResidentGoalsButDoesNotInventAnEnqueue() throws Exception {
        var previous = VSSClientConfig.CONFIG;
        var config = new VSSClientConfig();
        VSSClientConfig.CONFIG = config;
        try (var manager = manager(null, new AtomicInteger())) {
            set(manager, "unifiedVoxy", true);
            set(manager, "layout", LAYOUT);
            set(manager, "nextRingReport", 60_000 * MS);
            set(manager, "decorationRange", new PredictionDecorationRange(true, 8192, 0, 0));
            var resident = key(0, 3);
            var child = key(0, 2);
            var tile = PredictionVoxelCacheTest.tile(resident, 8, true);
            residents(manager).put(resident, tile);
            keys(manager, "desiredKeys").addAll(Set.of(resident, child));
            set(manager, "displayGoals", Map.of(resident, new DisplayGoal(tile.revision(), 0, 0, 8, false, true)));
            assertFalse(config.farDiagnostics);
            invoke(manager, "reportScheduling", MS);
            assertNull(get(manager, "firstWaits"));
            config.farDiagnostics = true;
            invoke(manager, "reportScheduling", 2 * MS);
            invoke(manager, "watchQueued", child, true, 3 * MS);
            invoke(manager, "watchQueued", child, false, 8 * MS);
            var waits = (PredictionFirstWaits)get(manager, "firstWaits");
            var result = waits.drain();
            assertTrue(result.contains("L2{demand(coverage/refinement/resident)=0/1/0 queue=1/6/6/6"), result);
            assertTrue(result.contains("L3{demand(coverage/refinement/resident)=0/0/1 queue=0/-/-/-"
                    + " visible=1/0/0/0 vegetation=1/0/0/0"), result);
            config.farDiagnostics = false;
            invoke(manager, "reportScheduling", 9 * MS);
            assertNull(get(manager, "firstWaits"));
        } finally {
            VSSClientConfig.CONFIG = previous;
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }
}
