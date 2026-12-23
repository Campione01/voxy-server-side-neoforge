package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.JsonObject;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class TerraBlenderCacheRestoreTest {
    @TempDir Path directory;
    private boolean remember;
    private List<PredictionTerrainBackend> previous;

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    @BeforeEach void setup() {
        remember = VSSClientConfig.CONFIG.rememberTerrain;
        VSSClientConfig.CONFIG.rememberTerrain = true;
        previous = PredictionTerrainBackends.snapshot();
        PredictionTerrainBackends.register(new TerraBlenderBackend());
    }

    @AfterEach void cleanup() throws Exception {
        VSSClientConfig.CONFIG.rememberTerrain = remember;
        PredictionTerrainBackends.unregister("terrablender");
        previous.forEach(PredictionTerrainBackends::register);
        PredictionResources.awaitRetired();
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    @Test void routedCachePromotesWithoutLosingArtifacts() throws Exception {
        var payload = TerraBlenderRequiredRoutingTest.routedProfile();
        var storage = new PredictionCacheStorage(directory, null);
        var key = new PredictionTileKey(Level.OVERWORLD, -1, -1, 1);
        var stages = new ArrayList<String>();
        var manager = new AtomicReference<PredictionTileManager>();
        var full = new AtomicReference<ClientTerrainSampler>();
        try (var session = ClientWorldgenProfileDecoder.prepare(payload, TerrainPredictionFixtures.access(), () -> true)) {
            session.decode(Level.OVERWORLD, () -> true, (dimension, sampler) -> full.set(sampler));
            var original = full.getAndSet(null);
            assertEquals("terrablender", original.terrainBackendOverride());
            try (original; var disk = storage.open(original);
                 var lease = disk.lease(PredictionDiskCache.Key.voxels(-1, -1, 1))) {
                int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION
                        | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
                assertTrue(disk.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(key, 64, true),
                        settings, PredictionVoxelCache.identity(original)).get(10, TimeUnit.SECONDS));
            }
            try (var warm = new PredictionCacheSampler.Warmup(storage, -1, -1)) {
                session.decode(Level.OVERWORLD, () -> true, (dimension, sampler) -> {
                    full.set(sampler);
                    stages.add("full");
                }, (dimension, sampler) -> {
                    stages.add("cache");
                    var disk = assertInstanceOf(PredictionCacheSampler.class, sampler).takePrepared();
                    assertNotNull(disk);
                    var budget = new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0,
                            () -> Long.MAX_VALUE, System::nanoTime, 1);
                    var m = new PredictionTileManager(dimension, sampler, budget, disk,
                            new PredictionCpuBudget(() -> 8, System::nanoTime));
                    manager.set(m);
                    disk.flush();
                    assertEquals(64, disk.cachedTerrainAxis(PredictionDiskCache.Key.terrain(-1, -1, 1)));
                    try {
                        PredictionCacheStartupTest.setup(m, key);
                        PredictionCacheStartupTest.enqueue(m, key, true);
                        PredictionCacheStartupTest.await(m);
                    } catch (Exception failure) { throw new AssertionError(failure); }
                });
            }
            assertEquals(List.of("cache", "full"), stages);
            var m = manager.get();
            var restored = m.readyTiles().iterator().next();
            assertTrue(restored.data().voxyTile.surfaceComplete());
            assertTrue(m.acceptsGeneration(full.get()));
            full.get().bindCacheFingerprint(m.sampler().cacheFingerprint());
            assertTrue(m.enableGeneration(full.getAndSet(null), null));
            assertSame(restored, m.readyTiles().iterator().next());
        } finally {
            if (manager.get() != null) manager.get().close();
            if (full.get() != null) full.get().close();
        }
    }

    @Test void mismatchCannotPublishAnEarlySampler() throws Exception {
        var payload = TerraBlenderRequiredRoutingTest.routedProfile();
        var storage = new PredictionCacheStorage(directory, null);
        var source = org.mockito.Mockito.mock(net.minecraft.world.level.biome.BiomeSource.class);
        org.mockito.Mockito.when(source.possibleBiomes()).thenReturn(java.util.Set.of());
        var profile = payload.dimensions().getFirst();
        var generator = new JsonObject();
        var registries = new JsonObject();
        try (var full = new ClientTerrainSampler(42, profile) {
            @Override net.minecraft.world.level.biome.BiomeSource biomeSourceContext() { return source; }
        }) {
            full.terrainBackendOverride("terrablender");
            PredictionBackendSelection.bind(full, generator, registries);
            try (var disk = storage.open(full)) { assertNotNull(disk); }
            try (var warm = new PredictionCacheSampler.Warmup(storage, 0, 0)) {
                PredictionCacheSampler.Warmup.terraBlender(true);
                PredictionCacheSampler.Warmup.routed(profile, source, new JsonObject(), generator, registries, null);
                full.bindPredictionBackend("terrablender", "different-effective-surface");
                PredictionCacheSampler.Warmup.verified(full, (dimension, draft) -> fail("mismatched cache escaped"));
            }
        }
    }

    @Test void newWorldOnlyPublishesFullSampler() throws Exception {
        var stages = new ArrayList<String>();
        var storage = new PredictionCacheStorage(directory.resolve("fresh"), null);
        try (var warm = new PredictionCacheSampler.Warmup(storage, 0, 0);
             var session = ClientWorldgenProfileDecoder.prepare(TerraBlenderRequiredRoutingTest.routedProfile(),
                     TerrainPredictionFixtures.access(), () -> true)) {
            session.decode(Level.OVERWORLD, () -> true, (dimension, sampler) -> {
                try (sampler) { stages.add(sampler.terrainBackendOverride()); }
            }, (dimension, sampler) -> fail("cold world cannot enter cache startup"));
        }
        assertEquals(List.of("terrablender"), stages);
        assertFalse(Files.exists(storage.base()));
    }
}
