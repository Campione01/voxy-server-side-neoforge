package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.*;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import net.minecraft.world.level.levelgen.placement.*;

/** Distant appearance. Immutable captured rules are shared; every build owns its scope and scratch. */
final class PredictionFarDecoration {
    private static final ThreadLocal<PredictionFarDecoration> ACTIVE = new ThreadLocal<>();
    static PredictionFarDecoration current() { return ACTIVE.get(); }
    static boolean approximating() { return current() != null && !current().structures; }
    boolean structures;
    private java.util.function.BooleanSupplier currentBuild = () -> true;
    private PredictionVoxySource.Tile displayGround;
    List<PredictionFarPlanting.Branch> branchChoices(PlacedFeature root) {
        return plantingCatalog.branches.get(root.feature().value());
    }
    PredictionVoxySource.Tile plantingTile() { return displayGround; }
    private java.util.function.LongPredicate captured = ignored -> false;
    private boolean isCaptured(int x,int z) { return captured.test((long)Math.floorDiv(x,16)<<32 | Math.floorDiv(z,16)&0xffffffffL); }
    int[] gpuCandidates;
    private PredictionPreviewGround previewGround;
    private PredictionAnchorGrid anchorGrid;
    void useAnchorGrid(RustTerrainSampler rust, ClientColumnSample[] samples) {
        if (nether != null) return;
        int stride = displayGround.axis() + 1;
        if (samples.length == stride * stride)
            anchorGrid = new PredictionAnchorGrid(rust, displayGround, samples, this::checkCurrent);
    }
    private int previewChecks;
    void usePreviewGround() { usePreviewGround(null); }
    void usePreviewGround(ClientColumnSample[] grid) {
        if (nether == null) previewGround = new PredictionPreviewGround(displayGround, sampler.cacheBiomes(), grid);
    }
    // Filtered terrain can synchronously load a whole RTF tile on a point miss.
    // Borrow only completed world anchors, never insert a tile-specific answer.
    void useResidentAnchors(ClientColumnSample[] grid) {
        if (nether == null) previewGround = new PredictionPreviewGround(displayGround, sampler.cacheBiomes(), grid, sampler, currentBuild);
    }
    void checkCurrent() {
        if (Thread.currentThread().isInterrupted() || (previewGround==null || (previewChecks++ & 63)==0) && !currentBuild.getAsBoolean())
            throw new java.util.concurrent.CancellationException("far decoration changed");
    }
    Scope enter(java.util.function.BooleanSupplier current, java.util.function.LongPredicate captured,
                PredictionVoxySource.Tile ground) {
        this.currentBuild=current; this.captured=captured; this.displayGround=ground;
        PredictionSnowDiagnostics.unavailable(plantingCatalog.observations, this, ground);
        var previous=ACTIVE.get(); ACTIVE.set(this); return new Scope(previous);
    }
    final class Scope implements AutoCloseable {
        private final PredictionFarDecoration previous;
        Scope(PredictionFarDecoration previous) { this.previous=previous; }
        @Override public void close() { if(previous==null) ACTIVE.remove(); else ACTIVE.set(previous); }
    }
    final ClientTerrainSampler sampler;
    final PredictionFarGround anchorGround;
    final ClientTerrainSampler context;
    final PredictionOwnForests forests;
    final boolean proxyEnvironment;
    final int environmentStep;
    final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<int[]> proxyColumns = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ClientColumnSample> javaColumns = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    final java.nio.ByteBuffer proxyInput=java.nio.ByteBuffer.allocateDirect(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    final java.nio.ByteBuffer proxyOutput=java.nio.ByteBuffer.allocateDirect(40).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    final Set<PlacedFeature> replaced;
    final Map<Integer,List<Rule>> biomeRules;
    private final PredictionFarPlanting.Catalog plantingCatalog;
    private PredictionFarPlanting planting;
    private boolean gridTrees;
    private PredictionNetherCanopy nether;
    private static final GroundCondition END_STONE = new GroundCondition(s -> s.is(Blocks.END_STONE), true);
    final Map<PlacedFeature,List<Choice>> parsed;
    // A child can also be listed as a biome feature. Only the latter owns a
    // top-level rule for spatial noise, so keep their density calculations separate.
    private final Map<PlacedFeature,List<Choice>> nested = new IdentityHashMap<>();
    final Map<PlacementModifier,Double> densities;
    private PlacementContext slopeContext;
    private Map<PlacementModifier, Long2IntOpenHashMap> slopeCounts;
    // A cropped edge page must never satisfy a larger footprint, even at another LOD.
    private record SelectionKey(long page, long mask, boolean refined) {
        SelectionKey(long page, long mask) { this(page, mask, false); }
    }
    final PredictionSharedCache<SelectionKey,SelectionPage> selections;
    final PredictionSharedCache<RotationKey,List<Span>> rotations;
    final PredictionFarProjection projections;
    final Map<ConfiguredFeature<?,?>,List<Template>> templates;
    final List<Map<String,Object>> audit;
    private static final int MAX_PENDING_TEMPLATES_PER_PASS = 32;
    long woodyCount;
    long anchors, selected, accepted, anchorSamples, emitted, tinyOmitted, templateAttempts, templateFailures;
    final Map<String,Long> acceptedByBiome = new TreeMap<>();
    final Map<String,Long> groundByBiome = new TreeMap<>();
    record Cell(int x,int y,int z,BlockState state) {}
    record Span(int x,int z,int bottom,int top,BlockState state) {}
    record GroundCondition(java.util.function.Predicate<BlockState> predicate,boolean expected) {
        // Vanilla and modded setDirtAt callbacks choose the block *under* a tree.
        // The template drops that write. Requiring the same branch on every soil
        // would turn e.g. a peat replacement into a veto on the whole crown.
        // Inspect the call site only during template capture, never per root.
        private static final StackWalker CALLER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
        private static boolean dirtWrite(StackWalker.StackFrame frame) {
            return frame.getDeclaringClass() == TrunkPlacer.class && frame.getMethodName().equals("setDirtAt");
        }
        private static boolean replacingSoil() {
            return CALLER.walk(GroundCondition::insideDirtWrite);
        }
        private static boolean insideDirtWrite(java.util.stream.Stream<StackWalker.StackFrame> frames) {
            return frames.anyMatch(GroundCondition::dirtWrite);
        }

        boolean matches(BlockState state) { return predicate.test(state)==expected; }
    }
    // Only rigid geometry goes through canopy voting. A patch records potential roots,
    // never the height of the flat world in which the feature was captured.
    record Template(List<Span> spans,int height,boolean woody,Set<GroundCondition> soils,boolean terrestrial,
                    List<Span> roots) {
        Template(List<Span> spans,int height,boolean woody,Set<GroundCondition> soils) {
            this(spans,height,woody,soils,spans.stream().anyMatch(s -> s.bottom == 0 && PredictionPlantSupport.trunk(s.state)));
        }
        Template(List<Span> spans,int height,boolean woody,Set<GroundCondition> soils,boolean terrestrial) {
            this(spans.stream().filter(s -> !PredictionVegetationTraits.groundCover(s.state)).toList(),
                    height,woody,soils,terrestrial,
                    spans.stream().filter(s -> s.bottom == 0 && PredictionVegetationTraits.groundCover(s.state)
                            && PredictionVegetationTraits.rootY(s.state,0) == 0).toList());
        }
    }
    record Choice(ConfiguredFeature<?,?> feature,double weight,List<Template> models,boolean corner) {
        Choice(ConfiguredFeature<?,?> feature,double weight,List<Template> models) { this(feature,weight,models,false); }
    }
    record Rule(long salt,double count,List<Choice> choices,boolean woody,boolean tinyOnly,boolean coverOnly,
                PlacementModifier slope,List<PlacementModifier> noise) {
        Rule(long salt,double count,List<Choice> choices,boolean woody) {
            this(salt,count,choices,woody,null,List.of());
        }
        Rule(long salt,double count,List<Choice> choices,boolean woody,PlacementModifier slope) {
            this(salt,count,choices,woody,slope,List.of());
        }
        Rule(long salt,double count,List<Choice> choices,boolean woody,boolean tinyOnly,PlacementModifier slope) {
            this(salt,count,choices,woody,tinyOnly,coverOnly(choices),slope,List.of());
        }
        Rule(long salt,double count,List<Choice> choices,boolean woody,PlacementModifier slope,List<PlacementModifier> noise) {
            this(salt,count,choices,woody,choices.stream().allMatch(c -> c.models.stream()
                    .allMatch(model -> model.height <= 2 && !model.woody)),coverOnly(choices),slope,noise);
        }
        private static boolean coverOnly(List<Choice> choices) {
            return choices.stream().allMatch(c -> c.models.stream().allMatch(m -> m.spans.isEmpty()));
        }
        boolean omitted(int step) {
            return step > 1 && coverOnly || step >= 4 && tinyOnly;
        }
    }
    record Anchor(int x,int y,int z,long id,Template model,int biome) {
        Anchor(int x,int y,int z,long id,Template model) { this(x,y,z,id,model,-1); }
    }
    private record SelectionCell(int biome,int selected,List<Anchor> sites) {}
    private record SelectionPage(SelectionCell[] cells,long bytes) {}
    private record RotationKey(Template template,int rotation) {
        @Override public boolean equals(Object other){return other instanceof RotationKey k && template==k.template && rotation==k.rotation;}
        @Override public int hashCode(){return System.identityHashCode(template)*31+rotation;}
    }
    record Result(List<PredictionVoxySource.Box> boxes,List<Anchor> anchors) {}
    static class MaterialVotes {
        final int step;
        int occupied, leaves, leafLayers, logLayers;
        // Each 4x4 patch records distinct horizontal columns and the real leaf
        // layers above them. Repeated leaves on one vertical line count once.
        private int[] patches, stems, logPatches;
        private int columns;
        int nearFootprint, logFootprint;
        private int firstState, firstWeight;
        private int leafState, leafWeight, otherState, otherWeight;
        private int logState = -1, logWeight;
        private it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap otherWeights;
        MaterialVotes(int step) { this.step = step; }

        void log(int state, int layers, int patch) {
            if (step == 8 || step == 16) {
                if (stems == null) stems = new int[(step / 4) * (step / 4)];
                stems[patch] |= layers;
            }
            logLayers |= layers;
            if (logWeight == 0 && (logState < 0 || state < logState)) logState = state;
        }

        /** The footprint holds the wood's horizontal columns in the 4x4 patch, like a leaf footprint. */
        void log(int state, int layers, int patch, int footprint) {
            log(state, layers, patch);
            if (step <= 4) logFootprint |= footprint;
            else if (step == 8 || step == 16) {
                if (logPatches == null) logPatches = new int[(step / 4) * (step / 4)];
                logPatches[patch] |= footprint;
            }
        }

        /** Moves footprints recorded in an enclosing 4x4 cell to the origin of this smaller cell. */
        void alignFootprints(int x, int z) {
            int shift = (z & 3) * 4 + (x & 3);
            nearFootprint >>>= shift;
            logFootprint >>>= shift;
        }

        void addStateWeight(int state, int weight, int layers, int patch, int footprint) {
            if (weight == 0) return;
            if (occupied == 0) firstState = state;
            occupied += weight;
            int total;
            if (state == firstState) total = firstWeight += weight;
            else {
                if (otherWeights == null) otherWeights = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(2);
                total = otherWeights.addTo(state, weight) + weight;
            }
            var material = Block.stateById(state);
            if (PredictionVegetationTraits.leaves(material)) {
                leaves += weight;
                leafLayers |= layers;
                if (step == 4 || step == 2) {
                    nearFootprint |= footprint;
                    columns = Integer.bitCount(nearFootprint);
                } else if (step == 8 || step == 16) {
                    if (patches == null) patches = new int[(step / 4) * (step / 4)];
                    columns += Integer.bitCount(footprint & ~patches[patch]);
                    patches[patch] |= footprint | (layers << 16);
                }
                if (total > leafWeight || total == leafWeight && state < leafState) {
                    leafState = state;
                    leafWeight = total;
                }
            } else if (material.is(BlockTags.LOGS)) {
                if (total > logWeight || total == logWeight && state < logState) {
                    logState = state;
                    logWeight = total;
                }
            } else if (total > otherWeight || total == otherWeight && state < otherState) {
                otherState = state;
                otherWeight = total;
            }
        }
        int weightOf(int state) {
            return state == firstState ? firstWeight : otherWeights == null ? 0 : otherWeights.get(state);
        }

        // At long range the tree can be shorter than a cell. Use the
        // silhouette of a thin crown, not the empty volume above and below.
        private boolean crown(long world) {
            if (leaves == 0) return false;
            if (step >= 8) {
                // Four columns around wood suffice for a supported branch.
                // Detached foliage needs a broader patch (two or three rows
                // of a 4x4 footprint), or a quarter of the whole cell plan.
                if (logLayers != 0 && columns >= 4 && leaves >= step) return true;
                if (columns * 4 > step * step) return true;
                if (Integer.bitCount(leafLayers) < step && columns >= Math.min(step, 12)) return true;
            }
            if (leaves <= occupied - leaves) return false;
            if (step <= 4 && logLayers == (1 << step) - 1) return false;
            if (step == 4 && logLayers != 0 && columns >= 4 && leaves >= 6) return true;
            int volume = step * step * step;
            return 4 * leaves > volume || 4 * leaves == volume && (mix(world) & 1) == 0;
        }

        BlockState winner(long world) {
            if (step == 1) return Block.stateById(firstState);
            if (crown(world)) return Block.stateById(leafState);
            if (logLayers != 0) return Block.stateById(logState);
            return otherWeight == 0 ? Blocks.AIR.defaultBlockState() : Block.stateById(otherState);
        }

        // A display cell shows its probe column (see probe): leaves or wood only where that column has
        // them, so a sparse crown keeps its share of the area and never becomes a solid cell.
        BlockState meshWinner(long world) {
            if (step < 2 || step > 16 || leaves == 0 && logLayers == 0) return winner(world);
            int probe = probe(Math.floorDiv(BlockPos.getX(world), step), Math.floorDiv(BlockPos.getZ(world), step), step);
            int dx = probe & 0xffff, dz = probe >>> 16, bit = 1 << ((dz & 3) * 4 + (dx & 3));
            int patch = (dz >> 2) * (step >> 2) + (dx >> 2);
            int leafColumns = step <= 4 ? nearFootprint : patches == null ? 0 : patches[patch];
            int woodColumns = step <= 4 ? logFootprint : logPatches == null ? 0 : logPatches[patch];
            if ((woodColumns & bit) != 0 && logLayers == (1 << step) - 1) return wood();
            if ((leafColumns & bit) != 0) return leaf(world);
            return (woodColumns & bit) != 0 ? Block.stateById(logState) : Blocks.AIR.defaultBlockState();
        }

        // Index of the 4x4 patch that holds the display probe at steps 8 and 16.
        int probePatch(long world) {
            int probe = probe(Math.floorDiv(BlockPos.getX(world), step), Math.floorDiv(BlockPos.getZ(world), step), step);
            return ((probe >>> 16) >> 2) * (step >> 2) + ((probe & 0xffff) >> 2);
        }

        private BlockState leaf(long world) {
            var material = Block.stateById(leafState);
            if (leafWeight == leaves) return material;
            // Choose among actual leaf states in proportion to occupied
            // voxels. Sorting keeps the result independent of insertion order.
            int pick = (int)Long.remainderUnsigned(mix(world ^ 0x6c656166L), leaves);
            int[] ids = Arrays.copyOf(otherWeights.keySet().toIntArray(), otherWeights.size() + 1);
            ids[ids.length - 1] = firstState;
            Arrays.sort(ids);
            for (int id : ids) {
                var candidate = Block.stateById(id);
                if (PredictionVegetationTraits.leaves(candidate) && (pick -= weightOf(id)) < 0) return candidate;
            }
            return material;
        }

        BlockState wood() { return Block.stateById(logState); }
    }

    static class Votes extends MaterialVotes {
        private long[] coverage;
        private long firstCoverage;

        Votes(int step) {
            super(step);
        }
        void add(BlockState state, int x, int z, int bottom, int top) {
            // Projected winners never need a fine-voxel union.
            if (step > 4 && coverage == null) coverage = new long[(step * step * step + 63) / 64];
            int id = Block.getId(state);
            int patch = (z >> 2) * (step >> 2) + (x >> 2);
            if (state.is(BlockTags.LOGS)) log(id, (1 << top) - (1 << bottom), patch, 1 << ((z & 3) * 4 + (x & 3)));
            int layers = 0;
            int weight = 0, bit = (z * step + x) * step + bottom, end = (z * step + x) * step + top;
            while (bit < end) {
                int count = Math.min(end - bit, 64 - (bit & 63));
                long mask = (-1L >>> (64 - count)) << (bit & 63);
                int word = bit >>> 6;
                long fresh = mask & ~(coverage == null ? firstCoverage : coverage[word]);
                if (coverage == null) firstCoverage |= mask;
                else coverage[word] |= mask;
                weight += Long.bitCount(fresh);
                layers |= (int)(fresh >>> (bit & 63)) << (bit % step);
                bit += count;
            }
            // Overlapping crowns cannot vote multiple times for the same fine voxel.
            addStateWeight(id, weight, layers, patch, 1 << ((z & 3) * 4 + (x & 3)));
        }
    }

    /**
     * The fine column (dx | dz << 16) that stands for display column (gx, gz) at this step, the same at every
     * height and in every build. An ordered 4x4 rank spreads neighbouring choices over the footprint, and the
     * jitter inside each rank gives every fine column the same probability, so expected top areas are kept.
     */
    static int probe(int gx, int gz, int step) {
        // The native tree stops at step 16. A synthetic larger read uses
        // the cell centre, without building any per-tile summary.
        if (step > 16) return (step / 2) | ((step / 2) << 16);
        int area = step * step;
        int rank = (((gx ^ gz) & 1) << 3) | ((gz & 1) << 2) | ((gx ^ gz) & 2) | ((gz >> 1) & 1);
        rank ^= (int)mix(BlockPos.asLong(gx >> 2, step, gz >> 2) ^ 0x70726f6265L) & 15;
        int jitter = (int)mix(BlockPos.asLong(gx, step, gz) ^ 0x6a69747465L) & (area - 1);
        int k = (rank * area + jitter) >> 4;
        return Integer.compress(k, 0x5555) | Integer.compress(k, 0xaaaa) << 16;
    }

    static boolean replace(PlacedFeature feature) {
        // The terrain writer already emits snow/ice from the sampled column flags.
        var active=current();
        return active!=null && (active.replaced.contains(feature)
                || active.proxyEnvironment && feature.feature().value().feature()==Feature.FREEZE_TOP_LAYER);
    }

    PredictionFarDecoration(ClientTerrainSampler sampler, boolean proxyEnvironment, int environmentStep) {
        this.sampler=sampler;
        anchorGround=new PredictionFarGround(sampler);
        selections=new PredictionSharedCache<>(4096,8L<<20,SelectionPage::bytes);
        rotations=new PredictionSharedCache<>(512,8L<<20,spans->64L+spans.size()*48L);
        projections=new PredictionFarProjection();
        this.proxyEnvironment=proxyEnvironment;
        this.environmentStep=environmentStep;
        context=sampler.decorationContext();
        forests=context==null ? null : context.ownForests();
        replaced=Collections.newSetFromMap(new IdentityHashMap<>());
        plantingCatalog = new PredictionFarPlanting.Catalog();
        biomeRules=new HashMap<>(); parsed=new IdentityHashMap<>(); densities=new IdentityHashMap<>(); templates=new IdentityHashMap<>(); audit=new ArrayList<>();
    }

    void initialize(java.util.function.BooleanSupplier current) {
        currentBuild = current;
        try {
            initializeBiomes();
        } finally {
            currentBuild = () -> true;
        }
    }

    private void initializeBiomes() {
        // Missing when this client cannot read one of the server's features. Then its biomes list no plants either.
        var registry=context.decorationAccess().registry(Registries.PLACED_FEATURE).orElse(null);
        if (registry == null) return;
        if (context.profile().dimension().equals(net.minecraft.world.level.Level.NETHER.location())) {
            nether = new PredictionNetherCanopy(context, this::checkCurrent);
            return;
        }
        plantingCatalog.index(context);
        var names=context.cacheBiomes();
        // Let independent features request their templates in parallel. Completed rules
        // and captured templates stay in the catalog while resources are pending.
        Set<PlacedFeature> awaiting = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int index = 0; index < names.size(); index++) {
            if (biomeRules.containsKey(index)) continue;
            checkCurrent();
            var holder=context.cacheBiomeHolder(index);
            if(holder==null)continue;
            plantingCatalog.indices.put(holder.value(), index);
            var features=context.generatorContext().getBiomeGenerationSettings(holder).features();
            var rules = new ArrayList<Rule>();
            boolean biomePending = false;
            // Keep terrain-changing features, local modifications, ores and structures on the existing path.
            // Only the biome's visible VEGETAL_DECORATION stage is eligible for distant templates.
            int ordinal = 0;
            if(features.size()>9) for(var entry:features.get(9)) {
                PlacedFeature feature=entry.value();
                var key = registry.getKey(feature);
                String name = key != null ? key.toString() : "inline/" + names.get(index) + "/9/" + ordinal;
                ordinal++;
                List<Choice> choices=parsed.get(feature);
                if (choices == null) {
                    if (awaiting.contains(feature)) {
                        biomePending = true;
                        continue;
                    }
                    try { choices = parsePlaced(feature, 0); }
                    catch (PredictionWorkDeferred pending) {
                        awaiting.add(feature);
                        if (awaiting.size() >= MAX_PENDING_TEMPLATES_PER_PASS) throw pending;
                        biomePending = true;
                        continue;
                    }
                    catch (java.util.concurrent.CancellationException | PredictionBiomeCache.LookupFailure passed) { throw passed; }
                    catch (RuntimeException unsupported) { choices = List.of(); }
                    parsed.put(feature,choices);
                    audit.add(Map.of("feature",name,"replaced",!choices.isEmpty(),
                            "choices",choices.size(),"featureType",String.valueOf(BuiltInRegistries.FEATURE.getKey(feature.feature().value().feature()))));
                }
                if(choices.isEmpty())continue;
                double count=choices.stream().mapToDouble(Choice::weight).sum();
                if(count<=0)continue;
                boolean woody=choices.stream().anyMatch(c->c.models.stream().anyMatch(Template::woody));
                var rule = new Rule(stringHash(name),count,choices,woody,chunkSlope(feature),localNoise(feature));
                if (woody || forests != null) plantingCatalog.register(rule, feature, forests);
                boolean planned = plantingCatalog.plans.containsKey(rule);
                // The grid knows none of the places and conditions of the generator's own forests.
                if (!planned && forests != null && forests.covers(feature)) continue;
                rules.add(rule);
                if (woody && !planned) gridTrees = true;
                replaced.add(feature);
            }
            if (!biomePending) {
                biomeRules.put(index,List.copyOf(rules));
                plantingCatalog.split(index,rules);
            }
        }
        if (!awaiting.isEmpty()) throw new PredictionWorkDeferred();
    }

