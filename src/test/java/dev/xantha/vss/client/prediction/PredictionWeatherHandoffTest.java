package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PredictionWeatherHandoffTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll static void bootstrap() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        lookup = VanillaRegistries.createLookup();
    }

    @AfterEach void awaitCacheClose() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test void previewSurvivesFailedPlacementUntilWeatherTakesOver() {
        var sampler = sampler(-0.5F, true);
        var terrain = terrain();
        var samples = samples();
        samples[0] = PredictionSurfaceRefinement.basic(samples[0]);
        assertTrue(hasSnow(PredictionSnowCover.preview(terrain, samples, sampler), 0));
        samples[0] = PredictionVoxelFixtures.sample(64);
        var failed = new PredictionVegetation(sampler, null, false);
        failed.chunk(0, 0);
        assertEquals(1L, failed.performanceSnapshot().get("failedFeatures"));
        var plants = failed.cachedDisplayForRendering(0, 0, 32, 1, ignored -> false);
        var completed = terrain.withVegetation(plants, null, true);
        assertTrue(completed.surfaceComplete());
        var unverified = PredictionSnowCover.withWeather(samples, completed, plants, null);
        assertTrue(hasSnow(PredictionSnowCover.preview(completed, unverified, sampler), 0));
        assertFalse(hasSnow(completed, 0), "the display preview must not change raw terrain");

        var cold = sampler(-0.5F, false);
        var recovered = new PredictionVegetation(cold, null, false);
        assertTrue(recovered.chunk(0, 0).get(new BlockPos(0, 64, 0)).is(Blocks.SNOW));
        var exact = recovered.cachedDisplayForRendering(0, 0, 32, 1, ignored -> false);
        var placed = terrain.withVegetation(exact, null, true);
        var display = PredictionSnowCover.preview(placed, PredictionSnowCover.withWeather(samples, placed, exact, null), cold);
        assertFalse(hasSnow(display, 0), "the feature now owns snow at this position");
        assertTrue(display.features().stream().anyMatch(box -> box.state().is(Blocks.SNOW)));
    }

    @Test void verifiedDryChunkSurvivesPartialRestoreWithoutWhiteningNeighbors(@TempDir Path directory) {
        // The display biome predicts snow. The real feature sees a warm biome and successfully writes nothing.
        var sampler = sampler(0.8F, false);
        try (var disk = new PredictionDiskCache(directory, 42)) {
            var source = new PredictionVegetation(sampler, disk, false);
            assertTrue(source.chunk(0, 0).isEmpty());
            disk.flush();
            var restored = new PredictionVegetation(sampler, disk, false)
                    .restoreForRendering(0, 0, 32, 1, true, ignored -> false, () -> true);
            assertFalse(restored.complete());
            var terrain = terrain();
            var samples = samples();
            var checked = PredictionSnowCover.withWeather(samples, terrain, restored.tile(), null);
            var display = PredictionSnowCover.preview(terrain, checked, sampler);
            assertFalse(hasSnow(display, 0), "a successful dry pass must suppress the cold preview");
            assertFalse(hasSnow(display, 1), "a previously sampled snow layer must also be withdrawn");
            assertFalse(display.columns()[1].runs().getLast().state().getValue(BlockStateProperties.SNOWY));
            assertTrue(hasSnow(terrain, 1));
            assertTrue(hasSnow(display, 2), "the missing neighboring source is still unverified");
            assertSame(terrain.columns()[4], display.columns()[4], "captured terrain remains untouched");
            assertEquals(samples[0], PredictionSnowCover.terrainSample(checked[0]));
            assertSame(samples[4], checked[4], "the mesh halo remains untouched");
        }
    }

    private static boolean hasSnow(Tile tile, int cell) {
        return tile.columns()[cell].runs().stream().anyMatch(run -> run.state().is(Blocks.SNOW));
    }

    private static Tile terrain() {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        var grass = Blocks.GRASS_BLOCK.defaultBlockState();
        var columns = new Column[16];
        Arrays.fill(columns, new Column(List.of(new Run(63, 64, grass)), "minecraft:snowy_plains"));
        columns[1] = new Column(List.of(new Run(63, 64, grass.setValue(BlockStateProperties.SNOWY, true)),
                new Run(64, 65, Blocks.SNOW.defaultBlockState())), "minecraft:snowy_plains");
        return new Tile(key, 0, 0, 32, 4, 8, columns, List.of(), 512, false, 0);
    }

    private static ClientColumnSample[] samples() {
        var samples = new ClientColumnSample[25];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(64));
        samples[1] = sampleWith(ClientColumnSample.FLAG_SNOW);
        samples[5] = sampleWith(ClientColumnSample.FLAG_CAPTURED);
        return samples;
    }

    private static ClientColumnSample sampleWith(int flag) {
        var s = PredictionVoxelFixtures.sample(64);
        return new ClientColumnSample(64, 64, 0, s.topBlockIndex(), 0, 0, 0, 0, 0, s.flags() | flag, 0,
                s.underBlockIndex(), s.deepBlockIndex(), s.surfaceBottom(), s.lowerTop(), s.lowerBottom(), s.spanFloor());
    }

    private static ClientTerrainSampler sampler(float temperature, boolean fail) {
        var freeze = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(
                Feature.FREEZE_TOP_LAYER, NoneFeatureConfiguration.INSTANCE)), List.of());
        var generation = new BiomeGenerationSettings.PlainBuilder();
        generation.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION, Holder.direct(freeze));
        var biome = new Biome.BiomeBuilder().hasPrecipitation(true).temperature(temperature).downfall(.5F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation.build()).build();
        var source = new FixedBiomeSource(Holder.direct(biome));
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var random = RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 42);
        var preview = lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.SNOWY_PLAINS);
        return new ClientTerrainSampler(42, PredictionDecorationQueryTest.PROFILE) {
            @Override public ClientColumnSample sampleSurface(int x, int z) {
                if (fail && x == 7 && z == 0) throw new PredictionDecorationLevel.LocalPlacementFailure("failed weather");
                return PredictionVoxelFixtures.sample(64);
            }
            @Override List<String> cacheBiomes() { return List.of("minecraft:snowy_plains"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return preview; }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override RegistryAccess decorationAccess() { return RegistryAccess.EMPTY; }
        };
    }
}
