package dev.xantha.vss.client.prediction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Where a generator bares its steep ground after the surface rules, for predicted columns that have no chunk. A compatibility mod
 * answers it through {@link ClientTerrainSampler#bareGround}. Client side; every prediction worker may ask, several at a time.
 */
public interface PredictionBareGround {
    /** What the surface rules put below the top block of the column in question. Only valid during the call it is passed to. */
    interface Soil {
        /** @param depthBlocks blocks below the top block, from 1 on */
        BlockState below(int depthBlocks);
    }

    /**
     * A column too steep for its soil, or for snow on rock that has none.
     *
     * @param top its top block, never null; the same object as the one of the surface rules where the ground stays as it is
     * @param shedsSnow whether snow that falls there does not stay
     */
    record Bared(BlockState top, boolean shedsSnow) { }

    /**
     * The finished ground of a sampled column. May wait for the terrain of that place, as the read of the column's height did.
     *
     * @param top the place of the top block, dry and with a surface
     * @param rules what the surface rules put there
     * @return null where the ground stays as it is, and so does its snow
     */
    Bared sampled(BlockPos top, BlockState rules, Holder<Biome> biome, Soil soil);

    /**
     * The same for a root between the samples, from the heights around it alone. Never starts terrain and never waits.
     *
     * @param heights NaN where the ground is unknown
     * @return never null; the same object as rules where the ground stays as it is
     */
    BlockState between(BlockPos top, BlockState rules, Holder<Biome> biome, ClientTerrainSampler.GroundHeights heights);
}
