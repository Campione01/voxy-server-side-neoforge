package dev.xantha.vss.common.worldgen;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.datafixers.util.Either;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.InclusiveRange;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.neoforged.fml.loading.FMLPaths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** The released mod's injectors, with the parameters a prediction client decodes. */
@EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
class LithostitchedParametersTest {
    private static final String BIOME_INJECTOR = "dev.worldgen.lithostitched.%s.worldgen.biomeinjector.";
    private static final ResourceKey<?> REGION = ResourceKey.create(
            ResourceKey.createRegistryKey(ResourceLocation.parse("lithostitched:region")), ResourceLocation.parse("test:region"));

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    /** Equal to every wave of its scale, like a function decoded twice. Counts what a lookup asks of it. */
    private static final class Wave implements DensityFunction.SimpleFunction {
        private final int scale;
        private int hashes, computed;

        Wave(int scale) { this.scale = scale; }

        @Override public double compute(FunctionContext at) {
            computed++;
            return Math.sin((at.blockX() * 31 + at.blockY() * 7 + at.blockZ()) / (double) scale);
        }
        @Override public double minValue() { return -1; }
        @Override public double maxValue() { return 1; }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { throw new UnsupportedOperationException(); }
        @Override public boolean equals(Object other) { return other instanceof Wave wave && wave.scale == scale; }
        @Override public int hashCode() { hashes++; return scale; }
    }

    private record Rules(List<Object> injectors, List<Wave> waves) {
        Object parameters(int injector) throws ReflectiveOperationException {
            Object owner = injectors.get(injector);
            return owner.getClass().getMethod("parameters").invoke(owner);
        }

        boolean matches(int injector, DensityFunction.FunctionContext at, Climate.TargetPoint climate,
                        HashMap<DensityFunction, Double> values, ResourceKey<?> region) throws ReflectiveOperationException {
            Object parameters = parameters(injector);
            return (boolean) parameters.getClass().getMethod("matches", DensityFunction.FunctionContext.class,
                    Climate.TargetPoint.class, HashMap.class, ResourceKey.class).invoke(parameters, at, climate, values, region);
        }
    }

    private static InclusiveRange<Double> range(double min, double max) { return new InclusiveRange<>(min, max); }

