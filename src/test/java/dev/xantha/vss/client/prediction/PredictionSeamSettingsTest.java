package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSeamSettingsTest {
    private VSSClientConfig saved;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void defaults() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
    }
    @AfterEach void cleanup() throws Exception {
        VSSClientConfig.CONFIG = saved;
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    private static PredictionTileManager manager() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 123);
        var m = new PredictionTileManager(Level.OVERWORLD, new ClientTerrainSampler(42, profile),
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), null);
        set(m, "unifiedVoxy", true);
        return m;
    }

    @Test void serverCapMovesSeamWithoutChangingClientPreference() throws Exception {
        // Use the real Options cap calculation without constructing a client or opening options.txt.
        var options = mock(Options.class, CALLS_REAL_METHODS);
        OptionInstance<Integer> distance = mock(OptionInstance.class);
        when(distance.get()).thenReturn(24);
        set(options, "renderDistance", distance);
        options.setServerRenderDistance(10);
        try (var m = manager()) {
            m.tick(8, 80, 8, 1000, null, ClientPredictionState.vanillaRadiusBlocks(options));
            assertEquals(160, ((PredictionTileManager.SeamPosition) get(m, "seamPosition")).radius());
            var candidates = (List<PredictionTileKey>)get(m, "seamCandidates");
            assertTrue(candidates.contains(new PredictionTileKey(Level.OVERWORLD, 0, 2, 0)));
            assertFalse(candidates.contains(new PredictionTileKey(Level.OVERWORLD, 0, 6, 0)));
            assertEquals(24, options.renderDistance().get());
            options.setServerRenderDistance(0);
            m.tick(8, 80, 8, 1000, null, ClientPredictionState.vanillaRadiusBlocks(options));
            assertEquals(384, ((PredictionTileManager.SeamPosition) get(m, "seamPosition")).radius());
            assertTrue(((List<?>)get(m, "seamCandidates")).contains(new PredictionTileKey(Level.OVERWORLD, 0, 6, 0)));
        }
    }

    private static Map<Object, Long> deadlines(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<Object, Long>)field.get(null);
    }

    @Test void bothProgressWarningsRequireFarDiagnosticsAndStayRateLimited() throws Exception {
        assertFalse(VSSClientConfig.CONFIG.farDiagnostics);
        boolean debug = VSSClientConfig.CONFIG.debugLogging;
        var report = PredictionTileManager.class.getDeclaredMethod("reportScheduling", long.class);
        report.setAccessible(true);
        var seam = deadlines(PredictionTileManager.class, "SEAM_REPORT_TIMES");
        var rings = deadlines(FarRings.class, "deadlines");
        var oldSeam = new HashMap<>(seam);
        var oldRings = new HashMap<>(rings);
        try (var m = manager()) {
            seam.clear();
            rings.clear();
            var tile = PredictionVoxelFixtures.tile(0, 2, 0, m.layout());
            ((Map<PredictionTileKey, PredictionTile>)get(m, "ready")).put(tile.key(), tile);
            set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
            set(m, "seamCandidates", List.of(tile.key()));
            set(m, "surfaceDesired", Set.of(tile.key()));
            set(m, "seamPosition", new PredictionTileManager.SeamPosition(0, 0, 160));
            try (var render = mockStatic(RenderSystem.class); var log = mockStatic(VSSLogger.class)) {
                render.when(RenderSystem::isOnRenderThread).thenReturn(true);
                report.invoke(m, 1L);
                // General debug logging no longer enables the two summaries.
                VSSClientConfig.CONFIG.debugLogging = true;
                report.invoke(m, 1L);
                log.verifyNoInteractions();
                assertTrue(seam.isEmpty() && rings.isEmpty());
                VSSClientConfig.CONFIG.debugLogging = false;
                VSSClientConfig.CONFIG.farDiagnostics = true;
                report.invoke(m, 2L);
                report.invoke(m, 3L);
                log.verify(() -> VSSLogger.warn(startsWith("VSS seam scheduling: dimension=minecraft:overworld, radius=160,")));
                log.verify(() -> VSSLogger.warn(startsWith("VSS far rings: dimension=minecraft:overworld,")));
                VSSClientConfig.CONFIG.farDiagnostics = false;
                report.invoke(m, 61_000_000_000L);
                log.verifyNoMoreInteractions();
            }
        } finally {
            VSSClientConfig.CONFIG.debugLogging = debug;
            VSSClientConfig.CONFIG.farDiagnostics = false;
            seam.clear();
            seam.putAll(oldSeam);
            rings.clear();
            rings.putAll(oldRings);
        }
    }
}
