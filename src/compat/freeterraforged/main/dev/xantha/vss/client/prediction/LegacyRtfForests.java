package dev.xantha.vss.client.prediction;

import com.google.common.collect.MapMaker;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/**
 * RTF's forests for distant planting: its Poisson spread, its chances by elevation and biome edge, and its template trees. RTF
 * reads the biome edge from a terrain tile. Its climate gives the same edge for a single column, so no tile is asked for.
 */
final class LegacyRtfForests implements PredictionOwnForests {
    /** Of RTF's FastPoissonModifier, which has it as a literal. */
    private static final int POISSON_SEED = 234523;
    private static final int SAMPLED_CHUNKS = 16, SAMPLED_COUNTS = 2048;

    /** One FastPoissonModifier. The density noise has no biome edge in it; fadesAtEdges says that RTF would add one. */
    private record Spread(int radius, float jitter, float scale, float fade, boolean fadesAtEdges, Object density, Object variance) { }
    /** One condition of a choice: RTF's range over the elevation, or over the distance to the biome's edge. */
    private record Condition(MethodHandle range, boolean edge) { }
    private record Choice(PlacedFeature feature, float chance, List<Condition> conditions) { }
    /** The template trees of one feature: the rule for a root, and the size of every template. */
    private record Trees(Object placement, Object[] dimensions, List<ConfiguredFeature<?, ?>> models) { }

    private final ClientTerrainSampler owner;
    private final Class<?> poisson, countExtra, selector, template, noiseType, visitorType, cellType, chunkType, templateApi;
    private final MethodHandle radius, scale, jitter, fade, density, variance, poissonContext, visit;
    private final MethodHandle tile, reader, cell, climate, edge, fading, densityNoise, compute;
    private final MethodHandle entries, option, chance, conditions, range, scaleY, elevation, chances, record, next;
    private final Class<?> atEdge, atElevation;
    private final MethodHandle templates, placement, paste, decorator, config, manager, load, dimensions, canPlaceAt;
    private final float leastFade;
    private final Map<PlacementModifier, Spread> spreads = new ConcurrentHashMap<>();
    // By identity: a feature's own hash goes through its whole configuration.
    private final Map<ConfiguredFeature<?, ?>, List<Choice>> selectors = new MapMaker().weakKeys().makeMap();
    private final Map<ConfiguredFeature<?, ?>, Trees> trees = new MapMaker().weakKeys().makeMap();
    private final AtomicBoolean unknownCondition = new AtomicBoolean();

    /** Null for another variant and where RTF changed one of the types; its forests then stay out of distant templates. */
    static LegacyRtfForests of(ClientTerrainSampler owner, Object context) throws ReflectiveOperationException {
        if (FreeTerraForgedVariant.fromClass(context.getClass()) != FreeTerraForgedVariant.LEGACY) return null;
        try { return new LegacyRtfForests(owner, context); }
        catch (ReflectiveOperationException | WrongMethodTypeException | ClassCastException | IllegalArgumentException changed) {
            VSSLogger.warn("Distant templates leave out ReTerraForged's own forests: " + changed);
            return null;
        }
    }

