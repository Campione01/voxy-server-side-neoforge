package dev.xantha.vss.common.worldgen;

import com.mojang.serialization.Codec;
import java.util.function.Function;
import net.minecraft.world.level.biome.Biome;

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
                .generationSettings(modified.generationSettings())
                // Prediction never spawns anything, and modifiers add far more spawns than features.
                .mobSpawnSettings(info.getOriginalBiomeInfo().mobSpawnSettings())
                .build();
    }
}
