package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.function.BooleanSupplier;

/** Visit complete 64-block filtered regions without allocating a map or boxed point lists. */
final class FreeTerraForgedGrid {
    /** RTF is asked for its hydrology, and keeps it, in squares of this size. */
    private static final int INPUT_SQUARE_BLOCKS = 1024;
    /** A coarser grid has so few points in a region that finding out about each region would read most of the grid. */
    private static final int REGION_STEP_BLOCKS = 16;

    @FunctionalInterface interface Query { ClientColumnSample sample(int x, int z); }

    static boolean sample(int x, int z, int step, int width, int height,
                          ClientColumnSample[] target, int offset, int stride,
                          BooleanSupplier valid, Query query) {
        if (step <= 0) throw new IllegalArgumentException("FTF grid step must be positive");
        boolean transferable = LegacyGridWait.active();
        PredictionWorkDeferred deferred = null;
        LongOpenHashSet waitingSquares = null;
        for (int rz = 0; rz < height;) {
            int endZ = end(z, rz, step, height);
            for (int rx = 0; rx < width;) {
                int endX = end(x, rx, step, width);
                region:
                for (int dz = rz; dz < endZ; dz++) for (int dx = rx; dx < endX; dx++) {
                    if (!valid.getAsBoolean()) return false;
                    int i = offset + dz * stride + dx;
                    if (target[i] != null) continue;
                    int bx = x + dx * step, bz = z + dz * step;
                    if (waitingSquares != null && waitingSquares.contains(inputSquare(bx, bz))) break region;
                    if (transferable) LegacyGridWait.beginColumn(i, bx, bz);
                    try { target[i] = query.sample(bx, bz); }
                    catch (PredictionWorkDeferred waiting) {
                        // The rest of this region would wait for the same input, so finish the other regions instead.
                        // The grid as a whole has waited only since the last of its inputs was asked for.
                        if (deferred == null || waiting.waitedNanos < deferred.waitedNanos) deferred = waiting;
                        // A square can be decided in part. A coarse grid does without the rest of it for now.
                        if (step > REGION_STEP_BLOCKS && waiting.input) {
                            if (waitingSquares == null) waitingSquares = new LongOpenHashSet();
                            waitingSquares.add(inputSquare(bx, bz));
                        }
                        break region;
                    } finally { if (transferable) LegacyGridWait.endColumn(); }
                }
                rx = endX;
            }
            rz = endZ;
        }
        if (deferred != null) throw deferred;
        return true;
    }

    private static long inputSquare(int x, int z) {
        return PositionUtil.packPosition(Math.floorDiv(x, INPUT_SQUARE_BLOCKS), Math.floorDiv(z, INPUT_SQUARE_BLOCKS));
    }

    private static int end(int origin, int start, int step, int size) {
        int toBoundary = 64 - Math.floorMod(origin + start * step, 64);
        return Math.min(size, start + (toBoundary - 1) / step + 1);
    }

    private FreeTerraForgedGrid() {}
}
