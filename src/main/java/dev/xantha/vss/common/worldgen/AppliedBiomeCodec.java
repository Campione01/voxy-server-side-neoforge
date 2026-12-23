package dev.xantha.vss.common.worldgen;

import com.mojang.serialization.Codec;
import dev.xantha.vss.common.VSSLogger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.GenerationStep;

/**
 * Biomes as the server plays them. The game's own codec writes a biome as its data pack defined it and leaves out what
 * biome modifiers added, removed or changed; a client without those features plants the wrong things. Reading is unchanged.
 */
public final class AppliedBiomeCodec {
    public static final Codec<Biome> CODEC = Biome.DIRECT_CODEC.xmap(Function.identity(), AppliedBiomeCodec::applied);

    private AppliedBiomeCodec() { }

    /** The biome itself while no modifier has run; otherwise a detached biome in the modified state. Never changes its argument. */
    static Biome applied(Biome biome) {
        var info = biome.modifiableBiomeInfo();
        var modified = info.getModifiedBiomeInfo();
        if (modified == null) return biome;
        var climate = modified.climateSettings();
        return new Biome.BiomeBuilder()
                .hasPrecipitation(climate.hasPrecipitation())
                .temperature(climate.temperature())
                .temperatureAdjustment(climate.temperatureModifier())
                .downfall(climate.downfall())
                .specialEffects(modified.effects())
                .generationSettings(encodable(modified.generationSettings()))
                // Prediction never spawns anything, and modifiers add far more spawns than features.
                .mobSpawnSettings(info.getOriginalBiomeInfo().mobSpawnSettings())
                .build();
    }

    private static BiomeGenerationSettings encodable(BiomeGenerationSettings settings) {
        var result = new BiomeGenerationSettings.PlainBuilder();
        for (int step = 0; step < settings.features().size(); step++)
            for (var feature : encodable(settings.features().get(step))) result.addFeature(step, feature);
        for (var step : GenerationStep.Carving.values())
            for (var carver : encodable(settings.getCarvers(step))) result.addCarver(step, carver);
        return result.build();
    }

    /**
     * The game's codec refuses a list that mixes entries with and without an id, and the client would lose the whole
     * biome. A modifier can add such an entry; it is left out where the list has others.
     */
    private static <T> List<Holder<T>> encodable(Iterable<Holder<T>> entries) {
        var all = new ArrayList<Holder<T>>();
        entries.forEach(all::add);
        var named = all.stream().filter(entry -> entry.kind() == Holder.Kind.REFERENCE).toList();
        if (named.isEmpty() || named.size() == all.size()) return all;
        VSSLogger.warn("VSS cannot send " + (all.size() - named.size()) + " worldgen entries that a biome modifier added without an id");
        return named;
    }
}
