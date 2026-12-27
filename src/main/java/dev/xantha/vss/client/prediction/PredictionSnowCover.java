package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Surface rules precede FREEZE_TOP_LAYER. Preview snow only in the display projection. */
final class PredictionSnowCover {
    // Preserve the sampler's FLAG_SNOW. The second bit records whether the
    // verified result differs, so returning to raw terrain is lossless.
    private static final int WEATHER_VERIFIED = 1 << 17;
    private static final int WEATHER_DIFFERS = 1 << 15;
    private static final int WEATHER_MASK = WEATHER_VERIFIED | WEATHER_DIFFERS;

    static ClientColumnSample terrainSample(ClientColumnSample sample) {
        return verified(sample) ? weather(sample, 0) : sample;
    }

    // Only for pre-split, verified samples without an exterior profile.
    static ClientColumnSample legacyTerrainSample(ClientColumnSample sample) {
        return weather(sample, 0, WEATHER_MASK | (1 << 21));
    }

    static boolean verified(ClientColumnSample sample) {
        return sample != null && (sample.flags() & WEATHER_VERIFIED) != 0;
    }

    private static boolean verifiedSnow(ClientColumnSample sample) {
        return sample.snow() ^ ((sample.flags() & WEATHER_DIFFERS) != 0);
    }

    private static ClientColumnSample weather(ClientColumnSample s, int bits) {
        return weather(s, bits, WEATHER_MASK);
    }

    private static ClientColumnSample weather(ClientColumnSample s, int bits, int mask) {
        return new ClientColumnSample(s.surfaceY(), s.fluidY(), s.biomeIndex(), s.topBlockIndex(),
                s.structureIndex(), s.treeKind(), s.treeDensity(), s.treeHeight(), s.fluid(),
                (s.flags() & ~mask) | bits, s.groundFeatureKind(), s.underBlockIndex(), s.deepBlockIndex(),
                s.surfaceBottom(), s.lowerTop(), s.lowerBottom(), s.spanFloor(), s.volume());
    }

    /** Only a successful freeze pass owns the weather for its source chunk. */
    static ClientColumnSample[] withWeather(ClientColumnSample[] samples, Tile raw, PredictionVegetation.Tile plants,
                                            PredictionTileManager.PredictionTile retained) {
        int axis = raw.axis(), stride = axis + 1;
        if (samples.length != stride * stride) return samples;
        ClientColumnSample[] result = samples;
        var pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            int i = z * stride + x;
            var sample = samples[i];
            if (sample == null || sample.captured() || sample.cityGround()
                    || (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0) continue;
            int bx = raw.baseX() + x * raw.step(), bz = raw.baseZ() + z * raw.step();
            boolean snow;
            if (plants.weatherVerified(bx, bz)) {
                // Read the placement at this ground point before clipping or stripping.
                var state = plants.blocks().get(pos.set(bx, sample.surfaceY(), bz));
                snow = state != null && state.is(Blocks.SNOW);
            } else {
                // Only a missing source can inherit a proof for exactly the same point.
                var previous = plants.climateWeather(bx, bz) ? null : retainedWeather(retained, bx, sample.surfaceY(), bz);
                if (previous == null) {
                    if (verified(sample)) {
                        if (result == samples) result = samples.clone();
                        result[i] = terrainSample(sample);
                    }
                    continue;
                }
                snow = verifiedSnow(previous);
            }
            int bits = WEATHER_VERIFIED | (snow != sample.snow() ? WEATHER_DIFFERS : 0);
            if ((sample.flags() & WEATHER_MASK) == bits) continue;
            if (result == samples) result = samples.clone();
            result[i] = weather(sample, bits);
        }
        return result;
    }

