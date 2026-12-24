package dev.xantha.vss.client.prediction;

/**
 * How deep a generator lays its natural snow and where it takes it away again, for predicted columns. A compatibility mod answers
 * it through {@link ClientTerrainSampler#snowDepth}. Whether it is cold enough for snow and what stands around is the caller's to
 * know. Client side; every prediction worker may ask, several at a time.
 */
public interface PredictionSnowDepth {
    /** The answer of {@link #openLayers} where the generator takes the snow away again and leaves the ground bare. */
    int SLIDES_OFF = 0;
    /** The answer of {@link #openLayers} for ground that is not the generator's own terrain: its snow stays one layer deep, and thins the snow around as bare ground does. */
    int OTHER_GROUND = -1;

    /**
     * The snow of a finished block column in the middle of open snow. May wait for the terrain there and fail with it, like exact
     * sampling.
     *
     * @param blockX world coordinate
     * @param surfaceY the block above the ground, where the snow lies
     * @param blockZ world coordinate
     * @return snow layers, 1 to 8, {@link #SLIDES_OFF} or {@link #OTHER_GROUND}
     */
    int openLayers(int blockX, int surfaceY, int blockZ);

    /**
     * Whether {@link #openLayers} would answer {@link #SLIDES_OFF}, for grids that show no depth. The same coordinates.
     *
     * @param finished whether the column has its finished ground. It may then wait like openLayers. For a preview it judges by the
     *                 terrain heights alone, starts no terrain, and answers false where they are unknown.
     */
    boolean slidesOff(int blockX, int surfaceY, int blockZ, boolean finished);

    /** The distance in blocks up to which ground without snow makes the snow around it thinner; 0 where it never does. */
    int reachBlocks();

    /**
     * The most snow layers, 1 to 8, of a column whose nearest ground without snow is this far away. Asks for no terrain.
     *
     * @param squaredDistanceBlocks the square of the distance between the two columns, from 1 to the square of {@link #reachBlocks}
     */
    int mostLayers(int squaredDistanceBlocks);
}