    private LegacyRtfForests(ClientTerrainSampler owner, Object context) throws ReflectiveOperationException {
        this.owner = owner;
        var types = new Types(context.getClass().getClassLoader());

        noiseType = types.of("noise.module.Noise");
        poisson = types.of("feature.placement.poisson.FastPoissonModifier");
        radius = types.field(poisson, "radius", int.class);
        scale = types.field(poisson, "scale", float.class);
        jitter = types.field(poisson, "jitter", float.class);
        fade = types.field(poisson, "biomeFade", float.class);
        density = types.method(poisson, "getDensityNoise", Object.class, int.class, ChunkPos.class, RandomState.class);
        var densityType = types.of("feature.placement.poisson.DensityNoise");
        var varianceType = types.of("feature.placement.poisson.BiomeVariance");
        variance = types.field(densityType, "variance", Object.class);
        densityNoise = types.create(densityType, varianceType, noiseType);
        leastFade = varianceType.getField("MIN_FADE").getFloat(null);
        compute = types.method(noiseType, "compute", float.class, float.class, float.class, int.class);
        var contextType = types.of("feature.placement.poisson.FastPoissonContext");
        poissonContext = types.create(contextType, int.class, float.class, float.class, noiseType);
        var spreader = types.of("feature.placement.poisson.FastPoisson");
        visitorType = types.of("feature.placement.poisson.FastPoisson$Visitor");
        var local = (ThreadLocal<?>) spreader.getField("LOCAL_POISSON").get(null);
        visit = MethodHandles.foldArguments(types.method(spreader, "visit", void.class, int.class, int.class, int.class, Random.class,
                contextType, Object.class, visitorType), types.lookup.findVirtual(ThreadLocal.class, "get", MethodType.methodType(Object.class)).bindTo(local));

        cellType = types.of("cell.Cell");
        cell = types.create(cellType);
        edge = types.field(cellType, "biomeRegionEdge", float.class);
        var tileType = types.of("densityfunction.tile.Tile");
        chunkType = types.of("densityfunction.tile.Tile$Chunk");
        var sizeType = types.of("densityfunction.tile.Size");
        var resource = types.load("concurrent.Resource");
        Object blocks = sizeType.getMethod("blocks", int.class, int.class).invoke(null, 0, 0);
        Object chunks = sizeType.getMethod("chunks", int.class, int.class).invoke(null, 0, 0);
        fading = types.create(varianceType, chunkType, float.class);
        var held = types.create(types.load("concurrent.SimpleResource"), Object.class, Consumer.class);
        // A tile of one chunk whose columns and chunks come from the caller's arrays.
        MethodHandle whole = MethodHandles.insertArguments(types.create(tileType, int.class, int.class, int.class, int.class, sizeType, sizeType,
                resource, resource), 0, 0, 0, 0, 0, blocks, chunks);
        var hold = MethodHandles.insertArguments(held, 1, (Consumer<Object>) ignored -> { });
        tile = MethodHandles.filterArguments(whole, 0, hold, hold);
        reader = types.method(tileType, "getChunkReader", Object.class, int.class, int.class);
        Object heightmap = context.getClass().getField("generator").get(context);
        heightmap = heightmap.getClass().getMethod("getHeightmap").invoke(heightmap);
        Object climates = heightmap.getClass().getMethod("climate").invoke(heightmap);
        climate = types.method(climates.getClass(), "apply", void.class, cellType, float.class, float.class, boolean.class).bindTo(climates);
        Object levels = heightmap.getClass().getMethod("levels").invoke(heightmap);
        scaleY = types.method(levels.getClass(), "scale", float.class, int.class).bindTo(levels);
        elevation = types.method(levels.getClass(), "elevation", float.class, float.class).bindTo(levels);

        countExtra = types.of("feature.placement.LegacyCountExtraModifier");
        selector = types.of("feature.chance.ChanceFeature");
        entries = types.method(types.of("feature.chance.ChanceFeature$Config"), "entries", List.class);
        var entry = types.of("feature.chance.ChanceFeature$Entry");
        option = types.method(entry, "feature", Holder.class);
        chance = types.method(entry, "chance", float.class);
        conditions = types.method(entry, "modifiers", List.class);
        range = types.method(types.of("feature.chance.RangeChanceModifier"), "apply", float.class, float.class);
        atEdge = types.of("feature.chance.BiomeEdgeChanceModifier");
        atElevation = types.of("feature.chance.ElevationChanceModifier");
        var chancesType = types.of("feature.chance.ChanceContext");
        chances = types.lookup(chancesType).unreflect(chancesType.getMethod("make", int.class)).asType(MethodType.methodType(Object.class, int.class));
        record = types.method(chancesType, "record", void.class, int.class, float.class);
        next = types.method(chancesType, "nextIndex", int.class, RandomSource.class);

        template = types.of("feature.template.TemplateFeature");
        var configType = types.of("feature.template.TemplateFeature$Config");
        var placementType = types.of("feature.template.placement.TemplatePlacement");
        var pasteType = types.of("feature.template.paste.PasteConfig");
        var decoratorType = types.of("feature.template.decorator.DecoratorConfig");
        templates = types.method(configType, "templates", List.class);
        placement = types.method(configType, "placement", Object.class);
        paste = types.method(configType, "paste", Object.class);
        decorator = types.method(configType, "decorator", Object.class);
        config = types.create(configType, List.class, placementType, pasteType, decoratorType);
        templateApi = types.load("server.RTFMinecraftServer");
        manager = types.method(templateApi, "getFeatureTemplateManager", Object.class);
        var templateType = types.of("feature.template.template.FeatureTemplate");
        load = types.method(types.of("feature.template.template.FeatureTemplateManager"), "load", Object.class, ResourceLocation.class);
        dimensions = types.method(templateType, "getDimensions", Object.class, Mirror.class, Rotation.class);
        canPlaceAt = types.method(placementType, "canPlaceAt", boolean.class, LevelAccessor.class, BlockPos.class,
                types.of("feature.template.template.Dimensions"));
    }

