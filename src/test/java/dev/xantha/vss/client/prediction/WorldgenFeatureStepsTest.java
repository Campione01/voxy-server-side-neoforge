package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.xantha.vss.common.worldgen.WorldgenFeatureSteps;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.networking.server.session.WorldgenRegistrySnapshotTestBridge;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.data.worldgen.placement.VegetationPlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.CheckerboardColumnBiomeSource;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.neoforged.neoforge.common.world.BiomeModifier;
import net.neoforged.neoforge.common.world.BiomeModifiers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A client numbers features as its server does, whatever order it lists the biomes in and whatever sorter it runs. */
class WorldgenFeatureStepsTest {
    private static final long SEED = 42;
    private static final int PLANTS = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
    private static final List<ResourceKey<Biome>> SERVER_ORDER = List.of(Biomes.TAIGA, Biomes.PLAINS, Biomes.SWAMP, Biomes.JUNGLE);
    private static final List<ResourceKey<Biome>> CLIENT_ORDER = SERVER_ORDER.reversed();

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    /** One server's registries and generator, and what it sends. */
    private static final class Server {
        final RegistryAccess access = TerrainPredictionFixtures.loadServerAccess();
        final NoiseBasedChunkGenerator generator = new NoiseBasedChunkGenerator(source(access, SERVER_ORDER),
                access.registryOrThrow(Registries.NOISE_SETTINGS).getHolderOrThrow(NoiseGeneratorSettings.OVERWORLD));

        Holder<PlacedFeature> feature(ResourceKey<PlacedFeature> key) { return access.registryOrThrow(Registries.PLACED_FEATURE).getHolderOrThrow(key); }

        void add(ResourceKey<Biome> biome, List<Holder<PlacedFeature>> features) { add(biome, features, GenerationStep.Decoration.VEGETAL_DECORATION); }

        void add(ResourceKey<Biome> biome, List<Holder<PlacedFeature>> features, GenerationStep.Decoration step) {
            var target = access.registryOrThrow(Registries.BIOME).getHolderOrThrow(biome);
            target.value().modifiableBiomeInfo().applyBiomeModifiers(target, List.<BiomeModifier>of(new BiomeModifiers.AddFeaturesBiomeModifier(
                    HolderSet.direct(target), HolderSet.direct(features), step)), access);
        }

        JsonObject snapshot() throws Exception { return WorldgenRegistrySnapshotTestBridge.encodeGenerator(generator, access); }
    }

    /** The same dimension as its client rebuilds it from those bytes. */
    private static final class Client implements AutoCloseable {
        final JsonObject snapshot;
        final JsonObject registrySnapshot;
        final RegistryAccess access;
        final DimensionProfile profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -64, 384, "noise", "minecraft:overworld", 0L);
        final ClientTerrainSampler sampler;

