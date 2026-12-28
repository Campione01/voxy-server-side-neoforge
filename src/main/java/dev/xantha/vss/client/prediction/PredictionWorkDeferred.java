package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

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
    private static final long LATE_NANOS = 5_000_000_000L;
    /** For {@link PredictionInputWait#wanted}: a tile in the spyglass comes before the rest of the view. */
    static final int SCOPED_BAND = PredictionWorkView.VISIBLE - 1;

    final long retryNanos;
    /** Terrain input is outstanding, as opposed to work that another prediction worker is about to finish. */
    final boolean input;
    /** How long that input has been outstanding, Long.MAX_VALUE if it is not coming. Negative for other work. */
    final long waitedNanos;
    /** Tells when some of that input has arrived. Null if only reading again can tell. */
    final PredictionInputWait wait;

    PredictionWorkDeferred() { this(CONTENTION_RETRY_NANOS, false, -1, null); }

    /** A shared terrain lookup can deliver the producer's signal through join, get, or both. */
    public static RuntimeException signal(Throwable failure) {
        while ((failure instanceof CompletionException || failure instanceof ExecutionException) && failure.getCause() != null)
            failure = failure.getCause();
        return failure instanceof PredictionWorkDeferred || failure instanceof CancellationException
                ? (RuntimeException) failure : null;
    }

    static void rethrowSignal(Throwable failure) {
        var signal = signal(failure);
        if (signal != null) throw signal;
    }

    private PredictionWorkDeferred(long retryNanos, boolean input, long waitedNanos, PredictionInputWait wait) {
        super(null, null, false, false);
        this.retryNanos = retryNanos;
        this.input = input;
        this.waitedNanos = waitedNanos;
        this.wait = wait;
    }

    /** Whether the input may still turn up while somebody waits for it. */
    boolean coming() { return input && waitedNanos != Long.MAX_VALUE; }

    boolean outOfPatience() { return waitedNanos >= PATIENCE_NANOS; }

    /** The same wait for a tile that knows by itself when to look again, so that its other work is not held up. */
    PredictionWorkDeferred briefly() { return new PredictionWorkDeferred(CONTENTION_RETRY_NANOS, input, waitedNanos, wait); }

    /**
     * For a tile that is offered again after {@link #retryNanos}, whether it shows anything meanwhile or not. Its worker can be
     * late, but not by so much that the input should be kept for it.
     */
    void wantedAgain(boolean scoped, int band, double playerX, double playerZ) {
        if (wait != null) wait.wanted(scoped ? SCOPED_BAND : band, playerX, playerZ, retryNanos + LATE_NANOS);
    }

    /**
     * One signal for two parts of a tile that were put off, this one if the other is null. The tile as a whole has waited only
     * since the last of its inputs was asked for, but either of them gets it further.
     */
    PredictionWorkDeferred and(PredictionWorkDeferred other) {
        if (other == null) return this;
        var later = other.waitedNanos < waitedNanos ? other : this;
        var both = wait == null ? other.wait : other.wait == null ? wait : wait.and(other.wait);
        return later.wait == both ? later : new PredictionWorkDeferred(later.retryNanos, later.input, later.waitedNanos, both);
    }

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
    public static PredictionWorkDeferred awaiting(long waitedNanos) { return awaiting(waitedNanos, null); }

    /**
     * Like {@link #awaiting(long)}, for an add-on that can tell when the input is there. A tile that is drawn without it is read
     * again as soon as the wait says so, and otherwise only every few minutes in case the news was lost.
     *
     * @param wait for this read only, null if the add-on cannot tell after all
     * @return a new signal, never null
     */
    public static PredictionWorkDeferred awaiting(long waitedNanos, PredictionInputWait wait) {
        long waited = Math.max(0, waitedNanos);
        long retry = Math.clamp(waited, MIN_INPUT_RETRY_NANOS, MAX_INPUT_RETRY_NANOS);
        // Be back when the patience ends rather than up to as long again after it.
        if (waited < PATIENCE_NANOS) retry = Math.clamp(PATIENCE_NANOS - waited, MIN_INPUT_RETRY_NANOS, retry);
        return new PredictionWorkDeferred(retry, true, waited, wait);
    }

    /**
     * Like {@link #awaiting}, for input that nothing is going to prepare any more as far as the caller can tell. The tile is
     * drawn without it at once. VSS repeats the read about once a minute, in case the input turns up after all.
     *
     * @return a new signal, never null
     */
    public static PredictionWorkDeferred unavailable() {
        return new PredictionWorkDeferred(UNAVAILABLE_RETRY_NANOS, true, Long.MAX_VALUE, null);
    }
}
