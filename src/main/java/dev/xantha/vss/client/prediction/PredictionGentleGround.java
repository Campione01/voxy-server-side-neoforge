package dev.xantha.vss.client.prediction;

/**
 * Tells from the heights of a grid alone which of its columns lie on ground too gentle for what generators do to steep ground. The
 * slope of a preview costs more than the preview itself, and most ground needs none.
 */
final class PredictionGentleGround {
    /** Heights are whole blocks, so nearer columns say little about a slope. */
    private static final int REACH_BLOCKS = 4;
    /** Rise in blocks a block. Generators leave ground alone up to about twice this. */
    private static final float GENTLE_RISE = 0.4F;

    /**
     * @param grid samples on one side of the array, step blocks apart
     * @param at index of a column that has a sample
     * @return true if the ground rises and falls gently towards every neighbour that the grid has
     */
    static boolean at(ClientColumnSample[] samples, int grid, int step, int at) {
        int apart = Math.max(1, Math.ceilDiv(REACH_BLOCKS, step)), x = at % grid, z = at / grid;
        float most = GENTLE_RISE * apart * step;
        int height = samples[at].surfaceY();
        return (x < apart || near(samples[at - apart], height, most)) && (x + apart >= grid || near(samples[at + apart], height, most))
                && (z < apart || near(samples[at - apart * grid], height, most))
                && (z + apart >= grid || near(samples[at + apart * grid], height, most));
    }

    private static boolean near(ClientColumnSample sample, int height, float most) {
        return sample == null || Math.abs(sample.surfaceY() - height) <= most;
    }

    private PredictionGentleGround() { }
}
