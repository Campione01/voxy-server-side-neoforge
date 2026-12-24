package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.common.worldgen.LegacyRtfHydrology;
import dev.xantha.vss.networking.server.session.WorldgenRegistrySnapshotTestBridge;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Levels on the Overworld's noise settings in a REALISTIC world, with -PvssReTerraForgedJar: one follows the Overworld's
 * landscape, the others are kept out by the preset's overworldTerrainOverrides. ReTerraForged decides each of them with the code
 * a server runs, and the prediction of each has to be the terrain of RTF's own level.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class LegacyRtfHydrologyTest {
    private static final String RTF = "raccoonman.reterraforged.", LANDSCAPES = RTF + "world.worldgen.hydrology.landscape.world.";
    private static final long SEED = 918273645123L;
    private static final ResourceKey<Level> FOLLOWER = level("follower"), EXCLUDED = level("excluded"), OTHER_TERRAIN = level("other_terrain");

    private final LegacyRtfRuntimeTest.RtfLoader loader = new LegacyRtfRuntimeTest.RtfLoader(Path.of(System.getProperty("vss.reTerraForgedJar")));
    private final FreeTerraForgedCompat.Api api = new FreeTerraForgedCompat.Api(loader);
    private final Class<?> stateClass = LegacyRtfRuntimeTest.stateClass(loader);
    private final List<NoiseRouter> routers = new ArrayList<>();
    private final List<Object> predictions = new ArrayList<>();

    LegacyRtfHydrologyTest() throws Exception { }

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static ResourceKey<Level> level(String name) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("vss_test", name));
    }

    @Test
    void onlyALevelThatFollowsTheOverworldIsPredictedWithItsRivers() throws Exception {
        Object preset = loader.loadClass(RTF + "data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
        boolean realistic = Arrays.stream(api.stateType.getMethods()).anyMatch(method -> method.getName().equals("fluvialOverlay"));
        if (realistic) preset = withRivers(preset);
        RegistryAccess world = LegacyRtfRuntimeTest.snapshot(loader, preset);
        try {
            if (!realistic) {
                Object overworld = predict(world), other = predict(world);
                assertFalse(LegacyRtfHydrology.keptOut(other, overworld), "a release before 0.0.9 keeps no level out");
                return;
            }
            try (var server = new RtfServer(world)) {
                Object overworld = server.open(Level.OVERWORLD);
                RegistryAccess received = received(world);
                // The follower comes last: a preset made for another level must not have changed the one it reads.
                for (var level : List.of(EXCLUDED, OTHER_TERRAIN, FOLLOWER)) {
                    Object own = server.open(level);
                    JsonObject root = WorldgenRegistrySnapshotTestBridge.withLegacyRtfHydrology(new JsonObject(), LegacyRtfHydrology.keptOut(own, overworld));
                    Object predicted = predict(LegacyRtfRuntime.registries(root, received, level.location()));
                    assertEquals(heights(own), heights(predicted), level + " is predicted as RTF generates it");
                    if (level == FOLLOWER) {
                        assertSame(server.landscape, overlay(predicted), "the Overworld's landscape");
                        assertEquals(heights(overworld), heights(predicted));
                    } else {
                        assertNull(overlay(predicted), level + " has no REALISTIC landscape");
                        assertNotEquals(heights(overworld), heights(predicted), level + " shows none of the Overworld's rivers");
                    }
                }
            }
        } finally {
            for (Object state : predictions) new FreeTerraForgedCells(api.context.invoke(state)).close();
            ((java.util.concurrent.ExecutorService) loader.loadClass(RTF + "concurrent.cache.Cache").getField("SCHEDULER").get(null)).shutdownNow();
        }
    }

    /** REALISTIC, with one level excluded and one on terrain of its own. */
    private Object withRivers(Object preset) throws Exception {
        Object rivers = preset.getClass().getMethod("rivers").invoke(preset);
        var mode = rivers.getClass().getField("hydrologyMode");
        mode.set(rivers, mode.getType().getField("REALISTIC").get(null));
        Class<?> override = loader.loadClass(RTF + "data.worldgen.preset.settings.OverworldTerrainOverride");
        Class<?> kind = loader.loadClass(override.getName() + "$Kind");
        var create = override.getConstructor(kind, boolean.class);
        return preset.getClass().getMethod("withOverworldTerrainOverrides", Map.class).invoke(preset, Map.of(
                EXCLUDED.location(), create.newInstance(kind.getField("MIRROR").get(null), true),
                OTHER_TERRAIN.location(), create.newInstance(kind.getField("TERRAIN").get(null), false)));
    }

    /** The world's registries as a client holds them: with an instance of the preset that went through its codec. */
    @SuppressWarnings("unchecked")
    private static RegistryAccess received(RegistryAccess world) throws Exception {
        Object preset = world.registryOrThrow(LegacyRtfRuntime.PRESETS).getOrThrow(LegacyRtfRuntime.PRESET);
        var codec = (Codec<Object>) preset.getClass().getField("DIRECT_CODEC").get(null);
        var presets = new MappedRegistry<Object>(LegacyRtfRuntime.PRESETS, Lifecycle.stable());
        presets.register(LegacyRtfRuntime.PRESET, codec.parse(JsonOps.INSTANCE, codec.encodeStart(JsonOps.INSTANCE, preset).getOrThrow()).getOrThrow(),
                RegistrationInfo.BUILT_IN);
        return new RegistryAccess.ImmutableRegistryAccess(List.of(presets.freeze(), world.registryOrThrow(LegacyRtfRuntime.NOISES),
                world.registryOrThrow(Registries.DENSITY_FUNCTION)));
    }

    private Object newState() throws Exception {
        return LegacyRtfRuntimeTest.newState(stateClass, loader, SEED, LegacyRtfRuntimeTest.markedRouter(loader), routers);
    }

    /** The state VSS initializes for a level that RTF bound on the server. */
    private Object predict(RegistryAccess registries) throws Exception {
        Object state = newState();
        FreeTerraForgedCompat.scoped(api.overworld, true, () -> { api.initialize(state, registries); return null; });
        predictions.add(state);
        return state;
    }

    private Object overlay(Object state) throws Exception {
        Object context = api.context.invoke(state);
        return context.getClass().getMethod("fluvialOverlay").invoke(context);
    }

    private List<Double> heights(Object state) throws Exception {
        var height = FreeTerraForgedDensity.map(api.context.invoke(state), routers.getFirst()).finalDensity();
        var result = new ArrayList<Double>();
        for (int i = 0; i < 16; i++) result.add(height.compute(new DensityFunction.SinglePointContext(i * 37 - 300, 80, -i * 53 + 200)));
        return result;
    }

    /** RTF's side of a server: levels opened by its own binding and initializer, the Overworld with a landscape that is one plain. */
    private final class RtfServer implements AutoCloseable {
        private static final float PLAIN_HEIGHT = 0.9F;
        private final RegistryAccess registries;
        private final Object landscape, binding;
        private final Class<?> request = loader.loadClass(LANDSCAPES + "FluvialOverlayRequest");
        private final Holder<NoiseGeneratorSettings> settings = Holder.Reference.createStandAlone(new HolderOwner<>() { }, NoiseGeneratorSettings.OVERWORLD);
        private final List<Object> states = new ArrayList<>();

        RtfServer(RegistryAccess registries) throws Exception {
            this.registries = registries;
            landscape = proxy(RTF + "world.worldgen.cell.fluvial.FluvialOverlay", (proxy, method, arguments) -> switch (method.getName()) {
                case "owns" -> true;
                case "mark" -> null;
                case "compose" -> {
                    arguments[0].getClass().getField("height").setFloat(arguments[0], PLAIN_HEIGHT);
                    yield true;
                }
                default -> method.isDefault() ? InvocationHandler.invokeDefault(proxy, method, arguments) : method.invoke(this, arguments);
            });
            Object source = proxy(LANDSCAPES + "FluvialOverlaySource", (proxy, method, arguments) ->
                    method.getName().equals("load") ? landscape : InvocationHandler.invokeDefault(proxy, method, arguments));
            Class<?> registry = loader.loadClass(RTF + "world.worldgen.cell.fluvial.FluvialOverlayRegistry");
            Consumer<String> ignored = message -> { };
            binding = loader.loadClass(LANDSCAPES + "FluvialWorldBinding").getConstructor(loader.loadClass(LANDSCAPES + "FluvialOverlaySource"),
                    registry, Consumer.class, Consumer.class).newInstance(source, registry.getMethod("global").invoke(null), ignored, ignored);
        }

        private Object proxy(String type, InvocationHandler handler) throws Exception {
            return Proxy.newProxyInstance(loader, new Class<?>[]{loader.loadClass(type)}, handler);
        }

        Object open(ResourceKey<Level> level) throws Exception {
            Object state = newState();
            Method bind = binding.getClass().getMethod("bind", boolean.class, boolean.class, Object.class, Holder.class, request);
            BiFunction<Object, Object, Object> overlay = (preset, noises) -> {
                try {
                    return bind.invoke(binding, level.equals(Level.OVERWORLD), true, this, settings,
                            request.getConstructor(Path.class, ResourceManager.class, String.class, long.class, preset.getClass(), HolderGetter.class)
                                    .newInstance(null, null, level.location().toString(), SEED, preset, noises));
                } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            };
            initialize(state, level, overlay);
            states.add(state);
            return state;
        }

        /** Since 0.0.11 RTF also asks for the biome source that the level's generator was built with. Neither source is needed here. */
        private void initialize(Object state, ResourceKey<Level> level, BiFunction<Object, Object, Object> overlay) throws Exception {
            Method initializer;
            Object[] arguments;
            try {
                initializer = own("initializeContext", ResourceKey.class, RegistryAccess.class, BiomeSource.class, BiomeSource.class, BiFunction.class);
                arguments = new Object[]{level, registries, null, null, overlay};
            } catch (NoSuchMethodException older) {
                initializer = own("initializeContext", ResourceKey.class, RegistryAccess.class, BiomeSource.class, BiFunction.class);
                arguments = new Object[]{level, registries, null, overlay};
            }
            initializer.invoke(state, arguments);
        }

        /** A method of RTF's RandomState mixin. */
        private Method own(String name, Class<?>... parameters) throws Exception {
            Method method = stateClass.getSuperclass().getDeclaredMethod(name, parameters);
            method.setAccessible(true);
            return method;
        }

        @Override public void close() throws Exception {
            for (Object state : states) own("reterraforged$RTFRandomState$closeGeneratorContext").invoke(state);
        }
    }
}
