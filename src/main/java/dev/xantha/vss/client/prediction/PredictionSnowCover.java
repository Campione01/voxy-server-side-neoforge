package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Surface rules precede FREEZE_TOP_LAYER. Preview snow only in the display projection. */
final class PredictionSnowCover {
    // Mesh samples already survive a voxel round trip. Never put this bit in the
    // raw terrain grid: a later placement can have a different capture mask.
    private static final int WEATHER_VERIFIED = 1 << 17;

    static ClientColumnSample terrainSample(ClientColumnSample sample) {
        return verified(sample) ? toggleWeather(sample) : sample;
    }

    private static boolean verified(ClientColumnSample sample) {
        return sample != null && (sample.flags() & WEATHER_VERIFIED) != 0;
    }

    private static ClientColumnSample toggleWeather(ClientColumnSample s) {
        return new ClientColumnSample(s.surfaceY(), s.fluidY(), s.biomeIndex(), s.topBlockIndex(),
                s.structureIndex(), s.treeKind(), s.treeDensity(), s.treeHeight(), s.fluid(),
                s.flags() ^ WEATHER_VERIFIED, s.groundFeatureKind(), s.underBlockIndex(), s.deepBlockIndex(),
                s.surfaceBottom(), s.lowerTop(), s.lowerBottom(), s.spanFloor(), s.volume());
    }

    /** Only a successful freeze pass owns the weather for its source chunk. */
    static ClientColumnSample[] withWeather(ClientColumnSample[] samples, Tile raw, PredictionVegetation.Tile plants,
                                            PredictionTileManager.PredictionTile retained) {
        int axis = raw.axis(), stride = axis + 1;
        if (samples.length != stride * stride) return samples;
        ClientColumnSample[] result = samples;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            int i = z * stride + x;
            var sample = samples[i];
            if (sample == null || sample.captured() || sample.cityGround()
                    || (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0) continue;
            int bx = raw.baseX() + x * raw.step(), bz = raw.baseZ() + z * raw.step();
            boolean checked = plants.weatherVerified(bx, bz) || retainedWeather(retained, bx, bz);
            if (checked == verified(sample)) continue;
            if (result == samples) result = samples.clone();
            result[i] = toggleWeather(sample);
        }
        return result;
    }

    private static boolean retainedWeather(PredictionTileManager.PredictionTile previous, int bx, int bz) {
        if (previous == null) return false;
        int step = previous.spacingBlocks(), axis = previous.cellAxis();
        // A geometry-only parent has no weather samples to transfer.
        if (step <= 0 || previous.samples() == null || previous.samples().length != (axis + 1) * (axis + 1))
            return false;
        int x = Math.floorDiv(bx - previous.baseBlockX(), step), z = Math.floorDiv(bz - previous.baseBlockZ(), step);
        return x >= 0 && x < axis && z >= 0 && z < axis
                && (previous.baseBlockX() + x * step >> 4) == (bx >> 4)
                && (previous.baseBlockZ() + z * step >> 4) == (bz >> 4)
                && verified(previous.samples()[z * (axis + 1) + x]);
    }