    private PredictionFarDecoration(PredictionFarDecoration model) {
        anchorGround=model.anchorGround;
        nether=model.nether;
        sampler=model.sampler; context=model.context; forests=model.forests; proxyEnvironment=model.proxyEnvironment; environmentStep=model.environmentStep;
        replaced=model.replaced; biomeRules=model.biomeRules; parsed=model.parsed;
        densities=model.densities;
        plantingCatalog=model.plantingCatalog;
        gridTrees=model.gridTrees;
        selections=model.selections;rotations=model.rotations;projections=model.projections;
        templates=model.templates; audit=model.audit;
    }
    PredictionFarDecoration session() { return new PredictionFarDecoration(this); }

    int[] proxyRecord(int x,int z) {
        checkCurrent();
        int ax=Math.floorDiv(x,environmentStep)*environmentStep,az=Math.floorDiv(z,environmentStep)*environmentStep;
        long key=(long)ax<<32|az&0xffffffffL;
        int[] record=proxyColumns.get(key);
        if(record==null) {
            proxyInput.clear();proxyInput.putInt(ax).putInt(az);
            if (!(sampler instanceof RustTerrainSampler rust)) throw new IllegalStateException("Native environment requested for a Java sampler");
            if(RustWorldgenBackend.decorationPoints(rust.handle(),proxyInput,proxyOutput,1)!=1)throw new AssertionError("Incomplete coarse environment");
            record=new int[10];for(int i=0;i<10;i++)record[i]=proxyOutput.getInt(i*4);
            proxyColumns.put(key,record);
        }
        return record;
    }

