package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.*;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class PredictionFeatureEvidenceTest {
    @Test void neighbourSelectorReportsFailureAndDistinctRollbackWithoutChangingDraws() {
        TerrainPredictionFixtures.bootstrap();
        var draws = new ArrayList<Integer>();
        var branch = new Feature<NoneFeatureConfiguration>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> context) {
                draws.add(context.random().nextInt());
                var pos = context.origin();
                context.level().getBlockState(pos.below());
                if (draws.size() == 2) throw new PredictionDecorationLevel.LocalPlacementFailure("second site failed");
                context.level().setBlock(pos, Blocks.OAK_LOG.defaultBlockState(), 2);
                context.level().setBlock(pos, Blocks.SPRUCE_LOG.defaultBlockState(), 2);
                return true;
            }
        };
        var registry = new MappedRegistry<ConfiguredFeature<?, ?>>(Registries.CONFIGURED_FEATURE, Lifecycle.stable());
        var named = registry.register(ResourceKey.create(Registries.CONFIGURED_FEATURE, ResourceLocation.parse("test:pine")),
                new ConfiguredFeature<>(branch, NoneFeatureConfiguration.INSTANCE), RegistrationInfo.BUILT_IN);
        registry.freeze();
        var selected = new PlacedFeature(named, List.of());
        var access = TerrainPredictionFixtures.access();
        var spruce = new PlacedFeature(access.registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(
                ResourceKey.create(Registries.CONFIGURED_FEATURE, ResourceLocation.withDefaultNamespace("spruce"))), List.of());
        var selector = new RandomFeatureConfiguration(List.of(new WeightedPlacedFeature(Holder.direct(selected), 1)),
                Holder.direct(spruce));
        var root = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.RANDOM_SELECTOR, selector)),
                List.of(CountPlacement.of(2), HeightmapPlacement.onHeightmap(Heightmap.Types.WORLD_SURFACE_WG), BiomeFilter.biome()));
        var settings = new BiomeGenerationSettings.PlainBuilder();
        settings.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(root));
        var biome = new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.23F).downfall(.8F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(settings.build()).build();
        var source = new FixedBiomeSource(Holder.direct(biome));
        var noise = TerrainPredictionFixtures.noise().generatorSettings();
        var generator = new NoiseBasedChunkGenerator(source, noise);
        var state = RandomState.create(noise.value(), access.lookupOrThrow(Registries.NOISE), 42);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 1);
        var sampler = new ClientTerrainSampler(42, profile) {
            @Override public ClientColumnSample sampleSurface(int x, int z) { return PredictionVoxelFixtures.sample(145); }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return state; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override RegistryAccess decorationAccess() { return RegistryAccess.EMPTY; }
        };
        var config = VSSClientConfig.CONFIG;
        String saved = config.snowDiagnosticPoints;
        var warnings = new ArrayList<String>();
        try (var log = Mockito.mockStatic(VSSLogger.class)) {
            log.when(() -> VSSLogger.warn(Mockito.anyString())).thenAnswer(call -> {
                String message = call.getArgument(0);
                if (message.startsWith("VSS snow feature ")) warnings.add(message);
                return null;
            });
            config.snowDiagnosticPoints = "";
            assertTrue(new PredictionVegetation(sampler).chunk(-1381, 419).isEmpty());
            assertEquals(2, draws.size());
            var expected = List.copyOf(draws);
            draws.clear();
            assertTrue(warnings.isEmpty());
            config.snowDiagnosticPoints = "-22085,6703";
            assertNotNull(PredictionSnowDiagnostics.featureSource(-1381, 418));
            assertNull(PredictionSnowDiagnostics.featureSource(-1381, 420));
            assertTrue(new PredictionVegetation(sampler).chunk(-1381, 419).isEmpty());
            assertEquals(expected, draws);
            assertEquals(3, warnings.size(), warnings.toString());
            String first = warnings.getFirst();
            assertTrue(first.contains("sourceChunk=-1381,419 targets=-22085,6703") && first.contains(" index=0 ")
                    && first.contains("candidate=1 pos=-22096,145,6704 species=test:pine soil=Block{minecraft:grass_block}")
                    && first.contains("result=exact-placed"), first);
            assertTrue(warnings.get(1).contains("candidate=2 ") && warnings.get(1).contains("result=interrupted"));
            String summary = warnings.getLast();
            assertTrue(summary.contains("candidates=2 success=false writes=2 distinct=1 rolledBack=1")
                    && summary.contains("second site failed"), summary);
        } finally {
            config.snowDiagnosticPoints = saved;
        }
    }
}
