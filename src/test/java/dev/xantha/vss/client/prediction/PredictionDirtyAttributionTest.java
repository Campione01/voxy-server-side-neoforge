package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import dev.xantha.vss.client.prediction.PredictionDispatch.Wait;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionDirtyAttributionTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test @SuppressWarnings("unchecked")
    void separatesOldestActiveFromPrunedIntervalAndExplainsLostPreview() throws Exception {
        var original = VSSClientConfig.CONFIG;
        var config = new VSSClientConfig();
        config.snowDiagnosticPoints = "";
        config.farDiagnostics = true;
        VSSClientConfig.CONFIG = config;
        try (var m = manager(null, new AtomicInteger())) {
            set(m, "layout", VssLodLayout.of(8192, 6, true, false));
            var oldest = key(-4, 3);
            var parent = key(-2, 4);
            var ended = key(1, 3);
            var younger = key(2, 3);
            for (var k : java.util.List.of(oldest, parent, ended, younger))
                residents(m).put(k, tile(m.layout(), k, 8));
            keys(m, "desiredKeys").add(oldest);
            set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
            set(m, "viewBands", Map.of(oldest, PredictionWorkView.VISIBLE, ended, PredictionWorkView.BUFFER));

            // A parked region is discarded exactly once, even across repeated invalidations.
            var state = mock(PredictionFarDecorations.PreviewState.class);
            var type = Class.forName(PredictionTileManager.class.getName() + "$ParkedPreview");
            var ctor = type.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            var charge = ((PredictionMemoryBudget) get(m, "memoryBudget")).tryReserve(256);
            assertNotNull(charge);
            var version = new PredictionFarDecorations.PreviewVersion(1, 1, 1, 1);
            ((Map<Object,Object>) get(m, "parkedPreviews")).put(oldest,
                    ctor.newInstance(null, version, state, null, charge, 256L));
            set(m, "parkedPreviewBytes", 256L);
            invoke(m, "markDirty", oldest, "capture-arrival");
            invoke(m, "deferAdmission", oldest, Stage.TERRAIN, Wait.CPU);
            invoke(m, "markDirty", younger, "child-refresh");
            invoke(m, "markDirty", oldest, "structure");
            invoke(m, "deferAdmission", oldest, Stage.TERRAIN, Wait.VIEW);
            invoke(m, "markDirty", ended, "capture-placement");
            invoke(m, "deferAdmission", ended, Stage.SURFACE, Wait.MEMORY);
            residents(m).remove(ended);
            invoke(m, "pruneCaptureEpochs");
            verify(state).discard();

            var counts = get(m, "schedulingCounts");
            long now = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            var line = (String) invoke(counts, "drain", null, now);
            assertTrue(line.contains("oldestActive={-4/0/3 ageMs="), line);
            assertTrue(line.contains("first=capture-arrival view=visible demand=true step=64 ancestor=-2/0/4 lastRefusal=TERRAIN/VIEW"), line);
            assertTrue(line.contains("longestEnded={1/0/3 ageMs="), line);
            assertTrue(line.contains("first=capture-placement view=buffer demand=false step=64 ancestor=none lastRefusal=SURFACE/MEMORY end=orphan"), line);
            assertTrue(line.contains("previewDiscardReasons={capture-arrival=1}"), line);
            var next = (String) invoke(counts, "drain", null, now + TimeUnit.MINUTES.toNanos(1));
            assertTrue(next.contains("oldestActive={-4/0/3 ageMs="), next);
            assertTrue(next.contains("longestEnded={none}, previewDiscardReasons={}"), next);
            config.farDiagnostics = false;
            invoke(m, "reportScheduling", now);
            assertNull(get(m, "schedulingCounts"));
        } finally {
            VSSClientConfig.CONFIG = original;
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }
}
