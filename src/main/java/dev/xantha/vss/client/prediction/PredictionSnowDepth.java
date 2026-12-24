package dev.xantha.vss.client.prediction;

/**
 * How deep a generator lays its natural snow, for predicted columns. A compatibility mod answers it through
 * {@link ClientTerrainSampler#snowDepth}. Client side; every prediction worker may ask, several at a time.
 */
public interface PredictionSnowDepth {
    /** The answer of {@link Chunk#openLayers} where the generator takes the snow away again and leaves the ground bare. */
    int SLIDES_OFF = 0;
    /** The answer of {@link Chunk#openLayers} for ground that is not the generator's own terrain: its snow stays one layer deep, and thins the snow around as bare ground does. */
    int OTHER_GROUND = -1;

    /** The snow of one chunk, for the thread that asked for it and only until that thread asks for another. */
    @FunctionalInterface
    interface Chunk {
        /**
         * The snow of a block column in the middle of open snow. Whether it is cold enough there and what stands around is the
         * caller's to know.
         *
         * @param blockX world coordinate inside the chunk
         * @param surfaceY the block above the ground, where the snow lies
         * @param blockZ world coordinate inside the chunk
         * @return snow layers, 1 to 8, {@link #SLIDES_OFF} or {@link #OTHER_GROUND}
         */
        int openLayers(int blockX, int surfaceY, int blockZ);
    }

    /** May wait for the terrain of that chunk and fail with it, like exact sampling. Never null. */
    Chunk chunk(int chunkX, int chunkZ);

    /** The distance in blocks up to which ground without snow makes the snow around it thinner; 0 where it never does. */
    int reachBlocks();

    /**
     * The most snow layers, 1 to 8, of a column whose nearest ground without snow is this far away. Asks for no terrain.
     *
     * @param squaredDistanceBlocks the square of the distance between the two columns, from 1 to the square of {@link #reachBlocks}
     */
    int mostLayers(int squaredDistanceBlocks);
}
