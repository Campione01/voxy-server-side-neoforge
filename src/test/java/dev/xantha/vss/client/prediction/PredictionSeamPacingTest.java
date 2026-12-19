package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSeamPacingTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static PredictionTileKey key(int z) {
        return new PredictionTileKey(Level.OVERWORLD, 0, z, 0);
    }

    private static String admit(PredictionTileManager m) throws Exception {
        Method seam = PredictionTileManager.class.getDeclaredMethod("admitSeam", int.class, int.class, long.class);
        seam.setAccessible(true);
        return seam.invoke(m, 0, 0, Long.MAX_VALUE).toString();
    }

    /** Ends the queued seam job as a worker would, without running it. */
    private static void finish(PredictionTileManager m) throws Exception {
        var pool = (ThreadPoolExecutor) get(m, "executor");
        var queued = new ArrayList<Runnable>();
        pool.getQueue().drainTo(queued);
        for (var task : queued) if (task instanceof PredictionTask t) t.releaseAdmission();
        for (String set : List.of("pending", "surfacePending", "refinementPending", "cachePending"))
            ((Set<?>) get(m, set)).clear();
    }

    @Test void stalledLanesDoNotFreezeSeamTurns() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 123);
        var sampler = new ClientTerrainSampler(42, profile) {
            @Override boolean stagedSurface() { return true; }
        };
        var release = new CountDownLatch(1);
        try (var m = new PredictionTileManager(Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(8))) {
            set(m, "unifiedVoxy", true);
            set(m, "generationReady", true);
            set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
            var update = PredictionTileManager.class.getDeclaredMethod("updateSeam", int.class, int.class, int.class);
            update.setAccessible(true);
            update.invoke(m, 0, 0, 128);
            var pool = (ThreadPoolExecutor) get(m, "executor");
            pool.setCorePoolSize(1);
            pool.setMaximumPoolSize(1);
            var running = new CountDownLatch(1);
            pool.execute(new PredictionTask(null, 0, 0D, () -> {
                running.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }));
            assertTrue(running.await(5, TimeUnit.SECONDS));

            var first = key(2);
            var second = key(-2);
            var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
            for (var key : List.of(first, second)) {
                assertTrue(PredictionWorkOrder.intersectsSeam(key, m.layout(), 8, 8, 128));
                ((Set<PredictionTileKey>) get(m, "desiredKeys")).add(key);
                ((Set<PredictionTileKey>) get(m, "surfaceDesired")).add(key);
                ready.put(key, PredictionVoxelCacheTest.tile(key, 64, false));
            }
            set(m, "viewBands", Map.of(first, 0, second, 0));
            set(m, "seamCandidates", List.of(first, second));
            synchronized (m) {
                assertEquals("QUEUED", admit(m));
                assertEquals(first, get(m, "seamInFlight"));
                assertEquals(1, get(m, "nearGenerationAdmissions"));
                long paced = (long) get(m, "nextSeamTurn");
                assertTrue((long) get(m, "generationEnqueues") < paced);
                assertEquals("DEFERRED", admit(m), "one seam job at a time");
                assertEquals("DEFERRED", admit(m), "one seam job at a time");

                finish(m);
                var dirty = (Set<PredictionTileKey>) get(m, "dirtyTiles");
                dirty.add(first);
                // Other lanes admit work: the seam keeps its pacing.
                assertEquals("DEFERRED", admit(m));
                set(m, "generationEnqueues", (long) get(m, "generationEnqueues") + 1);
                assertEquals("DEFERRED", admit(m));
                set(m, "generationEnqueues", (long) get(m, "generationEnqueues") + 1);
                assertEquals("DEFERRED", admit(m));

                // A whole turn admitted nothing after the paced refusal: the seam may go.
                assertTrue((long) get(m, "generationEnqueues") < paced);
                long before = (long) get(m, "generationEnqueues");
                assertEquals("QUEUED", admit(m), "stalled lanes must not freeze the seam");
                assertEquals(before + 16, get(m, "nextSeamTurn"), "a borrowed turn re-arms the opening pacing");
                assertEquals(second, get(m, "seamInFlight"));
                assertEquals(2L, get(m, "seamAdmissions"));
                assertEquals(1, get(m, "nearGenerationAdmissions"), "a borrowed turn keeps the close burst");

                // A borrowed turn is used once, even when it admits nothing.
                finish(m);
                dirty.add(second);
                assertEquals("DEFERRED", admit(m));
                assertEquals("DEFERRED", admit(m));
                dirty.remove(second);
                assertEquals("DEFERRED", admit(m), "the stalled lanes get the turn after a borrowed one");
                assertEquals("QUEUED", admit(m));

                // Either pacing counter alone still holds the seam back.
                finish(m);
                set(m, "nearGenerationAdmissions", 0);
                assertTrue((long) get(m, "generationEnqueues") < (long) get(m, "nextSeamTurn"));
                assertEquals("DEFERRED", admit(m), "turn pacing alone");
                set(m, "nearGenerationAdmissions", 3);
                set(m, "generationEnqueues", (long) get(m, "nextSeamTurn"));
                assertEquals("DEFERRED", admit(m), "close burst alone");
                assertEquals("QUEUED", admit(m));
                assertEquals(3, get(m, "nearGenerationAdmissions"), "a due fair turn stays due");
            }
        } finally { release.countDown(); }
    }
}
