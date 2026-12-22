package dev.xantha.vss.client.prediction;

import java.util.Arrays;
import java.util.function.IntUnaryOperator;

/** Immutable vertical runs. Air is implicit; each run stores bottom, top, block and fluid kind. */
public final class PredictionColumnVolume {
    static final int MAX_RUNS = 4096;
    private static final int[] EMPTY_RUNS = new int[0];
    private static final PredictionColumnVolume EMPTY = new PredictionColumnVolume(EMPTY_RUNS);
    private static final ThreadLocal<RunBuffer> BUFFERS = ThreadLocal.withInitial(RunBuffer::new);

    // Two signed world endpoints biased by 96, a registry id, and the fluid kind.
    // The storage form is canonical, including for negative heights and large mod ids.
    private static final int BIAS = 96;
    private final int[] runs;
    // null: in-word ids; nonempty: parallel full ids; EMPTY_RUNS: original wide tuples.
    private final int[] blocks;
    private final int hash;

    private static final class RunBuffer {
        int[] values = new int[64];
        boolean inUse;
    }

    PredictionColumnVolume(int[] runs) {
        this(runs, runs == null ? -1 : runs.length);
    }

    static PredictionColumnVolume takeDecoded(int[] intervals) {
        return intervals.length == 0 ? EMPTY : new PredictionColumnVolume(intervals);
    }

    /** Public LOD integration factory; intervals are [bottom, top, block registry ID, fluid kind]. */
    public static PredictionColumnVolume ofRuns(int[] runs) { return new PredictionColumnVolume(runs); }

    // Copy directly from the live prefix of a scratch buffer. No scratch storage escapes.
    PredictionColumnVolume(int[] source, int length) {
        if (length < 0 || (length & 3) != 0 || length > MAX_RUNS * 4 || length > source.length)
            throw new IllegalArgumentException("Invalid column runs");
        int previous = Integer.MIN_VALUE, ids = 0, h = 1;
        for (int i = 0; i < length; i += 4) {
            int lo = source[i], hi = source[i+1], id = source[i+2], fluid = source[i+3];
            if (lo < previous || hi <= lo || id < 0 || fluid < 0 || fluid > 2)
                throw new IllegalArgumentException("Invalid column interval");
            previous = hi;
            ids |= id;
            h = (((h * 31 + lo) * 31 + hi) * 31 + id) * 31 + fluid;
        }
        hash = h;
        if (length != 0 && (source[0] < -BIAS || previous >= 512 - BIAS)) {
            runs = Arrays.copyOf(source, length);
            blocks = EMPTY_RUNS;
            return;
        }
        runs = new int[length / 4];
        blocks = ids < 4096 ? null : new int[runs.length];
        for (int j = 0; j < runs.length; j++) {
            int i = j << 2;
            runs[j] = (source[i] + BIAS) | (source[i+1] + BIAS) << 9
                    | (source[i+2] & 4095) << 18 | source[i+3] << 30;
            if (blocks != null) blocks[j] = source[i+2];
        }
    }

    static PredictionColumnVolume sample(int minY, int height, IntUnaryOperator blockAt, IntUnaryOperator fluidOf) {
        return sample(minY, height, blockAt, fluidOf, null);
    }

    static PredictionColumnVolume sample(int minY, int height, IntUnaryOperator blockAt,
                                         IntUnaryOperator fluidOf, PredictionColumnVolume adjacent) {
        if (height < 1 || height > MAX_RUNS || (long) minY + height > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Unsupported column height");
        RunBuffer buffer = BUFFERS.get();
        // Block queries may reenter sampling. Nested calls must not overwrite
        // the outer scan, and no scratch array may escape into a column.
        if (buffer.inUse) buffer = new RunBuffer();
        buffer.inUse = true;
        try {
            int[] result = buffer.values;
            int size = 0, start = minY, previous = -1;
            for (int offset = 0; offset <= height; offset++) {
                int y = minY + offset;
                if ((y & 15) == 0 && Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                int block = offset == height ? -1 : blockAt.applyAsInt(y);
                if (block == previous) continue;
                if (previous >= 0) {
                    if (size + 4 > result.length) {
                        int next = Math.min(MAX_RUNS * 4, Math.max(size + 4, result.length * 2));
                        buffer.values = result = Arrays.copyOf(result, next);
                    }
                    result[size++] = start; result[size++] = y;
                    result[size++] = previous; result[size++] = fluidOf.applyAsInt(previous);
                }
                start = y; previous = block;
            }
            if (size == 0) return EMPTY;
            // Compare the complete run stream, including caves, overhangs, materials and fluid kinds.
            if (adjacent != null && adjacent.matches(result, size)) return adjacent;
            return new PredictionColumnVolume(result, size);
        } finally {
            buffer.inUse = false;
        }
    }

    private boolean matches(int[] source, int length) {
        if (size() * 4 != length) return false;
        for (int j = 0; j < length; j += 4) {
            int i = j >> 2;
            if (bottom(i) != source[j] || top(i) != source[j+1]
                    || block(i) != source[j+2] || fluid(i) != source[j+3]) return false;
        }
        return true;
    }

    int size() { return blocks == EMPTY_RUNS ? runs.length / 4 : runs.length; }
    int bottom(int i) { return blocks == EMPTY_RUNS ? runs[i * 4] : (runs[i] & 511) - BIAS; }
    int top(int i) { return blocks == EMPTY_RUNS ? runs[i * 4 + 1] : ((runs[i] >>> 9) & 511) - BIAS; }
    int block(int i) {
        return blocks == null ? (runs[i] >>> 18) & 4095 : blocks == EMPTY_RUNS ? runs[i * 4 + 2] : blocks[i];
    }
    int fluid(int i) { return blocks == EMPTY_RUNS ? runs[i * 4 + 3] : runs[i] >>> 30; }
    int minY() { return size() == 0 ? 0 : bottom(0); }
    int maxY() { return size() == 0 ? 0 : top(size() - 1); }
    long bytes() {
        long array = 16L + 8L * ((runs.length + 1) / 2);
        return 24L + array + (blocks != null && blocks != EMPTY_RUNS ? array : 0);
    }

    int blockAt(int y) {
        for (int i = 0; i < size(); i++) {
            if (bottom(i) > y) break;
            if (top(i) > y) return block(i);
        }
        return ClientColumnSample.NO_BLOCK;
    }

    boolean occupied(int y, boolean solidOnly) {
        for (int i = 0; i < size(); i++) {
            if (bottom(i) > y) return false;
            if (top(i) > y && (!solidOnly || fluid(i) == 0)) return true;
        }
        return false;
    }

    static PredictionColumnVolume empty() { return EMPTY; }

    int highestSolid() {
        for (int i = size() - 1; i >= 0; i--) if (fluid(i) == 0) return i;
        return -1;
    }

    ClientColumnSample asSample() {
        int solid = highestSolid();
        int solidTop = solid < 0 ? minY() : top(solid);
        int block = solid < 0 ? ClientColumnSample.NO_BLOCK : block(solid);
        return new ClientColumnSample(solidTop, solidTop, -1, block, 0, 0, 0, 0, 0,
                block == ClientColumnSample.NO_BLOCK ? ClientColumnSample.FLAG_NO_SURFACE : 0,
                0, block, block, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, this);
    }

    @Override public boolean equals(Object other) {
        return this == other || other instanceof PredictionColumnVolume v && hash == v.hash
                && Arrays.equals(runs, v.runs) && Arrays.equals(blocks, v.blocks);
    }
    @Override public int hashCode() { return hash; }
}
