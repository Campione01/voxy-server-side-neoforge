package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.synth.PerlinSimplexNoise;

/** Optional observations only. No state from these events is used in a prediction or persisted. */
final class PredictionSnowDiagnostics {
    private static final String PREFIX = "VSS snow ";
    private record Point(int x, int z) {
        boolean in(int bx, int bz, int span) { return x >= bx && x < bx + span && z >= bz && z < bz + span; }
        String label() { return " x=" + x + " z=" + z; }
    }
    private record Selection(String text, List<Point> points) {}
    private static volatile Selection last = new Selection("", List.of());

    private static List<Point> points() {
        var config = VSSClientConfig.CONFIG;
        String text = config == null ? null : config.snowDiagnosticPoints;
        if (text == null || text.isBlank()) return List.of();
        var old = last;
        if (old.text.equals(text)) return old.points;
        var result = new ArrayList<Point>();
        for (String entry : text.split(";")) {
            if (entry.isBlank()) continue;
            var parts = entry.split(",", -1);
            try {
                if (parts.length != 2) throw new NumberFormatException();
                result.add(new Point(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())));
            } catch (NumberFormatException invalid) {
                VSSLogger.warn(PREFIX + "invalid snowDiagnosticPoints entry: " + entry);
            }
        }
        last = new Selection(text, List.copyOf(result));
        return result;
    }

    // Match the write window, not just the chunk containing the target. A tree
    // anywhere in that source can fail and undo an earlier crown at the target.
    static String featureSource(int cx, int cz) {
        StringBuilder targets = null;
        for (var p : points()) {
            if (Math.abs((p.x >> 4) - cx) > 1 || Math.abs((p.z >> 4) - cz) > 1) continue;
            if (targets == null) targets = new StringBuilder();
            else targets.append(';');
            targets.append(p.x).append(',').append(p.z);
        }
        if (targets == null) return null;
        return PREFIX + "feature sourceChunk=" + cx + "," + cz + " targets=" + targets
                + " source=" + (PredictionFarDecoration.current() == null ? "formal" : "far");
    }

    /** One transaction on one decoration level. Never retained in the shared model cache. */
    static final class FeatureEvidence {
        private final PlacedFeature root;
        private final String header;
        private int candidates;
        int terminals;
        private BlockPos site;
        private String species;
        boolean model;
        BlockState soil;
        RuntimeException failure;

        FeatureEvidence(String source, int step, int index, PlacedFeature root, ResourceLocation id) {
            this.root = root;
            this.header = source + " step=" + step + " index=" + index + " feature=" + (id == null ? name(root) : id);
        }

        private static String name(PlacedFeature feature) {
            var key = feature.feature().unwrapKey().orElse(null);
            if (key != null) return key.location().toString();
            return feature.feature().isBound() ? "direct/" + feature.feature().value().feature().getClass().getSimpleName()
                    : "unbound";
        }

        private boolean treeOrSelector() {
            if (!root.feature().isBound()) return false;
            var type = root.feature().value().feature();
            return type == Feature.TREE || type == Feature.RANDOM_SELECTOR
                    || type == Feature.SIMPLE_RANDOM_SELECTOR || type == Feature.RANDOM_BOOLEAN_SELECTOR;
        }

        void skipped(String reason) {
            if (treeOrSelector()) VSSLogger.warn(header + " path=" + reason);
        }

        // A selected species may fail its own modifiers before it reaches a terminal.
        void selected(PlacedFeature feature, BlockPos pos) {
            site = pos.immutable();
            species = name(feature);
            soil = null;
        }

        void terminal(PlacedFeature feature, BlockPos pos) {
            terminals++;
            if (feature == root) candidates++;
            if (feature == root || !pos.equals(site)) selected(feature, pos);
        }

        void observe(BlockPos pos, BlockState state) {
            if (site != null && soil == null && pos.getY() == site.getY()-1
                    && pos.getX() == site.getX() && pos.getZ() == site.getZ()) soil = state;
        }

        void result(PredictionDecorationLevel level, String outcome) {
            if (site == null) return;
            var ground = soil;
            var edit = level.placed().get(site);
            VSSLogger.warn(header + " candidate=" + candidates + " pos=" + site.getX() + "," + site.getY()
                    + "," + site.getZ() + " species=" + species + " soil=" + (ground == null ? "unobserved" : ground)
                    + " result=" + outcome + " siteEdit=" + edit + " writesSoFar=" + level.featureWriteCount());
            site = null;
        }

        void finish(PredictionDecorationLevel level, boolean success, int distinct) {
            if (site != null) result(level, "interrupted");
            if (success && !model && !treeOrSelector()) return;
            VSSLogger.warn(header + (model ? " path=tree-model candidates=" + candidates : " path=java candidates=unobserved")
                    + " success=" + success
                    + " writes=" + level.featureWriteCount() + " distinct=" + distinct
                    + " rolledBack=" + (success ? 0 : distinct) + (failure == null ? "" : " failure=" + failure));
        }
    }

    // Biome.getTemperature is private. Reconstruct the 1.21.1 height adjustment
    // for comparison with the actual coldEnoughToSnow and precipitation calls.
    private static final class Temperature {
        static final PerlinSimplexNoise NOISE = new PerlinSimplexNoise(
                new WorldgenRandom(new LegacyRandomSource(1234L)), List.of(0));
        static float at(Biome biome, BlockPos pos) {
            float t = biome.getModifiedClimateSettings().temperatureModifier().modifyTemperature(pos, biome.getBaseTemperature());
            if (pos.getY() <= 80) return t;
            float noise = (float)(NOISE.getValue(pos.getX()/8f, pos.getZ()/8f, false)*8);
            return t - (noise + pos.getY() - 80f)*.05f/40f;
        }
    }

    private static String climate(Holder<Biome> holder, BlockPos pos, int seaLevel) {
        String info = " y=" + pos.getY() + " seaLevel=" + seaLevel + " adjustmentBase=80 holder=" + (holder != null);
        if (holder == null) return info;
        var key = holder.unwrapKey().orElse(null);
        var biome = holder.value();
        info += " biome=" + (key == null ? "direct" : key.location())
                + " base=" + biome.getBaseTemperature() + " temperature1211=" + Temperature.at(biome,pos)
                + " climateWet=" + biome.getModifiedClimateSettings().hasPrecipitation()
                + " cold=" + biome.coldEnoughToSnow(pos);
        try {
            return info + " precipitation=" + biome.getPrecipitationAt(pos);
        } catch (RuntimeException ex) {
            return info + " precipitationError=" + ex;
        }
    }

    record Target(BlockPos pos, BlockState before, String details) {}

    static List<Target> beforeFreeze(PredictionDecorationLevel level, BlockPos origin) {
        List<Target> targets = null;
        for (var p : points()) if (p.in(origin.getX(), origin.getZ(), 16)) {
            try {
                var pos = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, new BlockPos(p.x, 0, p.z));
                var holder = level.getBiome(pos);
                var target = level.getBlockState(pos);
                var support = level.getBlockState(pos.below());
                int light = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos);
                var sample = level.column(p.x, p.z);
                var details = p.label() + " groundY=" + sample.surfaceY() + " flags=0x" + Integer.toHexString(sample.flags())
                        + " heightmapY=" + pos.getY() + " support=" + support + " target=" + target
                        + " inBuildHeight=" + !level.isOutsideBuildHeight(pos)
                        + " blockLight=" + light + " airOrSnow=" + (target.isAir() || target.is(Blocks.SNOW))
                        + " canSurvive=" + Blocks.SNOW.defaultBlockState().canSurvive(level, pos)
                        + " warm=" + (holder == null ? "unknown" : holder.value().warmEnoughToRain(pos))
                        + " hasPrecipitation=" + (holder == null ? "unknown" : holder.value().hasPrecipitation())
                        + " shouldSnow=" + (holder == null ? "unknown" : holder.value().shouldSnow(level,pos))
                        + climate(holder, pos, level.getSeaLevel());
                if (targets == null) targets = new ArrayList<>();
                targets.add(new Target(pos, level.placed().get(pos), details));
            } catch (RuntimeException ex) {
                VSSLogger.warn(PREFIX + "freeze observation unavailable" + p.label() + " error=" + ex);
            }
        }
        return targets;
    }

    static void afterFreeze(PredictionDecorationLevel level, List<Target> targets, boolean completed, String source) {
        if (targets == null) return;
        for (var t : targets) {
            var state = level.placed().get(t.pos);
            VSSLogger.warn(PREFIX + "freeze source=" + source + t.details
                    + " reached=" + (completed ? "completed-footprint" : "unconfirmed")
                    + " edit=" + state + " wroteSnow=" + (state != null && state.is(Blocks.SNOW) && state != t.before));
        }
    }

    static void outcome(BlockPos origin, boolean checked, boolean outside, Map<BlockPos,BlockState> blocks) {
        var far = PredictionFarDecoration.current();
        String source = far != null && far.proxyEnvironment ? "far-suppressed" : "formal";
        result(origin.getX(), origin.getZ(), source, checked, outside, blocks);
    }

    static void restored(int cx, int cz, boolean checked, Map<BlockPos,BlockState> blocks) {
        result(cx << 4, cz << 4, "surface-cache", checked, !checked, blocks);
    }

    private static void result(int bx, int bz, String source, boolean checked, boolean outside,
                               Map<BlockPos,BlockState> blocks) {
        for (var p : points()) if (p.in(bx,bz,16)) {
            int snow = Integer.MIN_VALUE;
            for (var e : blocks.entrySet()) if (e.getKey().getX() == p.x && e.getKey().getZ() == p.z
                    && e.getValue().is(Blocks.SNOW)) snow = Math.max(snow,e.getKey().getY());
            VSSLogger.warn(PREFIX + "placement source=" + source + p.label()
                    + " outcome=" + (checked ? "verified" : outside ? "resolved" : "unverified")
                    + " snowY=" + (snow == Integer.MIN_VALUE ? "none" : snow));
        }
    }

    static PredictionVoxySource.Tile display(PredictionVoxySource.Tile raw, PredictionVoxySource.Tile shown,
                                              ClientTerrainSampler sampler, ClientColumnSample[] samples) {
        for (var p : points()) if (p.in(raw.baseX(),raw.baseZ(),raw.span())) {
            try {
                describe(p, raw, shown, sampler, samples);
            } catch (RuntimeException ex) {
                VSSLogger.warn(PREFIX + "display observation unavailable" + p.label() + " error=" + ex);
            }
        }
        return shown;
    }

    private static void describe(Point p, PredictionVoxySource.Tile tile, PredictionVoxySource.Tile shown,
                                 ClientTerrainSampler sampler, ClientColumnSample[] samples) {
        int x = p.x - tile.baseX(), z = p.z - tile.baseZ(), step = tile.step();
        int cx = x / step, cz = z / step, cell = cz * tile.axis() + cx;
        var s = samples == null ? null : samples[cz * (tile.axis()+1) + cx];
        var column = tile.columns()[cell];
        int y = s != null ? s.surfaceY() : column.runs().isEmpty() ? 0 : column.runs().getLast().top();
        int id = sampler.cacheBiomeIndices().getOrDefault(column.biome(), -1);
        var at = new BlockPos(tile.baseX()+cx*step, y, tile.baseZ()+cz*step);
        String details = PREFIX + "display" + p.label() + " tile=" + tile.key() + " step=" + step
                + " complete=" + tile.surfaceComplete() + " approximate=" + tile.approximateDecorations()
                + " flags=" + (s == null ? "missing" : "0x"+Integer.toHexString(s.flags()))
                + " captured=" + (s != null && s.captured()) + " verified=" + PredictionSnowCover.verified(s)
                + " city=" + (s != null && s.cityGround()) + " captureMip=" + (s != null && (s.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0)
                + " groundY=" + y + " sample=" + at + " columnBiome=" + column.biome()
                + " groundTop=" + (column.runs().isEmpty() ? "empty" : column.runs().getLast().state())
                + " shownTop=" + (shown.columns()[cell].runs().isEmpty() ? "empty" : shown.columns()[cell].runs().getLast().state())
                + climate(sampler.cacheBiomeHolder(id),at,sampler.seaLevel());
        var boxes = shown.boxes();
        int support = -1, snow = Integer.MIN_VALUE, h = Integer.MIN_VALUE;
        for (int i=0;i<boxes.size();i++) {
            if (x < boxes.coordinate(i,0) || x >= boxes.coordinate(i,3)
                    || z < boxes.coordinate(i,2) || z >= boxes.coordinate(i,5)) continue;
            var state = boxes.state(i);
            if (state.is(Blocks.SNOW)) snow = Math.max(snow, boxes.coordinate(i,1));
            else if ((state.blocksMotion() || !state.getFluidState().isEmpty()) && boxes.coordinate(i,4) >= h) {
                support = i;
                h = boxes.coordinate(i,4);
            }
        }
        if (support >= 0) {
            var pos = new BlockPos(p.x,h,p.z);
            var context = sampler.decorationContext();
            Holder<Biome> holder = null;
            if (context != null && context.biomeSourceContext() != null)
                holder = new BiomeManager(context::noiseBiome, BiomeManager.obfuscateSeed(context.profile().seed())).getBiome(pos);
            var key = holder == null ? null : holder.unwrapKey().orElse(null);
            if (key != null) id = sampler.cacheBiomeIndices().getOrDefault(key.location().toString(),-1);
            details += " source=" + (support < tile.cityFeatures() ? "city" : tile.template(support) ? "template"
                    : tile.approximateDecorations() ? "fallback" : "formal-or-retained")
                    + " crownY=" + h + " block=" + boxes.state(support) + " spatialHolder=" + (holder != null)
                    + " index=" + id + climate(sampler.cacheBiomeHolder(id),pos,sampler.seaLevel());
        }
        else details += " source=terrain crownY=none";
        VSSLogger.warn(details + " snowY=" + (snow == Integer.MIN_VALUE ? "none" : snow));
    }
}
