package dev.xantha.vss.client.prediction;

/**
 * Yield a worker while shared chunk data or a native workspace is being built, or while terrain input is not decided yet.
 * The tile manager puts the tile back and offers it again after {@link #retryNanos}; the tile does not count as failed.
 */
public final class PredictionWorkDeferred extends RuntimeException {
    private static final long CONTENTION_RETRY_NANOS = 100_000_000L;
    private static final long MIN_INPUT_RETRY_NANOS = 250_000_000L, MAX_INPUT_RETRY_NANOS = 10_000_000_000L;

    final long retryNanos;
    /** Terrain input is outstanding, as opposed to work that another prediction worker is about to finish. */
    final boolean input;

    PredictionWorkDeferred() { this(CONTENTION_RETRY_NANOS, false); }

    private PredictionWorkDeferred(long retryNanos, boolean input) {
        super(null, null, false, false);
        this.retryNanos = retryNanos;
        this.input = input;
    }

    /**
     * For a terrain mod's prediction add-on: throw the result from a terrain read on a client prediction worker when the read
     * would have to wait for input that is still being prepared, such as river hydrology. Nothing read before that input is
     * decided may be kept. The caller asks for the input itself; VSS only repeats the read, after as long as the input has
     * been outstanding, at least a quarter of a second and at most ten seconds.
     *
     * @param waitedNanos nanoseconds since the input was first asked for, 0 on the first request
     * @return a new signal, never null
     */
    public static PredictionWorkDeferred awaiting(long waitedNanos) {
        return new PredictionWorkDeferred(Math.clamp(waitedNanos, MIN_INPUT_RETRY_NANOS, MAX_INPUT_RETRY_NANOS), true);
    }
}
