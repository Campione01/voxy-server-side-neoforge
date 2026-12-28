package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionFarDecoration.*;

import dev.xantha.vss.common.worldgen.WorldgenFeatureSteps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicateType;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.*;
import net.minecraft.world.level.levelgen.placement.*;

/** Replay planting attempts, not full block generation. Earlier crowns in the
 * same source chunk change the height and substrate of subsequent attempts. */
final class PredictionFarPlanting extends PredictionTemplateStampLevel {
    record Branch(PlacedFeature feature, int weight) {}
    /** A cover plan only marks plants that stand where a later forest may not root. The grid draws them. */
    record Plan(PlacedFeature feature, int index, long salt, boolean cover) {}

    // Lithostitched wraps placed trees. Flatten its public configuration at catalog
    // time so three sampled outputs cannot silently lose a minority species.
    static List<Branch> branches(Object config) {
        String type = config.getClass().getName();
        String prefix = "dev.worldgen.lithostitched.worldgen.feature.config.";
        try {
            if (type.equals(prefix+"SimplePlacedConfig")) {
                var child = (Holder<?>)config.getClass().getMethod("feature").invoke(config);
                return List.of(new Branch((PlacedFeature)child.value(),1));
            }
        } catch (ReflectiveOperationException | ClassCastException changed) {
            // Other mod versions retain the original opaque template path.
            return null;
        }
        if (!(config instanceof FeatureConfiguration typed)) return null;
        var weighted = LithostitchedWeightedSelector.branches(typed);
        return weighted == null ? null : weighted.stream().map(b -> new Branch(b.feature(), b.weight())).toList();
    }

    // OTTYG tests each red marker downwards before placing a standard tree.
    // BlockPredicate reads getBlockState directly, bypassing isStateAtPosition.
    // Capture the first query per column, not the later search or fill writes.
    static final class RootProbe implements BlockPredicate {
        private final Map<Long,BlockPos> starts = new LinkedHashMap<>();
        private BlockPredicate soil;
        private int depth;
        private boolean supported;

        @Override public BlockPredicateType<?> type() { return soil.type(); }

        @Override public boolean test(WorldGenLevel level, BlockPos pos) {
            starts.putIfAbsent(BlockPos.asLong(pos.getX(),0,pos.getZ()),
                    new BlockPos(pos.getX(),pos.getY()-GROUND_Y,pos.getZ()));
            boolean match = soil.test(level,pos);
            supported |= match;
            return match;
        }

        // Wrap only a detached capture copy. The registered feature and its
        // predicate remain untouched, including during parallel formal jobs.
        @SuppressWarnings({"rawtypes","unchecked"})
        ConfiguredFeature<?,?> wrap(ConfiguredFeature<?,?> original) {
            var config = original.config();
            var type = config.getClass();
            if (!type.isRecord()) return original;
            var fields = type.getRecordComponents();
            int slot = -1;
            for (int i=0; i<fields.length; i++)
                if (fields[i].getName().equals("growableOn") && fields[i].getType()==BlockPredicate.class) slot=i;
            if (slot<0) return original;
            try {
                var orientation = type.getMethod("orientation").invoke(config);
                if (!"STANDARD".equals(orientation instanceof Enum<?> e ? e.name() : orientation)) return original;
                depth=(int)type.getMethod("maxLogDepth").invoke(config);
                var types = new Class<?>[fields.length];
                var args = new Object[fields.length];
                for (int i=0; i<fields.length; i++) {
                    types[i]=fields[i].getType();
                    args[i]=fields[i].getAccessor().invoke(config);
                }
                soil=(BlockPredicate)args[slot];
                args[slot]=this;
                return new ConfiguredFeature(original.feature(),type.getConstructor(types).newInstance(args));
            } catch (ReflectiveOperationException | ClassCastException changed) {
                return original;
            }
        }

