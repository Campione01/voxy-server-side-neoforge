package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * Features of the game as VSS predicts them under ReTerraForged's own feature mixins and VSS's shipped adaptation of them, with
 * -PvssReTerraForgedJar.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfFeaturePlacementTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void onlyTheReleaseWithHooksHasItsFeaturesAdapted() throws Exception {
        for (String feature : RtfPreviewNoiseTest.HOOKED_FEATURES) {
            var node = new ClassNode();
            new ClassReader(RtfPreviewNoiseTest.MIXED.get(RtfPreviewNoiseTest.LEVELGEN + "feature." + feature)).accept(node, 0);
            var calls = new TreeSet<String>();
            for (var method : node.methods) for (var instruction : method.instructions)
                if (instruction instanceof MethodInsnNode call && (call.name.equals("positionState") || call.name.equals("getLevel"))) calls.add(call.name);
            assertEquals(RtfFluvialColumnsTest.realistic() ? Set.of("positionState") : Set.of(), calls, feature);
        }
    }

    @Test void aForestGrowsNearAndFar() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "forest", false); }

    @Test void riversAndLakesRefuseWhatRtfRefuses() throws Exception {
        Assumptions.assumeTrue(RtfFluvialColumnsTest.realistic(), "this release has no REALISTIC hydrology");
        RtfPreviewNoiseTest.inGame(Scene.class, "banks", false);
    }

    static final class Scene {
        private static final long SEED = 918273645123L;
        private static final int SEA = 63, MIN_Y = -64, HEIGHT = 384, GROUND = 85;
        private static final int X0 = RtfFluvialColumnsTest.Scene.X0, Z0 = RtfFluvialColumnsTest.Scene.Z0;

        /** One chunk of a birch and oak forest on level grass over the state RTF bound, then the templates of every distant tree. */
        static void forest() throws Exception {
            TerrainPredictionFixtures.bootstrap();
            FarVanillaTags.bootstrap();
            var loader = Scene.class.getClassLoader();
            Object preset = loader.loadClass("raccoonman.reterraforged.data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
            var rtf = LegacyRtfRuntimeTest.snapshot(loader, preset);
            var vanilla = TerrainPredictionFixtures.access();
            var base = TerrainPredictionFixtures.noise().generatorSettings().value();
            var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(), LegacyRtfRuntimeTest.markedRouter(loader),
                    base.surfaceRule(), base.spawnTarget(), SEA, base.disableMobGeneration(), base.isAquifersEnabled(), base.oreVeinsEnabled(),
                    base.useLegacyRandomSource());
            var state = FreeTerraForgedCompat.create(true, true, rtf, "reterraforged", settings, true,
                    () -> RandomState.create(settings, vanilla.lookupOrThrow(Registries.NOISE), SEED));
            assertNotNull(Class.forName(LegacyRtfRuntime.STATE).getMethod("generatorContext").invoke(state));
            var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(vanilla.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.FOREST)),
                    Holder.direct(settings));
            var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), MIN_Y, HEIGHT, "noise", "minecraft:overworld", SEED);
            var sampler = new ClientTerrainSampler(SEED, profile, generator, state, LevelHeightAccessor.create(MIN_Y, HEIGHT), SEA, null, vanilla) {
                @Override public ClientColumnSample sampleSurface(int x, int z) { return PredictionVoxelFixtures.sample(GROUND); }
            };

            var vegetation = new PredictionVegetation(sampler);
            assertTrue(vegetation.chunk(0, 0).entrySet().stream().anyMatch(e -> e.getKey().getY() == GROUND && e.getValue().is(BlockTags.LOGS)),
                    vegetation::diagnostics);
            assertEquals(0, vegetation.performanceSnapshot().get("unsupportedFeatures"), vegetation::diagnostics);

            var models = new PredictionTreeModels(vanilla, generator);
            var level = new PredictionDecorationLevel(sampler, sampler, vanilla, 0, 0);
            models.place(new PlacedFeature(Holder.direct(feature("oak")), List.of()), level, RandomSource.create(1), new BlockPos(8, GROUND, 8));
            assertTrue(level.getBlockState(new BlockPos(8, GROUND, 8)).is(BlockTags.LOGS), models::diagnostics);
            assertTrue(models.diagnostics().contains("built=1,hits=0,fallback=0,placed=1"), models::diagnostics);

            var far = new PredictionFarDecoration(sampler, false, 4);
            far.initialize(() -> true);
            var templates = new TreeMap<String, Integer>();
            far.templates.forEach((feature, shapes) -> {
                if (feature.config() instanceof TreeConfiguration) templates.put(features().getKey(feature).getPath(), shapes.size());
            });
            assertEquals(Map.of("birch_bees_0002", 3, "fancy_oak_bees_0002", 3, "oak_bees_0002", 3), templates);
        }

        private static Registry<ConfiguredFeature<?, ?>> features() {
            return TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE);
        }

        private static ConfiguredFeature<?, ?> feature(String name) {
            return features().getOptional(ResourceLocation.withDefaultNamespace(name)).orElseThrow();
        }

        private interface Planting { void at(ConfiguredFeature<?, ?> feature, PredictionDecorationLevel level, BlockPos pos); }

        /** Around the creek (row 3), the river (rows 8 to 12) and the lake (rows 14 to 40) of RtfFluvialColumnsTest. */
        static void banks() throws Exception {
            var world = RtfFluvialColumnsTest.Scene.open();
            FarVanillaTags.bootstrap();
            // Tall seagrass asks for this tag; the block tags above do not include it.
            BuiltInRegistries.FLUID.bindTags(Map.of(FluidTags.WATER, List.of(
                    BuiltInRegistries.FLUID.wrapAsHolder(Fluids.WATER), BuiltInRegistries.FLUID.wrapAsHolder(Fluids.FLOWING_WATER))));
            var sampler = world.samplers().get();
            var generator = sampler.generatorContext();
            var models = new PredictionTreeModels(TerrainPredictionFixtures.access(), generator);
            Planting model = (feature, level, pos) -> models.place(new PlacedFeature(Holder.direct(feature), List.of()), level, RandomSource.create(1), pos);
            Planting game = (feature, level, pos) -> feature.place(level, generator, RandomSource.create(1), pos);
            // With Streams Reflowing VSS calls the feature itself, past RTF's hook.
            Planting direct = (feature, level, pos) -> PredictionConfiguredFeaturePlacement.place(feature, level, generator, RandomSource.create(1), pos, true);

            // The second row of this two-by-two trunk stands over the river, although its own column is dry.
            for (var planting : List.of(model, game, direct)) {
                assertTrue(grows(sampler, "dark_oak", 1, -6, planting), "away from the water");
                assertFalse(grows(sampler, "dark_oak", 1, 7, planting), "at the river's bank");
                assertFalse(grows(sampler, "oak", 1, 20, planting), "in the lake");
            }
            assertTrue(models.diagnostics().contains("fallback=0"), models::diagnostics);
            assertTrue(grows(sampler, "forest_rock", 1, -6, game));
            assertFalse(grows(sampler, "forest_rock", 1, 7, game), "a boulder beside the river");
            assertTrue(grows(sampler, "kelp", 1, 20, game), "still water of the lake");
            assertTrue(grows(sampler, "seagrass_tall", 1, 22, game), "still water of the lake");
            assertFalse(grows(sampler, "kelp", 1, 3, game), "the creek");

            var river = Class.forName("raccoonman.reterraforged.world.worldgen.feature.template.TemplateFeature")
                    .getMethod("standsInRiver", WorldGenLevel.class, BlockPos.class, long[].class);
            var place = new BlockPos(X0 + 1, 85, Z0 + 10);
            long[] trunk = {ChunkPos.asLong(0, 0)};
            assertEquals(true, river.invoke(null, new PredictionDecorationLevel(sampler, sampler, TerrainPredictionFixtures.access(), X0 >> 4, Z0 >> 4), place, trunk));
            assertEquals(false, river.invoke(null, new PredictionTemplateStampLevel(SEED, sampler, Blocks.GRASS_BLOCK.defaultBlockState(), false), place, trunk),
                    "a template under construction stands nowhere");
            distantTrees(world, sampler);
        }

        private static boolean grows(ClientTerrainSampler sampler, String name, int dx, int dz, Planting planting) {
            var level = new PredictionDecorationLevel(sampler, sampler, TerrainPredictionFixtures.access(), X0 >> 4, Z0 >> 4);
            planting.at(feature(name), level, new BlockPos(X0 + dx, level.getHeight(Heightmap.Types.OCEAN_FLOOR, X0 + dx, Z0 + dz), Z0 + dz));
            return level.placed().values().stream().anyMatch(state -> !state.isAir());
        }

        /** Distant trees ask for no further terrain. Their own column already shows RTF's water. */
        private static void distantTrees(RtfFluvialColumnsTest.Scene.World world, ClientTerrainSampler sampler) throws Exception {
            var catalog = new PredictionFarDecoration(sampler, false, 4);
            var tree = new PredictionFarDecoration.Template(List.of(new PredictionFarDecoration.Span(0, 0, 0, 6, Blocks.OAK_LOG.defaultBlockState())), 6, true, Set.of());
            var rule = new PredictionFarDecoration.Rule(123, 16, List.of(new PredictionFarDecoration.Choice(null, 16, List.of(tree))), true);
            for (int biome = 0; biome < sampler.cacheBiomes().size(); biome++) catalog.biomeRules.put(biome, List.of(rule));
            var context = world.context();
            var guard = Class.forName("raccoonman.reterraforged.world.worldgen.surface.fluvial.FluvialFeatureGuard");
            var cell = Class.forName("raccoonman.reterraforged.world.worldgen.cell.Cell");
            var wetted = guard.getMethod("wetted", context.getClass(), cell, int.class, int.class);
            var session = catalog.session();
            try (var scope = session.enter(() -> true, chunk -> false, null)) {
                var anchors = session.generate(X0, Z0, 64, 4, false).anchors();
                assertTrue(anchors.size() > 50, "trees on the land around: " + anchors.size());
                for (var anchor : anchors)
                    assertEquals(false, wetted.invoke(null, context, cell.getConstructor().newInstance(), anchor.x(), anchor.z()), anchor::toString);
            }
        }
    }
}