    // Verification is chunk-wide, but the snow result belongs to a single point.
    private static ClientColumnSample retainedWeather(PredictionTileManager.PredictionTile previous,
                                                       int bx, int y, int bz) {
        if (previous == null) return null;
        int step = previous.spacingBlocks(), axis = previous.cellAxis();
        if (step <= 0 || previous.samples() == null || previous.samples().length != (axis + 1) * (axis + 1))
            return null;
        int dx = bx - previous.baseBlockX(), dz = bz - previous.baseBlockZ();
        if (dx < 0 || dz < 0 || dx >= axis * step || dz >= axis * step || dx % step != 0 || dz % step != 0)
            return null;
        var old = previous.samples()[dz / step * (axis + 1) + dx / step];
        return verified(old) && old.surfaceY() == y ? old : null;
    }

    // Keep the existing preview call sites and descriptors for weather hooks.
    // A nested publication must restore the outer worker's validity check.
    private static final ThreadLocal<BooleanSupplier> CURRENT = new ThreadLocal<>();
    private static final int BOX_BATCH = 256;

    static final class Scope implements AutoCloseable {
        private final BooleanSupplier previous = CURRENT.get();

        Scope(BooleanSupplier current) { CURRENT.set(current); }

        @Override public void close() {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static void check() {
        var current = CURRENT.get();
        if (Thread.currentThread().isInterrupted() || current != null && !current.getAsBoolean())
            throw new CancellationException("snow preview expired");
    }

    static Tile preview(Tile raw, ClientColumnSample[] samples, ClientTerrainSampler sampler, BooleanSupplier current) {
        try (var scope = new Scope(current)) {
            return preview(raw, samples, sampler);
        }
    }

    static Tile preview(Tile raw, ClientColumnSample[] samples, ClientTerrainSampler sampler) {
        return snowOver(raw, samples, sampler, false);
    }

    /**
     * The same snow from the biomes that the tile itself carries. A biome source may have to generate the terrain of a
     * place before it can name its biome, which takes minutes for a view restored from disk. Only crowns whose column
     * lies in another biome than they do can differ from {@link #preview}.
     */
    static Tile fromColumns(Tile raw, ClientColumnSample[] samples, ClientTerrainSampler sampler) {
        return snowOver(raw, samples, sampler, true);
    }

    private static Tile snowOver(Tile raw, ClientColumnSample[] samples, ClientTerrainSampler sampler, boolean columnBiomes) {
        check();
        int axis = raw.axis(), stride = axis + 1;
        if (samples == null || samples.length != stride * stride) {
            var display = crownSnow(raw, sampler, null, columnBiomes);
            check();
            return PredictionSnowDiagnostics.display(raw, display, sampler, null);
        }
        var pos = new BlockPos.MutableBlockPos();
        var indices = sampler.cacheBiomeIndices();
        Column[] columns = null;
        IdentityHashMap<Column, Column> covered = null;
        IdentityHashMap<Column, Column> dry = null;
        IdentityHashMap<Column, Column> delegated = null;
        java.util.BitSet snowBoxes = null;
        long extra = 0;
        String lastBiome = null;
        int index = -1;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            if (x == 0) check();
            var sample = samples[z * stride + x];
            if (sample == null || sample.captured() || sample.cityGround() || sample.hasFluid()
                    || !sample.hasSurface() || (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0) continue;
            // The generator takes snow off its slopes after the freeze step, whatever that step or the climate says of the point.
            boolean slides = sample.snowSlides();
            boolean checked = slides || verified(sample);
            boolean wet = !slides && checked && verifiedSnow(sample);
            if (checked && !wet && !sample.snow()) continue;
            int cell = z * axis + x;
            var column = raw.columns()[cell];
            int y = sample.surfaceY();
            boolean boxed = false;
            boolean bare = checked && !wet;
            if (wet) {
                if (snowBoxes == null) snowBoxes = matchingSnow(raw, raw.boxes(),
                        raw.cityFeatures() + raw.templateFeatures(), samples);
                boxed = snowBoxes.get(cell);
                if (!boxed && sample.snow()) continue;
            } else if (!checked) {
                if (lastBiome != column.biome()) {
                    lastBiome = column.biome();
                    index = indices.getOrDefault(lastBiome, -1);
                }
                // The terrain flag uses temperature alone. A cold, dry biome
                // may still forbid precipitation at the sampled surface.
                if (index < 0) continue;
                check();
                boolean snow = sampler.snowAt(index, pos.set(raw.baseX() + x * raw.step(), y, raw.baseZ() + z * raw.step()));
                if (snow == sample.snow()) continue;
                bare = !snow;
            }
            // Only a positive result handed to a box may come back after clipping.
            var cache = bare ? dry : boxed ? delegated : covered;
            var replacement = cache == null ? null : cache.get(column);
            if (replacement == null) {
                if (bare) {
                    replacement = removeSampleSnow(column, y, false);
                } else {
                    var snowy = sample.snow() ? column : cover(column, y, wet);
                    replacement = boxed ? removeSampleSnow(snowy, y, true) : snowy;
                }
                if (replacement == column) continue;
                if (columns == null) {
                    columns = raw.columns().clone();
                    extra = 128L + 8L * columns.length;
                }
                if (cache == null) {
                    cache = new IdentityHashMap<>();
                    if (bare) dry = cache;
                    else if (boxed) delegated = cache;
                    else covered = cache;
                }
                cache.put(column, replacement);
                extra += 184L + 8L * replacement.runs().size();
            }
            if (bare || checked || replacement.runs().getLast().bottom() == y) columns[cell] = replacement;
        }
        var display = columns == null ? raw : new Tile(raw.key(), raw.baseX(), raw.baseZ(), raw.span(), axis, raw.step(),
                columns, raw.features(), raw.terrainBytes() + extra, raw.surfaceComplete(), raw.cityFeatures(),
                raw.featureIndex(), raw.approximateDecorations(), raw.decorationStep(), raw.templateFeatures(), raw.levels());
        display = PredictionSnowLayers.withoutSlidSnow(crownSnow(display, sampler, samples, columnBiomes), samples);
        display = PredictionSnowLayers.lay(display, samples, sampler);
        check();
        return PredictionSnowDiagnostics.display(raw, display, sampler, samples);
    }

    // FREEZE_TOP_LAYER normally runs before the template and fallback are
    // composed. Emulate its snow pass on the display copy, never on cached
    // placement or on the verified ground-weather bits.
    static Tile crownSnow(Tile tile, ClientTerrainSampler sampler, ClientColumnSample[] samples) {
        return crownSnow(tile, sampler, samples, false);
    }

    private static Tile crownSnow(Tile tile, ClientTerrainSampler sampler, ClientColumnSample[] samples, boolean columnBiomes) {
        try (var biomes = columnBiomes ? PredictionCrownBiomes.ofColumns() : PredictionCrownBiomes.open(sampler)) {
            return crownSnow(tile, sampler, samples, biomes);
        }
    }

    private static Tile crownSnow(Tile tile, ClientTerrainSampler sampler, ClientColumnSample[] samples,
                                  PredictionCrownBiomes.Pass biomes) {
        check();
        if (!tile.hasVegetation()) return tile;
        int span = tile.span(), axis = tile.axis(), step = tile.step();
        var boxes = tile.boxes();
        // Highest motion-blocking box at each horizontal position. Zero means
        // no raised support; ground weather is already handled by preview().
        int[] support = new int[span * span];
        var blocked = new java.util.BitSet();
        var existingSnow = new java.util.BitSet();
        var lowerSnow = new java.util.BitSet();
        int placementStart = tile.cityFeatures() + tile.templateFeatures();
        for (int i = 0; i < boxes.size(); i++) {
            if (i % BOX_BATCH == 0) check();
            var state = boxes.state(i);
            if (!state.blocksMotion() && state.getFluidState().isEmpty()) continue;
            int top = boxes.coordinate(i, 4);
            int z0 = boxes.coordinate(i, 2);
            for (int z = z0; z < boxes.coordinate(i, 5); z++) {
                if (z != z0) check();
                for (int x = boxes.coordinate(i, 0); x < boxes.coordinate(i, 3); x++) {
                    int at = z * span + x;
                    if (support[at] == 0 || top >= boxes.coordinate(support[at]-1, 4))
                        support[at] = i + 1;
                }
            }
        }
        // Check the target air block separately: snow already present or a
        // plant occupying that block prevents a second placement.
        for (int i = 0; i < boxes.size(); i++) {
            if (i % BOX_BATCH == 0) check();
            var state = boxes.state(i);
            if (state.isAir() || state.blocksMotion() || !state.getFluidState().isEmpty()) continue;
            boolean placedLayer = step > 1 && i >= placementStart && state.is(Blocks.SNOW)
                    && state.getValue(BlockStateProperties.LAYERS) == 1 && boxes.coordinate(i,4) == boxes.coordinate(i,1)+1;
            int z0 = boxes.coordinate(i, 2);
            for (int z = z0; z < boxes.coordinate(i, 5); z++) {
                if (z != z0) check();
                for (int x = boxes.coordinate(i, 0); x < boxes.coordinate(i, 3); x++) {
                    int at = z * span + x;
                    if (support[at] == 0) continue;
                    int h = boxes.coordinate(support[at]-1, 4);
                    if (boxes.coordinate(i, 1) <= h && h < boxes.coordinate(i, 4)) {
                        blocked.set(at);
                        if (state.is(Blocks.SNOW)) existingSnow.set(at);
                    } else if (placedLayer && boxes.coordinate(i,1) < h && (x % step != 0 || z % step != 0)) {
                        // The coarse sample belongs to another XZ. This column's
                        // actual freeze layer can be below even a low overhang.
                        lowerSnow.set(at);
                    }
                }
            }
        }
        check();
        var indices = sampler.cacheBiomeIndices();
        check();
        var pos = new BlockPos.MutableBlockPos();
        var valid = new IdentityHashMap<net.minecraft.world.level.block.state.BlockState, Boolean>();
        var covered = new java.util.BitSet();
        var displaced = new java.util.BitSet();
        for (int z = 0; z < span; z++) {
            check();
            for (int x = 0; x < span; x++) {
                int at = z * span + x;
                int box = support[at] - 1;
                if (box >= tile.cityFeatures()) {
                    int h = boxes.coordinate(box, 4);
                    var state = boxes.state(box);
                    if ((!blocked.get(at) || existingSnow.get(at)) && state.getFluidState().isEmpty() && !state.is(Blocks.SNOW)
                            && valid.computeIfAbsent(state, s -> PredictionMaterialPalette.supportsSnow(
                                    BuiltInRegistries.BLOCK.getId(s.getBlock())))) {
                        int cx = x / step, cz = z / step;
                        var column = tile.columns()[cz * axis + cx];
                        var sample = samples == null ? null : samples[cz * (axis + 1) + cx];
                        int wx = tile.baseX() + x, wz = tile.baseZ() + z;
                        int ground = column.runs().isEmpty() ? Integer.MIN_VALUE : column.runs().getLast().top()
                                + tile.previewOffset(column, wx, wz, 1);
                        // The local freeze checked the ground before neighbouring edits were merged.
                        // Keep its result for the ground, even when a higher leaf now owns the sky.
                        boolean leaf = state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock
                                || state.is(net.minecraft.tags.BlockTags.LEAVES);
                        boolean tree = leaf || state.is(net.minecraft.tags.BlockTags.LOGS);
                        boolean checked = verified(sample);
                        boolean localGround = checked && !sample.captured() && lowerSnow.get(at);
                        boolean raised = leaf && checked && (localGround || h > sample.surfaceY());
                        if ((h > ground || localGround) && (!checked || raised)
                                && (sample == null || (!sample.captured() || tree)
                                && !sample.cityGround() && (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) == 0)) {
                            if (existingSnow.get(at)) {
                                if (raised && !sample.captured()) displaced.set(at);
                                continue;
                            }
                            int biome = biomes.index(pos.set(wx, h, wz), indices, column.biome());
                            if (biome >= 0 && sampler.snowAt(biome, pos)) {
                                covered.set(at);
                                if (raised && !sample.captured()) displaced.set(at);
                            }
                        }
                    }
                }
            }
        }
        check();
        Column[] columns = tile.columns();
        int lastRow = -1;
        long bytes = tile.terrainBytes();
        // A stripped record may supply a ground run instead of a freeze box.
        // Hide that run only at its own sample point, and retain it for clipping.
        for (int at = displaced.nextSetBit(0); at >= 0; at = displaced.nextSetBit(at+1)) {
            int x = at % span, z = at / span;
            if (z != lastRow) { check(); lastRow = z; }
            if (x % step != 0 || z % step != 0) continue;
            int cell = z/step * axis + x/step;
            var column = columns[cell];
            if (column.runs().isEmpty() || !column.runs().getLast().state().is(Blocks.SNOW)) continue;
            int y = samples[z/step * (axis+1) + x/step].surfaceY();
            var bare = removeSampleSnow(column, y, true);
            if (bare == column) continue;
            if (columns == tile.columns()) {
                columns = columns.clone();
                bytes += 128L + 8L * columns.length;
            }
            columns[cell] = bare;
            bytes += 184L + 8L * bare.runs().size();
        }
        var output = withoutBuriedSnow(tile, samples, displaced, support);
        if (output == null && covered.isEmpty() && columns == tile.columns()) return tile;
        if (output == null && !covered.isEmpty()) {
            output = new PredictionVoxyBoxes.Builder();
            copyBoxes(output, boxes, 0, boxes.size());
        }
        lastRow = -1;
        for (int at = covered.nextSetBit(0); at >= 0; ) {
            int x = at % span, z = at / span, h = boxes.coordinate(support[at]-1, 4);
            if (z != lastRow) { check(); lastRow = z; }
            int end = at + 1;
            while (end < (z+1)*span && covered.get(end) && boxes.coordinate(support[end]-1, 4) == h) end++;
            output.add(x, h, z, x+end-at, h+1, z+1, Blocks.SNOW.defaultBlockState());
            at = covered.nextSetBit(end);
        }
        check();
        var levels = tile.levels();
        if (levels != null) {
            levels = new PredictionFarProjection.Levels(
                    snowLayer(tile, levels.eight(), 8, support, covered),
                    snowLayer(tile, levels.sixteen(), 16, support, covered),
                    levels.bottom(), levels.top(), levels.surface());
        }
        return new Tile(tile.key(), tile.baseX(), tile.baseZ(), span, axis, step,
                columns, output == null ? boxes : output.build(), bytes, tile.surfaceComplete(), tile.cityFeatures(),
                null, tile.approximateDecorations(), tile.decorationStep(), tile.templateFeatures(), levels);
    }

    // Large template prefixes can take longer to repack than to sample.
    private static void copyBoxes(PredictionVoxyBoxes.Builder target, PredictionVoxyBoxes boxes, int from, int to) {
        while (from < to) {
            check();
            int end = Math.min(from + BOX_BATCH, to);
            target.addRange(boxes, from, end);
            from = end;
        }
    }

    // Only predicted freeze boxes may move. Preserve the city/template prefix and
    // split a packed snow rectangle around the individual overhanging columns.
    private static PredictionVoxyBoxes.Builder withoutBuriedSnow(Tile tile, ClientColumnSample[] samples,
                                                                  java.util.BitSet displaced, int[] support) {
        if (displaced.isEmpty()) return null;
        var boxes = tile.boxes();
        PredictionVoxyBoxes.Builder result = null;
        int start = 0, step = tile.step();
        for (int i = tile.cityFeatures()+tile.templateFeatures(); i < boxes.size(); i++) {
            if (i % BOX_BATCH == 0) check();
            if (!boxes.state(i).is(Blocks.SNOW)) continue;
            int x0 = boxes.coordinate(i,0), y = boxes.coordinate(i,1), z0 = boxes.coordinate(i,2);
            int x1 = boxes.coordinate(i,3), z1 = boxes.coordinate(i,5);
            if (boxes.coordinate(i,4) != y+1) continue;
            int firstRow = z0;
            for (int z = z0; z < z1; z++) {
                if (z != z0) check();
                int left = x0;
                for (int x = x0; x < x1; x++) {
                    int at = z * tile.span() + x;
                    if (!displaced.get(at)) continue;
                    // At the sample itself only the verified height is delegated.
                    // Elsewhere the one-layer placement has its own exact Y.
                    if (x % step == 0 && z % step == 0) {
                        if (y != samples[z/step * (tile.axis()+1) + x/step].surfaceY()) continue;
                    } else if (y >= boxes.coordinate(support[at]-1,4)
                            || boxes.state(i).getValue(BlockStateProperties.LAYERS) != 1) continue;
                    if (result == null) result = new PredictionVoxyBoxes.Builder();
                    if (start <= i) {
                        copyBoxes(result, boxes, start, i);
                        start = i+1;
                    }
                    if (firstRow < z) result.add(x0,y,firstRow,x1,y+1,z,boxes.state(i));
                    firstRow = z+1;
                    if (left < x) result.add(left,y,z,x,y+1,z+1,boxes.state(i));
                    left = x+1;
                }
                if (left > x0 && left < x1) result.add(left,y,z,x1,y+1,z+1,boxes.state(i));
            }
            if (firstRow > z0 && firstRow < z1) result.add(x0,y,firstRow,x1,y+1,z1,boxes.state(i));
        }
        if (result != null) copyBoxes(result, boxes, start, boxes.size());
        return result;
    }

    // Project the weather onto the same exposed representative as the
    // template. A packed cell has an aligned top, not the fine support Y.
    private static PredictionVoxyBoxes snowLayer(Tile tile, PredictionVoxyBoxes layer, int step,
                                                 int[] support, java.util.BitSet covered) {
        PredictionVoxyBoxes.Builder result = null;
        int start = 0;
        for (int i = 0; i < layer.size(); i++) {
            if (i % BOX_BATCH == 0) check();
            int x = layer.coordinate(i, 0), y = layer.coordinate(i, 1), z = layer.coordinate(i, 2);
            int probe = PredictionFarDecoration.probe(Math.floorDiv(tile.baseX() + x, step),
                    Math.floorDiv(tile.baseZ() + z, step), step);
            int at = (z + (probe >>> 16)) * tile.span() + x + (probe & 65535);
            if (!covered.get(at)) continue;
            int h = tile.boxes().coordinate(support[at]-1, 4);
            if (h <= y || h > y + step) continue;
            if (result == null) result = new PredictionVoxyBoxes.Builder();
            copyBoxes(result, layer, start, i);
            result.add(x, y, z, x+step, y+step, z+step, Blocks.SNOW.defaultBlockState());
            start = i + 1;
        }
        if (result == null) return layer;
        copyBoxes(result, layer, start, layer.size());
        return result.build();
    }

    // Match the sample point and height, not just any snow in the same
    // chunk. A city roof or a snow-covered tree does not own ground snow.
    private static java.util.BitSet matchingSnow(Tile tile, PredictionVoxyBoxes boxes, int start,
                                                  ClientColumnSample[] samples) {
        var matches = new java.util.BitSet();
        int step = tile.step(), axis = tile.axis();
        for (int i = start; i < boxes.size(); i++) {
            if (samples != null && (i - start) % BOX_BATCH == 0) check();
            if (!boxes.state(i).is(Blocks.SNOW)) continue;
            int x0 = Math.max(0, Math.ceilDiv(boxes.coordinate(i, 0), step));
            int z0 = Math.max(0, Math.ceilDiv(boxes.coordinate(i, 2), step));
            int x1 = Math.min(axis, Math.ceilDiv(boxes.coordinate(i, 3), step));
            int z1 = Math.min(axis, Math.ceilDiv(boxes.coordinate(i, 5), step));
            for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
                if (samples != null && x == x0 && z != z0) check();
                int cell = z * axis + x;
                int y;
                if (samples != null) {
                    var sample = samples[z * (axis + 1) + x];
                    if (sample == null) continue;
                    y = sample.surfaceY();
                } else {
                    var original = tile.columns()[cell].sampledSnow();
                    if (original == null) continue;
                    y = original.runs().getLast().bottom();
                }
                // During clipping a retained crown layer still hides its delegated ground run.
                if ((samples == null || boxes.coordinate(i, 1) <= y) && y < boxes.coordinate(i, 4)) matches.set(cell);
            }
        }
        return matches;
    }

