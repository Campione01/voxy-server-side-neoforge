package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSnowCancellationTest {
    private static final class Weather extends ClientTerrainSampler {
        Runnable onFirstRead;
        int reads, requests;
        Holder<Biome> crown;

        Weather() {
            super(42, new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 77));
        }

        @Override public ClientColumnSample sample(int x, int z) { return PredictionVoxelFixtures.sample(64); }
        @Override List<String> cacheBiomes() { return List.of("minecraft:snowy_plains"); }
        @Override SamplingScope terrainRequest() {
            requests++;
            return () -> requests--;
        }

        @Override BiomeSource biomeSourceContext() {
            return crown == null ? null : new FixedBiomeSource(crown);
        }

        @Override Holder<Biome> noiseBiome(int x, int y, int z) {
            read();
            return crown;
        }

        @Override boolean snowAt(int index, BlockPos pos) {
            read();
            return true;
        }

        private void read() {
            if (++reads == 1 && onFirstRead != null) onFirstRead.run();
        }
    }

    private final PredictionCpuBudget cpu = PredictionCpuBudget.fixed(1);
    private final PredictionMemoryBudget memory = new PredictionMemoryBudget(
            512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1);
    private VSSClientConfig saved;
    private Weather sampler;
    private PredictionTileManager manager;
    private ThreadPoolExecutor workers;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void setup() throws Exception {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        sampler = new Weather();
        manager = new PredictionTileManager(Level.OVERWORLD, sampler, memory, null, cpu);
        workers = (ThreadPoolExecutor) get(manager, "executor");
    }

    @AfterEach void cleanup() {
        try {
            if (manager != null) manager.close();
        } finally {
            VSSClientConfig.CONFIG = saved;
        }
    }

    private void generate() throws Exception {
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, manager.layout().levelCount() - 1);
        ((Set<PredictionTileKey>) get(manager, "desiredKeys")).add(key);
        ((Set<PredictionTileKey>) get(manager, "terrainLeaves")).add(key);
        set(manager, "terrainTargets", Map.of(key, 32));
        set(manager, "ordinaryTargets", Map.of(key, 32));
        var enqueue = PredictionTileManager.class.getDeclaredMethod("enqueue", PredictionTileKey.class, int.class, int.class);
        enqueue.setAccessible(true);
        enqueue.invoke(manager, key, 0, 0);
    }

    private PredictionTile restore() throws Exception {
        // The stored columns use plains, absent from this sampler's palette.
        // The first climate access is the seeded biome query above the leaves.
        sampler.crown = TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME)
                .getHolderOrThrow(Biomes.SNOWY_PLAINS);
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        var tile = PredictionVoxelCacheTest.tile(key, 8, true);
        ((Set<PredictionTileKey>) get(manager, "desiredKeys")).add(key);
        ((Map<PredictionTileKey, PredictionTile>) get(manager, "ready")).put(key, tile);
        ((Set<PredictionTileKey>) get(manager, "restoredSnow")).add(key);
        var offer = PredictionTileManager.class.getDeclaredMethod("offerRestoredSnow");
        offer.setAccessible(true);
        offer.invoke(manager);
        return tile;
    }

    private void awaitWorker() throws Exception {
        // Drain the submitted job without interrupting it. A close inside the
        // sampler clears pending before the worker's finally block has run.
        workers.shutdown();
        assertTrue(workers.awaitTermination(15, TimeUnit.SECONDS));
        assertEquals(0, manager.pendingCount());
        assertEquals(0, manager.failedTileCount());
        assertEquals(0, sampler.requests);
        assertEquals(0, memory.activeBuildCount());
        assertTrue(cpu.diagnostics().contains("active=0,"), cpu.diagnostics());
        try (var slot = cpu.tryReserve(true)) { assertNotNull(slot, cpu.diagnostics()); }
    }

    private void assertCancelled() throws Exception {
        awaitWorker();
        assertEquals(1, sampler.reads, "another climate read started after invalidation");
        assertEquals(0, manager.builtTileCount());
        assertFalse(manager.hasReadyTiles());
        assertEquals(0, memory.usedBytes());
    }

    @Test void closeDuringGroundWeatherStopsPublicationAndReleasesTheBuild() throws Exception {
        sampler.onFirstRead = manager::close;
        generate();
        assertCancelled();
    }

    @Test void changedRevisionWithoutInterruptAlsoStopsGroundWeather() throws Exception {
        var revision = (AtomicLong) get(manager, "meshRevision");
        sampler.onFirstRead = revision::incrementAndGet;
        generate();
        assertCancelled();
    }

    @Test void closeInsideRestoredBiomeLookupSkipsEvenTheSameCellsSnowRead() throws Exception {
        sampler.onFirstRead = manager::close;
        var tile = restore();
        assertCancelled();
        assertSame(tile.data().voxyTile, tile.data().displayTerrain());
    }

    @Test void liveWeatherAddsExactlyOneLayerAndLeavesRawColumnsUntouched() throws Exception {
        generate();
        awaitWorker();
        assertEquals(1, manager.builtTileCount());
        var tile = manager.readyTiles().iterator().next();
        assertEquals(tile.cellAxis() * tile.cellAxis(), sampler.reads);
        var snow = new PredictionVoxySource.Run(64, 65, Blocks.SNOW.defaultBlockState());
        for (var column : tile.data().displayTerrain().columns()) assertEquals(snow, column.runs().getLast());
        for (var column : tile.data().voxyTile.columns()) assertEquals(64, column.runs().getLast().top());
    }

    @Test void restoredWeatherKeepsTheExactCrownFootprint() throws Exception {
        var tile = restore();
        awaitWorker();
        assertEquals(2 * 6 * 6, sampler.reads);
        var raw = tile.data().voxyTile.features();
        var shown = tile.data().displayTerrain().features();
        assertEquals(2, raw.size());
        assertEquals(raw, shown.subList(0, raw.size()));
        assertEquals(raw.size() + 6, shown.size());
        for (int i = 0; i < 6; i++)
            assertEquals(new PredictionVoxySource.Box(10, 76, 10 + i, 16, 77, 11 + i, Blocks.SNOW.defaultBlockState()),
                    shown.get(raw.size() + i));
    }
}
