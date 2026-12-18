package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** A chunk whose biomes have no freeze feature has a complete weather result: there is nothing to freeze. */
class PredictionWeatherResolvedTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll static void bootstrap() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        lookup = VanillaRegistries.createLookup();
    }

    @AfterEach void awaitCacheClose() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test void aFrozenChunkIsUsableFromTheCacheOnlyLane(@TempDir Path directory) throws Exception {
        for (var catalog : new String[]{null, "a".repeat(64)}) {
            var restored = restoredFromCache(sampler(true), directory.resolve("frozen" + (catalog != null)), catalog);
            assertTrue(restored.complete());
            assertTrue(restored.tile().weatherVerified(8, 8), "the freeze pass proves where snow is absent");
        }
    }

    @Test void aChunkWithoutAnApplicableFreezeIsUsableFromTheCacheOnlyLane(@TempDir Path directory) throws Exception {
        // Plain and template-identity records store the resolved outcome under different versions.
        for (var catalog : new String[]{null, "a".repeat(64)}) {
            var restored = restoredFromCache(sampler(false), directory.resolve("bare" + (catalog != null)), catalog);
            assertTrue(restored.complete(), "the cache-only lane rejects a chunk that had nothing to freeze");
            assertFalse(restored.tile().weatherVerified(8, 8), "no freeze ran, so nothing proves snow absent");
        }
    }

    @Test void anOlderUncheckedRecordIsResolvedOnceAndThenServesTheCacheOnlyLane(@TempDir Path directory) throws Exception {
        var sampler = sampler(false);
        try (var disk = new PredictionDiskCache(directory, 42)) {
            int settings = (int) get(new PredictionVegetation(sampler, disk, false), "settings");
            for (int cz = -1; cz <= 1; cz++) for (int cx = -1; cx <= 1; cx++)
                try (var lease = disk.lease(PredictionDiskCache.Key.surface(cx, cz, settings))) {
                    assertTrue(disk.writeSurface(lease, Map.of(), false));
                }
            var generation = new PredictionVegetation(sampler, disk, false);
            for (int cz = -1; cz <= 1; cz++) for (int cx = -1; cx <= 1; cx++) generation.chunk(cx, cz);
            disk.flush();
            var restored = new PredictionVegetation(sampler, disk, false)
                    .restoreForRendering(0, 0, 16, 1, true, ignored -> false, () -> true);
            assertTrue(restored.complete(), "the weather replay found nothing to freeze and must record that");
            assertFalse(restored.tile().weatherVerified(8, 8));
        }
    }

    private static PredictionVegetation.CachedTile restoredFromCache(ClientTerrainSampler sampler, Path directory, String catalog)
            throws Exception {
        try (var disk = new PredictionDiskCache(directory, 42, null, catalog)) {
            var source = new PredictionVegetation(sampler, disk, false);
            assertNotEquals(0, (int) get(source, "settings") & 1 << 22, "another biome of the dimension freezes");
            for (int cz = -1; cz <= 1; cz++) for (int cx = -1; cx <= 1; cx++) source.chunk(cx, cz);
            disk.flush();
            return new PredictionVegetation(sampler, disk, false)
                    .restoreForRendering(0, 0, 16, 1, true, ignored -> false, () -> true);
        }
    }

    private static Biome biome(boolean freezes) {
        var generation = new BiomeGenerationSettings.PlainBuilder();
        if (freezes) generation.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION, Holder.direct(new PlacedFeature(
                Holder.direct(new ConfiguredFeature<>(Feature.FREEZE_TOP_LAYER, NoneFeatureConfiguration.INSTANCE)), List.of())));
        return new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8F).downfall(.5F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation.build()).build();
    }

    /** The chunks near the origin are all in one biome; the dimension has both. */
    private static ClientTerrainSampler sampler(boolean originFreezes) {
        var origin = Holder.direct(biome(originFreezes));
        var far = Holder.direct(biome(!originFreezes));
        var source = new BiomeSource() {
            @Override protected com.mojang.serialization.MapCodec<? extends BiomeSource> codec() { throw new UnsupportedOperationException(); }
            @Override protected java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() { return java.util.stream.Stream.of(origin, far); }
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) { return x > 1024 ? far : origin; }
        };
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var random = RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 42);
        var preview = lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        return new ClientTerrainSampler(42, PredictionDecorationQueryTest.PROFILE) {
            @Override public ClientColumnSample sampleSurface(int x, int z) { return PredictionVoxelFixtures.sample(64); }
            @Override List<String> cacheBiomes() { return List.of("minecraft:plains"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return preview; }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override RegistryAccess decorationAccess() { return RegistryAccess.EMPTY; }
        };
    }
}
