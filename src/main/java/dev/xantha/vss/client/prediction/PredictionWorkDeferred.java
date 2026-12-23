package dev.xantha.vss.client.prediction;

/**
 * Yield a worker while shared chunk data or a native workspace is being built, or while terrain input is not decided yet.
 * The tile manager puts the tile back and offers it again after {@link #retryNanos}; the tile does not count as failed.
 */
public final class PredictionWorkDeferred extends RuntimeException {
    private static final long CONTENTION_RETRY_NANOS = 100_000_000L;
    static final long MIN_INPUT_RETRY_NANOS = 250_000_000L;
    private static final long MAX_INPUT_RETRY_NANOS = 10_000_000_000L, UNAVAILABLE_RETRY_NANOS = 60_000_000_000L;
    /**
     * How long a tile waits for its input before it shows provisional terrain instead. RTF decides an island within about five
     * seconds of being asked. A landmass that takes longer takes minutes, and nobody should look at a gap for that long.
     */
    static final long PATIENCE_NANOS = 10_000_000_000L;

    final long retryNanos;
    /** Terrain input is outstanding, as opposed to work that another prediction worker is about to finish. */
    final boolean input;
    /** How long that input has been outstanding, Long.MAX_VALUE if it is not coming. Negative for other work. */
    final long waitedNanos;

    PredictionWorkDeferred() { this(CONTENTION_RETRY_NANOS, false, -1); }

    private PredictionWorkDeferred(long retryNanos, boolean input, long waitedNanos) {
        super(null, null, false, false);
        this.retryNanos = retryNanos;
        this.input = input;
        this.waitedNanos = waitedNanos;
    }

    /** Whether the input may still turn up while somebody waits for it. */
    boolean coming() { return input && waitedNanos != Long.MAX_VALUE; }

    boolean outOfPatience() { return waitedNanos >= PATIENCE_NANOS; }

    /** The same wait for a tile that knows by itself when to look again, so that its other work is not held up. */
    PredictionWorkDeferred briefly() { return new PredictionWorkDeferred(CONTENTION_RETRY_NANOS, input, waitedNanos); }

    /**
     * For a terrain mod's prediction add-on: throw the result from a terrain read on a client prediction worker when the read
     * would have to wait for input that is still being prepared, such as river hydrology. Nothing read before that input is
     * decided may be kept. The caller asks for the input itself; VSS only repeats the read, after as long as the input has
     * been outstanding, at least a quarter of a second and at most ten seconds. A tile whose input has been outstanding for ten
     * seconds is drawn without it, and drawn again once the read succeeds.
     *
     * @param waitedNanos nanoseconds since the input was first asked for, 0 on the first request
     * @return a new signal, never null
     */
    public static PredictionWorkDeferred awaiting(long waitedNanos) {
        long waited = Math.max(0, waitedNanos);
        long retry = Math.clamp(waited, MIN_INPUT_RETRY_NANOS, MAX_INPUT_RETRY_NANOS);
        // Be back when the patience ends rather than up to as long again after it.
        if (waited < PATIENCE_NANOS) retry = Math.clamp(PATIENCE_NANOS - waited, MIN_INPUT_RETRY_NANOS, retry);
        return new PredictionWorkDeferred(retry, true, waited);
    }

    /**
     * Like {@link #awaiting}, for input that nothing is going to prepare any more as far as the caller can tell. The tile is
     * drawn without it at once. VSS repeats the read about once a minute, in case the input turns up after all.
     *
     * @return a new signal, never null
     */
    public static PredictionWorkDeferred unavailable() {
        return new PredictionWorkDeferred(UNAVAILABLE_RETRY_NANOS, true, Long.MAX_VALUE);
    }
}