    /** RTF's types by their name below its world generation package, as handles that take and return them as Object. */
    static final class Types {
        private final ClassLoader loader;
        private final MethodHandles.Lookup lookup = MethodHandles.lookup();

        Types(ClassLoader loader) { this.loader = loader; }

        Class<?> of(String name) throws ClassNotFoundException { return loader.loadClass(FreeTerraForgedVariant.LEGACY.worldgenClass(name)); }
        Class<?> load(String name) throws ClassNotFoundException { return loader.loadClass(FreeTerraForgedVariant.LEGACY.packagePrefix + name); }

        MethodHandles.Lookup lookup(Class<?> type) throws IllegalAccessException { return MethodHandles.privateLookupIn(type, lookup); }

        private static MethodHandle plain(MethodHandle handle) {
            var type = handle.type();
            for (int i = 0; i < type.parameterCount(); i++) {
                var parameter = type.parameterType(i);
                if (parameter.getName().startsWith(FreeTerraForgedVariant.LEGACY.packagePrefix)) type = type.changeParameterType(i, Object.class);
            }
            return handle.asType(type.returnType().isPrimitive() ? type : type.changeReturnType(Object.class));
        }

        MethodHandle field(Class<?> owner, String name, Class<?> type) throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            return lookup(owner).unreflectGetter(field).asType(MethodType.methodType(type, Object.class));
        }

        MethodHandle method(Class<?> owner, String name, Class<?> result, Class<?>... parameters) throws ReflectiveOperationException {
            var handle = plain(lookup(owner).unreflect(owner.getDeclaredMethod(name, parameters)));
            return handle.asType(handle.type().changeParameterType(0, Object.class).changeReturnType(result));
        }

