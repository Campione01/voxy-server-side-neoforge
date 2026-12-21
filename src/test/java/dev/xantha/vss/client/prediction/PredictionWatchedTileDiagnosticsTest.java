package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import dev.xantha.vss.client.prediction.PredictionDispatch.Wait;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

@SuppressWarnings("unchecked")
class PredictionWatchedTileDiagnosticsTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static List<String> rings(MockedStatic<VSSLogger> log) {
        var lines=ArgumentCaptor.forClass(String.class);
        log.verify(() -> VSSLogger.warn(lines.capture()),atLeastOnce());
        return lines.getAllValues().stream().filter(line -> line.startsWith("VSS far rings")).toList();
    }

    @Test void minuteReportTracksOnlyChangedPointKeysAndPreservesDiskTotals(@TempDir Path directory) throws Exception {
        var saved=VSSClientConfig.CONFIG;
        var deadlineField=FarRings.class.getDeclaredField("deadlines");
        deadlineField.setAccessible(true);
        var deadlines=(Map<Object,Long>)deadlineField.get(null);
        var old=new HashMap<>(deadlines);
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",123);
        var config=new VSSClientConfig();
        VSSClientConfig.CONFIG=config;
        try (var disk=new PredictionDiskCache(directory,77);
             var m=new PredictionTileManager(Level.OVERWORLD,new ClientTerrainSampler(42,profile),
                     new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),disk);
             var render=mockStatic(RenderSystem.class); var log=mockStatic(VSSLogger.class)) {
            deadlines.clear();
            render.when(RenderSystem::isOnRenderThread).thenReturn(true);
            set(m,"unifiedVoxy",true);
            var key=new PredictionTileKey(Level.OVERWORLD,-44,13,3);
            var neighbor=new PredictionTileKey(Level.OVERWORLD,-45,13,3);
            var ready=(Map<PredictionTileKey,PredictionTile>)get(m,"ready");
            for (var k:List.of(key,neighbor)) {
                ready.put(k,PredictionVoxelCacheTest.tile(k,8,true));
                ((Set<PredictionTileKey>)get(m,"desiredKeys")).add(k);
            }
            ready.get(key).data().surfacePending=true;
            config.snowDiagnosticPoints="-22528,6656;-22527,6657;bad,x";
            ((LongAdder)get(disk,"coalescedWrites")).add(3);
            ((LongAdder)get(disk,"terrainWriteDeferrals")).add(5);
            ((LongAdder)get(disk,"deferredEncodes")).add(7);
            var report=PredictionTileManager.class.getDeclaredMethod("reportScheduling",long.class);
            report.setAccessible(true);
            long now=System.nanoTime(),minute=TimeUnit.MINUTES.toNanos(1);
            config.farDiagnostics=false;
            report.invoke(m,now);
            config.farDiagnostics=true;
            report.invoke(m,now);
            report.invoke(m,now+minute-1);
            report.invoke(m,now+minute);
            var lines=rings(log);
            assertEquals(2,lines.size());
            String first=lines.getFirst();
            assertTrue(first.contains("{watch=-44/13/3 demandMs=0"),first);
            assertEquals(first.indexOf("{watch="),first.lastIndexOf("{watch="),first);
            assertTrue(first.contains(" terrainStep=64 decorationStep=") && first.contains(" surfacePending=true"),first);
            assertTrue(first.contains(" startedMs=-1 "),first);
            assertFalse(lines.get(1).contains("{watch="),lines.get(1));
            for (var line:lines) {
                assertTrue(line.contains("coalescedWrites=3, terrainWriteDeferrals=5, deferredEncodes=7"),line);
                assertFalse(line.contains("disk={hits="),line);
            }

            var deny=PredictionTileManager.class.getDeclaredMethod("deferAdmission",PredictionTileKey.class,Stage.class,Wait.class);
            deny.setAccessible(true);
            for (var reason:List.of(Wait.CPU,Wait.CPU,Wait.DETAIL)) deny.invoke(m,key,Stage.SURFACE,reason);
            var dirty=PredictionTileManager.class.getDeclaredMethod("markDirty",PredictionTileKey.class);
            dirty.setAccessible(true);
            dirty.invoke(m,key);
            // Supply completed worker segments without starting terrain generation.
            var trace=((Map<?,?>)get(m,"watchedTiles")).get(key);
            var start=trace.getClass().getDeclaredMethod("startRegion",boolean.class);
            var segment=trace.getClass().getDeclaredMethod("segment",PredictionFarDecorations.PreviewSegment.class);
            start.setAccessible(true);
            segment.setAccessible(true);
            start.invoke(trace,false);
            segment.invoke(trace,new PredictionFarDecorations.PreviewSegment(65_536,41,0,
                    mock(PredictionFarDecorations.PreviewState.class),null));
            start.invoke(trace,true);
            segment.invoke(trace,new PredictionFarDecorations.PreviewSegment(12_288,77,0,null,ready.get(key).data().voxyTile));
            report.invoke(m,now+2*minute);
            String changed=rings(log).get(2);
            assertTrue(changed.contains("mainWait=CPU dirty=true/1") && !changed.contains(" startedMs=-1 "),changed);
            assertTrue(changed.contains("segments=2 resumes=1 lastRegionInclMergeNs=77/"),changed);
            assertTrue(changed.contains("segmentAreas=65536/12288"),changed);
            config.snowDiagnosticPoints="-22529,6656";
            report.invoke(m,now+3*minute);
            String moved=rings(log).get(3);
            assertTrue(moved.contains("{watch=-45/13/3") && !moved.contains("{watch=-44/13/3"),moved);
            config.farDiagnostics=false;
            report.invoke(m,now+4*minute);
            assertEquals(4,rings(log).size());
            assertTrue(((Map<?,?>)get(m,"watchedTiles")).isEmpty());
        } finally {
            VSSClientConfig.CONFIG=saved;
            deadlines.clear();
            deadlines.putAll(old);
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }

    @Test void lateWatchTimesOnlyTheMissingGridAndReportsOnlyChanges() throws Exception {
        var saved=VSSClientConfig.CONFIG;
        var config=new VSSClientConfig();
        config.farDiagnostics=true;
        config.snowDiagnosticPoints="0,0";
        VSSClientConfig.CONFIG=config;
        try (var m=PredictionTeleportSchedulingTest.manager(null,new java.util.concurrent.atomic.AtomicInteger())) {
            var key=new PredictionTileKey(Level.OVERWORLD,0,0,0);
            var ready=PredictionTeleportSchedulingTest.residents(m);
            ready.put(key,PredictionVoxelCacheTest.tile(key,8,true));
            PredictionTeleportSchedulingTest.keys(m,"desiredKeys").add(key);
            long start=1_000_000L, minute=TimeUnit.MINUTES.toNanos(1);
            PredictionTeleportSchedulingTest.invoke(m,"refreshWatches",start);
            PredictionTeleportSchedulingTest.invoke(m,"watchDemand",key,start);
            String first=summary(m,start+minute);
            assertTrue(first.contains("demandMs=0 ") && first.contains("gridWaitMs={} gridState=- "),first);
            assertTrue(first.contains("terrainPublishedMs=-1 ") && first.contains("publishedMs=-1 "),first);
            assertEquals("",summary(m,start+2*minute));

            ready.remove(key);
            long missing=start+3*minute;
            PredictionTeleportSchedulingTest.invoke(m,"watchDemand",key,missing);
            String waiting=summary(m,missing+minute);
            assertTrue(waiting.contains("demandMs=0 ") && waiting.contains("gridWaitMs={NOT_SELECTED=60000}"),waiting);
            PredictionTeleportSchedulingTest.invoke(m,"watchDemand",key,missing+2*minute);
            assertEquals("",summary(m,missing+2*minute));
            var trace=((Map<?,?>)get(m,"watchedTiles")).get(key);
            PredictionTeleportSchedulingTest.invoke(trace,"published",missing+3*minute);
            String done=summary(m,missing+4*minute);
            assertTrue(done.contains("gridWaitMs={NOT_SELECTED=180000} gridState=- ") &&
                    done.contains("publishedMs=360000 "),done);
            assertEquals("",summary(m,missing+5*minute));
        } finally {
            VSSClientConfig.CONFIG=saved;
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }

    private static String summary(PredictionTileManager m,long now) throws Exception {
        return (String)PredictionTeleportSchedulingTest.invoke(m,"watchedSummary",now);
    }
}