        void reset() { starts.clear(); supported=false; }
        boolean foundSupport() { return supported; }
        Roots roots() {
            return starts.isEmpty() ? null : new Roots(soil,depth,List.copyOf(starts.values()));
        }
    }

    record Roots(BlockPredicate soil, int depth, List<BlockPos> starts) {
        boolean supported(WorldGenLevel level, BlockPos origin, int turn) {
            for (var offset : starts) {
                var p = origin.offset(offset.rotate(PredictionFarDecoration.turn(turn)));
                int d=0;
                while (d<depth && !soil.test(level,p.below(d))) d++;
                if (d==depth) return false;
            }
            return true;
        }
    }

    static final class Catalog {
        final PredictionSnowDiagnostics.CanopyLog observations = new PredictionSnowDiagnostics.CanopyLog();
        final Set<ConfiguredFeature<?,?>> emptyTrees = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<ConfiguredFeature<?,?>> sharedSpruce = Collections.newSetFromMap(new IdentityHashMap<>());
        final IdentityHashMap<Template,Roots> roots = new IdentityHashMap<>();
        final IdentityHashMap<PlacedFeature,List<Template>> repeated = new IdentityHashMap<>();
        final IdentityHashMap<Rule,Plan> plans = new IdentityHashMap<>();
        private final IdentityHashMap<Rule,Plan> covers = new IdentityHashMap<>();
        private final Set<Plan> ownForests = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<ConfiguredFeature<?,?>> ownSelectors = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<ConfiguredFeature<?,?>> ownTrees = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Plan> unusableCovers = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final IdentityHashMap<ConfiguredFeature<?,?>,List<Branch>> branches = new IdentityHashMap<>();
        final IdentityHashMap<Biome,Integer> indices = new IdentityHashMap<>();
        private final Set<PlacedFeature> failed = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        private final Map<Integer,Plan[]> byBiome = new HashMap<>();
        private final Map<Integer,List<Rule>> grid = new HashMap<>();
        final Map<Integer,List<Rule>> corners = new HashMap<>();
        boolean hasCornerPlans;

        void split(int biome, List<Rule> rules) {
            var scheduled = new TreeMap<Integer,Plan>();
            var remaining = new ArrayList<Rule>();
            var fixed = new LinkedHashSet<Rule>();
            int lastForest = -1;
            for (var rule : rules) {
                var p = plans.get(rule);
                if (p != null && ownForests.contains(p)) lastForest = Math.max(lastForest,p.index);
            }
            for (var rule : rules) {
                var cover = covers.get(rule);
                if (cover != null && cover.index < lastForest) scheduled.put(cover.index,cover);
                var p = plans.get(rule);
                if (p != null) {
                    // The real selector runs once, including when just one branch has in_square.
                    scheduled.put(p.index,p);
                    hasCornerPlans |= rule.choices().stream().anyMatch(Choice::corner);
                } else if (rule.choices().stream().noneMatch(Choice::corner)) remaining.add(rule);
                else {
                    for (var part : rule.choices().stream().collect(java.util.stream.Collectors.partitioningBy(Choice::corner)).entrySet()) {
                        var choices = part.getValue();
                        double count = choices.stream().mapToDouble(Choice::weight).sum();
                        if (count <= 0) continue;
                        boolean woody = choices.stream().anyMatch(c -> c.models().stream().anyMatch(Template::woody));
                        var split = new Rule(rule.salt(),count,List.copyOf(choices),woody,rule.slope(),rule.noise());
                        if (part.getKey()) fixed.add(split);
                        else remaining.add(split);
                    }
                }
            }
            byBiome.put(biome,scheduled.values().toArray(new Plan[0]));
            grid.put(biome,List.copyOf(remaining));
            if (!fixed.isEmpty()) corners.put(biome,List.copyOf(fixed));
        }