    static Tile preview(Tile raw, ClientColumnSample[] samples, ClientTerrainSampler sampler) {
        int axis = raw.axis(), stride = axis + 1;
        if (samples == null || samples.length != stride * stride) return raw;
        var pos = new BlockPos.MutableBlockPos();
        var indices = sampler.cacheBiomeIndices();
        Column[] columns = null;
        IdentityHashMap<Column, Column> covered = null;
        IdentityHashMap<Column, Column> uncovered = null;
        java.util.BitSet snowBoxes = null;
        long extra = 0;
        String lastBiome = null;
        int index = -1;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            var sample = samples[z * stride + x];
            if (sample == null || sample.captured() || sample.cityGround() || sample.hasFluid()
                    || !sample.hasSurface() || (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0) continue;
            boolean checked = verified(sample);
            if (checked != sample.snow()) continue;
            int cell = z * axis + x;
            var column = raw.columns()[cell];
            int y = sample.surfaceY();
            if (checked) {
                // Verification survives a terrain-only disk record. Only an actual
                // placement at this sample can take over its weather layer.
                if (snowBoxes == null) snowBoxes = matchingSnow(raw, raw.boxes(),
                        raw.cityFeatures() + raw.templateFeatures(), samples);
                if (!snowBoxes.get(cell)) continue;
            } else {
                if (lastBiome != column.biome()) {
                    lastBiome = column.biome();
                    index = indices.getOrDefault(lastBiome, -1);
                }
                if (index < 0 || !sampler.snowAt(index, pos.set(raw.baseX() + x * raw.step(), y, raw.baseZ() + z * raw.step()))) continue;
            }
            var cache = checked ? uncovered : covered;
            var replacement = cache == null ? null : cache.get(column);
            if (replacement == null) {
                replacement = checked ? removeSampleSnow(column, y) : cover(column, y);
                if (replacement == column) continue;
                if (columns == null) {
                    columns = raw.columns().clone();
                    extra = 128L + 8L * columns.length;
                }
                if (cache == null) {
                    cache = new IdentityHashMap<>();
                    if (checked) uncovered = cache;
                    else covered = cache;
                }
                cache.put(column, replacement);
                extra += 184L + 8L * replacement.runs().size();
            }
            if (checked || replacement.runs().getLast().bottom() == y) columns[cell] = replacement;
        }
        return columns == null ? raw : new Tile(raw.key(), raw.baseX(), raw.baseZ(), raw.span(), axis, raw.step(),
                columns, raw.features(), raw.terrainBytes() + extra, raw.surfaceComplete(), raw.cityFeatures(),
                raw.featureIndex(), raw.approximateDecorations(), raw.decorationStep(), raw.templateFeatures(), raw.levels(), raw.distantView());
    }

    // Match the sample point and height, not just any snow in the same
    // chunk. A city roof or a snow-covered tree does not own ground snow.
    private static java.util.BitSet matchingSnow(Tile tile, PredictionVoxyBoxes boxes, int start,
                                                  ClientColumnSample[] samples) {
        var matches = new java.util.BitSet();
        int step = tile.step(), axis = tile.axis();
        for (int i = start; i < boxes.size(); i++) {
            if (!boxes.state(i).is(Blocks.SNOW)) continue;
            int x0 = Math.max(0, Math.ceilDiv(boxes.coordinate(i, 0), step));
            int z0 = Math.max(0, Math.ceilDiv(boxes.coordinate(i, 2), step));
            int x1 = Math.min(axis, Math.ceilDiv(boxes.coordinate(i, 3), step));
            int z1 = Math.min(axis, Math.ceilDiv(boxes.coordinate(i, 5), step));
            for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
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
                if (boxes.coordinate(i, 1) <= y && y < boxes.coordinate(i, 4)) matches.set(cell);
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
    private static Column removeSampleSnow(Column column, int y) {
        var runs = column.runs();
        var result = new ArrayList<>(runs);
        if (!result.removeIf(run -> run.bottom() == y && run.top() == y + 1 && run.state().is(Blocks.SNOW))) return column;
        for (int i = 0; i < result.size(); i++) {
            var run = result.get(i);
            if (run.top() == y && run.state().hasProperty(BlockStateProperties.SNOWY))
                result.set(i, new Run(run.bottom(), y, run.state().setValue(BlockStateProperties.SNOWY, false)));
        }
        return new Column(List.copyOf(result), column.biome(), column);
    }

    private static Column cover(Column column, int y) {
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
                || state.is(Blocks.POWDER_SNOW) || !PredictionMaterialPalette.supportsSnow(BuiltInRegistries.BLOCK.getId(state.getBlock()))) return column;
        var result = new ArrayList<>(runs);
        if (state.hasProperty(BlockStateProperties.SNOWY)) {
            if (top.bottom() < y - 1) result.set(cap, new Run(top.bottom(), y - 1, state));
            else result.remove(cap);
            result.add(new Run(y - 1, y, state.setValue(BlockStateProperties.SNOWY, true)));
        }
        result.add(new Run(y, y + 1, Blocks.SNOW.defaultBlockState()));
        return new Column(List.copyOf(result), column.biome());
    }
}
