package dev.xantha.vss.client.prediction;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import com.mojang.serialization.MapCodec;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.zip.ZipFile;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.RegistryOps;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.featuresize.FeatureSize;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.trunkplacers.StraightTrunkPlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Same S30 stand-producing features for both passes. No feature counts or geometry from the measured tiles. */
final class DensityBiomes {
    static final String PINE_SOIL = "regions_unexplored:dirt_and_podzol";
    static final List<String> PINE_GRASS = List.of("minecraft:grass_block",
            "regions_unexplored:peat_grass_block", "regions_unexplored:silt_grass_block",
            "regions_unexplored:stone_grass_block", "regions_unexplored:deepslate_grass_block");
    private static final String LITHO = "dev.worldgen.lithostitched.";
    private static final String RU = "net.regions_unexplored.worldgen.";
    private static final String SLOPE = LITHO + "worldgen.placementmodifier.NoiseSlopePlacement";
    private static final Map<String, List<String>> trees = new HashMap<>();
    private static Loader loader;

    static Registry<NormalNoise.NoiseParameters> setup(VoxyMixinHarness harness, JsonObject registries)
            throws Exception {
        loader = new Loader();
        loader.define(SLOPE, harness.apply(SLOPE));
        for (String biome : List.of("regions_unexplored:redwoods", "regions_unexplored:pine_taiga",
                "regions_unexplored:boreal_taiga", "biomeswevegone:cika_woods", "biomeswevegone:zelkova_forest")) {
            var stage = registries.getAsJsonObject("biomes").getAsJsonObject(biome)
                    .getAsJsonArray("features").get(9).getAsJsonArray();
            trees.put(biome, stage.asList().stream().map(item -> item.getAsString())
                    .filter(id -> id.startsWith("regions_unexplored:tree/group/") || id.endsWith("_trees")).toList());
        }
        var noises = new MappedRegistry<NormalNoise.NoiseParameters>(Registries.NOISE, Lifecycle.stable());
        TerrainPredictionFixtures.access().registryOrThrow(Registries.NOISE).holders()
                .forEach(h -> noises.register(h.key(), h.value(), RegistrationInfo.BUILT_IN));
        String density = "regions_unexplored:tree_density";
        Registry.register(noises, ResourceLocation.parse(density), NormalNoise.NoiseParameters.DIRECT_CODEC
                .parse(JsonOps.INSTANCE, registries.getAsJsonObject("noises").get(density)).getOrThrow());
        return noises.freeze();
    }

    static List<String> keys(String biome) {
        return trees.getOrDefault(biome, List.of());
    }

