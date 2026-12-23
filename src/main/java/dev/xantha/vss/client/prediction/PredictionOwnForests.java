package dev.xantha.vss.client.prediction;

import java.util.List;
import java.util.OptionalDouble;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/**
 * The forests of a generator that spreads, chooses and builds trees with feature types of its own. Those would ask a server or
 * start terrain, so distant planting replays them through this. Client side; one for each predicted world, used by every
 * planting thread. Nothing here starts terrain.
 */
interface PredictionOwnForests {
    /** A feature that a selector may choose, with its share where the place forbids nothing. */
    record Option(PlacedFeature feature, float share) { }

    /** Whether types of the generator place or build the feature or one it chooses from. Only its own places are then right. */
    boolean covers(PlacedFeature feature);

    /** Places in a chunk for each place the modifier is asked about, on average; empty when the modifier is not the generator's. */
    OptionalDouble mean(PlacementModifier modifier);

    /** The places in the chunk whose lowest corner is origin, with no height yet; null when the modifier does not spread over a chunk. */
    List<BlockPos> places(PlacementModifier modifier, BlockPos origin);

    /** What a selector of the generator chooses from; null when the feature is none, empty when its conditions are unknown. */
    List<Option> options(ConfiguredFeature<?, ?> feature);

    /** The choice for a root at pos, one block above the ground; null when nothing grows there. Draws from random as the generator does. */
    PlacedFeature choose(ConfiguredFeature<?, ?> selector, RandomSource random, BlockPos pos);

    /** Detached copies of a tree feature, each with one of the models it draws from, in that order; null when it is not the generator's. */
    List<ConfiguredFeature<?, ?>> models(ConfiguredFeature<?, ?> feature);

    /** The index in models of the tree with its root at pos, or -1 where it does not stand. Draws from random as the generator does. */
    int grow(ConfiguredFeature<?, ?> tree, WorldGenLevel level, RandomSource random, BlockPos pos);
}