    private static Rules rules(ClassLoader loader) throws ReflectiveOperationException {
        String implementation = BIOME_INJECTOR.formatted("impl");
        var climate = loader.loadClass(BIOME_INJECTOR.formatted("api") + "BiomeInjector$ClimateParameter");
        var map = loader.loadClass(implementation + "internal.ParameterMap").getConstructor(Map.class, Optional.class);
        var biomes = TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME);
        Holder<?> plains = biomes.getHolderOrThrow(Biomes.PLAINS), river = biomes.getHolderOrThrow(Biomes.RIVER);
        var waves = List.of(new Wave(50), new Wave(50), new Wave(17));
        var caves = new HashMap<Either<Object, DensityFunction>, InclusiveRange<Double>>();
        caves.put(Either.right(waves.get(0)), range(-0.5, 0.8));
        caves.put(Either.left(climate.getField("DEPTH").get(null)), range(0.2, 0.9));
        caves.put(Either.left(climate.getField("WEIRDNESS").get(null)), range(-1, 0.1));
        var rivers = new HashMap<Either<Object, DensityFunction>, InclusiveRange<Double>>();
        rivers.put(Either.right(waves.get(1)), range(-0.2, 1));
        var layouts = new HashMap<Either<Object, DensityFunction>, InclusiveRange<Double>>();
        layouts.put(Either.right(waves.get(2)), range(-0.7, 0.7));
        layouts.put(Either.left(climate.getField("CONTINENTALNESS").get(null)), range(-0.4, 0.4));
        var injectors = new ArrayList<Object>();
        injectors.add(loader.loadClass(implementation + "ForcePlacement").getConstructors()[0].newInstance(
                Optional.empty(), LevelStem.OVERWORLD, 1000, plains, map.newInstance(caves, Optional.empty())));
        injectors.add(loader.loadClass(implementation + "ReplacePartially").getConstructors()[0].newInstance(
                Optional.empty(), LevelStem.OVERWORLD, 1000, HolderSet.direct(List.of()), river, map.newInstance(rivers, Optional.of(REGION))));
        injectors.add(loader.loadClass(implementation + "DispatchAlternateLayout").getConstructors()[0].newInstance(
                Optional.empty(), LevelStem.OVERWORLD, 1000, map.newInstance(layouts, Optional.empty()),
                new Climate.ParameterList<>(List.of(com.mojang.datafixers.util.Pair.of(Climate.parameters(0, 0, 0, 0, 0, 0, 0), plains)))));
        injectors.add(loader.loadClass(implementation + "ReplaceFully").getConstructors()[0].newInstance(
                Optional.empty(), LevelStem.OVERWORLD, 1000, HolderSet.direct(List.of()), river));
        return new Rules(injectors, waves);
    }

    /** The released classes read their mod's configuration when they load, from a library inside the jar. */
    private static URLClassLoader open(Path folder) throws Exception {
        var jar = Path.of(System.getProperty("vss.lithostitchedJar"));
        var urls = new ArrayList<>(List.of(jar.toUri().toURL()));
        try (var file = new JarFile(jar.toFile())) {
            for (var entry : (Iterable<JarEntry>) file.stream().filter(e -> e.getName().matches("META-INF/jarjar/.*\\.jar"))::iterator) {
                var library = folder.resolve(entry.getName().substring(entry.getName().lastIndexOf('/') + 1));
                try (var content = file.getInputStream(entry)) { Files.copy(content, library); }
                urls.add(library.toUri().toURL());
            }
        }
        var loader = new URLClassLoader(urls.toArray(java.net.URL[]::new), LithostitchedParametersTest.class.getClassLoader());
        var directory = FMLPaths.class.getDeclaredField("absolutePath");
        directory.setAccessible(true);
        Object before = directory.get(FMLPaths.CONFIGDIR);
        directory.set(FMLPaths.CONFIGDIR, folder);
        try {
            Class.forName("dev.worldgen.lithostitched.Lithostitched", true, loader);
        } finally {
            directory.set(FMLPaths.CONFIGDIR, before);
        }
        return loader;
    }

    @Test void preparedInjectorsMatchTheSamePlacesWithoutHashingTheirFunctions(@TempDir Path folder) throws Exception {
        try (var loader = open(folder)) {
            Rules decoded = rules(loader), prepared = rules(loader);
            LithostitchedBiomeSnapshot.prepareParameters(prepared.injectors());
            prepared.waves().forEach(wave -> wave.hashes = wave.computed = 0);
            decoded.waves().forEach(wave -> wave.hashes = wave.computed = 0);
            var matched = new int[3];
            int lookups = 0;
            for (int x = -64; x < 64; x += 3) for (int step = 0; step < 24; step++) {
                var at = new DensityFunction.SinglePointContext(x, 60 - step, step * 11);
                var climate = Climate.target(0, 0, (step % 7 - 3) * 0.2F, 0, (step % 6) * 0.2F, (step % 5 - 2) * 0.3F);
                var region = step % 2 == 0 ? REGION : ResourceKey.create(REGION.registryKey(), ResourceLocation.parse("test:other"));
                HashMap<DensityFunction, Double> before = new HashMap<>(), after = new HashMap<>();
                int computed = prepared.waves().get(0).computed + prepared.waves().get(1).computed;
                for (int i = 0; i < 3; i++) {
                    boolean expected = decoded.matches(i, at, climate, before, region);
                    assertEquals(expected, prepared.matches(i, at, climate, after, region), i + " at " + x + "," + step);
                    if (expected) matched[i]++;
                }
                assertTrue(prepared.waves().get(0).computed + prepared.waves().get(1).computed <= computed + 1,
                        "equal functions of two injectors share one value for a lookup");
                lookups++;
            }
            for (int i = 0; i < 3; i++) assertTrue(matched[i] > 0 && matched[i] < lookups, "injector " + i + " decides nothing: " + matched[i]);
            for (int i = 0; i < 3; i++) {
                assertEquals(0, prepared.waves().get(i).hashes, "a lookup hashed function " + i);
                assertTrue(decoded.waves().get(i).hashes > 0);
            }
            assertTrue(prepared.waves().get(2).computed < lookups, "a climate range that fails first needs no density");

            // Lithostitched binds an injector's functions again when it is given to another source.
            var visitor = loader.loadClass("dev.worldgen.lithostitched.api.worldgen.util.DensityFunctionWrapper");
            var bind = Arrays.stream(visitor.getConstructors()).filter(c -> c.getParameterCount() == 4).findFirst().orElseThrow();
            for (Rules rules : List.of(decoded, prepared)) for (int i = 0; i < 3; i++) {
                Object parameters = rules.parameters(i);
                parameters.getClass().getMethod("mapAll", visitor).invoke(parameters, bind.newInstance(5L, false, null, null));
            }
            for (int x = -40; x < 40; x += 9) for (int i = 0; i < 3; i++) {
                var at = new DensityFunction.SinglePointContext(x, 40, 3);
                var climate = Climate.target(0, 0, 0, 0, 0.5F, 0);
                assertEquals(decoded.matches(i, at, climate, new HashMap<>(), REGION), prepared.matches(i, at, climate, new HashMap<>(), REGION));
            }
        }
    }

    @Test void parametersOfAnotherShapeStayAsTheyAre() {
        var ranges = new LinkedHashMap<String, String>(Map.of("temperature", "0..1"));
        var other = new Object() { public Map<String, String> parameters() { return ranges; } };
        assertDoesNotThrow(() -> LithostitchedBiomeSnapshot.prepareParameters(List.of(other, "no injector")));
        assertSame(ranges, other.parameters());
        assertEquals(Map.of("temperature", "0..1"), ranges);
    }
}
