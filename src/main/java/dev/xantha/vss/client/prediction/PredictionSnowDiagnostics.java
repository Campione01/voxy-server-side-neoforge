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

    private static List<Point> canopyPoints() {
        var c = VSSClientConfig.CONFIG;
        return c != null && c.farDiagnostics ? points() : List.of();
    }

    // Keep only the latest observation of each watched layer, never a tile or sampler.
    static final class CanopyLog {
        private final Map<String,String> lastLine = new java.util.HashMap<>();
        private String selection;
        synchronized void changed(String layer, String line) {
            String text = VSSClientConfig.CONFIG.snowDiagnosticPoints;
            if (!java.util.Objects.equals(selection, text)) {
                lastLine.clear();
                selection = text;
            }
            if (!line.equals(lastLine.put(layer,line))) VSSLogger.warn("VSS canopy " + line);
        }
    }

    static final class PlantingTrace {
        final CanopyLog log;
        final String label;
        final StringBuilder line;
        private String pending;
        private BlockState lastSoil;
        PlantingTrace(CanopyLog log, String label, StringBuilder line) {
            this.log=log; this.label=label; this.line=line;
        }
        void candidate(int x, int y, int z) {
            flush();
            line.append(" root=").append(x).append(',').append(y).append(',').append(z);
            pending = "placement-filter";
            lastSoil = null;
        }
        void observed(BlockState soil, String outcome) {
            if (pending != null) {
                if (soil != null && soil != lastSoil) {
                    lastSoil = soil;
                    line.append(" soil=").append(id(soil));
                }
                pending=outcome;
            }
        }
        void species(PlacedFeature branch) {
            line.append(" species=").append(FeatureEvidence.name(branch));
        }
        void flush() {
            if (pending != null) line.append(" result=").append(pending);
            pending=null;
        }
        void finish() {
            flush();
            log.changed(label,line.toString());
        }
    }

    static PlantingTrace planting(CanopyLog log, PredictionFarDecoration session,
            PredictionVoxySource.Tile tile, PredictionFarPlanting.Plan rule, int x, int z) {
        if (tile == null) return null;
        var watched = canopyPoints();
        if (watched.isEmpty()) return null;
        for (var p : watched) {
            if (!p.in(x,z,16)) continue;
            var branches=session.branchChoices(rule.feature());
            if (branches == null) return null;
            var label = key(tile) + " chunk=" + (x>>4) + "," + (z>>4) + " index=" + rule.index();
            var line=new StringBuilder("roots ").append(label).append(p.label()).append(" step=").append(tile.step()).append(" variants=");
            for (var b : branches) {
                var models = session.templates.get(b.feature().feature().value());
                line.append(FeatureEvidence.name(b.feature())).append('=').append(models == null ? -1 : models.size()).append(';');
            }
            return new PlantingTrace(log,label,line);
        }
        return null;
    }

    // A selector that failed during capture never reaches the planting loop.
    static void unavailable(CanopyLog log, PredictionFarDecoration session, PredictionVoxySource.Tile tile) {
        if (tile==null) return;
        for (var p:canopyPoints()) if (p.in(tile.baseX(),tile.baseZ(),tile.span())) {
            int i=(p.z-tile.baseZ())/tile.step()*tile.axis()+(p.x-tile.baseX())/tile.step();
            var biome=tile.columns()[i].biome();
            var index=session.context.cacheBiomeIndices().get(biome);
            if (index==null) continue;
            var holder=session.context.cacheBiomeHolder(index);
            if (holder==null) continue;
            var lists=session.context.generatorContext().getBiomeGenerationSettings(holder).features();
            if (lists.size()<=9) continue;
            for (var entry:lists.get(9)) {
                var feature=entry.value();
                var choices=session.parsed.get(feature);
                if (choices==null || !choices.isEmpty()) continue;
                var branches=PredictionFarPlanting.branches(feature.feature().value().config());
                if (branches==null) continue;
                String label=key(tile)+p.label()+" feature="+FeatureEvidence.name(feature);
                var line=new StringBuilder("unavailable ").append(label).append(" step=").append(tile.step());
                for (var b:branches) {
                    var models=session.templates.get(b.feature().feature().value());
                    line.append(' ').append(FeatureEvidence.name(b.feature())).append('=')
                            .append(models==null ? "not-captured" : models.size());
                }
                log.changed(label,line.toString());
            }
        }
    }

    private static String id(BlockState state) {
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }
    private static String key(PredictionVoxySource.Tile t) {
        if (t == null) return "none";
        var k=t.key();
        return k.dimension().location()+"/"+k.tileX()+"/"+k.tileZ()+"/"+k.lod();
    }
    private static String owner(PredictionVoxySource.Tile t) {
        return t == null ? "none" : key(t) + "@" + t.step() + " decorationStep=" + t.decorationStep()
                + " stage=" + (t.approximateDecorations() ? t.surfaceComplete() ? "mixed" : "preview"
                : t.surfaceComplete() ? "exact" : t.hasVegetation() ? "partial" : "terrain");
    }

    static final class Draw {
        final Point point;
        final int column;
        final BlockState[] states;
        final long[] mapped;
        final PredictionVoxySource.Tile[] winners;
        final Draw next;
        Draw(Point p, int column, int width, Draw next) {
            point=p; this.column=column; this.next=next;
            states=new BlockState[width]; mapped=new long[width]; winners=new PredictionVoxySource.Tile[width];
        }

        void winner(int col, int y, PredictionVoxySource.Tile tile) {
            for (Draw d=this; d!=null; d=d.next) if (col==d.column) d.winners[y]=tile;
        }

        void write(int col, int y, BlockState state, long value) {
            for (Draw d=this; d!=null; d=d.next) if (col==d.column) {
                d.states[y]=state;
                d.mapped[y]=value;
            }
        }

        void finish(CanopyLog log, int bx, int by, int bz, int step, int width, long[] result, long air,
                    PredictionVoxySource.Tile[] ground, PredictionVoxySource.Tile[] templates,
                    PredictionVoxySource.Tile[] formal, List<PredictionVoxySource.Tile> snapshot, int[] probes) {
            for (Draw d=this; d!=null; d=d.next) {
                int i=d.column, probe=step==1 ? 0 : probes[i];
                int x=bx+i%width*step+(probe&65535), z=bz+i/width*step+(probe>>>16);
                int high=by+width*step;
                String after="none";
                for (int y=width-1;y>=0;y--) {
                    long word=result[y*width*width+i];
                    if (d.states[y]!=null && d.states[y].is(net.minecraft.tags.BlockTags.LEAVES)
                            && word!=air && word==d.mapped[y]) {
                        after=id(d.states[y])+"@"+(by+(y+1)*step-1)+" source="+key(d.winners[y]);
                        break;
                    }
                }
                var before=new StringBuilder();
                var hits=new it.unimi.dsi.fastutil.ints.IntArrayList();
                for (var tile:snapshot) {
                    int u=d.point.x-tile.baseX(),v=d.point.z-tile.baseZ();
                    if (u<0 || v<0 || u>=tile.span() || v>=tile.span()) continue;
                    hits.clear();
                    tile.featureIndex().intersect(u,by,v,u+1,high,v+1,hits);
                    int top=Integer.MIN_VALUE, templateTop=Integer.MIN_VALUE;
                    BlockState leaf=null, templateLeaf=null;
                    for (int n=0;n<hits.size();n++) {
                        int at=hits.getInt(n);
                        var box=tile.boxes();
                        if (!box.state(at).is(net.minecraft.tags.BlockTags.LEAVES)) continue;
                        if (tile.template(at)) {
                            if (box.coordinate(at,4)>templateTop) {
                                templateLeaf=box.state(at); templateTop=box.coordinate(at,4);
                            }
                        } else if (box.coordinate(at,4)>top) {
                            leaf=box.state(at); top=box.coordinate(at,4);
                        }
                    }
                    if (templateLeaf!=null) before.append(key(tile)).append("/template=").append(id(templateLeaf)).append('@').append(templateTop-1).append(';');
                    if (leaf!=null) before.append(key(tile)).append('=').append(id(leaf)).append('@').append(top-1).append(';');
                }
                var t=ground[i];
                if (before.isEmpty() && after.equals("none")) {
                    if (t==null) continue;
                    int top=PredictionFarDecoration.solidTop(t.columns()[Math.clamp((z-t.baseZ())/t.step(),0,t.axis()-1)*t.axis()
                            +Math.clamp((x-t.baseX())/t.step(),0,t.axis()-1)]);
                    if (top<by || top>=high) continue;
                }
                var label=d.point.label()+" mesh="+step+" by="+by;
                log.changed(label,"draw"+label+" probe="+x+","+z+" terrain="+owner(t)
                        +" template="+owner(templates[i])+" formal="+owner(formal[i])
                        +" before="+(before.isEmpty()?"none":before)+" after="+after);
            }
        }
    }

    static Draw draw(int bx, int bz, int step, int width) {
        Draw head=null;
        for (var p:canopyPoints()) if (p.in(bx,bz,width*step)) {
            int column=(p.z-bz)/step*width+(p.x-bx)/step;
            head=new Draw(p,column,width,head);
        }
        return head;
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
        var groundTop = column.exposed();
        var shownTop = shown.columns()[cell].exposed();
        int y = s != null ? s.surfaceY() : groundTop == null ? 0 : groundTop.top();
        int id = sampler.cacheBiomeIndices().getOrDefault(column.biome(), -1);
        var at = new BlockPos(tile.baseX()+cx*step, y, tile.baseZ()+cz*step);
        String details = PREFIX + "display" + p.label() + " tile=" + tile.key() + " step=" + step
                + " complete=" + tile.surfaceComplete() + " approximate=" + tile.approximateDecorations()
                + " flags=" + (s == null ? "missing" : "0x"+Integer.toHexString(s.flags()))
                + " captured=" + (s != null && s.captured()) + " verified=" + PredictionSnowCover.verified(s)
                + " city=" + (s != null && s.cityGround()) + " captureMip=" + (s != null && (s.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0)
                + " groundY=" + y + " sample=" + at + " columnBiome=" + column.biome()
                + " groundTop=" + (groundTop == null ? "empty" : groundTop.state())
                + " shownTop=" + (shownTop == null ? "empty" : shownTop.state())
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
