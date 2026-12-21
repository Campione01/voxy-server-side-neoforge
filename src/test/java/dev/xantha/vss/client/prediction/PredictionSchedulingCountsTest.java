package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import dev.xantha.vss.client.prediction.PredictionDispatch.Wait;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;

class PredictionSchedulingCountsTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test @SuppressWarnings("unchecked")
    void minuteWarnCountsActualRefusalsAndResets() throws Exception {
        var field = PredictionTileManager.FarRings.class.getDeclaredField("deadlines");
        field.setAccessible(true);
        var deadlines = (Map<Object, Long>) field.get(null);
        var previous = new HashMap<>(deadlines);
        var saved = VSSClientConfig.CONFIG;
        var config = new VSSClientConfig();
        config.farDiagnostics = false;
        config.snowDiagnosticPoints = "";
        VSSClientConfig.CONFIG = config;
        try (var m = manager(null, new AtomicInteger());
             var render = mockStatic(RenderSystem.class); var log = mockStatic(VSSLogger.class)) {
            deadlines.clear();
            render.when(RenderSystem::isOnRenderThread).thenReturn(true);
            set(m, "layout", VssLodLayout.of(8192, 6, true, false));
            set(m, "unifiedVoxy", true);
            var near = key(0, 3);
            residents(m).put(near, tile(m.layout(), near, 8));
            invoke(m, "deferAdmission", near, Stage.TERRAIN, Wait.MEMORY);
            invoke(m, "reportScheduling", System.nanoTime());
            config.farDiagnostics = true;
            invoke(m, "deferAdmission", near, Stage.TERRAIN, Wait.MEMORY);
            invoke(m, "deferAdmission", near, Stage.TERRAIN, Wait.MEMORY);
            invoke(m, "deferAdmission", near, Stage.TERRAIN, Wait.CPU);
            invoke(m, "deferAdmission", near, Stage.TERRAIN, Wait.DETAIL);
            invoke(m, "deferAdmission", key(1, 3), Stage.SURFACE, Wait.CPU);
            invoke(m, "deferAdmission", key(2, 3), Stage.CACHE, Wait.MEMORY);
            invoke(m, "deferAdmission", key(2, 3), Stage.SURFACE_CACHE, Wait.MEMORY);
            invoke(m, "deferAdmission", key(4, 3), Stage.SURFACE, Wait.MEMORY);
            invoke(m, "markDirty", near);

            // A matching covered turn can find a preferred parent without
            // actually dispatching it. Keep both executors idle in this test.
            var view = PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6);
            set(m, "workView", view);
            set(m, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
            var ordinary = new PredictionTileKey(Level.OVERWORLD, 1, 2, 3);
            var preferred = new PredictionTileKey(Level.OVERWORLD, 0, 2, 3);
            var cover = new PredictionTileKey(Level.OVERWORLD, 0, 1, 4);
            residents(m).put(cover, tile(m.layout(), cover, 8));
            keys(m, "desiredKeys").add(ordinary);
            var ctor = PredictionTileManager.class.getDeclaredField("parentDemand").getType().getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            set(m, "parentDemand", ctor.newInstance(view, System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
                    get(m, "navigationGeneration"), ((AtomicLong) get(m, "meshRevision")).get(),
                    List.of(preferred), Set.of(preferred)));
            set(m, "paused", true);
            invoke(m, "enqueue", ordinary, 0, 0, false);
            set(m, "paused", false);

            // Moving before the report must not reclassify earlier refusals.
            set(m, "cameraBlockX", 4096D);
            long minute = TimeUnit.MINUTES.toNanos(1), now = System.nanoTime() + minute;
            invoke(m, "reportScheduling", now);
            invoke(m, "reportScheduling", now + minute - 1);
            invoke(m, "reportScheduling", now + minute);
            var lines = ArgumentCaptor.forClass(String.class);
            log.verify(() -> VSSLogger.warn(lines.capture()), atLeastOnce());
            var rings = lines.getAllValues().stream().filter(s -> s.startsWith("VSS far rings")).toList();
            assertEquals(2, rings.size());
            var first = rings.getFirst();
            assertTrue(first.contains("denied[<512]=2/0/0|1/0/0 denied[512-1024]=0/0/0|0/1/0"
                    + " denied[1024-2048]=0/0/2|0/0/0 denied[>=2048]=0/1/0|0/0/0"), first);
            assertTrue(first.contains("parentSwap(eligible/preferred/queued/continuationBlocked)=1/1/0/0"), first);
            assertTrue(first.contains("parentLoansExpired=1"), first);
            assertTrue(first.contains("gate(buildSlot/bytes/cpu)=0/5/2"),first);
            var next = rings.getLast();
            assertEquals(4, next.split("=0/0/0[|]0/0/0", -1).length - 1, next);
            assertTrue(next.contains("parentSwap(eligible/preferred/queued/continuationBlocked)=0/0/0/0"), next);
            assertTrue(next.contains("parentLoansExpired=0"), next);
            assertTrue(Long.parseLong(next.split("dirtyMaxMs=")[1].split(",")[0]) >= 120_000L, next);
        } finally {
            deadlines.clear();
            deadlines.putAll(previous);
            VSSClientConfig.CONFIG = saved;
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }

    @Test void elapsedWaitBelongsToExactlyOneGateUntilPublication() {
        var clock=new PredictionTileManager.GridClock();
        clock.candidate(2,1_000_000L);
        clock.transition("BYTES",4_000_000L);
        clock.transition("BYTES",5_000_000L);
        clock.transition("CPU",9_000_000L);
        clock.transition(null,11_000_000L);
        clock.finish(20_000_000L);
        clock.transition("QUEUE",23_000_000L);
        String line=clock.summary(30_000_000L,0);
        assertTrue(line.contains("gridWaitMs={TURN=3, BYTES=5, CPU=2}"),line);
        assertTrue(line.contains("rank=2"),line);
        assertTrue(line.contains("eligibleMs=1"),line);
        assertTrue(line.contains("publishedMs=20"),line);
    }

    @Test void gridLimitAndByteFailuresAreSeparateAndOptIn() {
        var saved=VSSClientConfig.CONFIG;
        var config=new VSSClientConfig();
        VSSClientConfig.CONFIG=config;
        try {
            var pool=new PredictionSuspendedSamples();
            var cpu=PredictionCpuBudget.fixed(1);
            var memory=new PredictionMemoryBudget(1,0,()->Long.MAX_VALUE,System::nanoTime);
            var grid=new ClientColumnSample[1];
            config.farDiagnostics=false;
            assertNull(pool.reserveGrid(cpu,memory,grid,false));
            assertEquals("{}",pool.drainCapacity());
            config.farDiagnostics=true;
            assertNull(pool.reserveGrid(cpu,memory,grid,false));
            assertNull(pool.reserveGrid(cpu,memory,grid,true));
            assertTrue(cpu.reserveGrid(false));
            assertNull(pool.reserveGrid(cpu,memory,grid,false));
            cpu.releaseGrid(false);
            assertEquals("{heapBytes=1, farLimit=1, gridLimit=1}",pool.drainCapacity());
            assertEquals("{}",pool.drainCapacity());
        } finally { VSSClientConfig.CONFIG=saved; }
    }

    @Test void workerSlotRefusalHasItsOwnPressureSample() throws Exception {
        var saved=VSSClientConfig.CONFIG;
        var config=new VSSClientConfig();
        config.farDiagnostics=true;
        VSSClientConfig.CONFIG=config;
        try (var m=manager(null,new AtomicInteger())) {
            invoke(m,"budgetGate",key(0,3),m.layout(),Stage.TERRAIN,Wait.MEMORY,true);
            var counts=get(m,"schedulingCounts");
            var line=invoke(counts,"drain",null,System.nanoTime()).toString();
            assertTrue(line.contains("gate(buildSlot/bytes/cpu)=1/0/0"),line);
            assertTrue(line.contains("BUILD_SLOT"),line);
            assertTrue(line.contains("workspaceMiB=") && line.contains("farWaiting=")
                    && line.contains("gcTotalMs="),line);
        } finally { VSSClientConfig.CONFIG=saved; }
    }
}
