package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.mojang.datafixers.util.Pair;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * Coarse previews under ReTerraForged's own RandomState and NoiseChunk mixins, with -PvssReTerraForgedJar: no preview asks for
 * a terrain tile, and its surface is the one it had when its NoiseChunk was made from the state RTF bound.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfPreviewNoiseTest {
    static final String LEVELGEN = "net.minecraft.world.level.levelgen.";
    static final String RTF_MIXINS = "raccoonman.reterraforged.mixin.";
    static final List<String> HOOKED_FEATURES = List.of("ConfiguredFeature", "SeagrassFeature", "KelpFeature");
    private static final Set<String> FEATURE_MIXINS = Set.of("client.FreeTerraForgedPredictionDecorationMixin",
            "client.ReTerraForgedPredictionFeatureMixin");
    private static VoxyMixinHarness mixins;
    static final Map<String, byte[]> MIXED = new LinkedHashMap<>();

    @BeforeAll
    static void applyRtfsMixins() throws Exception {
        if (mixins != null) return; // Mixin allows one transformer per JVM; RtfFluvialColumnsTest uses these classes too.
        var own = new ArrayList<>(List.of("MixinRandomState", "MixinNoiseChunk"));
        // Hooks of 0.0.9 in the game's features.
        for (String hook : List.of("MixinConfiguredFeature", "MixinWaterPlantFeature")) if (released(RTF_MIXINS + hook)) own.add(hook);
        boolean surface = erodesSurface();
        if (surface) own.add("MixinSurfaceSystem");
        mixins =new VoxyMixinHarness(System.getProperty("vss.reTerraForgedJar"), """
                {"required": true, "package": "raccoonman.reterraforged.mixin", "compatibilityLevel": "JAVA_17",
                 "mixins": %s, "injectors": {"defaultRequire": 1}}""".formatted(new Gson().toJson(own)));
        mixins.addConfiguration("vss.compat.test.mixins.json", shippedFeatureMixins());
        boolean snowDepth = RtfSnowLayersTest.hooked();
        if (snowDepth) mixins.addConfiguration("addon.snow.test.mixins.json", RtfSnowLayersTest.HOOK);
        mixins.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        var targets = new ArrayList<>(List.of(LEVELGEN + "RandomState", LEVELGEN + "NoiseChunk"));
        if (surface) targets.add(LEVELGEN + "SurfaceSystem");
        for (String feature : List.of("template.TemplateFeature", "placement.poisson.FastPoissonModifier", "ErodeFeature",
                "chance.BiomeEdgeChanceModifier", "chance.ElevationChanceModifier"))
            targets.add("raccoonman.reterraforged.world.worldgen.feature." + feature);
        for (String feature : HOOKED_FEATURES) targets.add(LEVELGEN + "feature." + feature);
        if (snowDepth) for (String type : List.of("ClientTerrainSampler", "FreeTerraForgedTerrainSampler", "FreeTerraForgedDensity$ExactCell"))
            targets.add("dev.xantha.vss.client.prediction." + type);
        for (String target : targets) MIXED.put(target, mixins.apply(target));
    }

    static boolean released(String type) throws IOException {
        try (var jar = new ZipFile(System.getProperty("vss.reTerraForgedJar"))) {
            return jar.getEntry(type.replace('.', '/') + ".class") != null;
        }
    }

    /** Since RTF 0.0.11 the surface stage of new worlds erodes the ground. Before, a feature did, in every world. */
    static boolean erodesSurface() throws IOException { return released("raccoonman.reterraforged.world.worldgen.feature.SurfaceErosion"); }

    /** The shipped configuration with only the mixins that adapt RTF's features. */
    private static String shippedFeatureMixins() throws IOException {
        var shipped = JsonParser.parseString(Files.readString(Path.of("src/main/resources/vss.compat.mixins.json"))).getAsJsonObject();
        shipped.remove("mixins");
        shipped.remove("refmap");
        var client = new JsonArray();
        for (var name : shipped.getAsJsonArray("client")) if (FEATURE_MIXINS.contains(name.getAsString())) client.add(name);
        shipped.add("client", client);
        return shipped.toString();
    }

    /** RTF asks for C2ME once, when NoiseChunk is initialized. */
    private static byte[] withC2me(byte[] noiseChunk, boolean present) {
        var node = new ClassNode();
        new ClassReader(noiseChunk).accept(node, 0);
        int answers = 0;
        for (var method : node.methods) if (method.name.equals("<clinit>")) for (var insn : method.instructions.toArray())
            if (insn instanceof FieldInsnNode field && field.name.equals("C2ME_PRESENT")
                    && field.getPrevious() instanceof MethodInsnNode question && question.desc.equals("()Z")) {
                method.instructions.set(question, new InsnNode(present ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
                answers++;
            }
        assertEquals(1, answers, "RTF's C2ME question");
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    @Test void previewsWaitForNoTileAndKeepTheirSurface() throws Exception { inGame(Scene.class, "run", false); }

    @Test void previewsWaitForNoTileAndKeepTheirSurfaceWithC2me() throws Exception { inGame(Scene.class, "run", true); }

    /** Runs a static method of the scene with Minecraft, VSS and RTF loaded once more around the mixed classes. */
    static void inGame(Class<?> scene, String method, boolean c2me) throws Exception {
        var path = new ArrayList<URL>();
        path.add(Path.of(System.getProperty("vss.reTerraForgedJar")).toUri().toURL());
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) path.add(Path.of(entry).toUri().toURL());
        var thread = Thread.currentThread();
        var outer = thread.getContextClassLoader();
        var out = System.out;
        var err = System.err;
        try (var loader = new URLClassLoader(path.toArray(URL[]::new), ClassLoader.getPlatformClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] bytes = MIXED.get(name);
                if (bytes != null && name.endsWith(".NoiseChunk")) bytes = withC2me(bytes, c2me);
                if (bytes == null && name.startsWith(LEVELGEN + "RandomState$")) bytes = mixins.generate(name);
                return bytes == null ? super.findClass(name) : defineClass(name, bytes, 0, bytes.length);
            }
        }) {
            thread.setContextClassLoader(loader);
            var run = loader.loadClass(scene.getName()).getDeclaredMethod(method);
            run.setAccessible(true);
            run.invoke(null);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw (Exception) failure.getCause();
        } finally {
            thread.setContextClassLoader(outer);
            System.setOut(out);
            System.setErr(err);
        }
    }

    static final class Scene {
        private static final long SEED = 918273645123L;
        private static final int SEA = 63;
        private static final int[] BLOCKS = {3, 7, 21, -13, 640, 1639, -4588};
        private static final ClientTerrainSampler.TerrainFunction TERRAIN = (x, z) -> 40 + Math.floorMod(x * 31 + z * 17, 90);
        /** What a rule got back from its NoiseChunk while it was bound. */
        private static Map<String, DensityFunction> wrapped;
        private static Map<String, DensityFunction> functions;

        static void run() throws Exception {
            TerrainPredictionFixtures.bootstrap();
            var loader = Scene.class.getClassLoader();
            Object preset = loader.loadClass("raccoonman.reterraforged.data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
            var rtf = LegacyRtfRuntimeTest.snapshot(loader, preset);
            var vanilla = TerrainPredictionFixtures.access();
            var base = TerrainPredictionFixtures.noise().generatorSettings().value();
            var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(),
                    LegacyRtfRuntimeTest.markedRouter(loader), SurfaceRules.sequence(wrappingRule(), base.surfaceRule()), base.spawnTarget(), SEA,
                    base.disableMobGeneration(), base.isAquifersEnabled(), base.oreVeinsEnabled(), base.useLegacyRandomSource());
            var state = FreeTerraForgedCompat.create(true, true, rtf, "reterraforged", settings, true,
                    () -> RandomState.create(settings, vanilla.lookupOrThrow(Registries.NOISE), SEED));
            Object context = context(state);
            assertNotNull(context, "RTF's router markers bind a generator context");
            Object cache = context.getClass().getField("cache").get(context);
            functions = functions(loader, state.router().finalDensity());

            var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(vanilla.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.PLAINS)),
                    Holder.direct(settings));
            var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), -64, 384, "noise", "minecraft:overworld", 1L);
            var sampler = new ClientTerrainSampler(SEED, profile, generator, state, LevelHeightAccessor.create(-64, 384), SEA, null, vanilla);
            var resolver = (ClientSurfaceResolver) field(ClientTerrainSampler.class, "surfaceMaterials").get(sampler);
            var previewState = field(ClientSurfaceResolver.class, "previewState");
            assertNull(context((RandomState) previewState.get(resolver)));

            var own = previews(resolver);
            var ownWrapped = wrapped;
            for (int x : BLOCKS) for (int z : BLOCKS) assertFalse(tile(cache, x, z), "a preview made the tile at " + x + ", " + z);

            // The previous preview: its NoiseChunk made from RTF's state.
            var previous = new ClientSurfaceResolver(generator, state, LevelHeightAccessor.create(-64, 384),
                    vanilla.registryOrThrow(Registries.BIOME), new PredictionBiomeCache(generator.getBiomeSource(), state.sampler()),
                    vanilla.lookupOrThrow(Registries.NOISE));
            previewState.set(previous, state);
            assertEquals(previews(previous), own, "every preview column");
            assertTrue(tile(cache, BLOCKS[0], BLOCKS[0]), "RTF binds a tile to a NoiseChunk made from its state");
            var tops = new HashSet<Integer>();
            for (var column : own) tops.add(column.topBlockIndex());
            assertTrue(tops.containsAll(List.of(BuiltInRegistries.BLOCK.getId(Blocks.GRASS_BLOCK), BuiltInRegistries.BLOCK.getId(Blocks.STONE))),
                    "columns above and far below their preliminary surface");

            boolean readsTiles = readsTiles(context);
            for (var entry : functions.entrySet()) for (int block : BLOCKS) {
                // Away from the chunk of the first preview, whose cells the previous NoiseChunk read from the filtered tile.
                var at = new DensityFunction.SinglePointContext(block + 160, 80, -block);
                double expected = entry.getValue().compute(at);
                // Gradient, erosion and sediment come from the tile filters and may be zero without them.
                if (!entry.getKey().startsWith("field ")) assertNotEquals(0.0, expected, entry.getKey());
                for (String form : List.of("", ", children wrapped")) {
                    String name = entry.getKey() + form;
                    assertEquals(expected, ownWrapped.get(name).compute(at), name + " at " + at);
                    if (!readsTiles) assertEquals(wrapped.get(name).compute(at), ownWrapped.get(name).compute(at), name + " as before at " + at);
                }
            }
        }

        private static List<ClientColumnSample> previews(ClientSurfaceResolver resolver) {
            wrapped = new LinkedHashMap<>();
            var result = new ArrayList<ClientColumnSample>();
            int stone = BuiltInRegistries.BLOCK.getId(Blocks.STONE), none = ClientColumnSample.NO_SPAN;
            try (var request = resolver.request()) {
                for (int x : BLOCKS) for (int z : BLOCKS) for (int step = 0; step < 6; step++) {
                    int bx = x + step * 3, bz = z - step * 5, surface = TERRAIN.surfaceY(bx, bz);
                    boolean flooded = surface < SEA;
                    result.add(resolver.resolvePreview(new ClientColumnSample(surface, flooded ? SEA : none, 0, stone, 0, 0, 0, 0, flooded ? 1 : 0,
                            0, 0, stone, stone, none, none, none, none), bx, bz, TERRAIN));
                }
            }
            return result;
        }

        /** RTF's sampler alone and inside each function RTF maps again for C2ME, and inside vanilla's flat cache. */
        private static Map<String, DensityFunction> functions(ClassLoader loader, DensityFunction sampler) throws Exception {
            String prefix = "raccoonman.reterraforged.world.worldgen.densityfunction.";
            assertEquals(prefix + "CellSampler", sampler.getClass().getName());
            var result = new LinkedHashMap<String, DensityFunction>();
            result.put("CellSampler", sampler);
            result.put("ClampToNearestUnit", (DensityFunction) loader.loadClass(prefix + "ClampToNearestUnit")
                    .getConstructor(DensityFunction.class, int.class).newInstance(sampler, 256));
            result.put("ConditionalFlatCache", (DensityFunction) loader.loadClass(prefix + "ConditionalFlatCache")
                    .getConstructor(DensityFunction.class).newInstance(sampler));
            result.put("LinearSplineFunction", (DensityFunction) loader.loadClass(prefix + "LinearSplineFunction")
                    .getConstructor(DensityFunction.class, List.class)
                    .newInstance(sampler, List.of(Pair.of(0.0, DensityFunctions.constant(0.5)), Pair.of(1.0, sampler))));
            result.put("FlatCache", DensityFunctions.flatCache(sampler));
            Class<?> field = loader.loadClass(prefix + "CellSampler$Field");
            Object lookup = sampler.getClass().getMethod("deferredLookup").invoke(sampler);
            for (Object value : field.getEnumConstants()) result.put("field " + value, (DensityFunction) sampler.getClass()
                    .getConstructor(java.util.function.Supplier.class, field).newInstance(lookup, value));
            return result;
        }

        /** A modded rule that wraps density functions when it is bound and leaves every block to the rules after it. */
        private static SurfaceRules.RuleSource wrappingRule() throws Exception {
            var loader = Scene.class.getClassLoader();
            Class<?> rule = Class.forName(LEVELGEN + "SurfaceRules$SurfaceRule");
            return (SurfaceRules.RuleSource) Proxy.newProxyInstance(loader, new Class<?>[]{SurfaceRules.RuleSource.class}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == args[0];
                    case "toString": return "wrapping rule";
                    case "apply": break;
                    default: throw new UnsupportedOperationException(method.toString());
                }
                if (wrapped.isEmpty()) {
                    var noise = field(args[0].getClass(), "noiseChunk").get(args[0]);
                    var wrap = NoiseChunk.class.getDeclaredMethod("wrap", DensityFunction.class);
                    wrap.setAccessible(true);
                    DensityFunction.Visitor visitor = function -> {
                        try { return (DensityFunction) wrap.invoke(noise, function); }
                        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
                    };
                    functions.forEach((name, function) -> {
                        wrapped.put(name, visitor.apply(function));
                        wrapped.put(name + ", children wrapped", function.mapAll(visitor));
                    });
                }
                return Proxy.newProxyInstance(loader, new Class<?>[]{rule}, (bound, apply, position) -> null);
            });
        }

        private static Object context(RandomState state) throws Exception {
            return Class.forName(LegacyRtfRuntime.STATE).getMethod("generatorContext").invoke(state);
        }

        /** Since 0.0.9 a NoiseChunk with a tile also waits for the tiles of other chunks its functions are asked about. */
        private static boolean readsTiles(Object context) throws Exception {
            Object lookup = context.getClass().getField("lookup").get(context);
            for (var method : lookup.getClass().getMethods())
                if (method.getName().equals("requiresSamplerTile")) return (boolean) method.invoke(lookup, true);
            return false;
        }

        private static boolean tile(Object cache, int x, int z) throws Exception {
            return cache.getClass().getMethod("provideAtChunkIfPresent", int.class, int.class).invoke(cache, x >> 4, z >> 4) != null;
        }

        private static java.lang.reflect.Field field(Class<?> owner, String name) throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
    }
}