    static PlacedFeature placed(JsonObject registries, String key) throws Exception {
        if (key.startsWith("biomeswevegone:")) return SkyrisReplayFeatures.placed(registries, key);
        var outer = registries.getAsJsonObject("placed_features").getAsJsonObject(key);
        var configured = registries.getAsJsonObject("configured_features");
        var definition = configured.getAsJsonObject(outer.get("feature").getAsString());
        var modifiers = new ArrayList<PlacementModifier>();
        var ops = RegistryOps.create(JsonOps.INSTANCE, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        for (var item : outer.getAsJsonArray("placement")) {
            var modifier = item.getAsJsonObject().deepCopy();
            if (modifier.get("type").getAsString().equals("lithostitched:noise_slope")) {
                modifiers.add((PlacementModifier) decode(SLOPE, modifier));
            } else {
                if (modifier.has("predicate")) carriers(modifier.getAsJsonObject("predicate"));
                modifiers.add(PlacementModifier.CODEC.parse(ops, modifier).getOrThrow());
            }
        }
        return new PlacedFeature(Holder.direct(selector(configured, definition)), modifiers);
    }

    // Match the soil carriers assigned by PredictionSoilReplay. Preserve the offset, negation and
    // conjunctions, including the redwood neighbour check and the distinction between grass and podzol.
    private static void carriers(JsonObject predicate) {
        if (predicate.has("predicates"))
            for (var child : predicate.getAsJsonArray("predicates")) carriers(child.getAsJsonObject());
        if (predicate.has("predicate")) carriers(predicate.getAsJsonObject("predicate"));
        if (predicate.has("state")) {
            var state = predicate.getAsJsonObject("state");
            if (state.get("Name").getAsString().startsWith("regions_unexplored:"))
                state.addProperty("Name", "minecraft:spruce_sapling");
        }
        if (predicate.has("tag") && predicate.get("tag").getAsString().equals(PINE_SOIL)) {
            predicate.remove("tag");
            predicate.addProperty("type", "minecraft:matching_blocks");
            var blocks = new JsonArray();
            for (String id : List.of("minecraft:coarse_dirt", "minecraft:dirt", "minecraft:podzol")) blocks.add(id);
            predicate.add("blocks", blocks);
        } else if (predicate.has("blocks")) {
            var blocks = predicate.get("blocks");
            if (blocks.isJsonArray() && blocks.getAsJsonArray().asList().stream()
                    .map(block -> block.getAsString()).toList().equals(PINE_GRASS))
                predicate.addProperty("blocks", "minecraft:grass_block");
            else if (blocks.isJsonPrimitive() && blocks.getAsString().equals("regions_unexplored:redwood_log"))
                predicate.addProperty("blocks", "minecraft:jungle_log");
        }
    }

    // Keep the actual Lithostitched feature/config classes and integer-weight selection.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ConfiguredFeature<?, ?> selector(JsonObject configured, JsonObject definition) throws Exception {
        var config = definition.getAsJsonObject("config");
        String kind;
        Object argument;
        Class<?> parameter;
        switch (definition.get("type").getAsString()) {
            case "lithostitched:placed" -> {
                kind = "SimplePlaced";
                parameter = Holder.class;
                argument = child(configured, config);
            }
            case "lithostitched:weighted_selector" -> {
                kind = "WeightedSelector";
                var weighted = loader.loadClass(LITHO + "api.util.Weighted").getConstructor(Object.class, int.class);
                var entries = new ArrayList<>();
                for (var value : config.getAsJsonArray("features")) {
                    var item = value.getAsJsonObject();
                    var entry = item.has("data") ? item.getAsJsonObject("data") : item;
                    int weight = item.has("weight") ? item.get("weight").getAsInt() : 1;
                    entries.add(weighted.newInstance(child(configured, entry), weight));
                }
                parameter = loader.loadClass(LITHO + "api.util.WeightedList");
                argument = parameter.getMethod("of", List.class).invoke(null, entries);
            }
            default -> throw new IllegalArgumentException("Expected a Lithostitched tree group " + definition);
        }
        String path = LITHO + "worldgen.feature.";
        var feature = (Feature) loader.loadClass(path + kind + "Feature").getConstructor().newInstance();
        var options = (FeatureConfiguration) loader.loadClass(path + "config." + kind + "Config")
                .getConstructor(parameter).newInstance(argument);
        return new ConfiguredFeature(feature, options);
    }

