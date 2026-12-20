package dev.xantha.vss.compat.confluence;

import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.client.prediction.feature.PredictionLevelDimension;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;

/** Only the two values consumed by PineTreeFeature. No server is attached to the stamp. */
public final class PinePrediction {
    private PinePrediction() {}

    public static ResourceKey<Level> dimension(WorldGenLevel level) {
        if (!(level instanceof FeatureStampLevel)) return level.getLevel().dimension();
        var dimension = PredictionLevelDimension.of(level);
        // Unidentified stamps cannot claim Confluence's overworld.
        return dimension == null ? null : ResourceKey.create(Registries.DIMENSION, dimension);
    }

    public static boolean generationRegion(WorldGenLevel level) {
        return level instanceof WorldGenRegion || level instanceof FeatureStampLevel;
    }
}