        List<Rule> gridRules(int biome, Map<Integer,List<Rule>> rules) {
            var remaining = grid.get(biome);
            return remaining == null ? rules.getOrDefault(biome,List.of()) : remaining;
        }

        private final Map<PlacedFeature,Integer> order = new HashMap<>();
        void index(ClientTerrainSampler context) {
            if (!order.isEmpty()) return;
            var generator = context.generatorContext();
            if (generator == null) return;
            // Same numbering as PredictionVegetation, including slots occupied by non-tree features.
            try {
                var steps = WorldgenFeatureSteps.of(generator);
                if (steps.size() <= 9) return;
                var plants = steps.get(9).features();
                for (int i=0; i<plants.size(); i++) order.put(plants.get(i),i);
            } catch (IllegalStateException cycle) {
                dev.xantha.vss.common.VSSLogger.warn("VSS preview keeps grid rules without local feature order: " + cycle);
            }
        }

        void register(Rule rule, PlacedFeature feature) { register(rule,feature,null); }

        /** Own forests ask for the highest block, plants included. So the plants that stand first are replayed for them. */
        void register(Rule rule, PlacedFeature feature, PredictionOwnForests forests) {
            Integer index = order.get(feature);
            if (index == null) return;
            boolean own = forests != null && forests.covers(feature);
            // Filters and counts never move a site sideways, nor does a count of the generator's own.
            // Without in_square every attempt stays at the chunk's corner, where the spatial grid would scatter it.
            boolean square = false, height = false, corner = true;
            for (var modifier : feature.placement()) {
                if (modifier instanceof InSquarePlacement) square = true;
                if (modifier instanceof HeightmapPlacement) height = true;
                else if (!(modifier instanceof PlacementFilter || modifier instanceof RepeatingPlacement
                        || !own && forests != null && forests.mean(modifier).isPresent())) corner = false;
            }
            if (!height || !square && !corner && !own) return;
            var plan = new Plan(feature,index,rule.salt(),!rule.woody());
            if (own) ownForests.add(plan);
            if (rule.woody()) plans.put(rule,plan);
            else if (forests != null && feature.getFeatures().anyMatch(part -> part.config() instanceof RandomPatchConfiguration))
                covers.put(rule,plan);
        }
    }

