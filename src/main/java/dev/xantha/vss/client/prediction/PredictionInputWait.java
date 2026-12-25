package dev.xantha.vss.client.prediction;

/**
 * What one tile's put-off read waits for, implemented by the add-on that prepares the input, see
 * {@link PredictionWorkDeferred#awaiting(long, PredictionInputWait)}. With one of these the add-on learns which input is wanted
 * most, and VSS reads the tile again when some of it is there instead of every few seconds. Any thread calls the methods, VSS's
 * planner among them, so none may wait for anything.
 */
public interface PredictionInputWait {
    /** Whether part of the input has arrived, so that the next read gets further than the last. Asked several times a second. */
    boolean arrived();

    /**
     * The tile is still wanted, and is going to be read once this has {@link #arrived}. VSS repeats this a few times a second for
     * as long as it is so, also after the arrival.
     *
     * @param band 0 if the tile is in view, larger the less it matters to the view, smaller if the player looks at it in particular
     * @param playerX in blocks. A large tile can wait for input far apart, of which the nearest to the player comes first
     * @param playerZ in blocks
     * @param forNanos after so many nanoseconds without another call the tile is no longer wanted
     */
    void wanted(int band, double playerX, double playerZ, long forNanos);

    /**
     * One wait for two put-off reads of the same tile, which has arrived as soon as either has.
     *
     * @param other of the same add-on, not used any more after this
     * @return this or a new wait, never null
     */
    PredictionInputWait and(PredictionInputWait other);

    /** The tile has been read again, or is not going to be. What arrived for it alone need not be kept. May be called twice. */
    void close();
}
