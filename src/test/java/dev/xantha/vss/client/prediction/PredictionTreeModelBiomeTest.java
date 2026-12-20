package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class PredictionTreeModelBiomeTest {
    @BeforeAll static void bootstrap() { PredictionVegetationTest.bootstrap(); }
    @AfterAll static void restoreTags() { PredictionVegetationTest.restoreTags(); }

    @Test void spruceStampUsesPlantingBiomeAndReusesOnlyMatchingModels() {
        var lookup = VanillaRegistries.createLookup();
        var biomes = lookup.lookupOrThrow(Registries.BIOME);
        var taiga = biomes.getOrThrow(Biomes.TAIGA);
        var snowy = biomes.getOrThrow(Biomes.SNOWY_TAIGA);
        var plains = biomes.getOrThrow(Biomes.PLAINS);
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains),
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD));
        var spruce = new PlacedFeature(lookup.lookupOrThrow(Registries.CONFIGURED_FEATURE).getOrThrow(
                ResourceKey.create(Registries.CONFIGURED_FEATURE, ResourceLocation.withDefaultNamespace("spruce"))),
                List.of());
        var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), 42,
                -64, 384, "noise", "minecraft:overworld", 1);
        var models = new PredictionTreeModels(RegistryAccess.EMPTY, generator);
        var observed = new ArrayList<Holder<Biome>>();
        // Probe the same LevelReader call as a biome-aware placement hook, then run the real spruce.
        try (var placement = Mockito.mockStatic(PredictionConfiguredFeaturePlacement.class, invocation -> {
            if (invocation.getArguments().length == 5) {
                FeatureStampLevel stamp = invocation.getArgument(1);
                BlockPos origin = invocation.getArgument(4);
                assertFalse(stamp instanceof PredictionDecorationLevel, "model fell back to exact placement");
                var biome = stamp.getBiome(origin);
                assertSame(biome, stamp.getBiomeManager().getBiome(origin.above(4)));
                assertSame(biome, stamp.getUncachedNoiseBiome(0, 16, 0));
                assertEquals(profile.dimension(), stamp.predictionDimension());
                observed.add(biome);
            }
            return invocation.callRealMethod();
        })) {
            var pos = new BlockPos(136, 85, 8);
            for (var site : List.of(taiga, snowy, taiga)) {
                var terrain = new ClientTerrainSampler(42, profile) {
                    @Override public ClientColumnSample sampleSurface(int x, int z) {
                        return PredictionVoxelFixtures.sample(85);
                    }
                    @Override Holder<Biome> noiseBiome(int x, int y, int z) { return x > 20 ? site : plains; }
                };
                var level = new PredictionDecorationLevel(terrain, terrain, RegistryAccess.EMPTY, 8, 0);
                models.place(spruce, level, RandomSource.create(1), pos);
                assertTrue(level.getBlockState(pos).is(Blocks.SPRUCE_LOG), models.diagnostics());
            }
        }
        assertEquals(List.of(taiga, snowy), observed);
        assertTrue(models.diagnostics().contains("built=2,hits=1,fallback=0,placed=3"), models.diagnostics());

        for (int i = 0; i < 2; i++) {
            var plain = new FeatureStampLevel(42, RegistryAccess.EMPTY, Blocks.GRASS_BLOCK.defaultBlockState());
            models.place(spruce, plain, RandomSource.create(1), new BlockPos(136, 64, 8));
        }
        assertTrue(models.diagnostics().contains("built=3,hits=2,fallback=0,placed=5"), models.diagnostics());
    }
}
