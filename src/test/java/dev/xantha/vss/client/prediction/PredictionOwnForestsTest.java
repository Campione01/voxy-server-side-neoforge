package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomPatchConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleBlockConfiguration;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.PlacementModifierType;
import org.junit.jupiter.api.Test;

/** Distant planting of a generator that spreads and chooses trees with feature types of its own. */
class PredictionOwnForestsTest {
    private static final int GROUND = 64, EVERY = 8;
    private static final int RIVER = 40, ROCK = 104;

    /** A modifier only the generator can place; asked itself, it would need a live world. */
    private static final class Spread extends PlacementModifier {
        @Override public Stream<BlockPos> getPositions(PlacementContext context, RandomSource random, BlockPos origin) { throw new AssertionError("asked for a live world"); }
        @Override public PlacementModifierType<?> type() { return null; }
    }

    private static ConfiguredFeature<?, ?> own() {
        return new ConfiguredFeature<>(new Feature<NoneFeatureConfiguration>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(net.minecraft.world.level.levelgen.feature.FeaturePlaceContext<NoneFeatureConfiguration> context) {
                throw new AssertionError("built by the generator");
            }
        }, NoneFeatureConfiguration.INSTANCE);
    }

    /** A square of 1,024 blocks, the unit in which the generator brings its rivers into memory. */
    private record Page(int x, int z) {
        static Page at(int x, int z) { return new Page(x >> 10, z >> 10); }
    }

    /** Every eighth column of a chunk; a birch in one row and, in the next, a model that has no blocks. */
    private static final class Forests implements PredictionOwnForests {
        final ConfiguredFeature<?, ?> selector = own(), birch = own(), missing = own();
        final PlacedFeature birches = new PlacedFeature(Holder.direct(birch), List.of()), nothing = new PlacedFeature(Holder.direct(missing), List.of());
        final ConfiguredFeature<?, ?> tree = TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE).getOrThrow(TreeFeatures.BIRCH);
        final ConfiguredFeature<?, ?> empty = new ConfiguredFeature<>(new Feature<NoneFeatureConfiguration>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(net.minecraft.world.level.levelgen.feature.FeaturePlaceContext<NoneFeatureConfiguration> context) { return false; }
        }, NoneFeatureConfiguration.INSTANCE);
        /** The generator does not know its rivers at the moment. */
        boolean riversUnknown;
        /** Pages whose rivers are not in memory. A dropped one is back after a wait if it was asked for, an undecided one is not. */
        final Set<Page> dropped = new HashSet<>(), asked = new HashSet<>(), undecided = new HashSet<>();
        /** The only page with trees, null for trees everywhere. */
        Page only;
        /** Whether the generator changes the ground after its surface rules, how often it was asked for that, and biomes looked up. */
        boolean finishesSoil = true;
        int soils, biomes;
        /** Grass stands before the trees come. While it asks for its biome, the generator may fail to tell it. */
        boolean grass, grassAsks, biomeFails;

        @Override public boolean covers(PlacedFeature feature) { return feature.placement().stream().anyMatch(Spread.class::isInstance); }
        @Override public OptionalDouble mean(PlacementModifier modifier) { return modifier instanceof Spread ? OptionalDouble.of(4) : OptionalDouble.empty(); }
        @Override public List<BlockPos> places(PlacementModifier modifier, BlockPos origin) {
            if (!(modifier instanceof Spread)) return null;
            if (only != null && !only.equals(Page.at(origin.getX(), origin.getZ()))) return List.of();
            var result = new ArrayList<BlockPos>();
            for (int dx = 0; dx < 16; dx += EVERY) for (int dz = 0; dz < 16; dz += EVERY) result.add(new BlockPos(origin.getX() + dx, 0, origin.getZ() + dz));
            return result;
        }
        @Override public List<Option> options(ConfiguredFeature<?, ?> feature) {
            return feature == selector ? List.of(new Option(birches, .5f), new Option(nothing, .5f)) : null;
        }
        @Override public PlacedFeature choose(ConfiguredFeature<?, ?> selector, RandomSource random, BlockPos pos) {
            assertEquals(grass && pos.getY() > GROUND ? GROUND + 1 : GROUND, pos.getY());
            return (pos.getZ() & EVERY) == 0 ? birches : nothing;
        }
        @Override public List<ConfiguredFeature<?, ?>> models(ConfiguredFeature<?, ?> feature) {
            return feature == birch ? List.of(tree) : feature == missing ? List.of(empty) : null;
        }
        @Override public int grow(ConfiguredFeature<?, ?> tree, WorldGenLevel level, RandomSource random, BlockPos pos) {
            return level.getBlockState(pos.below()).is(BlockTags.DIRT) ? 0 : -1;
        }
        void readRivers(int x, int z) {
            var page = Page.at(x, z);
            if (dropped.contains(page)) asked.add(page);
            else if (!undecided.contains(page)) return;
            throw PredictionWorkDeferred.awaiting(0);
        }
    }

    private static PredictionFarDecoration catalog(Forests forests, PlacedFeature feature, int riverX, int rockZ) {
        return catalog(forests, List.of(feature), riverX, rockZ);
    }

    private static PredictionFarDecoration catalog(Forests forests, List<PlacedFeature> vegetation, int riverX, int rockZ) {
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        var features = new BiomeGenerationSettings.PlainBuilder();
        for (var feature : vegetation) {
            Registry.register(registry, ResourceLocation.parse("test:own" + registry.size()), feature);
            features.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(feature));
        }
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var forest = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.6f).downfall(.6f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(features.build()).build());
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(forest), TerrainPredictionFixtures.noise().generatorSettings());
        long seed = 20261216;
        var catalog = new PredictionFarDecoration(new ClientTerrainSampler(seed, new DimensionProfile(Level.OVERWORLD.location(), seed, -64, 384, "noise", "overworld", 1)) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("test:forest"); }
            @Override Holder<Biome> cacheBiomeHolder(int i) { return forest; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) {
                forests.biomes++;
                if (forests.grassAsks && forests.biomeFails) throw new PredictionBiomeCache.LookupFailure(x, y, z, new IllegalStateException("not now"));
                forests.readRivers(x << 2, z << 2);
                return forest;
            }
            @Override boolean supportsLodGrid() { return true; }
            @Override ClientColumnSample sampleDisplay(int x, int z) { throw new AssertionError("terrain read for a tree"); }
            @Override PredictionOwnForests ownForests() { return forests; }
            @Override WaterColumn previewWater(int x, int z, int groundY, int fluidY) {
                if (forests.riversUnknown) throw PredictionWorkDeferred.awaiting(0);
                forests.readRivers(x, z);
                return x == riverX ? new WaterColumn(GROUND - 3, GROUND) : null;
            }
            @Override boolean finishesSoil() { return forests.finishesSoil; }
            @Override BlockState finishedSoil(BlockPos top, BlockState soil, Holder<Biome> biome, GroundHeights heights) {
                forests.soils++;
                assertEquals(GROUND, heights.at(top.getX(), top.getZ()));
                assertSame(forest, biome);
                return top.getZ() == rockZ ? Blocks.STONE.defaultBlockState() : soil;
            }
        }, true, 8);
        catalog.initialize(() -> true);
        return catalog;
    }

    private static PredictionVoxySource.Tile meadow() {
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, GROUND, Blocks.GRASS_BLOCK.defaultBlockState())), "test:forest"));
        return PredictionFirstPreviewTest.terrain(2, columns);
    }

    private static PlacedFeature spread(Forests forests) {
        return new PlacedFeature(Holder.direct(forests.selector), List.of(new Spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.WORLD_SURFACE)));
    }

    /** A patch in every chunk, where the biome allows it. */
    private static PlacedFeature grass(Forests forests) {
        return grass(new PlacementModifier() {
            @Override public Stream<BlockPos> getPositions(PlacementContext context, RandomSource random, BlockPos pos) {
                forests.grassAsks = true;
                try { return context.getLevel().getBiome(pos) == null ? Stream.empty() : Stream.of(pos); }
                finally { forests.grassAsks = false; }
            }
            @Override public PlacementModifierType<?> type() { return PlacementModifierType.BIOME_FILTER; }
        });
    }

    private static PlacedFeature grass(PlacementModifier last) {
        var blade = new ConfiguredFeature<>(Feature.SIMPLE_BLOCK, new SimpleBlockConfiguration(BlockStateProvider.simple(Blocks.SHORT_GRASS)));
        var patch = new ConfiguredFeature<>(Feature.RANDOM_PATCH, new RandomPatchConfiguration(96, 7, 0, Holder.direct(new PlacedFeature(Holder.direct(blade), List.of()))));
        return new PlacedFeature(Holder.direct(patch), List.of(InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.WORLD_SURFACE_WG), last));
    }

    @Test void grassWhoseBiomeCannotBeToldForAMomentIsNotForgotten() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var tile = meadow();
        var ground = new ClientColumnSample[81];
        Arrays.fill(ground, PredictionVoxelFixtures.sample(GROUND));
        var forests = new Forests();
        var everywhere = roots(catalog(forests, spread(forests), Integer.MIN_VALUE, Integer.MIN_VALUE), tile, ground);
        forests.grass = true;
        var vegetation = List.of(grass(forests), spread(forests));
        var expected = roots(catalog(forests, vegetation, Integer.MIN_VALUE, Integer.MIN_VALUE), tile, ground);
        assertTrue(everywhere.containsAll(expected) && expected.size() < everywhere.size(), expected.size() + " trees between the grass, " + everywhere.size() + " without it");

        var catalog = catalog(forests, vegetation, Integer.MIN_VALUE, Integer.MIN_VALUE);
        forests.biomeFails = true;
        assertThrows(PredictionBiomeCache.LookupFailure.class, () -> roots(catalog, tile, ground));
        forests.biomeFails = false;
        assertEquals(expected, roots(catalog, tile, ground));
    }

    @Test void grassWhosePlacementNeedsAClassThatIsNotHereCostsNoTree() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var tile = meadow();
        var ground = new ClientColumnSample[81];
        Arrays.fill(ground, PredictionVoxelFixtures.sample(GROUND));
        var forests = new Forests();
        var expected = roots(catalog(forests, spread(forests), Integer.MIN_VALUE, Integer.MIN_VALUE), tile, ground);
        assertFalse(expected.isEmpty());
        int[] asked = {0};
        var broken = grass(new PlacementModifier() {
            @Override public Stream<BlockPos> getPositions(PlacementContext context, RandomSource random, BlockPos pos) {
                asked[0]++;
                throw new NoClassDefFoundError("mod/ServerOnly");
            }
            @Override public PlacementModifierType<?> type() { return PlacementModifierType.BIOME_FILTER; }
        });
        assertEquals(expected, roots(catalog(forests, List.of(broken, spread(forests)), Integer.MIN_VALUE, Integer.MIN_VALUE), tile, ground));
        assertEquals(1, asked[0], "it is left out from then on");
    }

    @Test void treesStandWhereTheGeneratorPutsThemExceptInItsWaterAndOnBareGround() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var tile = meadow();
        var ground = new ClientColumnSample[81];
        Arrays.fill(ground, PredictionVoxelFixtures.sample(GROUND));
        var forests = new Forests();
        var feature = spread(forests);
        var catalog = catalog(forests, feature, tile.baseX() + RIVER, tile.baseZ() + ROCK * 2);
        assertTrue(catalog.replaced.contains(feature));
        forests.riversUnknown = true;
        assertThrows(PredictionWorkDeferred.class, () -> roots(catalog, tile, ground), "a tree could stand in a river");
        forests.riversUnknown = false;
        var expected = new TreeSet<Long>();
        for (int dx = 0; dx < tile.span(); dx += EVERY) for (int dz = 0; dz < tile.span(); dz += 2 * EVERY)
            if (dx != RIVER && dz != ROCK * 2) expected.add(BlockPos.asLong(tile.baseX() + dx, 0, tile.baseZ() + dz));
        assertEquals(expected, roots(catalog, tile, ground));
    }

    /** A biome is looked up for every root whose ground the generator may change, and only then. */
    @Test void groundThatStaysAsItIsNeedsNoBiome() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var tile = meadow();
        var ground = new ClientColumnSample[81];
        Arrays.fill(ground, PredictionVoxelFixtures.sample(GROUND));
        var forests = new Forests();
        var expected = roots(catalog(forests, spread(forests), Integer.MIN_VALUE, Integer.MIN_VALUE), tile, ground);
        int asked = forests.soils, biomes = forests.biomes;
        assertTrue(asked >= expected.size() && !expected.isEmpty(), asked + " grounds for " + expected.size() + " trees");

        forests.finishesSoil = false;
        forests.soils = forests.biomes = 0;
        assertEquals(expected, roots(catalog(forests, spread(forests), Integer.MIN_VALUE, Integer.MIN_VALUE), tile, ground));
        assertEquals(0, forests.soils);
        assertEquals(biomes - asked, forests.biomes);
    }

    private static TreeSet<Long> roots(PredictionFarDecoration catalog, PredictionVoxySource.Tile tile, ClientColumnSample[] ground) {
        var session = catalog.session();
        var roots = new TreeSet<Long>();
        try (var scope = session.enter(() -> true, chunk -> false, tile)) {
            session.usePreviewGround(ground);
            for (var root : session.generate(tile.baseX(), tile.baseZ(), tile.span(), 16, true).anchors()) {
                assertEquals(GROUND, root.y());
                assertTrue(root.model().woody());
                if (root.x() >= tile.baseX() && root.x() < tile.baseX() + tile.span() && root.z() >= tile.baseZ() && root.z() < tile.baseZ() + tile.span())
                    assertTrue(roots.add(BlockPos.asLong(root.x(), 0, root.z())));
            }
        }
        return roots;
    }

    private static final int WOODS_X = -45 * 512, WOODS_Z = 13 * 512, REGION = 256 * 256;
    /** The woods fill the south-eastern quarter of their page, and trees of the pages around reach in. */
    private static final Page WOODS = Page.at(WOODS_X, WOODS_Z);
    private static final List<Page> AROUND = List.of(new Page(WOODS.x + 1, WOODS.z), new Page(WOODS.x, WOODS.z + 1), new Page(WOODS.x + 1, WOODS.z + 1));

    /** The finished woods, and how many regions were planted and waits taken until then. */
    private record Planted(int regions, int waits, List<PredictionVoxySource.Box> plants) { }

    /** Region by region as the tile manager does it, which starts again after every wait. */
    private static Planted plant(Forests forests, int step) {
        int axis = 512 / step;
        var columns = new PredictionVoxySource.Column[axis * axis];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, GROUND, Blocks.GRASS_BLOCK.defaultBlockState())), "test:forest"));
        var tile = new PredictionVoxySource.Tile(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, WOODS_X / 512, WOODS_Z / 512, 3),
                WOODS_X, WOODS_Z, 512, axis, step, columns, List.of(), 1024);
        var ground = new ClientColumnSample[(axis + 1) * (axis + 1)];
        Arrays.fill(ground, PredictionVoxelFixtures.sample(GROUND));
        var service = new PredictionFarDecorations(catalog(forests, spread(forests), Integer.MIN_VALUE, Integer.MIN_VALUE).sampler);
        var version = new PredictionFarDecorations.PreviewVersion(1, 2, 3, 4);
        PredictionFarDecorations.PreviewState parked = null;
        int regions = 0, waits = 0;
        while (true) {
            try {
                var part = service.previewRegion(tile, ground, null, true, chunk -> false, () -> true, version, parked, REGION, Long.MAX_VALUE);
                assertEquals(REGION, part.area());
                regions++;
                if (part.tile() != null) return new Planted(regions, waits, part.tile().features());
                parked = part.next();
            } catch (PredictionWorkDeferred waiting) {
                if (!forests.dropped.removeAll(forests.asked)) throw waiting;
                waits++;
                parked = null;
            }
        }
    }

    /** A wait costs a tile everything it has planted. So it asks for the rivers of all pages in reach before the first region. */
    @Test void aTileWaitsOnceForTheRiversOfEveryPageItReaches() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var cost = new TreeMap<Integer, String>();
        for (int step : new int[]{16, 64}) {
            var forests = new Forests();
            var expected = plant(forests, step);
            assertFalse(expected.plants.isEmpty());
            forests.dropped.add(WOODS);
            forests.dropped.addAll(AROUND);
            var planted = plant(forests, step);
            assertEquals(expected.plants, planted.plants);
            cost.put(step, planted.regions + " regions planted, waits " + planted.waits);
        }
        assertEquals("{16=4 regions planted, waits 1, 64=4 regions planted, waits 1}", cost.toString());
    }

    /** The rivers of a large landmass take minutes. What the trees of a tile do not need, the tile must not wait for. */
    @Test void aTileDoesNotWaitForRiversThatItsTreesDoNotNeed() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        // The biomes of a near tile are in its samples. Only trees between the samples ask for rivers, and around it there are none.
        var near = new Forests();
        near.only = WOODS;
        var expected = plant(near, 16);
        assertFalse(expected.plants.isEmpty());
        near.undecided.addAll(AROUND);
        assertEquals(expected, plant(near, 16));
        // A coarse tile needs the generator's biome of every chunk it plants. The next pages are out of the plants' range.
        try (var range = new PredictionDecorationRange(true, 256, WOODS_X, WOODS_Z).enter()) {
            var coarse = new Forests();
            expected = plant(coarse, 64);
            assertFalse(expected.plants.isEmpty());
            coarse.undecided.addAll(AROUND);
            assertEquals(expected, plant(coarse, 64));
        }
    }

    @Test void aForestThatCannotBeReplayedStaysOut() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var forests = new Forests();
        var catalog = catalog(forests, new PlacedFeature(Holder.direct(forests.selector), List.of(new Spread())), 0, 0);
        assertTrue(catalog.replaced.isEmpty(), "no height to plant at");
        assertTrue(catalog.biomeRules.get(0).isEmpty(), "the grid would scatter it anywhere");
    }
}
