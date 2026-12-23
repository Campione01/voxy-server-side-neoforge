package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelSimulatedReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.featuresize.TwoLayersFeatureSize;
import net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.trunkplacers.StraightTrunkPlacer;
import net.minecraft.world.level.levelgen.placement.*;
import org.junit.jupiter.api.Test;

class PredictionPlantingBoundaryTest {
    private record Fixture(PredictionFarDecoration catalog, Holder<ConfiguredFeature<?,?>> spruce,
                           BiomeManager climate, Holder<Biome> forest, Holder<Biome> plains) {}

    private static Fixture fixture() { return fixture(false); }

    private static Fixture fixture(boolean vanilla) {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        return fixture(vanilla, new StraightTrunkPlacer(6,3,3));
    }

    private static Fixture fixture(boolean vanilla, StraightTrunkPlacer trunk) {
        long seed = 20261216;
        // Same height and foliage draws as the captured larch.
        var tree = new TreeConfiguration.TreeConfigurationBuilder(BlockStateProvider.simple(Blocks.SPRUCE_LOG),
                trunk,BlockStateProvider.simple(Blocks.SPRUCE_LEAVES),
                new SpruceFoliagePlacer(UniformInt.of(2,3), UniformInt.of(1,2), UniformInt.of(1,2)),
                new TwoLayersFeatureSize(2,0,2)).build();
        Holder<ConfiguredFeature<?,?>> spruce = vanilla
                ? TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                        .getHolderOrThrow(net.minecraft.data.worldgen.features.TreeFeatures.SPRUCE)
                : Holder.direct(new ConfiguredFeature<>(Feature.TREE,tree));
        return fixture(seed, spruce);
    }

