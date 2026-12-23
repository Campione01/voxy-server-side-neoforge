package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.Util;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.neoforged.neoforge.common.util.Lazy;

/**
 * The number a feature has within its generation step. The number seeds every placement of the feature, so a client that
 * numbers the same features differently plants all of them somewhere else. It follows from the order in which the server
 * lists its biomes and from its sorter, which mods replace, so the server's result travels instead of being repeated.
 */
public final class WorldgenFeatureSteps {
    /** Generator snapshot: per generation step, the server's features by number. */
    public static final String FIELD = "vss_feature_steps";
    private static final Field STEPS;

    static {
        try {
            STEPS = ChunkGenerator.class.getDeclaredField("featuresPerStep");
            STEPS.setAccessible(true);
        } catch (NoSuchFieldException changed) { throw new ExceptionInInitializerError(changed); }
    }

    private WorldgenFeatureSteps() { }

    /**
     * Either side: the numbering this generator places with, sorted on first use.
     * @throws IllegalStateException when the installed sorter cannot order the biomes' lists
     */
    @SuppressWarnings("unchecked")
    public static List<FeatureSorter.StepFeatureData> of(ChunkGenerator generator) {
        try {
            return ((Supplier<List<FeatureSorter.StepFeatureData>>) STEPS.get(generator)).get();
        } catch (IllegalAccessException impossible) { throw new AssertionError(impossible); }
    }

    /** Server: records the numbering. Without the field a client numbers the features on its own. */
    public static void write(JsonObject root, ChunkGenerator generator, RegistryAccess access) {
        List<FeatureSorter.StepFeatureData> steps;
        try {
            steps = of(generator);
        } catch (IllegalStateException unordered) {
            VSSLogger.warn("VSS cannot send this server's feature order; clients sort the features themselves", unordered);
            return;
        }
        var placed = access.registryOrThrow(Registries.PLACED_FEATURE);
        var result = new JsonArray();
        for (int step = 0; step < steps.size(); step++) {
            var names = new JsonArray();
            for (var feature : steps.get(step).features()) {
                var id = placed.getKey(feature);
                names.add(id != null ? id.toString() : inlineName(generator, step, feature, names.size()));
            }
            result.add(names);
        }
        root.add(FIELD, result);
    }

    /** Client: gives a rebuilt generator the server's numbering. The biomes in access must be the snapshot's. */
    public static void restore(JsonObject root, ChunkGenerator generator, RegistryAccess access) {
        if (!root.has(FIELD)) return;
        var placed = access.registryOrThrow(Registries.PLACED_FEATURE);
        var biomes = access.registryOrThrow(Registries.BIOME);
        var steps = new ArrayList<FeatureSorter.StepFeatureData>();
        int unknown = 0;
        for (var names : root.getAsJsonArray(FIELD)) {
            var features = new ArrayList<PlacedFeature>();
            for (var name : names.getAsJsonArray()) {
                var feature = resolve(name.getAsString(), steps.size(), placed, biomes);
                if (feature == null) {
                    // Keeps the number taken. No biome holds this feature, so nothing is planted for it.
                    feature = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.NO_OP, FeatureConfiguration.NONE)), List.of());
                    unknown++;
                }
                features.add(feature);
            }
            steps.add(new FeatureSorter.StepFeatureData(List.copyOf(features), Util.createIndexIdentityLookup(features)));
        }
        if (unknown > 0) VSSLogger.debug("VSS server feature order has " + unknown + " features without a registry entry");
        var numbering = List.copyOf(steps);
        try {
            // ChunkGenerator.refreshFeaturesPerStep expects a Lazy.
            STEPS.set(generator, Lazy.of(() -> numbering));
        } catch (IllegalAccessException impossible) { throw new AssertionError(impossible); }
    }

    /** A feature written directly into a biome has no id: name it by its first place, or by its number when no biome lists it. */
    private static String inlineName(ChunkGenerator generator, int step, PlacedFeature feature, int number) {
        for (var biome : generator.getBiomeSource().possibleBiomes()) {
            var lists = generator.getBiomeGenerationSettings(biome).features();
            if (biome.unwrapKey().isEmpty() || step >= lists.size()) continue;
            var list = lists.get(step);
            for (int slot = 0; slot < list.size(); slot++)
                if (list.get(slot).value() == feature) return biome.getRegisteredName() + '#' + slot;
        }
        return "unnamed#" + number;
    }

    private static PlacedFeature resolve(String name, int step, Registry<PlacedFeature> placed, Registry<Biome> biomes) {
        int mark = name.indexOf('#');
        if (mark < 0) return placed.get(ResourceLocation.tryParse(name));
        var biome = biomes.get(ResourceLocation.tryParse(name.substring(0, mark)));
        if (biome == null || step >= biome.getGenerationSettings().features().size()) return null;
        var list = biome.getGenerationSettings().features().get(step);
        int slot = Integer.parseInt(name.substring(mark + 1));
        // AppliedBiomeCodec can leave such a feature out; its place then holds one that has a number of its own.
        return slot < list.size() && list.get(slot).unwrapKey().isEmpty() ? list.get(slot).value() : null;
    }
}