    ClientColumnSample proxySample(int x, int z) {
        checkCurrent();
        int ax = Math.floorDiv(x, environmentStep) * environmentStep, az = Math.floorDiv(z, environmentStep) * environmentStep;
        long key = (long) ax << 32 | az & 0xffffffffL;
        var sample = javaColumns.get(key);
        if (sample == null) { sample = anchorGround.sample(ax, az, this::checkCurrent); javaColumns.put(key, sample); }
        return sample;
    }

    // A leading noise_slope reads the decoration origin before in_square moves the sites.
    // Nested selectors can have different origins and must keep their full placement.
    private static PlacementModifier chunkSlope(PlacedFeature feature) {
        var modifiers = feature.placement();
        if (modifiers.isEmpty()) return null;
        var first = modifiers.getFirst();
        return first.getClass().getName().equals("dev.worldgen.lithostitched.worldgen.placementmodifier.NoiseSlopePlacement")
                ? first : null;
    }

    private int slopeCount(PlacementModifier slope, int x, int z) {
        if (slopeContext == null) {
            var level = new PredictionTemplateStampLevel(context.profile().seed(), context, Blocks.GRASS_BLOCK.defaultBlockState(), false);
            slopeContext = new PlacementContext(level, context.generatorContext(), Optional.empty());
            slopeCounts = new IdentityHashMap<>();
        }
        // Only this build owns the placement context and the per-modifier chunk counts.
        var counts = slopeCounts.computeIfAbsent(slope, ignored -> new Long2IntOpenHashMap());
        long key = BlockPos.asLong(x & ~15, 0, z & ~15);
        int count = counts.getOrDefault(key, -1);
        if (count < 0) {
            var origin = new BlockPos(x & ~15, sampler.profile().minY(), z & ~15);
            // The prediction mixin supplies the generator's RandomState to Lithostitched itself.
            try (var positions = slope.getPositions(slopeContext, slopeContext.getLevel().getRandom(), origin)) {
                count = Math.toIntExact(positions.count());
            }
            counts.put(key, count);
        }
        return count;
    }

    // Two noise counts at the same scattered position form a spatial mask. Multiplying
    // independent averages would plant both sides of the mask across the whole biome.
    private static List<PlacementModifier> localNoise(PlacedFeature feature) {
        var modifiers = feature.placement();
        boolean scattered = false;
        for (int i = 0; i < modifiers.size(); i++) {
            var type = modifiers.get(i).getClass();
            if (type == InSquarePlacement.class) scattered = true;
            if (!scattered || type != NoiseBasedCountPlacement.class) continue;
            int end = i+1;
            while (end < modifiers.size() && modifiers.get(end).getClass() == NoiseBasedCountPlacement.class) end++;
            if (end-i >= 2) return List.copyOf(modifiers.subList(i,end));
        }
        return List.of();
    }

    private double localCount(Rule rule,int x,int z) {
        double count = rule.slope == null ? rule.count : rule.count * slopeCount(rule.slope,x,z);
        if (count > 0 && !rule.noise.isEmpty()) {
            if (noiseRandom == null) noiseRandom = RandomSource.create(0L);
            var position = new BlockPos(x,64,z);
            for (var gate : rule.noise) {
                count *= PredictionFarPlacementCount.sample(gate, noiseRandom, position);
                if (count == 0) break;
            }
        }
        return count;
    }
    private RandomSource noiseRandom;