    // Window changes reuse the resident preview without re-running weather.
    static Column[] afterClip(Tile tile, PredictionVoxyBoxes kept, int start) {
        Column[] result = tile.columns();
        java.util.BitSet matches = null;
        for (int i = 0; i < result.length; i++) {
            var original = result[i].sampledSnow();
            if (original == null) continue;
            if (matches == null) matches = matchingSnow(tile, kept, start, null);
            if (matches.get(i)) continue;
            if (result == tile.columns()) result = result.clone();
            result[i] = original;
        }
        return result;
    }

    // A FLAG_SNOW column may already contain a synthetic layer. Actual snow
    // from the feature is in the independent boxes and remains untouched.
    private static Column removeSampleSnow(Column column, int y, boolean restoreOnClip) {
        var runs = column.runs();
        var result = new ArrayList<>(runs);
        if (!result.removeIf(run -> run.bottom() == y && run.top() == y + 1 && run.state().is(Blocks.SNOW))) return column;
        for (int i = 0; i < result.size(); i++) {
            var run = result.get(i);
            if (run.top() == y && run.state().hasProperty(BlockStateProperties.SNOWY))
                result.set(i, new Run(run.bottom(), y, run.state().setValue(BlockStateProperties.SNOWY, false)));
        }
        return new Column(List.copyOf(result), column.biome(), restoreOnClip ? column : null, column.cityGround());
    }

    private static Column cover(Column column, int y, boolean verified) {
        var runs = column.runs();
        int cap = -1;
        for (int i = 0; i < runs.size(); i++) {
            var run = runs.get(i);
            if (run.top() > y) return column;
            if (run.top() == y) cap = i;
        }
        if (cap < 0) return column;
        var top = runs.get(cap);
        var state = top.state();
        if (state.isAir() || !state.getFluidState().isEmpty() || state.is(Blocks.SNOW) || state.is(Blocks.SNOW_BLOCK)
                || state.is(Blocks.POWDER_SNOW) || !verified && !PredictionMaterialPalette.supportsSnow(BuiltInRegistries.BLOCK.getId(state.getBlock()))) return column;
        var result = new ArrayList<>(runs);
        if (state.hasProperty(BlockStateProperties.SNOWY)) {
            if (top.bottom() < y - 1) result.set(cap, new Run(top.bottom(), y - 1, state));
            else result.remove(cap);
            result.add(new Run(y - 1, y, state.setValue(BlockStateProperties.SNOWY, true)));
        }
        result.add(new Run(y, y + 1, Blocks.SNOW.defaultBlockState()));
        return new Column(List.copyOf(result), column.biome(), column.cityGround());
    }
}
