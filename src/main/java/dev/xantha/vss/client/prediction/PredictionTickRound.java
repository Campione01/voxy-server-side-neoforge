package dev.xantha.vss.client.prediction;

/**
 * Spreads the periodic jobs of the client tick, so that the longest tick stays short. The clock or a change asks for a
 * job, and the jobs run in the order in which they were first asked for, as many in one tick as it has places.
 * Used on the client thread only.
 */
final class PredictionTickRound {
    enum Job { PLAN, DEMAND, SCHEDULE, CLEANUP }

    private final long[] asked = new long[Job.values().length]; // number of the first open request, 0 for none
    private long requests;
    private boolean spread;
    private int places = Integer.MAX_VALUE;

    /** Starts a tick that runs at most this many jobs. */
    void begin(int limit) {
        spread = true;
        places = limit;
    }

    /** Back to running every job at once, as outside a tick. */
    void end() {
        spread = false;
        places = Integer.MAX_VALUE;
    }

    boolean spread() { return spread; }

    void ask(Job job) {
        if (asked[job.ordinal()] == 0) asked[job.ordinal()] = ++requests;
    }

    /** Whether the job runs now. That answers its request; false leaves it waiting, or nobody asked for it. */
    boolean take(Job job) {
        long own = asked[job.ordinal()];
        if (own == 0) return false;
        int earlier = 0;
        for (long other : asked) if (other != 0 && other < own) earlier++;
        if (earlier >= places) return false;
        asked[job.ordinal()] = 0;
        places--;
        return true;
    }
}
