package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTask;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The periodic work of the client tick, counted tick by tick through the public entry. */
class PredictionTickSpreadTest {
    private static final int ROUND = 5; // ticks between two periodic turns
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private final CountDownLatch release = new CountDownLatch(1);
    private PredictionTileManager manager;
    private PredictionPlanningPipeline planning;
    private double x = 8;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void open() throws Exception {
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations = false;
        manager = PredictionTeleportSchedulingTest.manager(null, new AtomicInteger());
        // Preparation finishes at once, and the only worker never gets to a tile.
        planning = new PredictionPlanningPipeline(Runnable::run, ClientPredictionState::planningCoverage);
        set(manager, "planning", planning);
        set(manager, "unifiedVoxy", true);
        manager.setWorkView(PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
        var entered = new CountDownLatch(1);
        ((ThreadPoolExecutor) get(manager, "executor")).execute(new PredictionTask(null, Integer.MIN_VALUE, 0, () -> {
            entered.countDown();
            try { release.await(60, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
    }

    @AfterEach void close() {
        try { manager.close(); }
        finally { release.countDown(); VSSClientConfig.CONFIG = saved; }
    }

    private record Jobs(long plans, long demands, long schedules, long cleanups) {
        long total() { return plans+demands+schedules+cleanups; }
    }

    private Jobs tick() throws Exception {
        long plans = planning.plan.jobs(), demands = planning.details.jobs(), schedules = planning.schedule.jobs();
        var expired = key(5000, 0); // what every cleanup takes away
        @SuppressWarnings("unchecked") var retries = (Map<PredictionTileKey, Long>) get(manager, "deferredUntil");
        retries.put(expired, System.nanoTime()-1);
        manager.tick(x, 80, 8, 1000, null);
        return new Jobs(planning.plan.jobs()-plans, planning.details.jobs()-demands, planning.schedule.jobs()-schedules,
                retries.containsKey(expired) ? 0 : 1);
    }

    private List<Jobs> ticks(int count, double step) throws Exception {
        var result = new ArrayList<Jobs>();
        for (int n = 0; n < count; n++) {
            x += step;
            result.add(tick());
        }
        return result;
    }

    private static Jobs sum(List<Jobs> ticks) {
        return ticks.stream().reduce(new Jobs(0, 0, 0, 0), (a, b) -> new Jobs(a.plans+b.plans, a.demands+b.demands,
                a.schedules+b.schedules, a.cleanups+b.cleanups));
    }

    /** Terrain for the whole plan, and one round for the loading lane to see it. */
    private void cover() throws Exception {
        ticks(ROUND, 0);
        var plan = new HashSet<>(((PredictionMediumCoverage) get(manager, "mediumCoverage")).paths());
        for (var key : (List<?>) get(manager, "scheduledPlan")) plan.add((PredictionTileKey) key);
        assertFalse(plan.isEmpty());
        for (var key : plan) {
            residents(manager).put(key, tile(manager.layout(), key, 64));
            manager.markCoverageDirty(key);
        }
        for (int n = 0; n < 4*ROUND && !(boolean) invoke(manager, "coverageEstablished"); n++) tick();
        assertEquals(true, invoke(manager, "coverageEstablished"));
        ticks(ROUND, 0);
    }

    @Test void theOpeningDoesEverythingInThePeriodicTick() throws Exception {
        ticks(1, 0);
        var ticks = ticks(3*ROUND, 0);
        assertEquals(false, invoke(manager, "coverageEstablished"));
        assertTrue(ticks.stream().anyMatch(t -> t.plans == 1 && t.demands == 1 && t.schedules == 1 && t.cleanups == 1), ticks::toString);
    }

    @Test void aCoveredViewGivesEachPeriodicJobATickOfItsOwn() throws Exception {
        cover();
        for (double step : new double[]{0, 1e-4}) { // These ticks follow each other at once, so a longer step is a flight.
            var ticks = ticks(8*ROUND, step);
            for (var tick : ticks) assertTrue(tick.total() <= 1, ticks::toString);
            var sum = sum(ticks);
            assertTrue(sum.demands >= 7 && sum.schedules >= 7 && sum.cleanups >= 7, () -> "no job is left out: "+sum);
            assertTrue(step == 0 ? sum.plans >= 3 && sum.plans <= 5 : sum.plans >= 7,
                    () -> "a camera at rest plans every second round, a moving one in each: "+sum);
        }
    }

    @Test void aWorldEditIsScheduledWithoutWaitingForTheRound() throws Exception {
        cover();
        while (tick().schedules == 0) { }
        // The periodic turn is a whole round away now.
        var edit = PredictionTileManager.class.getDeclaredMethod("capturedTerrainChanged", LongSet.class, boolean.class);
        edit.setAccessible(true);
        edit.invoke(manager, LongSets.singleton(0L), true);
        assertEquals(1, sum(ticks(2, 0)).schedules);
    }

    @Test void theResidentScanRestsAfterFindingNothing() throws Exception {
        cover();
        int residents = residents(manager).size();
        ticks(residents/64+ROUND, 0);
        long checks = (long) get(manager, "retirementChecks");
        ticks(ROUND, 0);
        assertEquals(checks, get(manager, "retirementChecks"), residents+" residents are still where they were");

        var gone = key(-100000, 0);
        residents(manager).put(gone, tile(manager.layout(), gone, 64));
        x += 16; // Another chunk: what it left behind cannot wait.
        for (int n = 0; n < 200 && residents(manager).containsKey(gone); n++) tick();
        assertFalse(residents(manager).containsKey(gone));
    }
}