    private final PredictionFarDecoration session;
    private final Catalog catalog;
    private final PredictionPreviewGround preview;
    private final PredictionOwnForests forests;
    private final BiomeManager climate;
    private final WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0));
    private final LongOpenHashSet visited = new LongOpenHashSet();
    private final Long2ObjectOpenHashMap<List<Anchor>> buckets = new Long2ObjectOpenHashMap<>();
    private final TreeMap<Integer,Plan> mixed = new TreeMap<>();
    private Plan[] first;
    private int previousBiome;
    private final IdentityHashMap<Template,Footprint[]> footprints = new IdentityHashMap<>();
    private final int[] tops = new int[256];
    private final BlockState[] cover = new BlockState[256];
    private final BlockState[] stems = new BlockState[256];
    private final int[] stemBase = new int[256], stemTop = new int[256];
    private final BlockState[] plants = new BlockState[256];
    private final int[] plantTop = new int[256];
    private final BlockState[] soils = new BlockState[256];
    private final ClientColumnSample[] terrain = new ClientColumnSample[256];
    private int bx, bz, attempt;
    private Plan plan;
    private PredictionSnowDiagnostics.PlantingTrace trace;

    PredictionFarPlanting(PredictionFarDecoration session, Catalog catalog, PredictionPreviewGround preview) {
        super(session.sampler.profile().seed(), session.context, Blocks.GRASS_BLOCK.defaultBlockState(), false);
        this.session = session;
        this.catalog = catalog;
        this.preview = preview;
        forests = session.forests;
        climate = new BiomeManager(preview != null && preview.residentOnly()
                ? this::residentBiome : session.context::noiseBiome, BiomeManager.obfuscateSeed(getSeed()));
    }

    @Override public boolean atWorldPositions() { return true; }

    // Filtered noiseBiome can load another tile. Keep the seeded quart lookup
    // but read that quart's available surface biome without opening a request.
    private Holder<Biome> residentBiome(int qx, int qy, int qz) {
        int index = preview.sample(qx << 2, qz << 2).biomeIndex();
        return index < 0 ? null : session.context.cacheBiomeHolder(index);
    }

    // The five-block grid remains a spatial index only. Roots can cross a
    // grid boundary but every source is evaluated in full, even at tile edges.
    void collect(int gx, int gz, List<Anchor> out) {
        for (int z = (gz*5-2)&~15; z <= gz*5+2; z+=16)
            for (int x = (gx*5-2)&~15; x <= gx*5+2; x+=16)
                if (visited.add(BlockPos.asLong(x,0,z))) generate(x,z);
        var roots = buckets.get(BlockPos.asLong(gx,0,gz));
        if (roots != null) out.addAll(roots);
    }

    private void generate(int x, int z) {
        bx=x; bz=z;
        mixed.clear();
        first=null;
        previousBiome=Integer.MIN_VALUE;
        Arrays.fill(cover,null);
        Arrays.fill(stems,null);
        Arrays.fill(plants,null);
        Arrays.fill(soils,null);
        Arrays.fill(terrain,null);
        // This union only schedules attempts. BiomeFilter makes the final
        // decision at each root. Reuse the display pages on fine terrain.
        if (preview == null || preview.residentOnly()) {
            var g = session.anchorGround;
            for (int gz=Math.floorDiv(z+2,5); gz<=Math.floorDiv(z+17,5); gz++)
                for (int gx=Math.floorDiv(x+2,5); gx<=Math.floorDiv(x+17,5); gx++) {
                    long hash = g.root(gx,gz);
                    int ax = g.x(gx,hash), az = g.z(gz,hash);
                    gather(ax,az,preview == null ? g.at(gx,gz,session::checkCurrent) : preview.sample(ax,az));
                }
        } else {
            // A 32-block terrain sample can miss a forest narrower than a
            // single cell. Include both edges without sampling new terrain.
            for (int dz=0; dz<=15; dz+=5) for (int dx=0; dx<=15; dx+=5)
                gather(x+dx,z+dz,preview.sample(x+dx,z+dz));
        }
        if (first==null) return;
        long seed = random.setDecorationSeed(getSeed(),x,z);
        var origin = new BlockPos(x,session.sampler.profile().minY(),z);
        if (mixed.isEmpty()) {
            for (var rule : first) plant(rule,seed,origin);
        } else {
            for (var rule : mixed.values()) plant(rule,seed,origin);
        }
    }

    private void plant(Plan rule, long seed, BlockPos origin) {
        session.checkCurrent();
        plan=rule;
        attempt=0;
        random.setFeatureSeed(seed,rule.index,9);
        if (rule.cover) {
            cover(rule,origin);
            return;
        }
        trace=PredictionSnowDiagnostics.planting(catalog.observations,session,session.plantingTile(),rule,bx,bz);
        try {
            visit(rule.feature,origin);
            if (trace!=null) trace.finish();
        } catch (java.util.concurrent.CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure passed) {
            throw passed;
        } catch (RuntimeException | LinkageError failure) {
            PredictionWorkDeferred.rethrowSignal(failure);
            // The chunk's other rules seed themselves. What this one planted before it failed is the same every time.
            if (catalog.failed.add(rule.feature)) {
                var id = session.context.decorationAccess().registryOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE).getKey(rule.feature);
                dev.xantha.vss.common.VSSLogger.warn("VSS leaves out distant plants of " + id + " where its placement fails", failure);
            }
        } finally { trace=null; }
    }

    private void cover(Plan rule, BlockPos origin) {
        if (catalog.unusableCovers.contains(rule)) return;
        try {
            visit(rule.feature,origin);
        } catch (java.util.concurrent.CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure stop) {
            throw stop;
        } catch (RuntimeException | LinkageError unsupported) {
            PredictionWorkDeferred.rethrowSignal(unsupported);
            // A plant whose survival test needs a real world cannot thin the forest. The trees do not depend on it otherwise.
            if (catalog.unusableCovers.add(rule)) dev.xantha.vss.common.VSSLogger.warn("Distant forests ignore the plants of "
                    + session.context.decorationAccess().registryOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE)
                    .getKey(rule.feature) + ": " + unsupported);
        }
    }

    /**
     * RandomPatchFeature's draws. Only a plant on the ground of this chunk can stand in the way of its trees. Half of the
     * neighbours are decorated earlier, and as much of their patches reaches in as leaves here. So every second plant that
     * leaves comes back, mirrored at the edge.
     */
    private void patch(RandomPatchConfiguration patch, BlockPos pos) {
        int wide = patch.xzSpread()+1, high = patch.ySpread()+1;
        for (int i=0; i<patch.tries(); i++) {
            int x = pos.getX()+random.nextInt(wide)-random.nextInt(wide);
            int y = pos.getY()+random.nextInt(high)-random.nextInt(high);
            int z = pos.getZ()+random.nextInt(wide)-random.nextInt(wide);
            if (slot(x,z)<0) {
                if ((i&1)!=0) continue;
                x = mirrored(x,bx);
                z = mirrored(z,bz);
            }
            int at = slot(x,z);
            if (at<0 || plants[at]!=null) continue;
            var ground = sample(x,z);
            if (!ground.hasSurface() || ground.hasFluid() || y!=floor(x,z,ground)) continue;
            visit(patch.feature().value(),new BlockPos(x,y,z));
        }
    }

    private static int mirrored(int v, int chunk) {
        return v < chunk ? 2*chunk-1-v : v > chunk+15 ? 2*chunk+31-v : v;
    }

    private void plantOn(SimpleBlockConfiguration plant, BlockPos pos) {
        var state = plant.toPlace().getState(random,pos);
        int at = slot(pos.getX(),pos.getZ());
        if (at<0 || !state.canSurvive(this,pos)) return;
        plants[at] = state;
        plantTop[at] = pos.getY()+(state.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock ? 2 : 1);
    }

    /** The generator's own places in the chunk of origin; null for a modifier that answers for itself. */
    List<BlockPos> ownPlaces(PlacementModifier modifier, BlockPos origin) {
        return forests == null ? null : forests.places(modifier,origin);
    }

    private void gather(int x, int z, ClientColumnSample ground) {
        if (!ground.hasSurface()) return;
        int biome = biomeAt(x,z,ground);
        if (biome==previousBiome) return;
        previousBiome=biome;
        var rules = catalog.byBiome.get(biome);
        if (rules==null || rules.length==0) return;
        // Single-biome chunks can use the sorted catalog array directly.
        // For A,B,A the last A must still win repeated feature indices.
        if (first==null) first=rules;
        else if (first!=rules || !mixed.isEmpty()) {
            if (mixed.isEmpty()) for (var p : first) mixed.put(p.index,p);
            for (var p : rules) mixed.put(p.index,p);
        }
    }

    private void visit(PlacedFeature feature, BlockPos origin) {
        // Nested attempts at a single root were captured together. The same
        // feature in a biome slot must still run its own placement modifiers.
        if (feature != plan.feature && !plan.cover && !catalog.repeated.isEmpty()) {
            var variants = catalog.repeated.get(feature);
            if (variants != null) {
                plantTemplate(feature.feature().value(),origin,variants);
                return;
            }
        }
        if (feature.placement().isEmpty()) {
            select(feature.feature().value(),origin);
            return;
        }
        var context = new PlacementContext(this,session.context.generatorContext(),Optional.of(plan.feature));
        PredictionPlacementExecutor.visit(feature,context,random,origin,
                pos -> select(feature.feature().value(),pos));
    }

    private void select(ConfiguredFeature<?,?> configured, BlockPos pos) {
        session.checkCurrent();
        if (configured.config() instanceof RandomFeatureConfiguration selector) {
            for (var child : selector.features) if (random.nextFloat() < child.chance) {
                visit(child.feature.value(),pos);
                return;
            }
            visit(selector.defaultFeature.value(),pos);
            return;
        }
        if (configured.config() instanceof SimpleRandomFeatureConfiguration selector) {
            visit(selector.features.get(random.nextInt(selector.features.size())).value(),pos);
            return;
        }
        if (configured.config() instanceof RandomBooleanFeatureConfiguration selector) {
            visit((random.nextBoolean()?selector.featureTrue:selector.featureFalse).value(),pos);
            return;
        }
        var branches = catalog.branches.get(configured);
        if (branches != null) {
            int total=0;
            for (var child : branches) total+=child.weight;
            int pick=branches.size()==1 ? 0 : random.nextInt(total);
            for (var child : branches) if ((pick-=child.weight)<0) {
                if (trace!=null) trace.species(child.feature);
                visit(child.feature,pos);
                return;
            }
        }
        if (catalog.ownSelectors.contains(configured)) {
            var child = forests.choose(configured,random,pos);
            if (child==null) return;
            if (trace!=null) trace.species(child);
            visit(child,pos);
            return;
        }
        if (plan.cover) {
            if (configured.config() instanceof RandomPatchConfiguration patch) patch(patch,pos);
            else if (configured.config() instanceof SimpleBlockConfiguration plant) plantOn(plant,pos);
            return;
        }
        plantTemplate(configured,pos,session.templates.get(configured));
    }

    private void plantTemplate(ConfiguredFeature<?,?> configured, BlockPos pos, List<Template> variants) {
        boolean own = catalog.ownTrees.contains(configured);
        int grown = own ? forests.grow(configured,this,random,pos) : -1;
        // A cleanly rejected branch still consumes its original selector draw.
        if (variants.isEmpty() || own && (grown<0 || variants.get(grown).spans().isEmpty())) return;
        int x=pos.getX(), z=pos.getZ(), y=pos.getY();
        var ground = sample(x,z);
        if (!ground.hasSurface() || ground.hasFluid()) {
            if (trace!=null) trace.observed(null,"no-dry-surface");
            return;
        }
        var soil = getBlockState(pos.below());
        if (trace!=null) trace.observed(soil,"occupied");
        if (PredictionVegetationTraits.leaves(soil) || soil.is(BlockTags.LOGS)) return;
        if (own && underOwnWater(x,z,ground)) return;
        long id=mix(plan.salt ^ BlockPos.asLong(x,0,z) ^ getSeed() ^ (long)attempt++ * 0x632be59bd9b4e019L);
        int variant = own ? grown : catalog.sharedSpruce.contains(configured)
                ? PredictionTreeModels.variant(getSeed(),pos)
                : (int)Long.remainderUnsigned(mix(id^31),variants.size());
        var model=variants.get(variant);
        if (trace!=null) trace.observed(null,"template-soil");
        if (model.terrestrial() && ground.ice() || !supportsSoil(model,soil)) return;
        if (trace!=null) trace.observed(null,"trunk-clearance");
        // A wide trunk cannot start through a higher adjacent bank.
        if (configured.config() instanceof TreeConfiguration tree) {
            int radius=tree.minimumSize.getSizeAtHeight(model.height(),0);
            for (int dx=-radius; dx<=radius; dx++) for (int dz=-radius; dz<=radius; dz++)
                if ((dx!=0 || dz!=0) && !tree.trunkPlacer.isFree(this,pos.offset(dx,0,dz))) return;
        }
        int rotation=(int)mix(id^41)&3;
        var supports = catalog.roots.get(model);
        if (trace!=null) trace.observed(null,"root-support");
        if (supports!=null && !supports.supported(this,pos,rotation)) return;
        if (trace!=null) trace.observed(null,"placed");
        var root=new Anchor(x,y,z,id,model,ground.biomeIndex());
        long key=BlockPos.asLong(Math.floorDiv(x+2,5),0,Math.floorDiv(z+2,5));
        buckets.computeIfAbsent(key,ignored -> new ArrayList<>()).add(root);
        // A tree may extend across chunk boundaries in the output. Only its
        // own source's heightmap observes it during this phase.
        var footprint = footprint(model,rotation);
        for (var span : footprint.canopy) {
            int at=slot(x+span.x(),z+span.z());
            if (at<0) continue;
            int top=y+span.top();
            if (cover[at]==null || top>tops[at]) {
                cover[at]=span.state();
                tops[at]=top;
            }
        }
        for (var stem : footprint.bases) {
            int at=slot(x+stem.x(),z+stem.z());
            if (at<0) continue;
            stems[at]=stem.state();
            stemBase[at]=y;
            stemTop[at]=y+stem.top();
        }
    }

    /** Whether a river or lake runs between the samples here. Ground of the column itself already shows its water. */
    private boolean underOwnWater(int x, int z, ClientColumnSample ground) {
        return preview != null && preview.interpolated(x,z,ground)
                && session.context.previewWater(x,z,Integer.MIN_VALUE,Integer.MIN_VALUE) != null;
    }

    private record Footprint(Span[] canopy, Span[] bases) {}

    private Footprint footprint(Template model,int rotation) {
        var turns = footprints.get(model);
        if (turns==null) {
            turns=new Footprint[4];
            footprints.put(model,turns);
        }
        if (turns[rotation]!=null) return turns[rotation];
        // Capture groups spans by (x,z); rotation preserves those groups.
        // Keep the first maximum and every base write in original order.
        var canopy=new ArrayList<Span>();
        var bases=new ArrayList<Span>();
        Span highest=null;
        for (var span : session.rotated(model,rotation)) {
            if (!span.state().blocksMotion()) continue;
            if (span.bottom()==0 && span.state().is(BlockTags.LOGS)) bases.add(span);
            if (highest!=null && (span.x()!=highest.x() || span.z()!=highest.z())) {
                canopy.add(highest);
                highest=null;
            }
            if (highest==null || span.top()>highest.top()) highest=span;
        }
        if (highest!=null) canopy.add(highest);
        return turns[rotation]=new Footprint(canopy.toArray(new Span[0]),bases.toArray(new Span[0]));
    }

    private int slot(int x, int z) {
        return ((x-bx | z-bz) & ~15) == 0 ? (z-bz)*16+x-bx : -1;
    }

    int biomeAt(int x, int z, ClientColumnSample ground) {
        var holder = climate.getBiome(new BlockPos(x,floor(x,z,ground),z));
        var index = holder == null ? null : catalog.indices.get(holder.value());
        return index != null ? index : fallback(x,z,ground);
    }

    private int fallback(int x, int z, ClientColumnSample ground) {
        return preview == null || !preview.interpolated(x,z,ground) ? ground.biomeIndex() : preview.biomeAt(x,z,ground.biomeIndex());
    }

    private ClientColumnSample sample(int x, int z) {
        int at=slot(x,z);
        if (at>=0 && terrain[at]!=null) return terrain[at];
        var s=preview == null ? session.anchorGround.sample(x,z,session::checkCurrent) : preview.sample(x,z);
        if (at>=0) terrain[at]=s;
        return s;
    }

    @Override public Holder<Biome> getBiome(BlockPos pos) {
        // Same seeded quart selection and placement Y as PredictionDecorationLevel.
        if (trace!=null) trace.observed(null,"biome-filter");
        var local = climate.getBiome(pos);
        if (local != null) return local;
        int x=pos.getX(),z=pos.getZ();
        return session.context.cacheBiomeHolder(fallback(x,z,sample(x,z)));
    }

    @Override public int getMinBuildHeight() { return session.sampler.profile().minY(); }
    @Override public int getHeight() { return session.sampler.profile().height(); }

    private int floor(int x, int z, ClientColumnSample s) {
        if (!s.hasSurface()) return getMinBuildHeight();
        if (preview==null || !preview.interpolated(x,z,s)) return s.surfaceY();
        // Resolve the slope before clearance and heightmap updates, not just
        // when drawing. Otherwise a wide trunk can pass through the uphill bank.
        var block=BuiltInRegistries.BLOCK.byId(s.topBlockIndex());
        return preview.anchorY(x,z,block==Blocks.SNOW ? s.surfaceY()-1 : s.surfaceY());
    }

    @Override public int getHeight(Heightmap.Types type, int x, int z) {
        var s=sample(x,z);
        int y=floor(x,z,s);
        if (s.hasFluid() && type.isOpaque().test(Blocks.WATER.defaultBlockState())) y=Math.max(y,s.fluidY());
        int at=slot(x,z);
        if (at>=0 && plants[at]!=null && type.isOpaque().test(plants[at])) y=Math.max(y,plantTop[at]);
        if (at>=0 && cover[at]!=null && type.isOpaque().test(cover[at])) y=Math.max(y,tops[at]);
        if (trace!=null && type==Heightmap.Types.OCEAN_FLOOR) {
            trace.candidate(x,y,z);
            trace.observed(getBlockState(new BlockPos(x,y-1,z)),"survival-filter");
        }
        return y;
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        int x=pos.getX(), z=pos.getZ(), y=pos.getY(), at=slot(x,z);
        if (at>=0 && cover[at]!=null && tops[at]==y+1) return cover[at];
        if (at>=0 && stems[at]!=null && y>=stemBase[at] && y<stemTop[at]) return stems[at];
        var s=sample(x,z);
        int surface=floor(x,z,s);
        if (y>=surface && at>=0 && plants[at]!=null && y<plantTop[at]) return plants[at];
        if (y>=surface) return s.hasFluid() && y<s.fluidY() ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
        if (y<surface-1) {
            int depth=surface-1-y;
            if (preview!=null && preview.interpolated(x,z,s)) {
                // Undo the interpolated offset and skip the display snow layer.
                int top=s.surfaceY();
                if (BuiltInRegistries.BLOCK.byId(s.topBlockIndex())==Blocks.SNOW) top--;
                return preview.blockAt(x,top-1-depth,z);
            }
            int block=depth<4 ? s.underBlockIndex() : s.deepBlockIndex();
            return block==ClientColumnSample.NO_BLOCK ? Blocks.STONE.defaultBlockState()
                    : BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
        }
        // The sampled surface already includes the generator's preview rules.
        // Pending chunk refinement does not invalidate the supplied planting soil.
        var soil = BuiltInRegistries.BLOCK.byId(s.topBlockIndex()).defaultBlockState();
        boolean between = preview == null || preview.interpolated(x,z,s);
        if (between) soil = session.previewSoil(x,z,s.surfaceY(),soil);
        // Low plants do not need the finished ground. Where it is bare, no tree asks for them.
        if (preview == null || at < 0 || plan.cover || !between && !s.surfacePending() || !session.context.finishesSoil()) return soil;
        if (soils[at] == null) {
            var biome = climate.getBiome(pos);
            soils[at] = session.context.finishedSoil(pos.immutable(),soil,
                    biome != null ? biome : session.context.cacheBiomeHolder(fallback(x,z,s)),preview::height);
        }
        return soils[at];
    }

    @Override public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> predicate) {
        return predicate.test(getBlockState(pos));
    }
}