    private static Fixture fixture(long seed, Holder<ConfiguredFeature<?,?>> spruce) {
        return fixture(seed, spruce, List.of(CountPlacement.of(12), InSquarePlacement.spread(),
                HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR), BiomeFilter.biome()));
    }

    private static Fixture fixture(long seed, Holder<ConfiguredFeature<?,?>> spruce, List<PlacementModifier> placement) {
        return fixture(seed, spruce, new PlacedFeature(spruce, placement));
    }

    private static Fixture fixture(long seed, Holder<ConfiguredFeature<?,?>> spruce, PlacedFeature... trees) {
        return fixture(seed, spruce, () -> {}, trees);
    }

    /** @param lookup runs in every biome lookup, which fails when this throws */
    private static Fixture fixture(long seed, Holder<ConfiguredFeature<?,?>> spruce, Runnable lookup, PlacedFeature... trees) {
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        for (int i = 0; i < trees.length; i++) Registry.register(registry, ResourceLocation.parse("test:spruce" + i), trees[i]);
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var effects = new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build();
        var plains = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(effects).mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY).build());
        var settings = new BiomeGenerationSettings.PlainBuilder();
        for (var tree : trees) settings.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(tree));
        var forest = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.3f).downfall(.7f)
                .specialEffects(effects).mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(settings.build()).build());
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(forest),
                TerrainPredictionFixtures.noise().generatorSettings());
        var strips = new FixedBiomeSource(forest) {
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) {
                lookup.run();
                return (x & 7) == 3 || (x & 7) == 4 ? forest : plains;
            }
        };
        var profile = new DimensionProfile(Level.OVERWORLD.location(), seed, -64, 384, "noise", "overworld", 1);
        var sampler = new ClientTerrainSampler(seed, profile) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("minecraft:plains", "test:forest"); }
            @Override Holder<Biome> cacheBiomeHolder(int i) { return i == 0 ? plains : forest; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) { return PredictionBiomeCache.sample(strips, null, x, y, z); }
            @Override ClientColumnSample sampleDisplay(int x, int z) { throw new AssertionError("wide terrain read"); }
        };
        var climate = new BiomeManager(sampler::noiseBiome, BiomeManager.obfuscateSeed(seed));
        var model = new PredictionFarDecoration(sampler,true,8);
        model.initialize(() -> true);
        return new Fixture(model,spruce,climate,forest,plains);
    }

    @Test void previewSpruceRetainsTheFormalLeafWidthAtEachRoot() {
        var data=fixture(true);
        var models=data.catalog.templates.get(data.spruce.value());
        // Distinct XZ columns in the eight vanilla spruce models on grass.
        int[] formal={21,21,21,21,21,45,21,21};
        assertEquals(formal.length,models.size());
        for (int i=0;i<formal.length;i++) {
            long width=models.get(i).spans().stream().filter(s -> s.state().is(BlockTags.LEAVES))
                    .map(s -> BlockPos.asLong(s.x(),0,s.z())).distinct().count();
            assertEquals(formal[i],width,"spruce footprint "+i);
        }
        var columns=new PredictionVoxySource.Column[64];
        Arrays.fill(columns,new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:plains"));
        var base=PredictionFirstPreviewTest.terrain(2,columns);
        var session=data.catalog.session();
        try (var scope=session.enter(() -> true,k -> false,base)) {
            session.usePreviewGround();
            var anchors=session.generate(base.baseX(),base.baseZ(),base.span(),1,false).anchors();
            assertFalse(anchors.isEmpty());
            for (var root:anchors) {
                int i=PredictionTreeModels.variant(20261216L,new BlockPos(root.x(),root.y(),root.z()));
                assertSame(models.get(i),root.model(), "wrong spruce variant at "+root.x()+","+root.z());
            }
        }
    }

    @Test void aPeatReplacementMustNotBecomeACrownFilter() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var trunk = new StraightTrunkPlacer(6,3,3) {
            @Override public List<FoliagePlacer.FoliageAttachment> placeTrunk(
                    LevelSimulatedReader level, BiConsumer<BlockPos, BlockState> write,
                    RandomSource random, int height, BlockPos origin, TreeConfiguration config) {
                // A real site condition, evaluated before the dirt writer.
                if (level.isStateAtPosition(origin.below(), s -> s.is(Blocks.SAND))) return List.of();
                return super.placeTrunk(level, (pos, state) -> {
                    // Like RU, inspect the previous substrate inside setDirtAt.
                    if (pos.equals(origin.below()) && level.isStateAtPosition(pos, s -> s.is(Blocks.ROOTED_DIRT)))
                        state = Blocks.ROOTED_DIRT.defaultBlockState();
                    write.accept(pos, state);
                }, random, height, origin, config);
            }
        };
        var data = fixture(false, trunk);
        var templates = data.catalog.templates.get(data.spruce.value());
        assertFalse(templates.isEmpty());
        for (var tree : templates) {
            assertTrue(PredictionFarDecoration.supportsSoil(tree, Blocks.ROOTED_DIRT.defaultBlockState()),
                    "a substrate-specific dirt write cannot veto the crown");
            assertFalse(PredictionFarDecoration.supportsSoil(tree, Blocks.SAND.defaultBlockState()),
                    "a true site condition must still reject sand");
        }
    }

    public record SoilCheck(BlockPredicate growableOn, int maxLogDepth, String orientation)
            implements FeatureConfiguration {}

    private static Fixture selector(boolean broken) {
        var check = new SoilCheck(BlockPredicate.alwaysTrue(), 1, "STANDARD");
        var rejected = new Feature<SoilCheck>(com.mojang.serialization.Codec.unit(check)) {
            @Override public boolean place(FeaturePlaceContext<SoilCheck> c) {
                c.config().growableOn().test(c.level(), c.origin().below());
                if (broken) throw new UnsupportedOperationException("unavailable branch");
                return false;
            }
        };
        var empty = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(rejected, check)), List.of());
        var spruce = TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                .getHolderOrThrow(net.minecraft.data.worldgen.features.TreeFeatures.SPRUCE);
        var good = new PlacedFeature(spruce, List.of());
        var config = new RandomFeatureConfiguration(List.of(
                new WeightedPlacedFeature(Holder.direct(good), .25f),
                new WeightedPlacedFeature(Holder.direct(empty), .5f)), Holder.direct(good));
        return fixture(20261216L, Holder.direct(new ConfiguredFeature<>(Feature.RANDOM_SELECTOR, config)));
    }

    @Test void rejectedTreeDoesNotCancelItsSelectorOrRerollItsChance() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var data = selector(false);
        var rules = data.catalog.biomeRules.get(1);
        assertEquals(1, rules.size(), "other tree templates must survive a clean rejection");
        // Twelve attempts, first choice 1/4 plus fallback (3/4)*(1/2).
        assertEquals(7.5, rules.getFirst().count(), 1e-6);
        var session = data.catalog.session();
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:plains"));
        var base = PredictionFirstPreviewTest.terrain(2,columns);
        try (var scope = session.enter(() -> true, k -> false, base)) {
            session.usePreviewGround();
            assertFalse(session.generate(base.baseX(),base.baseZ(),base.span(),1,false).anchors().isEmpty());
        }
        assertTrue(selector(true).catalog.replaced.isEmpty(), "unsupported features must retain formal placement");
    }

    @Test void treesWithoutInSquareStandAtTheSameChunkCornersAsOnTheServer() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        long seed = 20261216;
        var data = fixture(seed, TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                .getHolderOrThrow(net.minecraft.data.worldgen.features.TreeFeatures.SPRUCE), List.of(
                HeightmapPlacement.onHeightmap(Heightmap.Types.MOTION_BLOCKING), RarityFilter.onAverageOnceEvery(3)));
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "test:forest"));
        var base = PredictionFirstPreviewTest.terrain(2,columns);
        // The game's own draws for feature 0 of the vegetation step, chunk by chunk.
        var server = new java.util.TreeSet<String>();
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        for (int z = base.baseZ(); z < base.baseZ()+base.span(); z += 16)
            for (int x = base.baseX(); x < base.baseX()+base.span(); x += 16) {
                random.setFeatureSeed(random.setDecorationSeed(seed,x,z), 0,
                        GenerationStep.Decoration.VEGETAL_DECORATION.ordinal());
                if (random.nextFloat() < 1f/3) server.add(x + "," + z);
            }
        assertFalse(server.isEmpty());
        var session = data.catalog.session();
        try (var scope = session.enter(() -> true, k -> false, base)) {
            session.usePreviewGround();
            var client = new java.util.TreeSet<String>();
            for (var root : session.generate(base.baseX(),base.baseZ(),base.span(),1,false).anchors())
                if (root.x() >= base.baseX() && root.z() >= base.baseZ()
                        && root.x() < base.baseX()+base.span() && root.z() < base.baseZ()+base.span())
                    client.add(root.x() + "," + root.z());
            assertEquals(server, client);
        }
    }

    /** Where a forest of two rules plants when a modded predicate of the first one answers no, or throws this. */
    private static List<BlockPos> besideABrokenRule(RuntimeException failure) {
        var predicate = new BlockPredicate() {
            @Override public boolean test(net.minecraft.world.level.WorldGenLevel level, BlockPos pos) {
                if (failure != null) throw failure;
                return false;
            }
            @Override public net.minecraft.world.level.levelgen.blockpredicates.BlockPredicateType<?> type() {
                return net.minecraft.world.level.levelgen.blockpredicates.BlockPredicateType.TRUE;
            }
        };
        var spruce = TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                .getHolderOrThrow(net.minecraft.data.worldgen.features.TreeFeatures.SPRUCE);
        var ground = HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR);
        var data = fixture(20261216, spruce,
                new PlacedFeature(spruce, List.of(InSquarePlacement.spread(), ground, BlockPredicateFilter.forPredicate(predicate))),
                new PlacedFeature(spruce, List.of(CountPlacement.of(12), InSquarePlacement.spread(), ground, BiomeFilter.biome())));
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "test:forest"));
        var base = PredictionFirstPreviewTest.terrain(2,columns);
        var session = data.catalog.session();
        try (var scope = session.enter(() -> true, k -> false, base)) {
            session.usePreviewGround();
            return session.generate(base.baseX(),base.baseZ(),base.span(),1,false).anchors().stream()
                    .map(root -> new BlockPos(root.x(),root.y(),root.z())).toList();
        }
    }

    @Test void aRuleThatThrowsLosesOnlyItsOwnPlants() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var expected = besideABrokenRule(null);
        assertFalse(expected.isEmpty());
        try (var log = new dev.xantha.vss.testutil.VssLogLines()) {
            assertEquals(expected, besideABrokenRule(new IllegalStateException("broken mod")));
            assertEquals(1, log.containing("test:spruce0").size(), "one line for a rule that fails in every chunk");
        }
        assertThrows(java.util.concurrent.CancellationException.class, () -> besideABrokenRule(new java.util.concurrent.CancellationException()));
        assertThrows(PredictionWorkDeferred.class, () -> besideABrokenRule(new PredictionWorkDeferred()));
    }

    /** The preview of one distant tile, as a manager asks for it. */
    private static PredictionVoxySource.Tile preview(PredictionFarDecorations decorations) {
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "test:forest"));
        return decorations.previewRegion(PredictionFirstPreviewTest.terrain(2,columns), null, null, true, chunk -> false, () -> true,
                new PredictionFarDecorations.PreviewVersion(0,0,0,3), null, Integer.MAX_VALUE, Long.MAX_VALUE).tile();
    }

    private static Object read(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /** A biome source of a mod can be unready for a moment. That says nothing about the rule being planted. */
    @Test void aLookupThatFailsWhilePlantingIsRetriedWithTheWholeTile() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var spruce = TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                .getHolderOrThrow(net.minecraft.data.worldgen.features.TreeFeatures.SPRUCE);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var unready = new java.util.concurrent.atomic.AtomicBoolean();
        // Asked once for each attempt of the second rule, right before its biome filter.
        var fifthAttempt = new BlockPredicate() {
            @Override public boolean test(net.minecraft.world.level.WorldGenLevel level, BlockPos pos) {
                if (attempts.incrementAndGet() == 5) unready.set(true);
                return true;
            }
            @Override public net.minecraft.world.level.levelgen.blockpredicates.BlockPredicateType<?> type() {
                return net.minecraft.world.level.levelgen.blockpredicates.BlockPredicateType.TRUE;
            }
        };
        var ground = HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR);
        var data = fixture(20261216, spruce, () -> { if (unready.getAndSet(false)) throw new IllegalStateException("no seed set yet"); },
                new PlacedFeature(spruce, List.of(CountPlacement.of(12), InSquarePlacement.spread(), ground, BiomeFilter.biome())),
                new PlacedFeature(spruce, List.of(CountPlacement.of(12), InSquarePlacement.spread(), ground,
                        BlockPredicateFilter.forPredicate(fifthAttempt), BiomeFilter.biome())));
        var decorations = new PredictionFarDecorations(data.catalog.sampler);
        try (var log = new dev.xantha.vss.testutil.VssLogLines()) {
            assertThrows(PredictionBiomeCache.LookupFailure.class, () -> preview(decorations), "a tile without these trees must not be finished");
            assertEquals(5, attempts.get(), "nothing is planted after the failure");
            var retried = preview(decorations);
            assertTrue(attempts.get() > 5);
            // The attempts are past the fifth now, so these lookups never fail.
            var undisturbed = preview(new PredictionFarDecorations(data.catalog.sampler));
            assertTrue(undisturbed.templateFeatures() > 0);
            assertEquals(undisturbed.features(), retried.features());
            assertEquals(java.util.Set.of(), read(read(read(decorations, "models"), "plantingCatalog"), "failed"));
            assertEquals(List.of(), log.containing("leaves out distant plants"));
        }
    }

    @Test void changingTheDirtWriteDoesNotRejectPodzol() {
        var data = fixture();
        var soil = Blocks.PODZOL.defaultBlockState();
        for (var template : data.catalog.templates.get(data.spruce.value()))
            assertTrue(PredictionFarDecoration.supportsSoil(template,soil));
        assertFalse(new PredictionFarDecoration.GroundCondition(b -> b.is(Blocks.GRASS_BLOCK),true).matches(soil));
    }

    @Test void rootsUseSeededClimateInsideAPlainsCellAndLeavesCanCross() {
        var data = fixture();
        var catalog = data.catalog;
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns,new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:plains"));
        var base = PredictionFirstPreviewTest.terrain(2, columns);
        var session = catalog.session();
        try (var scope = session.enter(() -> true, k -> false, base)) {
            session.usePreviewGround();
            var result = session.generate(base.baseX(),base.baseZ(),base.span(),1,false);
            assertFalse(result.anchors().isEmpty(), "forest strip missing from step 32");
            for (var root : result.anchors())
                assertSame(data.forest,data.climate.getBiome(new BlockPos(root.x(),root.y(),root.z())));
            assertTrue(result.boxes().stream().anyMatch(box -> box.state().is(BlockTags.LEAVES)
                    && data.climate.getBiome(new BlockPos(base.baseX()+box.minX(),64,base.baseZ()+box.minZ())) == data.plains));
            assertTrue(catalog.templates.get(data.spruce.value()).stream().flatMap(model -> model.spans().stream())
                    .anyMatch(span -> Math.abs(span.x()) == 3 && span.state().is(BlockTags.LEAVES)));
        }
    }
}