    private List<Choice> parsePlaced(PlacedFeature feature,int depth) {
        checkCurrent();
        if(depth>12 || depth>0 && chunkSlope(feature)!=null)return List.of();
        if (depth == 0) return parsePlacedNew(feature,depth);
        var cached=nested.get(feature);
        if(cached!=null)return cached;
        var result=parsePlacedNew(feature,depth);
        nested.put(feature,result);
        return result;
    }
    private List<Choice> parsePlacedNew(PlacedFeature feature,int depth) {
        double count=1;
        var slope = chunkSlope(feature);
        boolean moved = false, surface = false;
        PlacementModifier offset = null;
        var noise = depth == 0 ? localNoise(feature) : List.<PlacementModifier>of();
        for(var modifier:feature.placement()) {
            if (noise.contains(modifier)) {
                if (noiseRandom == null) noiseRandom = RandomSource.create(0L);
                PredictionFarPlacementCount.sample(modifier,noiseRandom,BlockPos.ZERO);
                continue;
            }
            if (modifier == slope) {
                if (context.randomStateContext() == null) return List.of();
                // Resolve the noise and hook before replacing the feature. A zero here is local.
                slopeCount(slope, 0, 0);
                continue;
            }
            if (modifier.getClass() == HeightmapPlacement.class) {
                if (offset != null) return List.of();
                surface = true;
            }
            if (modifier.getClass() == RandomOffsetPlacement.class) {
                if (!surface || offset != null || depth != 0) return List.of();
                offset = modifier;
                moved = true;
                continue;
            }
            Boolean dimensionAllowed = PredictionDimensionFilter.allows(modifier, context.profile().dimension());
            if (dimensionAllowed != null) {
                if (!dimensionAllowed) return List.of();
                continue;
            }
            Double places = densities.get(modifier);
            if (places == null && forests != null) {
                var mean = forests.mean(modifier);
                if (mean.isPresent()) densities.put(modifier, places = mean.getAsDouble());
            }
            if (places != null) {
                if (!(modifier instanceof PlacementFilter || modifier instanceof RepeatingPlacement))
                    moved = true;
                count *= places;
                continue;
            }
            String type=BuiltInRegistries.PLACEMENT_MODIFIER_TYPE.getKey(modifier.type()).getPath();
            if(type.equals("fast_poission") || type.equals("fast_poisson")) {
                moved = true;
                Double density=densities.get(modifier);
                if(density==null) {
                    var sampled=PredictionFarPlacementCount.distantDensity(modifier,context.profile().seed(),this::checkCurrent);
                    if(sampled.isEmpty())return List.of();
                    density=sampled.getAsDouble();densities.put(modifier,density);
                }
                count*=density;
            } else if(type.equals("count") || type.equals("rarity_filter") || type.equals("noise_based_count") || type.equals("noise_threshold_count")) {
                Double density=densities.get(modifier);
                if(density==null) {
                    var exact = PredictionFarPlacementCount.weightedDensity(modifier);
                    if (exact.isPresent()) density = exact.getAsDouble();
                    else {
                        int n=type.startsWith("noise_")?2048:256;
                        double sum=0;
                        var random=RandomSource.create(0x46524152554c4553L);
                        for(int i=0;i<n;i++) {
                            if((i&63)==0)checkCurrent();
                            var pos=new BlockPos((int)mix(i*0x9e3779b97f4a7c15L),64,(int)mix(i*0xc2b2ae3d27d4eb4fL));
                            sum+=PredictionFarPlacementCount.sample(modifier,random,pos);
                        }
                        density = sum / n;
                    }
                    densities.put(modifier, density);
                }
                count*=density;
            } else if(!Set.of("in_square","biome","heightmap","surface_water_depth_filter","block_predicate_filter").contains(type)) {
                return List.of();
            }
            moved |= type.equals("in_square");
        }
        // A nested selector may make many attempts on the very same block. Capture
        // the sequence on one stamp so roots and branches can see the preceding trunk.
        // Only a rooted tree qualifies. Independent scattered children keep their rules.
        if (depth > 0 && count > 1 && !moved && feature.feature().value().config() instanceof SimpleRandomFeatureConfiguration
                && repeatedAtOrigin(feature)) {
            var models = capture(feature.feature().value(),feature);
            if (!models.isEmpty()) plantingCatalog.repeated.put(feature, models);
            return models.isEmpty() ? List.of() : List.of(new Choice(feature.feature().value(),1,models,true));
        }
        var result=parseConfigured(feature.feature().value(),depth+1);
        if (offset != null) {
            // Only approximate a patch of ground cover. Offset trees, submerged
            // plants and complex features must keep their original placement.
            if (result.isEmpty() || result.stream().flatMap(c -> c.models.stream())
                    .anyMatch(model -> model.woody || model.height > 2 || !model.spans.isEmpty() || model.roots.isEmpty())) return List.of();
            double fraction = PredictionFarPlacementCount.groundFraction(feature, offset, this::checkCurrent);
            if (fraction == 0) return List.of();
            count *= fraction;
        }
        double rate=count;
        boolean stays = !moved;
        return result.stream().map(c->new Choice(c.feature,c.weight*rate,c.models,c.corner && stays)).toList();
    }

    // Only a direct tree that reached valid soil and declined every stamp
    // without a write may contribute zero weight. Unsupported placement
    // modifiers and exceptions must still leave the selector on its real path.
    private boolean emptyTree(PlacedFeature branch) {
        var tree = branch.feature().value();
        return plantingCatalog.emptyTrees.contains(tree) && (branch.placement().isEmpty() || plantingCatalog.ownTrees.contains(tree));
    }

