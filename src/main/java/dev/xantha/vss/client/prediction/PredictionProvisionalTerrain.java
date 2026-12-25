package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * Terrain shown where the generator has not decided its own yet, for RTF the rivers and lakes of a landmass it is still working
 * on. {@link ClientTerrainSampler#provisional()} samples it. One of these serves one tile manager, a {@link Build} one tile.
 *
 * <p>Coarse grids cover the view. They are drawn this way at once and without asking the generator: it works through requests in
 * their order, and the horizon is drawn before the player's surroundings. Finer grids, and coarse ones where a coarser tile
 * already shows the right terrain, ask and wait {@link PredictionWorkDeferred#PATIENCE_NANOS} first. The right terrain is never
 * replaced by this at the same spacing. A tile with such columns stays in memory only, grows no plants, and is read again until
 * it is right, see {@link Look}.
 */
final class PredictionProvisionalTerrain {
    /** The widest grid that waits. Coarser ones cover whatever the finer ones still wait for. */
    private static final int WAITING_STEP_BLOCKS = 16;
    /** Half as long again as a waiting tile lets pass at most between two reads, so that silence means that none is waiting. */
    private static final long QUIET_NANOS = 15_000_000_000L;
    /** For a tile that got some of its columns: the generator hands over what was asked for piece by piece. */
    private static final long PROGRESS_PAUSE_NANOS = 1_000_000_000L;
    /**
     * The tiles of one landmass read at different times, and the first one that turns right wakes the others. Also how long a coarse
     * tile lets the grids that wait go first once its own time has come.
     */
    private static final long LONGEST_PAUSE_NANOS = 30_000_000_000L;
    /** For a tile that is told when to read again, in case it is not told. */
    private static final long UNTOLD_PAUSE_NANOS = 120_000_000_000L;

    /** When a grid that waits was last put off by input that may still come. */
    private volatile long waitingNanos = System.nanoTime() - QUIET_NANOS;
    private final LongAdder grids = new LongAdder(), reads = new LongAdder(), replaced = new LongAdder();

    String diagnostics() {
        return "{grids=" + grids.sum() + ",reads=" + reads.sum() + ",replaced=" + replaced.sum() + "}";
    }

    /** What a tile with provisional columns still lacks, and when to read it again. */
    final class Look {
        /** Provisional columns of the sampled grid, at least one. */
        final int columns;
        private final boolean coarse;
        private int missing;
        /** Since when the tile has been trying to get them, on and off. */
        private long sinceNanos;
        private volatile long nextNanos;
        /** Leaves the generator to the grids that wait, for up to {@link #LONGEST_PAUSE_NANOS}: some landmasses take minutes. */
        private volatile boolean quietOnly;
        /** Tells when the columns that the last read left out can be had, null if only reading again can tell. */
        private volatile PredictionInputWait wait;
        private volatile long readNanos = System.nanoTime();

        private Look(int columns, boolean coarse, long sinceNanos, long nextNanos, PredictionInputWait wait) {
            this.columns = missing = columns;
            this.coarse = quietOnly = coarse;
            this.sinceNanos = sinceNanos;
            this.nextNanos = nextNanos;
            this.wait = wait;
        }

        /** Whether the tile is to be read again. Any thread. */
        boolean due(long nowNanos) {
            var wait = this.wait;
            // Input that is there already takes nothing from the grids that wait.
            if (wait != null && wait.arrived()) return nowNanos - readNanos >= PROGRESS_PAUSE_NANOS;
            long late = nowNanos - nextNanos;
            return late >= 0 && (!quietOnly || late >= LONGEST_PAUSE_NANOS || nowNanos - waitingNanos >= QUIET_NANOS);
        }

        /** The planner says from time to time that it would have the tile read if that were {@link #due}. Any thread. */
        void wanted(boolean scoped, int band, double playerX, double playerZ) {
            var wait = this.wait;
            if (wait == null) return;
            wait.wanted(scoped ? PredictionWorkDeferred.SCOPED_BAND : band, playerX, playerZ, QUIET_NANOS);
            // Such a grid no longer shows by its reads that it waits.
            if (!coarse && !wait.arrived()) waitingNanos = System.nanoTime();
        }

        private synchronized void wake(long nowNanos) {
            // The neighbours of the tile that turned right hear of their own input themselves.
            if (wait != null) return;
            sinceNanos = nextNanos = nowNanos;
            quietOnly = false;
        }

        private synchronized void closeWait() {
            if (wait != null) wait.close();
        }

        /** After a read that left so many columns missing: whether the others are worth a new tile, else when to read again. */
        private synchronized boolean improved(long nowNanos, int missing, PredictionWorkDeferred deferred) {
            boolean progress = missing < this.missing;
            this.missing = missing;
            long tried = nowNanos - sinceNanos;
            // A small tile whose columns are arriving is complete in a moment. A large one can need more than the generator
            // keeps in memory, so it holds on to what it has.
            if (missing < columns && tried >= PredictionWorkDeferred.PATIENCE_NANOS && deferred.outOfPatience()
                    && (coarse || !progress)) return true;
            if (deferred.wait == null) {
                long pause = progress ? PROGRESS_PAUSE_NANOS : Math.min(tried, deferred.waitedNanos);
                nextNanos = nowNanos + Math.clamp(pause, PredictionWorkDeferred.MIN_INPUT_RETRY_NANOS,
                        Math.max(LONGEST_PAUSE_NANOS, deferred.retryNanos));
            } else {
                // Without more news, show soon what has come and is not on screen.
                nextNanos = nowNanos + (missing < columns ? PredictionWorkDeferred.PATIENCE_NANOS : UNTOLD_PAUSE_NANOS);
            }
            quietOnly = coarse && !progress && deferred.outOfPatience();
            closeWait();
            wait = deferred.wait;
            readNanos = nowNanos;
            return false;
        }
    }

    /** When to read a tile again that has just been drawn without the input it was put off for. */
    private static long pauseNanos(PredictionWorkDeferred deferred) {
        return deferred.wait == null ? deferred.retryNanos : UNTOLD_PAUSE_NANOS;
    }

    /**
     * Whether a tile at its final spacing is to be built again: its surface is unfinished, or it is provisional and may be right
     * by now. Any thread.
     */
    static boolean unfinished(PredictionTile tile, long nowNanos) {
        var look = tile.data().provisional;
        return look == null ? PredictionSurfaceRefinement.pending(tile) : look.due(nowNanos);
    }

    /**
     * The caller holds the manager's monitor and has just put the tile in the place of the previous one, null if there was none.
     * A landmass is decided as a whole: once a tile is right, those around it are read at once instead of each in its own time.
     */
    void published(PredictionTile previous, PredictionTile tile, Map<PredictionTileKey, PredictionTile> residents) {
        var before = previous == null ? null : previous.data().provisional;
        if (before == null) return;
        var after = tile.data().provisional;
        if (after != before) before.closeWait();
        if (after != null && (tile.cellAxis() != previous.cellAxis() || after.columns >= before.columns)) return;
        if (after == null) replaced.increment();
        var key = tile.key();
        long now = System.nanoTime();
        for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++)
            wake(residents, key, key.tileX() + x, key.tileZ() + z, key.lod(), now);
        wake(residents, key, key.tileX() >> 1, key.tileZ() >> 1, key.lod() + 1, now);
        for (int child = 0; child < 4; child++)
            wake(residents, key, key.tileX() * 2 + (child & 1), key.tileZ() * 2 + (child >> 1), key.lod() - 1, now);
    }

    private static void wake(Map<PredictionTileKey, PredictionTile> residents, PredictionTileKey from,
                             int x, int z, int lod, long nowNanos) {
        var tile = residents.get(new PredictionTileKey(from.dimension(), x, z, lod));
        if (tile != null && tile.data().provisional != null && !tile.key().equals(from)) tile.data().provisional.wake(nowNanos);
    }

    /**
     * One build of a terrain grid by one worker. It is the build's own check that it is still wanted, which reaches the code that
     * samples the grid, and decides there what happens to columns that the sampler puts off.
     */
    final class Build implements BooleanSupplier {
        private final ClientTerrainSampler sampler;
        private final BooleanSupplier current;
        private final PredictionTileKey key;
        private final Map<PredictionTileKey, PredictionTile> residents;
        private final VssLodLayout layout;
        /** Spacing of the grid in blocks. */
        private final int step;
        /** Of the tile that the build replaces, null if that one is right or there is none. */
        private final Look look;
        private final boolean first, finer, dirty;
        private int columns;
        private long sinceNanos, nextNanos;
        /** For the provisional columns, null without them or if nothing tells when the right ones can be had. */
        private PredictionInputWait wait;

        /**
         * @param resident the tile that the build replaces, null without one
         * @param residents all of the manager's tiles, for any thread
         * @param cellAxis cells of the new grid along one side
         * @param dirty the resident lacks columns that the client has captured since
         * @param current whether the build is still wanted
         */
        Build(ClientTerrainSampler sampler, PredictionTileKey key, PredictionTile resident,
              Map<PredictionTileKey, PredictionTile> residents, VssLodLayout layout, int cellAxis, boolean dirty, BooleanSupplier current) {
            this.sampler = sampler;
            this.key = key;
            this.residents = residents;
            this.layout = layout;
            this.current = current;
            this.dirty = dirty;
            step = layout.tileBlocks(key.lod()) / cellAxis;
            look = resident == null ? null : resident.data().provisional;
            first = resident == null;
            finer = first || resident.cellAxis() < cellAxis;
        }

        @Override public boolean getAsBoolean() { return current.getAsBoolean(); }

        /** Whether the grid has provisional columns. No finish is due to it then, not even to its right ones. */
        boolean stoodIn() { return columns != 0; }

        /** For the new tile's data, null if all of its terrain is the generator's. */
        Look look() { return columns == 0 ? null : new Look(columns, coarse(), sinceNanos, nextNanos, wait); }

        private boolean coarse() { return step > WAITING_STEP_BLOCKS; }

        /** Whether a coarser tile already shows the right terrain all over this one, which then has been decided before. */
        private boolean covered() {
            for (int lod = key.lod() + 1; lod < layout.levelCount(); lod++) {
                int shift = lod - key.lod();
                var cover = residents.get(new PredictionTileKey(key.dimension(), key.tileX() >> shift, key.tileZ() >> shift, lod));
                if (cover == null) continue;
                if (cover.data().provisional == null) return true;
                int span = layout.tileBlocks(key.lod()), spacing = cover.spacingBlocks(), row = cover.cellAxis() + 1;
                int minX = key.tileX() * span - cover.baseBlockX(), minZ = key.tileZ() * span - cover.baseBlockZ();
                int maxX = Math.ceilDiv(minX + span, spacing), maxZ = Math.ceilDiv(minZ + span, spacing);
                for (int z = minZ / spacing; z <= maxZ; z++) for (int x = minX / spacing; x <= maxX; x++)
                    if (cover.samples()[z * row + x].terrainHint()) return false;
                return true;
            }
            return false;
        }

        /**
         * Completes a coarse grid with provisional columns right away, unless what the generator decides is known already.
         *
         * @param x block position of the grid's first column, in its margin
         * @return false if the grid is to be read from the generator
         */
        boolean begin(int x, int z, int size, ClientColumnSample[] samples, BooleanSupplier valid) {
            if (!coarse() || !(look != null ? finer || dirty : first && !covered())) return false;
            int last = (size - 1) * step;
            if (sampler.decided(x, z, x + last, z + last) || !fill(x, z, size, samples, valid)) return false;
            // The grids that wait are to ask before this one does.
            sinceNanos = nextNanos = System.nanoTime() + QUIET_NANOS;
            return true;
        }

        /**
         * For a grid whose sampler put off some of its columns, or the finish of a grid that has them all. Returns if the grid is
         * to be shown now; whatever was missing is provisional then.
         *
         * @throws PredictionWorkDeferred if the grid is to wait
         */
        void settle(PredictionWorkDeferred deferred, int x, int z, int size, ClientColumnSample[] samples, BooleanSupplier valid) {
            if (!deferred.input) throw deferred;
            long now = System.nanoTime();
            if (!coarse() && deferred.coming()) waitingNanos = now;
            int missing = 0;
            for (var sample : samples) if (sample == null) missing++;
            if (missing == 0) {
                // Right ground is worth a tile without its finish, but not the same tile over and over.
                if (finer || look != null || dirty) return;
                throw deferred;
            }
            if (finer) {
                if (!deferred.outOfPatience() && !(dirty && look != null)) throw deferred;
            } else if (look == null) {
                throw deferred;
            } else if (!dirty && !look.improved(now, missing, deferred)) {
                reads.increment();
                throw deferred.briefly();
            }
            if (!fill(x, z, size, samples, valid)) throw deferred;
            sinceNanos = now - Math.min(deferred.waitedNanos, LONGEST_PAUSE_NANOS);
            nextNanos = now + pauseNanos(deferred);
            wait = deferred.wait;
        }

        /** {@link PredictionSurfaceRefinement#completeGrid}, which takes the finished columns of every chunk. */
        void completeGrid(int baseX, int baseZ, int size, ClientColumnSample[] samples) {
            completeSlice(baseX, baseZ, size, samples, Long.MAX_VALUE, Integer.MAX_VALUE);
        }

        /**
         * A part of {@link #completeGrid} that ends when its time or its number of chunks is used up.
         *
         * @return false if chunks are left. A grid that is shown with provisional columns has none left
         */
        boolean completeSlice(int baseX, int baseZ, int size, ClientColumnSample[] samples, long budgetNanos, int maxChunks) {
            int x = baseX - VssLodLayout.SAMPLE_MARGIN * step, z = baseZ - VssLodLayout.SAMPLE_MARGIN * step;
            try {
                return PredictionSurfaceRefinement.completeChunks(sampler, baseX, baseZ, step, size, samples, this,
                        System::nanoTime, budgetNanos, maxChunks);
            } catch (PredictionWorkDeferred deferred) {
                // It stops at the first chunk that waits. The ground beyond it can be right already.
                if (deferred.outOfPatience() || look != null) {
                    try { sampler.sampleLodGridRequest(x, z, step, size, samples, true, this); }
                    catch (PredictionWorkDeferred ground) { deferred = ground; }
                }
                settle(deferred, x, z, size, samples, this);
                return true;
            }
        }

        /**
         * Puts provisional columns into the gaps of a grid, into all of them or none. False without a sampler for them.
         *
         * @throws PredictionWorkDeferred while that sampler is being built, and if the build is no longer wanted
         */
        private boolean fill(int x, int z, int size, ClientColumnSample[] samples, BooleanSupplier valid) {
            var source = sampler.provisional();
            if (source == null) return false;
            var drawn = samples.clone();
            source.sampleLodGridRequest(x, z, step, size, drawn, true, valid);
            for (var sample : drawn) if (sample == null) throw new PredictionWorkDeferred();
            int margin = VssLodLayout.SAMPLE_MARGIN * step;
            source.resolveBiomeIndices(drawn, size, x + margin, z + margin, step);
            source.finishWater(drawn, size, x + margin, z + margin, step);
            // As a preview, so that it reads no finished terrain, and only for the columns that will be used.
            for (int i = 0; i < drawn.length; i++)
                drawn[i] = samples[i] != null ? null : drawn[i].withFlags(drawn[i].flags() | ClientColumnSample.FLAG_APPROXIMATE);
            source.finishSnow(drawn, size, x + margin, z + margin, step);
            // Every column needs a biome of this sampler's palette, or it is asked about the biome there and puts the tile off.
            var palette = sampler.cacheBiomes();
            var names = source.cacheBiomes();
            var indices = palette.equals(names) ? null : sampler.cacheBiomeIndices();
            int marks = ClientColumnSample.FLAG_TERRAIN_HINT | ClientColumnSample.FLAG_APPROXIMATE
                    | (sampler.stagedSurface() ? ClientColumnSample.FLAG_SURFACE_PENDING : 0);
            int biome = 0;
            for (int i = 0; i < samples.length; i++) {
                if (samples[i] != null) continue;
                var sample = drawn[i];
                int index = sample.biomeIndex();
                if (indices != null) index = index < 0 || index >= names.size() ? -1 : indices.getOrDefault(names.get(index), -1);
                if (index >= 0 && index < palette.size() && !palette.get(index).isEmpty()) biome = index;
                samples[i] = (palette.isEmpty() ? sample : sample.withBiomeIndex(biome)).withFlags(sample.flags() | marks);
                columns++;
            }
            grids.increment();
            return true;
        }
    }

    /** The build whose check this is, null for any other check. */
    static Build of(BooleanSupplier current) { return current instanceof Build build ? build : null; }
}