    private static Holder<PlacedFeature> child(JsonObject configured, JsonObject entry) throws Exception {
        if (!entry.getAsJsonArray("placement").isEmpty()) throw new IllegalArgumentException(entry.toString());
        String id = entry.get("feature").getAsString();
        var definition = configured.getAsJsonObject(id);
        var config = definition.getAsJsonObject("config");
        var log = switch (config.getAsJsonObject("trunk_provider").getAsJsonObject("state").get("Name").getAsString()) {
            case "regions_unexplored:redwood_log" -> Blocks.JUNGLE_LOG;
            case "regions_unexplored:pine_log" -> Blocks.SPRUCE_LOG;
            case "regions_unexplored:larch_log" -> id.contains("golden") ? Blocks.OAK_LOG : Blocks.DARK_OAK_LOG;
            case "minecraft:birch_log" -> Blocks.BIRCH_LOG;
            case "minecraft:oak_log" -> Blocks.OAK_LOG;
            default -> throw new IllegalArgumentException(id);
        };
        var leaves = log == Blocks.JUNGLE_LOG ? Blocks.JUNGLE_LEAVES : log == Blocks.SPRUCE_LOG ? Blocks.SPRUCE_LEAVES
                : log == Blocks.DARK_OAK_LOG ? Blocks.DARK_OAK_LEAVES : log == Blocks.BIRCH_LOG ? Blocks.BIRCH_LEAVES
                : Blocks.OAK_LEAVES;
        TrunkPlacer trunk;
        if (config.has("trunk_placer")) {
            var spec = config.getAsJsonObject("trunk_placer");
            trunk = spec.get("type").getAsString().equals("regions_unexplored:redwood")
                    ? (TrunkPlacer) decode(RU + "trunkplacer.RedwoodTrunkPlacer", spec)
                    : TrunkPlacer.CODEC.parse(JsonOps.INSTANCE, spec).getOrThrow();
        } else {
            // The two older RU features depend on the live mod's block and branch configuration.
            // Use their size range and the captured small shrub / birch aspen foliage and clearance.
            trunk = new StraightTrunkPlacer(config.get("minimum_size").getAsInt(), config.get("size_variation").getAsInt(), 0);
            String proxy = switch (definition.get("type").getAsString()) {
                case "regions_unexplored:tree_shrub" -> "oak_shrub_small";
                case "regions_unexplored:aspen_tree" -> "birch_aspen_2";
                default -> throw new IllegalArgumentException(id);
            };
            config = configured.getAsJsonObject("regions_unexplored:tree/" + proxy).getAsJsonObject("config");
        }
        var spec = config.getAsJsonObject("foliage_placer");
        String species = switch (spec.get("type").getAsString()) {
            case "regions_unexplored:redwood" -> "Redwood";
            case "regions_unexplored:fancy_pine" -> "FancyPine";
            case "regions_unexplored:skinny_pine" -> "SkinnyPine";
            case "regions_unexplored:aspen" -> "Aspen";
            default -> null;
        };
        var foliage = species == null ? FoliagePlacer.CODEC.parse(JsonOps.INSTANCE, spec).getOrThrow()
                : (FoliagePlacer) decode(RU + "foliageplacer." + species + "FoliagePlacer", spec);
        // Leave branch and hive decorators out of the isolated tree fixture.
        var builder = new TreeConfiguration.TreeConfigurationBuilder(BlockStateProvider.simple(log), trunk,
                BlockStateProvider.simple(leaves), foliage, FeatureSize.CODEC.parse(JsonOps.INSTANCE,
                config.get("minimum_size")).getOrThrow()).dirt(BlockStateProvider.CODEC.parse(JsonOps.INSTANCE,
                config.get("dirt_provider")).getOrThrow());
        if (config.get("ignore_vines").getAsBoolean()) builder.ignoreVines();
        if (config.get("force_dirt").getAsBoolean()) builder.forceDirt();
        return Holder.direct(new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.TREE, builder.build())), List.of()));
    }

    private static Object decode(String name, JsonObject config) throws Exception {
        var codec = (MapCodec<?>) loader.loadClass(name).getField("CODEC").get(null);
        return codec.codec().parse(JsonOps.INSTANCE, config).getOrThrow();
    }

    private static final class Loader extends ClassLoader {
        Loader() throws Exception {
            super(DensityBiomes.class.getClassLoader());
            // None of these S30 tags has vanilla members. Supply the three keys read by
            // RUTrunkPlacer and RedwoodTrunkPlacer without starting RU's registry bootstrap.
            var tags = List.of("REPLACEABLE_BY_SILT_DIRT", "REPLACEABLE_BY_PEAT_DIRT", "BRANCHES");
            var type = fields("net.regions_unexplored.registry.tag.RUBlockTags", TagKey.class, tags);
            for (String tag : tags) type.getField(tag).set(null, TagKey.create(Registries.BLOCK,
                    ResourceLocation.parse("regions_unexplored:" + tag.toLowerCase(java.util.Locale.ROOT))));
            var soils = List.of("PEAT_DIRT", "SILT_DIRT");
            var blocks = fields("net.regions_unexplored.registry.RUBlocks", Supplier.class, soils);
            for (String soil : soils) blocks.getField(soil).set(null, (Supplier<?>) () -> Blocks.DIRT);
        }

        private Class<?> fields(String name, Class<?> type, List<String> names) {
            var out = new ClassWriter(0);
            out.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
            for (String field : names) out.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, field,
                    Type.getDescriptor(type), null, null).visitEnd();
            out.visitEnd();
            return define(name, out.toByteArray());
        }

        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            String path = name.startsWith(LITHO) ? "vss.lithostitchedJar" : "replay.ru";
            if (!name.startsWith(LITHO) && !name.startsWith(RU)) throw new ClassNotFoundException(name);
            try (var zip = new ZipFile(System.getProperty(path))) {
                var entry = zip.getEntry(name.replace('.', '/') + ".class");
                if (entry == null) throw new ClassNotFoundException(name);
                try (var stream = zip.getInputStream(entry)) { return define(name, stream.readAllBytes()); }
            } catch (IOException e) { throw new ClassNotFoundException(name, e); }
        }
    }
}