        Client(Server server, JsonObject snapshot) throws Exception {
            this.snapshot = snapshot;
            registrySnapshot = WorldgenRegistrySnapshotTestBridge.encode(server.access);
            var registries = ClientWorldgenRegistries.decode(registrySnapshot, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), List.of());
            access = registries.access();
            sampler = ClientWorldgenProfileDecoder.decodeJavaSampler(profile, snapshot, registries, access, source(access, CLIENT_ORDER));
        }

        NoiseBasedChunkGenerator generator() { return (NoiseBasedChunkGenerator) sampler.decorationContext().generatorContext(); }

        @Override public void close() { PredictionResources.releaseSampler(sampler); }
    }

    private static CheckerboardColumnBiomeSource source(RegistryAccess access, List<ResourceKey<Biome>> order) {
        var biomes = access.registryOrThrow(Registries.BIOME);
        return new CheckerboardColumnBiomeSource(HolderSet.direct(order.stream().map(biomes::getHolderOrThrow).toList()), 2);
    }

    private static List<List<String>> names(RegistryAccess access, List<List<PlacedFeature>> steps) {
        var registry = access.registryOrThrow(Registries.PLACED_FEATURE);
        return steps.stream().map(step -> step.stream().map(feature -> String.valueOf(registry.getKey(feature))).toList()).toList();
    }

    private static List<List<PlacedFeature>> features(List<FeatureSorter.StepFeatureData> steps) {
        return steps.stream().map(FeatureSorter.StepFeatureData::features).toList();
    }

    private static List<List<PlacedFeature>> ownSort(NoiseBasedChunkGenerator generator) {
        return features(FeatureSorter.buildFeaturesPerStep(List.copyOf(generator.getBiomeSource().possibleBiomes()),
                biome -> generator.getBiomeGenerationSettings(biome).features(), true));
    }

    @Test @SuppressWarnings("unchecked") void plantingUsesTheServersNumbers() throws Exception {
        var server = new Server();
        server.add(Biomes.TAIGA, List.of(server.feature(VegetationPlacements.BAMBOO)));
        var expected = names(server.access, features(WorldgenFeatureSteps.of(server.generator)));
        try (var client = new Client(server, server.snapshot())) {
            assertNotEquals(expected, names(client.access, ownSort(client.generator())), "the fixture's own sort must differ, or it proves nothing");

            var planted = PredictionVegetation.class.getDeclaredField("featureSteps");
            planted.setAccessible(true);
            assertEquals(expected, names(client.access, (List<List<PlacedFeature>>) planted.get(new PredictionVegetation(client.sampler))));

            var catalog = new PredictionFarPlanting.Catalog();
            catalog.index(client.sampler.decorationContext());
            var numbers = PredictionFarPlanting.Catalog.class.getDeclaredField("order");
            numbers.setAccessible(true);
            var bamboo = client.access.registryOrThrow(Registries.PLACED_FEATURE).getOrThrow(VegetationPlacements.BAMBOO);
            assertEquals(expected.get(PLANTS).indexOf("minecraft:bamboo"), ((java.util.Map<PlacedFeature, Integer>) numbers.get(catalog)).get(bamboo));
        }
    }

    @Test void featuresWithoutAnIdKeepTheirNumbers() throws Exception {
        var server = new Server();
        var oak = server.access.registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(TreeFeatures.OAK);
        var alone = new PlacedFeature(oak, List.of(BiomeFilter.biome()));
        var amongOthers = new PlacedFeature(oak, List.of(InSquarePlacement.spread()));
        server.add(Biomes.PLAINS, List.of(Holder.direct(alone)), GenerationStep.Decoration.RAW_GENERATION);
        server.add(Biomes.SWAMP, List.of(Holder.direct(amongOthers), server.feature(VegetationPlacements.BAMBOO)));
        var steps = WorldgenFeatureSteps.of(server.generator);
        var numbers = names(server.access, features(steps));
        var snapshot = server.snapshot();
        var plants = snapshot.getAsJsonArray(WorldgenFeatureSteps.FIELD).get(PLANTS).getAsJsonArray();
        plants.set(0, new JsonPrimitive("missing_mod:tree"));

        try (var client = new Client(server, snapshot)) {
            var restored = WorldgenFeatureSteps.of(client.generator());
            var expected = new ArrayList<>(numbers.get(PLANTS));
            expected.set(0, "null");
            assertEquals(expected, names(client.access, features(restored)).get(PLANTS));
            for (int unsent : new int[] {0, steps.get(PLANTS).features().indexOf(amongOthers)})
                assertEquals(Feature.NO_OP, restored.get(PLANTS).features().get(unsent).feature().value().feature());

            int raw = GenerationStep.Decoration.RAW_GENERATION.ordinal();
            var planted = restored.get(raw).features().get(steps.get(raw).indexMapping().applyAsInt(alone));
            var plains = client.access.registryOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).getGenerationSettings();
            assertTrue(plains.hasFeature(planted), "the number belongs to the client biome's own feature");
            assertEquals(Feature.TREE, planted.feature().value().feature());
        }
    }

    @Test void clientsOfAnOlderServerSortForThemselves() throws Exception {
        var server = new Server();
        var snapshot = server.snapshot();
        assertNotNull(snapshot.remove(WorldgenFeatureSteps.FIELD));
        try (var client = new Client(server, snapshot)) {
            assertEquals(ownSort(client.generator()), features(WorldgenFeatureSteps.of(client.generator())));
        }
    }

    /** Mods replace the sorter so that such a server still runs. The game's own sorter and the native core both refuse these lists. */
    @Test void theNativeCoreNumbersFeaturesLikeJavaEvenWhenTheListsFormACycle() throws Exception {
        assertTrue(RustTerrainSampler.available());
        var server = new Server();
        var birch = server.feature(VegetationPlacements.TREES_BIRCH);
        var savanna = server.feature(VegetationPlacements.TREES_SAVANNA);
        server.add(Biomes.PLAINS, List.of(birch, savanna));
        server.add(Biomes.SWAMP, List.of(savanna, birch));
        assertThrows(IllegalStateException.class, () -> WorldgenFeatureSteps.of(server.generator));
        var snapshot = server.snapshot();
        assertFalse(snapshot.has(WorldgenFeatureSteps.FIELD), "a server that cannot number its features says so by sending none");

        var order = new ArrayList<LinkedHashSet<String>>();
        for (var biome : server.generator.getBiomeSource().possibleBiomes()) {
            var lists = biome.value().getGenerationSettings().features();
            for (int step = 0; step < lists.size(); step++) {
                if (step == order.size()) order.add(new LinkedHashSet<>());
                for (var feature : lists.get(step)) order.get(step).add(feature.getRegisteredName());
            }
        }
        var sent = new JsonArray();
        for (var step : order) { var list = new JsonArray(); step.forEach(list::add); sent.add(list); }
        snapshot.add(WorldgenFeatureSteps.FIELD, sent);

        try (var client = new Client(server, snapshot)) {
            var document = RustWorldgenDocument.snapshot(client.snapshot, client.registrySnapshot, client.sampler);
            for (String color : List.of("grass", "foliage")) document.add(color + "_colormap", JsonParser.parseString(Files.readString(
                    Path.of("tools/rust/vss-native-core/tests/fixtures/worldgen/" + color + ".json"))));
            long world = RustWorldgenBackend.create(SEED, BiomeManager.obfuscateSeed(SEED), document.toString());
            try (var rust = new RustTerrainSampler(world, client.profile, client.sampler)) {
                assertEquals(order.stream().map(List::copyOf).toList(), Arrays.stream(rust.featureOrder()).map(List::of).toList());
                var birches = client.access.registryOrThrow(Registries.PLACED_FEATURE).getOrThrow(VegetationPlacements.TREES_BIRCH);
                var plants = WorldgenFeatureSteps.of(client.generator()).get(PLANTS);
                assertEquals("minecraft:trees_birch", rust.featureOrder()[PLANTS][plants.indexMapping().applyAsInt(birches)]);
            }
            assertFalse(client.registrySnapshot.getAsJsonObject("biomes").has(RustWorldgenDocument.NUMBERING_BIOME), "the shared snapshot stays as received");
        }
    }
}
