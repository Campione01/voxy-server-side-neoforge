package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;

/** A fixed world-space line. Only the worker appends; the volatile index publishes complete rows. */
final class FlightPath {
    static final int ROW_STEPS = 5;
    static final int LENGTH = 4 * FlightPolicy.HORIZON;
    private static final int LANES = 3;
    private final Course start;
    private final int[] tops = new int[LENGTH / ROW_STEPS + 1];
    private volatile int last = -1;
    volatile boolean stopped;

    FlightPath(Course start) {
        this.start = start;
    }

    static int nextEnd(int offset, boolean catchingUp) {
        // The next queued packet can arrive before a worker gets another turn.
        if (offset == 0) return catchingUp ? FlightPolicy.HORIZON * 2 : FlightPolicy.HORIZON + ROW_STEPS;
        return (offset / FlightPolicy.HORIZON + 1) * FlightPolicy.HORIZON;
    }

    long[] points(int through) {
        long[] points = new long[(through / ROW_STEPS - last) * LANES];
        for (int i = 0; i < points.length; i++) {
            int step = (last + 1 + i / LANES) * ROW_STEPS;
            points[i] = FlightPolicy.point(start, step, i % LANES - 1);
        }
        return points;
    }

    void append(int[] heights) {
        int end = last;
        for (int i = 0; i < heights.length; i += LANES) {
            int top = Math.max(heights[i], Math.max(heights[i + 1], heights[i + 2]));
            if (top == FlightPolicy.UNKNOWN) {
                stopped = true;
                break;
            }
            tops[++end] = top;
        }
        last = end;
    }

    private double position(Course now) {
        return ((now.x() - start.x()) * start.dx() + (now.z() - start.z()) * start.dz())
                / (start.dx() * start.dx() + start.dz() * start.dz());
    }

    boolean refresh(Course now) {
        return position(now) >= LENGTH / 2 || stopped && last * ROW_STEPS < LENGTH;
    }

    int crossedTop(Course before, Course after) {
        double from = position(before), to = position(after);
        if (!(from >= 0 && from <= to && to <= last * ROW_STEPS - FlightPolicy.END_MARGIN_STEPS))
            return FlightPolicy.UNKNOWN;
        int top = Integer.MIN_VALUE;
        int through = (int)Math.ceil(to / ROW_STEPS);
        for (int i = (int)Math.floor(from / ROW_STEPS); i <= through; i++) top = Math.max(top, tops[i]);
        return top;
    }

    Scan view(Course now) {
        double at = position(now);
        int from = Math.max(0, (int)Math.floor(at / ROW_STEPS));
        int end = last;
        // Never use a distant peak until its interval intersects the current one-second lookahead.
        int through = (int)Math.ceil((at + FlightPolicy.HORIZON * (now.speed() / start.speed())) / ROW_STEPS);
        if (at < 0 || through > end || at > end * ROW_STEPS - FlightPolicy.END_MARGIN_STEPS)
            return new Scan(start, FlightPolicy.UNKNOWN, this);
        int top = Integer.MIN_VALUE;
        for (int i = from; i <= through; i++) top = Math.max(top, tops[i]);
        return new Scan(start, top, this);
    }
}