        MethodHandle create(Class<?> type, Class<?>... parameters) throws ReflectiveOperationException {
            return plain(lookup(type).unreflectConstructor(type.getConstructor(parameters)));
        }
    }

    static RuntimeException failed(String what, Throwable failure) {
        PredictionWorkDeferred.rethrowSignal(failure);
        if (failure instanceof RuntimeException unchecked) return unchecked;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException("ReTerraForged's " + what + " failed", failure);
    }

    @Override public boolean covers(PlacedFeature feature) {
        return feature.placement().stream().anyMatch(poisson::isInstance)
                || feature.getFeatures().anyMatch(part -> selector.isInstance(part.feature()) || template.isInstance(part.feature()));
    }

    @Override public OptionalDouble mean(PlacementModifier modifier) {
        long total = 0;
        if (poisson.isInstance(modifier)) {
            for (int i = 0; i < SAMPLED_CHUNKS; i++) total += places(modifier, new BlockPos(i % 4 * 1024, 0, i / 4 * 1024)).size();
            // A forest too thin for these chunks still grows somewhere.
            return OptionalDouble.of((double) Math.max(1, total) / SAMPLED_CHUNKS);
        }
        if (!countExtra.isInstance(modifier)) return OptionalDouble.empty();
        var random = RandomSource.create(POISSON_SEED);
        // It reads nothing but the random source.
        for (int i = 0; i < SAMPLED_COUNTS; i++) try (var counted = modifier.getPositions(null, random, BlockPos.ZERO)) { total += counted.count(); }
        return OptionalDouble.of((double) total / SAMPLED_COUNTS);
    }

    private Spread spread(PlacementModifier modifier) {
        try {
            float fades = (float) fade.invokeExact((Object) modifier);
            // Without a state RTF leaves the edge out of the noise.
            Object noise = (Object) density.invokeExact((Object) modifier, poissonSeed(), ChunkPos.ZERO, (RandomState) null);
            return new Spread((int) radius.invokeExact((Object) modifier), (float) jitter.invokeExact((Object) modifier),
                    (float) scale.invokeExact((Object) modifier), fades, fades > leastFade, noise, (Object) variance.invokeExact(noise));
        } catch (Throwable failure) { throw failed("Poisson settings", failure); }
    }

    private int poissonSeed() { return (int) owner.profile().seed() + POISSON_SEED; }

    private float edge(Object column, float x, float z) throws Throwable {
        climate.invokeExact(column, x, z, true);
        return (float) edge.invokeExact(column);
    }

    @Override public List<BlockPos> places(PlacementModifier modifier, BlockPos origin) {
        if (!poisson.isInstance(modifier)) return null;
        var spread = spreads.computeIfAbsent(modifier, this::spread);
        var result = new ArrayList<BlockPos>();
        try {
            Object context = (Object) poissonContext.invokeExact(spread.radius, spread.jitter, spread.scale,
                    spread.fadesAtEdges ? fading(spread) : spread.density);
            InvocationHandler visitor = (proxy, method, point) -> {
                if (method.getDeclaringClass() == Object.class) throw new UnsupportedOperationException(method.toString());
                result.add(new BlockPos((int) point[0], 0, (int) point[1]));
                return null;
            };
            visit.invokeExact(poissonSeed(), origin.getX() >> 4, origin.getZ() >> 4, new Random(owner.profile().seed()), context, (Object) null,
                    Proxy.newProxyInstance(visitorType.getClassLoader(), new Class<?>[]{visitorType}, visitor));
            return result;
        } catch (Throwable failure) { throw failed("Poisson spread", failure); }
    }

    /** RTF's density noise over a chunk whose columns are all one cell, which gets the edge of a column just before it is read. */
    private Object fading(Spread spread) throws Throwable {
        Object column = (Object) cell.invokeExact();
        var columns = (Object[]) Array.newInstance(cellType, 256);
        Arrays.fill(columns, column);
        Object chunk = (Object) reader.invokeExact((Object) tile.invokeExact((Object) columns, (Object) Array.newInstance(chunkType, 1)), 0, 0);
        Object noise = (Object) densityNoise.invokeExact((Object) fading.invokeExact(chunk, spread.fade), spread.variance);
        InvocationHandler read = (proxy, method, point) -> {
            if (!method.getName().equals("compute")) throw new UnsupportedOperationException(method.toString());
            edge(column, (float) point[0], (float) point[1]);
            return (float) compute.invokeExact(noise, (float) point[0], (float) point[1], (int) point[2]);
        };
        return Proxy.newProxyInstance(noiseType.getClassLoader(), new Class<?>[]{noiseType}, read);
    }

    private List<Choice> choices(ConfiguredFeature<?, ?> feature) {
        try {
            var result = new ArrayList<Choice>();
            for (Object entry : (List<?>) entries.invokeExact((Object) feature.config())) {
                var limits = new ArrayList<Condition>();
                for (Object condition : (List<?>) conditions.invokeExact(entry)) {
                    if (!atEdge.isInstance(condition) && !atElevation.isInstance(condition)) {
                        if (!unknownCondition.getAndSet(true)) VSSLogger.warn("Distant templates leave out a forest with a chance of the unknown type "
                                + condition.getClass().getName());
                        return List.of();
                    }
                    limits.add(new Condition(range.bindTo(condition), atEdge.isInstance(condition)));
                }
                result.add(new Choice((PlacedFeature) ((Holder<?>) option.invokeExact(entry)).value(), (float) chance.invokeExact(entry), List.copyOf(limits)));
            }
            return List.copyOf(result);
        } catch (Throwable failure) { throw failed("chances", failure); }
    }

    @Override public List<Option> options(ConfiguredFeature<?, ?> feature) {
        if (!selector.isInstance(feature.feature())) return null;
        var choices = selectors.computeIfAbsent(feature, this::choices);
        float total = 0;
        for (var choice : choices) total += choice.chance;
        var result = new ArrayList<Option>();
        for (var choice : choices) result.add(new Option(choice.feature, total > 0 ? choice.chance / total : 0));
        return result;
    }

    @Override public PlacedFeature choose(ConfiguredFeature<?, ?> selector, RandomSource random, BlockPos pos) {
        var choices = selectors.computeIfAbsent(selector, this::choices);
        try {
            // RTF reads the filtered height of the column. It is the top block's here, whichever way the ground was sampled.
            float height = (float) elevation.invokeExact((float) scaleY.invokeExact(pos.getY() - 1));
            float edge = Float.NaN;
            Object odds = (Object) chances.invokeExact(choices.size());
            for (int i = 0; i < choices.size(); i++) {
                float chance = choices.get(i).chance;
                for (var condition : choices.get(i).conditions) {
                    if (condition.edge && Float.isNaN(edge)) edge = edge((Object) cell.invokeExact(), pos.getX(), pos.getZ());
                    chance *= (float) condition.range.invokeExact(condition.edge ? edge : height);
                }
                record.invokeExact(odds, i, chance);
            }
            int chosen = (int) next.invokeExact(odds, random);
            return chosen < 0 ? null : choices.get(chosen).feature;
        } catch (Throwable failure) { throw failed("chances", failure); }
    }

    private Trees trees(ConfiguredFeature<?, ?> feature) {
        Object own = feature.config();
        try {
            Object rule = (Object) placement.invokeExact(own);
            Object files = (Object) manager.invokeExact(FreeTerraForgedDecorationContext.templateServer(owner, templateApi));
            var sizes = new ArrayList<Object>();
            var models = new ArrayList<ConfiguredFeature<?, ?>>();
            for (Object name : (List<?>) templates.invokeExact(own)) {
                sizes.add((Object) dimensions.invokeExact((Object) load.invokeExact(files, (ResourceLocation) name), Mirror.NONE, Rotation.NONE));
                models.add(single(feature, (Object) config.invokeExact((List) List.of(name), rule, (Object) paste.invokeExact(own), (Object) decorator.invokeExact(own))));
            }
            return new Trees(rule, sizes.toArray(), List.copyOf(models));
        } catch (Throwable failure) { throw failed("tree templates", failure); }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ConfiguredFeature<?, ?> single(ConfiguredFeature<?, ?> original, Object config) {
        return new ConfiguredFeature(original.feature(), (FeatureConfiguration) config);
    }

    @Override public List<ConfiguredFeature<?, ?>> models(ConfiguredFeature<?, ?> feature) {
        return template.isInstance(feature.feature()) ? trees.computeIfAbsent(feature, this::trees).models : null;
    }

    @Override public int grow(ConfiguredFeature<?, ?> tree, WorldGenLevel level, RandomSource random, BlockPos pos) {
        var own = trees.get(tree);
        // RTF turns and mirrors a tree before it draws the template, and before it looks at the ground. Neither changes the height.
        random.nextInt(Mirror.values().length);
        random.nextInt(Rotation.values().length);
        int model = random.nextInt(own.models.size());
        try { return (boolean) canPlaceAt.invokeExact(own.placement, (LevelAccessor) level, pos, own.dimensions[model]) ? model : -1; }
        catch (Throwable failure) { throw failed("tree placement", failure); }
    }
}
