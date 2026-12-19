package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@SuppressWarnings("unchecked")
class PredictionFarDiagnosticsTest {
    private VSSClientConfig saved;
    @TempDir Path directory;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void defaults() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
    }
    @AfterEach void cleanup() throws Exception {
        VSSClientConfig.CONFIG = saved;
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    private static Map<Object, Long> deadlines(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<Object, Long>) field.get(null);
    }

    @Test void bothLinesCarryTheMemoryBudgetAndTheFarRingsCarryV13Writes() throws Exception {
        var seam = deadlines(PredictionTileManager.class, "SEAM_REPORT_TIMES");
        var rings = deadlines(FarRings.class, "deadlines");
        var oldSeam = new HashMap<>(seam);
        var oldRings = new HashMap<>(rings);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 123);
        try (var disk = new PredictionDiskCache(directory, 77);
             var m = new PredictionTileManager(Level.OVERWORLD, new ClientTerrainSampler(42, profile),
                     new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk)) {
            seam.clear();
            rings.clear();
            set(m, "unifiedVoxy", true);
            set(m, "generationReady", true);
            var key = new PredictionTileKey(Level.OVERWORLD, 0, 2, 0);
            var exact = PredictionVoxelCacheTest.tile(key, 8, true);
            var other = PredictionVoxelCacheTest.tile(new PredictionTileKey(Level.OVERWORLD, 1, 2, 0), 8, false);
            var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
            ready.put(exact.key(), exact);
            ready.put(other.key(), other);
            set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
            set(m, "seamCandidates", List.of(key));
            set(m, "surfaceDesired", Set.of(key));
            set(m, "seamPosition", new PredictionTileManager.SeamPosition(0, 0, 160));
            VSSClientConfig.CONFIG.farDiagnostics = true;
            var persist = PredictionTileManager.class.getDeclaredMethod("persistVoxels", PredictionTile.class,
                    long.class, long.class, int.class, byte[].class);
            persist.setAccessible(true);
            long revision = ((AtomicLong) get(m, "meshRevision")).get();
            for (var tile : List.of(exact, exact, other)) persist.invoke(m, tile, revision, 0L, 3, new byte[32]);
            var report = PredictionTileManager.class.getDeclaredMethod("reportScheduling", long.class);
            report.setAccessible(true);
            try (var render = mockStatic(RenderSystem.class); var log = mockStatic(VSSLogger.class)) {
                render.when(RenderSystem::isOnRenderThread).thenReturn(true);
                report.invoke(m, 2L);
                report.invoke(m, 3L);
                var lines = ArgumentCaptor.forClass(String.class);
                log.verify(() -> VSSLogger.warn(lines.capture()), times(2));
                String seamLine = lines.getAllValues().stream().filter(l -> l.startsWith("VSS seam scheduling")).findFirst().orElseThrow();
                String ringLine = lines.getAllValues().stream().filter(l -> l.startsWith("VSS far rings")).findFirst().orElseThrow();
                for (var line : List.of(seamLine, ringLine)) {
                    assertTrue(line.contains(", availableMiB="), line);
                    assertTrue(line.contains(", requiredMiB=192/192/192, reservedMiB=0, builders=0/1, memoryPaused=false"), line);
                }
                assertTrue(ringLine.contains(", v13Writes(exactOpen/preview/previewDone/exactDone)=1/0/0/2, v13Tiles=2, v13MaxPerTile=2"), ringLine);
            }
        } finally {
            seam.clear();
            seam.putAll(oldSeam);
            rings.clear();
            rings.putAll(oldRings);
        }
    }
}