    private List<Choice> parseConfigured(ConfiguredFeature<?,?> feature,int depth) {
        if(depth>12)return List.of();
        var out=new ArrayList<Choice>();
        if(feature.config() instanceof RandomFeatureConfiguration c) {
            double remaining=1;
            for(var child:c.features) {
                var choices=parsePlaced(child.feature.value(),depth+1);
                if(choices.isEmpty() && !emptyTree(child.feature.value()))return List.of();
                double weight=remaining*child.chance;
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*weight,choice.models,choice.corner));
                remaining*=1-child.chance;
            }
            var choices=parsePlaced(c.defaultFeature.value(),depth+1);
            if(choices.isEmpty() && !emptyTree(c.defaultFeature.value()))return List.of();
            for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*remaining,choice.models,choice.corner));
            return out;
        }
        if(feature.config() instanceof SimpleRandomFeatureConfiguration c) {
            for(var child:c.features) {
                var choices=parsePlaced(child.value(),depth+1);
                if(choices.isEmpty())return List.of();
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight/c.features.size(),choice.models,choice.corner));
            }
            return out;
        }
        if(feature.config() instanceof RandomBooleanFeatureConfiguration c) {
            for(var child:List.of(c.featureTrue,c.featureFalse)) {
                var choices=parsePlaced(child.value(),depth+1);
                if(choices.isEmpty())return List.of();
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*.5,choice.models,choice.corner));
            }
            return out;
        }
        var weighted = PredictionFarPlanting.branches(feature.config());
        if (weighted != null) {
            long total = 0;
            for (var entry : weighted) total += entry.weight();
            for (var entry : weighted) {
                var choices = parsePlaced(entry.feature(),depth+1);
                // A partial selector would reroll the missing species. Capture the whole group instead.
                if (choices.isEmpty()) { out.clear(); break; }
                for (var choice : choices)
                    out.add(new Choice(choice.feature,choice.weight*entry.weight()/total,choice.models,choice.corner));
            }
            if (!out.isEmpty()) {
                plantingCatalog.branches.put(feature, weighted);
                return out;
            }
        }
        var options = forests == null ? null : forests.options(feature);
        if (options != null) {
            for (var option : options) {
                var choices = parsePlaced(option.feature(),depth+1);
                if (choices.isEmpty() && !emptyTree(option.feature())) return List.of();
                for (var choice : choices) out.add(new Choice(choice.feature,choice.weight*option.share(),choice.models,choice.corner));
            }
            plantingCatalog.ownSelectors.add(feature);
            return out;
        }
        List<Template> models=templates.computeIfAbsent(feature,this::capture);
        return models.isEmpty()?List.of():List.of(new Choice(feature,1,models,true));
    }

    private static final Template NOTHING = new Template(List.of(),0,true,Set.of());

    private static boolean repeatedAtOrigin(PlacedFeature feature) {
        int counts = 0;
        for (var modifier : feature.placement()) {
            if (modifier.getClass() == CountPlacement.class) counts++;
            else if (modifier.getClass() != BlockPredicateFilter.class) return false;
        }
        return counts == 1 && hasRootTree(feature,0);
    }

    // Leave ordinary patch selectors and independently scattered trees on their
    // original paths. Only branches that can put a trunk at this position count.
    private static boolean hasRootTree(PlacedFeature feature,int depth) {
        if (depth > 6) return false;
        for (var modifier : feature.placement()) {
            var type = modifier.getClass();
            if (type != CountPlacement.class && type != BlockPredicateFilter.class && type != RarityFilter.class)
                return false;
        }
        var configured = feature.feature().value();
        if (configured.feature() == Feature.TREE) return true;
        if (configured.config() instanceof SimpleRandomFeatureConfiguration selector)
            for (var child : selector.features) if (hasRootTree(child.value(),depth+1)) return true;
        return false;
    }

    private List<Template> capture(ConfiguredFeature<?,?> feature) {
        return capture(feature,null);
    }

    private List<Template> capture(ConfiguredFeature<?,?> feature, PlacedFeature repeated) {
        var featureId = BuiltInRegistries.FEATURE.getKey(feature.feature());
        boolean nbtTree = featureId != null && featureId.getNamespace().equals("ohthetreesyoullgrow");
        var results=new ArrayList<Template>();
        boolean chorus = feature.feature() == Feature.CHORUS_PLANT;
        // PineTreeFeature starts with nextInt(4) in its overworld. The first four
        // existing template seeds draw 2, 1, 3, 0. Stopping at three loses every
        // special pine. Retain all four without changing the selector or anchors.
        int variants = feature.feature().getClass().getName().equals(
                "org.confluence.mod.common.worldgen.feature.PineTreeFeature") ? 4 : 3;
        // With the first three seeds, straight spruce foliage with a uniform
        // 2..3 radius always draws 2. The next five balance both radii, so
        // later attempts see the full distribution of occupied ground.
        if (feature.feature() == Feature.TREE && feature.config() instanceof TreeConfiguration tree
                && tree.foliagePlacer instanceof net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer)
            variants = 8;
        // Branch counts vary widely. Sample more of this inexpensive feature once per world.
        if (chorus) variants = 16;
        boolean shared = PredictionTreeModels.sharedSpruce(feature);
        if (shared) variants = PredictionTreeModels.VARIANTS;
        var ownModels = forests == null ? null : forests.models(feature);
        if (ownModels != null) variants = ownModels.size();
        var probe = new PredictionFarPlanting.RootProbe();
        var captureFeature = probe.wrap(feature);
        int declined = 0;
        for(int variant=0;variant<variants;variant++) {
            probe.reset();
            checkCurrent();
            templateAttempts++;
            long seed=shared ? PredictionTreeModels.modelSeed(variant) : mix(0x4652415254454d50L+variant);
            var soils=new LinkedHashSet<GroundCondition>();
            // ChorusPlantFeature reads the block directly, bypassing isStateAtPosition.
            if (chorus) soils.add(END_STONE);
            var level=new PredictionTemplateStampLevel(seed,context,(chorus ? Blocks.END_STONE : Blocks.GRASS_BLOCK).defaultBlockState(),
                    nbtTree || ownModels != null) {
                // The generator would make terrain to say which biome lies at this origin, which is no place of the world.
                @Override public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> getBiome(BlockPos p) {
                    return ownModels == null ? super.getBiome(p) : context.cacheBiomeHolder(0);
                }
                @Override public net.minecraft.resources.ResourceLocation predictionDimension() { return context.profile().dimension(); }
                @Override public boolean isStateAtPosition(BlockPos p,java.util.function.Predicate<BlockState> predicate) {
                    boolean result=super.isStateAtPosition(p,predicate);
                    if (p.getY()==GROUND_Y-1 && !placed().containsKey(p)) {
                        if (!GroundCondition.replacingSoil()) soils.add(new GroundCondition(predicate,result));
                    }
                    return result;
                }
                int writes;
                @Override public boolean setBlock(BlockPos p,BlockState state,int flags,int recursion) {
                    if((writes&255)==0)checkCurrent();
                    if(++writes>32768 || Math.abs(p.getX())>24 || Math.abs(p.getZ())>24 || p.getY()<GROUND_Y-8 || p.getY()>GROUND_Y+96)
                        throw new UnsupportedOperationException("template capture bounds");
                    return super.setBlock(p,state,flags,recursion);
                }
            };
            try {
                boolean success = repeated != null
                        ? repeated.place(level,context.generatorContext(),RandomSource.create(seed),new BlockPos(0,64,0))
                        : PredictionConfiguredFeaturePlacement.place(ownModels == null ? captureFeature : ownModels.get(variant),level,
                        context.generatorContext(),RandomSource.create(seed),new BlockPos(0,64,0));
                if (!success && level.writes==0 && probe.foundSupport()) declined++;
                var cells=level.placed().entrySet().stream()
                        .filter(e->!e.getValue().isAir() && e.getKey().getY()>=64 && PredictionVegetation.renderable(e.getValue()))
                        .map(e->new Cell(e.getKey().getX(),e.getKey().getY()-64,e.getKey().getZ(),e.getValue()))
                        .sorted(Comparator.comparingInt(Cell::z).thenComparingInt(Cell::x).thenComparingInt(Cell::y)).toList();
                if (ownModels != null && !success && level.writes==0) {
                    // Pasted on good ground, this model leaves nothing. So nothing grows where the generator draws it.
                    results.add(NOTHING);
                    continue;
                }
                if(!success || cells.isEmpty() || repeated != null && cells.stream().noneMatch(c ->
                        c.x == 0 && c.y == 0 && c.z == 0 && PredictionPlantSupport.trunk(c.state))) {
                    templateFailures++;
                    continue;
                }
                var spans=new ArrayList<Span>();
                for(Cell cell:cells) {
                    if(!spans.isEmpty()) {
                        var old=spans.getLast();
                        if(old.x==cell.x && old.z==cell.z && old.top==cell.y && old.state==cell.state) {
                            spans.set(spans.size()-1,new Span(old.x,old.z,old.bottom,cell.y+1,old.state));continue;
                        }
                    }
                    spans.add(new Span(cell.x,cell.z,cell.y,cell.y+1,cell.state));
                }
                // Fruit trees can use custom LeavesBlock variants without an explicit leaves tag.
                boolean woody=cells.stream().anyMatch(c -> PredictionVegetationTraits.leaves(c.state)
                        || c.state.is(BlockTags.LOGS));
                var template = new Template(List.copyOf(spans),cells.stream().mapToInt(Cell::y).max().orElse(0)+1,woody,Set.copyOf(soils));
                var roots = probe.roots();
                if (roots!=null) plantingCatalog.roots.put(template,roots);
                results.add(template);
            } catch(java.util.concurrent.CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure cancelled) {
                throw cancelled;
            } catch(RuntimeException unsupported) { templateFailures++; }
        }
        if (ownModels != null) {
            // The generator draws a model by its index, so a missing one leaves no right answer.
            if (results.size() != variants) return List.of();
            plantingCatalog.ownTrees.add(feature);
            if (results.stream().allMatch(model -> model == NOTHING)) {
                plantingCatalog.emptyTrees.add(feature);
                return List.of();
            }
            return List.copyOf(results);
        }
        if (declined==variants) plantingCatalog.emptyTrees.add(feature);
        if (shared && results.size()==variants) plantingCatalog.sharedSpruce.add(feature);
        // A failed flat-world capture must not permanently cache an empty highland.
        if (results.isEmpty() && chorus) {
            results.add(new Template(List.of(new Span(0,0,0,4,Blocks.CHORUS_PLANT.defaultBlockState()),
                    new Span(0,0,4,5,Blocks.CHORUS_FLOWER.defaultBlockState())),5,false,Set.of(END_STONE)));
        }
        return List.copyOf(results);
    }

    void reset() {
        planting = null;
        woodyCount=anchors=selected=accepted=anchorSamples=emitted=tinyOmitted=0;
        acceptedByBiome.clear();groundByBiome.clear();
    }

    private SelectionPage sharedSelection(long key,int gx,int gz,long mask) {
        // Keep the full page for dense requests and order-sensitive compatibility samplers.
        boolean sparse = Long.bitCount(mask) <= 40 && sampler instanceof RustTerrainSampler rust
                && rust.independentDisplayPoints();
        if (sparse) {
            var full = selections.peek(new SelectionKey(key,-1L));
            if (full != null) return full;
        }
        long requested = sparse ? mask : -1L;
        return selections.get(new SelectionKey(key,requested),()->selectPage(gx,gz,requested),this::checkCurrent);
    }

    private SelectionPage residentSelection(long key, int gx, int gz, long mask) {
        var id = new SelectionKey(key, -1L, true);
        var page = selections.peek(id);
        if (page != null) return page;
        var built = selectPage(gx, gz, mask);
        if (mask != -1L || previewGround.tileDependent()) return built;
        return selections.get(id, () -> built, this::checkCurrent);
    }

    private SelectionPage selectPage(int gx,int gz,long mask) {
        var cells=new SelectionCell[64];long bytes=64+64*40;
        var buffer=new SelectionBuffer();
        var edge = previewGround == null && anchorGrid == null && mask != -1L ? anchorGround.edge(gx,gz,mask,this::checkCurrent) : null;
        if (anchorGrid != null) {
            anchorGrid.clear();
            for (long bits = mask; bits != 0; bits &= bits - 1) {
                int i = Long.numberOfTrailingZeros(bits), x = gx + i%8, z = gz + i/8;
                long root = anchorGround.root(x,z);
                anchorGrid.request(anchorGround.x(x,root), anchorGround.z(z,root));
            }
            anchorGrid.flush();
        }
        for(long bits=mask;bits!=0;bits&=bits-1) {
            int i=Long.numberOfTrailingZeros(bits);
            checkCurrent();int cx=gx+i%8,cz=gz+i/8;
            long root=anchorGround.root(cx,cz);
            int anchorX=anchorGround.x(cx,root),anchorZ=anchorGround.z(cz,root);
            int biome=select(cx,cz,root,anchorX,anchorZ,buffer,1,edge == null ? null : edge[i]);
            cells[i]=new SelectionCell(biome,buffer.selected,List.copyOf(buffer.sites));
            bytes+=buffer.sites.size()*64L;
        }
        return new SelectionPage(cells,bytes);
    }

    static boolean supportsSoil(Template model,BlockState soil) {
        if (model.terrestrial && !PredictionPlantSupport.treeSoil(soil)) return false;
        for(var predicate:model.soils)if(!predicate.matches(soil))return false;
        return true;
    }

    // A display column may end with a thin weather layer. Test the actual
    // supporting block, without removing snow or treating snow blocks as soil.
    BlockState previewSoil(int x, int z, int top, BlockState surface) {
        if (previewGround == null || !surface.is(Blocks.SNOW)) return surface;
        int cx = Math.clamp((x - displayGround.baseX()) / displayGround.step(), 0, displayGround.axis() - 1);
        int cz = Math.clamp((z - displayGround.baseZ()) / displayGround.step(), 0, displayGround.axis() - 1);
        for (var run : displayGround.columns()[cz * displayGround.axis() + cx].runs())
            if (run.top() == top - 1 && !run.state().isAir()) return run.state();
        return surface;
    }

    // Session-local scratch. Only tile-independent choices may enter the cross-LOD selection cache.
    private static final class SelectionBuffer {
        final ArrayList<Anchor> sites=new ArrayList<>();
        int selected;
    }

    private int select(int cx,int cz,long root,int anchorX,int anchorZ,SelectionBuffer buffer,int outputStep,ClientColumnSample supplied) {
        buffer.sites.clear();
        var ground = supplied != null ? supplied : anchorGrid != null ? anchorGrid.get(anchorX,anchorZ)
                : previewGround==null ? anchorGround.at(cx,cz,this::checkCurrent) : previewGround.sample(anchorX,anchorZ);
        if (previewGround==null) anchorSamples++;
        int biome = previewGround == null || !previewGround.interpolated(anchorX,anchorZ,ground) ? ground.biomeIndex()
                : previewGround.biomeAt(anchorX, anchorZ, ground.biomeIndex());
        int chosen=0;
        if (planting == null && (gridTrees || !plantingCatalog.plans.isEmpty()))
            planting = new PredictionFarPlanting(this, plantingCatalog, previewGround);
        if (gridTrees && ground.hasSurface()) biome = planting.biomeAt(anchorX,anchorZ,ground);
        if (!plantingCatalog.plans.isEmpty()) {
            planting.collect(cx,cz,buffer.sites);
            chosen = buffer.sites.size();
        }
        if(ground.hasSurface() && !ground.hasFluid())for(var rule:plantingCatalog.gridRules(biome,biomeRules)) {
            // Each rule owns its random stream. A discarded rule cannot shift another tree.
            if(rule.omitted(outputStep))continue;
            long cellHash=mix(root^rule.salt);
            // The slope multiplies the whole selector; relative choice weights stay unchanged.
            double count = localCount(rule,anchorX,anchorZ);
            int candidates=densityPlacements(count*25.0/256.0,cellHash);
            for(int candidate=0;candidate<candidates;candidate++) {
                checkCurrent();long hash=candidate==0?cellHash:mix(cellHash^candidate*0x632be59bd9b4e019L);
                int x=candidate==0?anchorX:cx*5+(int)Long.remainderUnsigned(mix(hash^11),5)-2;
                int z=candidate==0?anchorZ:cz*5+(int)Long.remainderUnsigned(mix(hash^17),5)-2;
                if (candidate != 0 && !rule.noise.isEmpty() && localCount(rule,x,z) == 0) continue;
                var support=candidate==0?ground:previewGround==null ? anchorGround.sample(x,z,this::checkCurrent) : previewGround.sample(x,z);
                if(candidate!=0 && previewGround==null)anchorSamples++;
                int localBiome = previewGround == null || !previewGround.interpolated(x,z,support) ? support.biomeIndex()
                        : previewGround.biomeAt(x, z, support.biomeIndex());
                if (gridTrees && support.hasSurface())
                    localBiome = candidate==0 ? biome : planting.biomeAt(x,z,support);
                if(!support.hasSurface() || support.hasFluid()
                        || localBiome!=biome && !plantingCatalog.gridRules(localBiome,biomeRules).contains(rule))continue;
                chosen++;
                plant(rule,x,z,support,hash,buffer,outputStep,localBiome);
            }
        }
        if (!plantingCatalog.corners.isEmpty() && holdsChunkCorner(cx,cz))
            chosen += selectCorner(chunkCorner(cx),chunkCorner(cz),root,buffer,outputStep);
        buffer.selected=chosen;
        return biome;
    }

    /** The only block coordinate in this 5-block cell that can be the first one of a chunk. */
    private static int chunkCorner(int cell) { return Math.floorDiv(cell*5+2,16)*16; }

    private static boolean holdsChunkCorner(int cx,int cz) {
        return chunkCorner(cx)>=cx*5-2 && chunkCorner(cz)>=cz*5-2;
    }

    private int selectCorner(int x,int z,long root,SelectionBuffer buffer,int outputStep) {
        var support = previewGround == null ? anchorGround.sample(x,z,this::checkCurrent) : previewGround.sample(x,z);
        if (previewGround == null) anchorSamples++;
        if (!support.hasSurface() || support.hasFluid()) return 0;
        int biome = gridTrees ? planting.biomeAt(x,z,support)
                : previewGround != null && previewGround.interpolated(x,z,support)
                        ? previewGround.biomeAt(x,z,support.biomeIndex()) : support.biomeIndex();
        int chosen = 0;
        for (var rule : plantingCatalog.corners.getOrDefault(biome,List.of())) {
            if(rule.omitted(outputStep))continue;
            checkCurrent();
            long hash = mix(root^rule.salt);
            double count = localCount(rule,x,z);
            if (densityPlacements(Math.min(1,count),hash)==0) continue;
            chosen++;
            plant(rule,x,z,support,hash,buffer,outputStep,biome);
        }
        return chosen;
    }

    private void plant(Rule rule,int x,int z,ClientColumnSample support,long hash,SelectionBuffer buffer,int outputStep,int biome) {
        double value=unit(mix(hash^23))*rule.count;
        Choice choice=rule.choices.getLast();
        for(var c:rule.choices){value-=c.weight;if(value<0){choice=c;break;}}
        var model=choice.models.get((int)Long.remainderUnsigned(mix(hash^31),choice.models.size()));
        if ((outputStep >= 4 && model.height <= 2 && !model.woody)
                || (outputStep > 1 && model.spans.isEmpty())) return;
        int y = support.surfaceY();
        if (model.terrestrial && support.ice()) return;
        if (model.terrestrial || (!model.spans.isEmpty() && !model.soils.isEmpty())) {
            var surface = BuiltInRegistries.BLOCK.byId(support.topBlockIndex()).defaultBlockState();
            var soil = previewGround != null && !previewGround.interpolated(x,z,support)
                    ? surface : previewSoil(x, z, y, surface);
            if (!supportsSoil(model, soil)) return;
            if (soil != surface) y--;
        }
        if (previewGround != null && model.woody && previewGround.interpolated(x,z,support))
            y = previewGround.anchorY(x, z, y);
        buffer.sites.add(new Anchor(x,y,z,hash,model,biome));
    }
    private static final net.minecraft.world.level.block.Rotation[] ROTATIONS = net.minecraft.world.level.block.Rotation.values();

    static net.minecraft.world.level.block.Rotation turn(int index) { return ROTATIONS[index]; }

    List<Span> rotated(Template model,int rotation) {
        if(rotation==0)return model.spans;
        return rotations.get(new RotationKey(model,rotation),()->{
            var result=new ArrayList<Span>(model.spans.size());
            for(var s:model.spans) {
                int x=s.x,z=s.z;
                if(rotation==1){x=-s.z;z=s.x;}else if(rotation==2){x=-s.x;z=-s.z;}else{x=s.z;z=-s.x;}
                result.add(new Span(x,z,s.bottom,s.top,s.state.rotate(turn(rotation))));
            }
            return List.copyOf(result);
        },this::checkCurrent);
    }

    Result generate(int bx,int bz,int span,int step,boolean coarse) {
        return generate(bx, bz, span, step, coarse, true);
    }

    Result generate(int bx,int bz,int span,int step,boolean coarse,boolean reuseProjection) {
        return generate(bx,bz,span,step,coarse,reuseProjection,true);
    }

    PredictionFarProjection.Levels levels;
    private PredictionFarProjection.Regions regions;
    /** A tree this far outside a tile can still reach into it: 24 blocks of template, and 2 from its grid cell to where it stands. */
    private static final int TREE_BORDER_BLOCKS = 26;

    Result generateRegion(PredictionFarProjection.Regions work) {
        regions = work;
        gpuCandidates = work.gpuCandidates;
        var result = generateForMesh(displayGround.baseX(), displayGround.baseZ(),
                displayGround.span(), Math.min(16, displayGround.step()));
        work.woody += woodyCount;
        return result;
    }

    Result generateForMesh(int bx, int bz, int span, int step) {
        return generate(bx, bz, span, step, true, true, false, step >= 4);
    }

    Result generateForDisplay(int bx,int bz,int span,int step) {
        return generate(bx,bz,span,step,true,true,false);
    }

    private Result generate(int bx,int bz,int span,int step,boolean coarse,boolean reuseProjection,boolean auditSites) {
        return generate(bx, bz, span, step, coarse, reuseProjection, auditSites, false);
    }

    private Result generate(int bx, int bz, int span, int step, boolean coarse, boolean reuseProjection,
                            boolean auditSites, boolean meshLevels) {
        reset();
        levels = null;
        if (nether != null && displayGround != null) {
            var canopy = nether.generate(displayGround, captured, this::checkCurrent, regions);
            return canopy == null ? null : new Result(canopy, List.of());
        }
        if (previewGround != null && forests != null && (regions == null || regions.cursor == 0)) askForRivers(bx, bz, span);
        var previewSites=previewGround!=null && !previewGround.residentOnly() && !auditSites ? new SelectionBuffer() : null;
        var projection = coarse && reuseProjection && PredictionFarProjection.aligned(bx, bz, span, step)
                ? projections.new Build(bx, bz, span, step, displayGround, captured, this::checkCurrent) : null;
        var boxes=new PredictionVoxyBoxes.Builder();
        var coarseVoxels=coarse && projection == null?new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Votes>():null;
        var sites=new ArrayList<Anchor>();
        var cover = step == 1 && displayGround != null && displayGround.step() == 1
                ? new PredictionGroundCover(displayGround, captured) : null;
        // Fixed 5-block world grid, including template radius on all sides. Coordinates never depend on target LOD.
        int minX=Math.floorDiv(bx-TREE_BORDER_BLOCKS,5),maxX=Math.floorDiv(bx+span+TREE_BORDER_BLOCKS-1,5);
        int minZ=Math.floorDiv(bz-TREE_BORDER_BLOCKS,5),maxZ=Math.floorDiv(bz+span+TREE_BORDER_BLOCKS-1,5);
        int firstPageX = Math.floorDiv(minX,8);
        var strip = new SelectionPage[Math.floorDiv(maxX,8)-firstPageX+1];
        int stripZ = Integer.MIN_VALUE;
        int left = minX, right = maxX, near = minZ, far = maxZ;
        if (regions != null) {
            projection.regions = regions;
            int rx = regions.cursor % regions.across, rz = regions.cursor / regions.across;
            // Each 5-block cell may choose several roots at centre +/- 2.
            // Keep the full page mask, but inspect only cells touching this region.
            int size = PredictionFarProjection.Regions.SIDE;
            if (rx > 0) left = Math.floorDiv(bx + rx*size + 2, 5);
            if (rz > 0) near = Math.floorDiv(bz + rz*size + 2, 5);
            if (rx+1 < regions.across) right = Math.floorDiv(bx + (rx+1)*size + 1, 5);
            if (rz+1 < regions.across) far = Math.floorDiv(bz + (rz+1)*size + 1, 5);
        }
        boolean hasCorners = plantingCatalog.hasCornerPlans || !plantingCatalog.corners.isEmpty();
        for(int gz=near;gz<=far;gz++)for(int gx=left;gx<=right;gx++) {
            checkCurrent(); anchors++;
            int anchorX,anchorZ;
            long root;
            if (gpuCandidates != null && span == GpuPlantQueue.SPAN) {
                int bits=gpuCandidates[(gz-minZ)*GpuPlantQueue.SIDE+gx-minX];
                boolean corner=hasCorners && (bits&GpuPlantQueue.CORNER)!=0;
                if (!corner && (bits&GpuPlantQueue.OUTSIDE)!=0) continue;
                int offset=bits&31;
                anchorX=gx*5+offset%5-2;
                anchorZ=gz*5+offset/5-2;
                if (!corner && isCaptured(anchorX,anchorZ)) continue;
                root=anchorGround.root(gx,gz);
            } else {
                root=anchorGround.root(gx,gz);
                anchorX=anchorGround.x(gx,root);
                anchorZ=anchorGround.z(gz,root);
                // A chunk corner can lie in another chunk than the anchor of its cell.
                if ((!PredictionDecorationRange.placementPoint(anchorX,anchorZ) || isCaptured(anchorX,anchorZ))
                        && !(hasCorners && holdsChunkCorner(gx,gz))) continue;
            }
            List<Anchor> candidates;
            int biomeIndex;
            if(previewSites!=null) {
                // Tile-local preview pages cannot be reused. Visit only live cells and reuse one buffer.
                biomeIndex=select(gx,gz,root,anchorX,anchorZ,previewSites,step,null);
                candidates=previewSites.sites;
            } else {
                int px=Math.floorDiv(gx,8),pz=Math.floorDiv(gz,8);
                if (pz != stripZ) {
                    Arrays.fill(strip,null);
                    stripZ = pz;
                }
                int index = px-firstPageX;
                var page = strip[index];
                if (page == null) {
                    long mask = PredictionAnchorGrid.mask(px*8,pz*8,minX,minZ,maxX,maxZ);
                    // Display heights can be interpolated. Keep tile-dependent choices local.
                    long key = ((long) px << 32) | (pz & 0xffffffffL);
                    page = previewGround!=null && previewGround.residentOnly()
                            ? residentSelection(key,px*8,pz*8,mask)
                            : previewGround!=null || anchorGrid!=null ? selectPage(px*8,pz*8,mask)
                            : sharedSelection(key,px*8,pz*8,mask);
                    strip[index] = page;
                }
                var selection=page.cells[Math.floorMod(gz,8)*8+Math.floorMod(gx,8)];
                biomeIndex=selection.biome;
                selected+=selection.selected;
                candidates=selection.sites;
            }
            if (biomeIndex<0 && candidates.isEmpty()) continue;
            String biome=auditSites && biomeIndex>=0 ? sampler.cacheBiomes().get(biomeIndex) : null;
            if(biome!=null)groundByBiome.merge(biome,1L,Long::sum);
            for(int i=0;i<candidates.size();i++) {
                var site=candidates.get(i);
                int x=site.x,z=site.z;
                if (regions != null) {
                    if (regions.owner(x-bx, z-bz) != regions.cursor) continue;
                    int cell = (gz-minZ)*(maxX-minX+1) + gx-minX;
                    projection.order = (long)cell << 32 | i;
                }
                if(!PredictionDecorationRange.placementPoint(x,z) || isCaptured(x,z))continue;
                var model=site.model;
                // Shared sites are independent of the current display tile. Recheck here
                // before either projection path emits any part of the tree, including its crown.
                if (model.terrestrial && PredictionPlantSupport.blocked(displayGround,x,z)) continue;
                if(coarse && step>=4 && model.height<=2 && !model.woody){tinyOmitted++;continue;}
                accepted++;
                if(model.woody) {
                    woodyCount++;
                    if(biome!=null)acceptedByBiome.merge(biome,1L,Long::sum);
                }
                int rotation=(int)mix(site.id^41)&3;
                if(auditSites)sites.add(site);
                boolean chorus = displayGround != null && model.soils.contains(END_STONE);
                if (chorus || cover != null && !model.roots.isEmpty()) {
                    if (regions != null && regions.across > 1)
                        regions.sites.add(new PredictionFarProjection.Regions.Site(projection.order, site));
                    else scatter(boxes, cover, site, rotation, step);
                }
                if (model.spans.isEmpty() || chorus) continue;
                if (projection != null) {
                    projection.add(site, rotation, () -> rotated(model, rotation));
                    continue;
                }
                for(var s:rotated(model,rotation)) {
                    int wx=x+s.x,wz=z+s.z;
                    int localX=wx-bx,localZ=wz-bz;
                    if(localX<0||localZ<0||localX>=span||localZ>=span || isCaptured(wx,wz))continue;
                    // Accumulate real coverage; a thin leaf edge must not automatically fill a coarse cell.
                    int sx=coarse?Math.floorDiv(localX,step)*step:localX;
                    int sz=coarse?Math.floorDiv(localZ,step)*step:localZ;
                    int width=coarse?step:1;
                    BlockState rotated=s.state;
                    int bottom=site.y+s.bottom,top=site.y+s.top;
                    if(displayGround!=null && s.bottom==0 && s.state.is(BlockTags.LOGS)) {
                        int cellX=Math.min(displayGround.axis()-1,localX/displayGround.step());
                        int cellZ=Math.min(displayGround.axis()-1,localZ/displayGround.step());
                        int support=solidTop(displayGround.columns()[cellZ*displayGround.axis()+cellX]);
                        // Only bridge to the visible surface, never an underground material boundary.
                        if(support!=Integer.MIN_VALUE && bottom-support<=step)
                            bottom=Math.min(bottom,support);
                    }
                    if(coarse) {
                        for(int y=Math.floorDiv(bottom,step)*step;y<top;y+=step) {
                            long key=BlockPos.asLong(sx,y,sz);
                            var votes=coarseVoxels.get(key);
                            if(votes==null){votes=new Votes(step);coarseVoxels.put(key,votes);}
                            votes.add(rotated,localX-sx,localZ-sz,Math.max(y,bottom)-y,Math.min(y+step,top)-y);
                        }
                    } else boxes.add(sx,bottom,sz,Math.min(span,sx+width),top,Math.min(span,sz+width),rotated);
                    emitted++;
                }
            }
        }
        if (regions != null && !projection.closeRegion()) return null;
        if (regions != null && !regions.sites.isEmpty()) {
            regions.sites.sort(Comparator.comparingLong(PredictionFarProjection.Regions.Site::order));
            for (var pending : regions.sites) {
                checkCurrent();
                var site = pending.anchor();
                scatter(boxes, cover, site, (int)mix(site.id^41)&3, step);
            }
        }
        PredictionVoxyBoxes projected;
        if (projection != null && meshLevels) {
            var views = projection.finishLevels(previewGround == null ? null : previewGround.surface());
            // Packed levels only encode full cells. Thin chorus branches need
            // the ordinary feature list at every display resolution.
            if (boxes.size() == 0) levels = views.levels();
            projected = views.fine();
        } else projected = projection != null ? projection.finish()
                : coarse ? packVotes(coarseVoxels, span, step, bx, bz) : boxes.build();
        if (projection != null) emitted = projection.emitted;
        if (coarse && boxes.size() != 0) {
            boxes.addAll(projected);
            projected = boxes.build();
        }
        if (cover != null) projected = cover.finish(projected);
        return new Result(projected,List.copyOf(sites));
    }

    /**
     * Rivers that the generator has dropped from memory put the tile off, which undoes every region planted before. So the
     * generator is asked for all squares where trees of this tile can stand before the first region, and brings them back together.
     */
    private void askForRivers(int bx, int bz, int span) {
        int side = FreeTerraForgedGrid.INPUT_SQUARE_BLOCKS;
        PredictionWorkDeferred deferred = null;
        for (int pz = Math.floorDiv(bz - TREE_BORDER_BLOCKS, side) * side; pz < bz + span + TREE_BORDER_BLOCKS; pz += side)
            for (int px = Math.floorDiv(bx - TREE_BORDER_BLOCKS, side) * side; px < bx + span + TREE_BORDER_BLOCKS; px += side) {
                int x = Math.clamp(bx, px, px + side - 1), z = Math.clamp(bz, pz, pz + side - 1);
                try {
                    context.previewWater(x, z, Integer.MIN_VALUE, Integer.MIN_VALUE);
                } catch (PredictionWorkDeferred waiting) {
                    // Planting that asks the generator for its biomes reads this chunk too, and would stop there. A tile that has its
                    // biomes in its samples starts at once: only a tree can still need the answer, and then puts the tile off itself.
                    boolean needed = !previewGround.residentOnly() && PredictionDecorationRange.placementPoint(x, z) && !isCaptured(x, z);
                    if (needed) deferred = waiting.and(deferred);
                }
            }
        if (deferred != null) throw deferred;
    }

    private void scatter(PredictionVoxyBoxes.Builder boxes, PredictionGroundCover cover, Anchor site,
                         int rotation, int step) {
        if (site.biome < 0) return;
        if (cover != null && !site.model.roots.isEmpty())
            cover.scatter(site, rotation, sampler.cacheBiomes().get(site.biome));
        if (site.model.soils.contains(END_STONE)) chorus(boxes, site, rotation, step);
    }

    // Thin branches must not expand into whole 16-block cubes or inherit a clamped halo root.
    private void chorus(PredictionVoxyBoxes.Builder boxes, Anchor site, int rotation, int step) {
        var tile = displayGround;
        int x = site.x - tile.baseX(), z = site.z - tile.baseZ();
        if (x < 0 || z < 0 || x >= tile.span() || z >= tile.span()) return;
        var root = tile.columns()[z / tile.step() * tile.axis() + x / tile.step()];
        if (root.cityGround() || !root.biome().equals(sampler.cacheBiomes().get(site.biome))) return;
        int y = site.y;
        boolean supported = false;
        for (var run : root.runs()) {
            if (run.top() > y && !run.state().isAir()) return;
            if (run.top() == y && run.state().is(Blocks.END_STONE)) supported = true;
        }
        if (!supported || y + site.model.height > context.profile().minY() + context.profile().height()) return;
        boolean compact = step >= 8;
        var spans = compact ? site.model.spans : rotated(site.model, rotation);
        if (!compact) for (var s : spans) {
            int dx=x+s.x, dz=z+s.z;
            if (dx<0 || dz<0 || dx>=tile.span() || dz>=tile.span() || isCaptured(site.x+s.x,site.z+s.z)) {
                compact = true;
                break;
            }
            var column = tile.columns()[dz / tile.step() * tile.axis() + dx / tile.step()];
            if (column.cityGround()) { compact=true; break; }
            for (var run : column.runs())
                if (!run.state().isAir() && run.bottom()<y+s.top && run.top()>y+s.bottom) { compact=true; break; }
            if (compact) break;
        }
        if (compact) {
            int top = y + site.model.height;
            if (top>y+1) boxes.add(x,y,z,x+1,top-1,z+1,Blocks.CHORUS_PLANT.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.UP, true)
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.DOWN, true));
            boxes.add(x,top-1,z,x+1,top,z+1,Blocks.CHORUS_FLOWER.defaultBlockState());
        } else for (var s : spans)
            boxes.add(x+s.x,y+s.bottom,z+s.z,x+s.x+1,y+s.top,z+s.z+1,s.state);
    }

    static int solidTop(PredictionVoxySource.Column column) {
        int support = Integer.MIN_VALUE;
        for (var run : column.runs())
            if (!run.state().isAir() && run.state().getFluidState().isEmpty())
                support = Math.max(support, run.top());
        return support;
    }

    static PredictionVoxyBoxes packVotes(
            it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<? extends MaterialVotes> votes,
            int span, int step, int bx, int bz) {
        long[] keys = votes.keySet().toLongArray();
        Arrays.sort(keys);
        var packed = new PackedRuns(span);
        for (long p : keys) {
            int px = BlockPos.getX(p), pz = BlockPos.getZ(p), y = BlockPos.getY(p);
            MaterialVotes cell = votes.get(p);
            long world = BlockPos.asLong(bx + px, y, bz + pz);
            var state = cell.meshWinner(world);
            if (state.isAir() && cell.logLayers != 0) state = cell.wood();
            if (state.isAir()) continue;
            // Even two adjacent accepted cells can have a gap between their leaf layers.
            boolean crown = PredictionVegetationTraits.leaves(state);
            int layers = crown ? cell.leafLayers : cell.logLayers != 0 ? cell.logLayers : (1 << step) - 1;
            int wood = crown && step > 1 ? cell.logLayers & ~layers : 0;
            if (crown && step >= 8 && cell.patches != null) {
                // Preserve the occupied parts of a coarse crown for a finer mesh
                // using this preview. Keep at least its strongest patch and the probe's.
                int threshold = 0, probe = cell.probePatch(world);
                for (int patch : cell.patches)
                    threshold = Math.max(threshold, Integer.bitCount(patch & 0xffff));
                threshold = Math.min(4, threshold);
                for (int i = 0; i < cell.patches.length; i++) {
                    int patch = cell.patches[i];
                    int leaves = Integer.bitCount(patch & 0xffff) >= threshold || i == probe ? patch >>> 16 : 0;
                    int logs = cell.stems == null ? 0 : cell.stems[i] & ~leaves;
                    int sx = px + i % (step / 4) * 4, sz = pz + i / (step / 4) * 4;
                    if (logs != 0) packed.layers(sx, sz, y, logs, 4, cell.wood());
                    if (leaves != 0) packed.layers(sx, sz, y, leaves, 4, state);
                }
            } else {
                while ((layers | wood) != 0) {
                    int start = Integer.numberOfTrailingZeros(layers | wood);
                    boolean stem = (wood & (1 << start)) != 0;
                    int end = start + Integer.numberOfTrailingZeros(~((stem ? wood : layers) >>> start));
                    packed.add(px, pz, y + start, y + end, step, stem ? cell.wood() : state);
                    if (stem) wood &= -1 << end;
                    else layers &= -1 << end;
                }
            }
        }
        var result = packed.finish();
        // The aligned projection sorts its chunk results together in Build.finish().
        if (step < 8 || span == 16) return result;
        var ordered = new ArrayList<>(result);
        ordered.sort(Comparator.comparingLong(b -> BlockPos.asLong(b.minX(), b.minY(), b.minZ())));
        return PredictionVoxyBoxes.of(ordered);
    }

    static PredictionVoxyBoxes packStates(long[] keys, java.util.function.LongFunction<BlockState> stateAt,
                                          int span, int step) {
        Arrays.sort(keys);
        var packed = new PackedRuns(span);
        for (long p : keys) {
            var state = stateAt.apply(p);
            int y = BlockPos.getY(p);
            if (!state.isAir()) packed.add(BlockPos.getX(p), BlockPos.getZ(p), y, y + step, step, state);
        }
        return packed.finish();
    }

    private static final class PackedRuns {
        private final PredictionVoxyBoxes.Builder boxes = new PredictionVoxyBoxes.Builder();
        private final int span;
        private int x, z, bottom, top, width;
        private BlockState pending;

        PackedRuns(int span) { this.span = span; }

        void layers(int px, int pz, int y, int mask, int size, BlockState material) {
            while (mask != 0) {
                int start = Integer.numberOfTrailingZeros(mask);
                int end = start + Integer.numberOfTrailingZeros(~(mask >>> start));
                add(px, pz, y + start, y + end, size, material);
                mask &= -1 << end;
            }
        }

        void add(int px, int pz, int from, int to, int size, BlockState material) {
            if (pending != material || x != px || z != pz || top != from || width != size) {
                flush();
                width = size;
                x = px;
                z = pz;
                bottom = from;
                pending = material;
            }
            top = to;
        }

        private void flush() {
            if (pending != null)
                boxes.add(x, bottom, z, Math.min(span, x + width), top, Math.min(span, z + width), pending);
        }

        PredictionVoxyBoxes finish() { flush(); return boxes.build(); }
    }

    Map<String,Object> stats() {
        return Map.ofEntries(Map.entry("anchors",anchors),Map.entry("selected",selected),Map.entry("accepted",accepted),
                Map.entry("anchorSamples",anchorSamples),Map.entry("rawSpans",emitted),Map.entry("tinyOmitted",tinyOmitted),
                Map.entry("woodyByBiome",Map.copyOf(acceptedByBiome)),Map.entry("groundByBiome",Map.copyOf(groundByBiome)),
                Map.entry("selectionCache",selections.statistics()),Map.entry("rotationCache",rotations.statistics()),
                Map.entry("projectionCache",projections.statistics()));
    }
    Map<String,Object> initialization() {
        return Map.of("biomes",nether == null ? biomeRules.size() : nether.biomeCount(),"replacedFeatures",replaced.size(),"parsedFeatures",parsed.size(),
                "templateAttempts",templateAttempts,"templateFailures",templateFailures,
                "templates",templates.values().stream().mapToInt(List::size).sum(),"features",audit);
    }
    /** Stable stochastic rounding preserves expected biome density above one placement per grid cell. */
    static int densityPlacements(double expected,long hash) {
        int whole=(int)Math.floor(expected);
        return whole+(unit(hash)<expected-whole?1:0);
    }
    static long mix(long h) { h=(h^(h>>>30))*0xbf58476d1ce4e5b9L;h=(h^(h>>>27))*0x94d049bb133111ebL;return h^(h>>>31); }
    static double unit(long h) { return (h>>>11)*0x1.0p-53; }
    static long stringHash(String s) { long h=0xcbf29ce484222325L;for(int i=0;i<s.length();i++)h=(h^s.charAt(i))*0x100000001b3L;return mix(h); }
}
