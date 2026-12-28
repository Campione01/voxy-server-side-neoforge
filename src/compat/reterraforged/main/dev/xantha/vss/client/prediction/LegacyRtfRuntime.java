package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.LegacyRtfHydrology;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Prediction initializer for ReTerraForged (the legacy FreeTerraForged API). RTF's RandomState only initializes from a
 * ServerLevel, which a client never has, so VSS replays RTF's own MixinRandomState.initialize against the snapshot's
 * registries: the additional router functions and TerraBlender's uniqueness are wrapped by the state, the preset is
 * bound and, when the router carries CellSampler markers, a background generator context is built. RTF is reached by
 * reflection only, so nothing here links ReTerraForged.
 *
 * The initializer order and rules reproduce ReTerraForged's MixinRandomState (MIT, github.com/Campione01/ReterraForged,
 * branch rtf-0.0.7); the context uses GeneratorContext.makeBackground so prediction does not compete with world
 * generation threads, and makeCached in RTF builds without it.
 */
final class LegacyRtfRuntime {
    static final String STATE = LegacyRtfHydrology.STATE;
    private static final String PREFIX = "raccoonman.reterraforged.";
    static final ResourceKey<Registry<Object>> PRESETS = ResourceKey.createRegistryKey(ResourceLocation.parse("reterraforged:worldgen/preset"));
    static final ResourceKey<Registry<Object>> NOISES = ResourceKey.createRegistryKey(ResourceLocation.parse("reterraforged:worldgen/noise"));
    static final ResourceKey<Object> PRESET = ResourceKey.create(PRESETS, ResourceLocation.parse("reterraforged:preset"));
    static final TagKey<DensityFunction> ADDITIONAL = TagKey.create(Registries.DENSITY_FUNCTION,
            ResourceLocation.parse("reterraforged:additional_noise_router_functions"));
    static final ResourceKey<DensityFunction> UNIQUENESS = ResourceKey.create(Registries.DENSITY_FUNCTION,
            ResourceLocation.parse("terrablender:uniqueness"));
    /** Set while a state is initialized whose context leaves out the rivers and lakes RTF decides as time goes on. */
    static final ThreadLocal<Boolean> WITHOUT_HYDROLOGY = new ThreadLocal<>();

    private LegacyRtfRuntime() { }

    /** True for RTF's state interface with the ServerLevel-only initializer that VSS's FreeTerraForged path cannot call. */
    static boolean legacyState(Class<?> stateType) {
        if (!STATE.equals(stateType.getName())) return false;
        try {
            stateType.getMethod("initialize", net.minecraft.server.level.ServerLevel.class);
            return true;
        } catch (NoSuchMethodException other) {
            return false;
        }
    }

    /**
     * The registries a level's RTF state is initialized from: the snapshot's, or, for a level the server recorded as kept out of
     * the Overworld's REALISTIC rivers, the same with the preset RTF gives such a level: a copy of the world's that is FLAT. RTF
     * looks up the Overworld's rivers by preset and seed, so the world's own preset would find them here too.
     */
    static RegistryAccess registries(JsonObject generatorRoot, RegistryAccess registries, ResourceLocation dimension) {
        if (!LegacyRtfHydrology.keptOut(generatorRoot)) return registries;
        Object world = registries.registry(PRESETS).map(presets -> presets.get(PRESET)).orElse(null);
        if (world == null) return registries; // The initializer refuses a snapshot without a preset.
        Object own;
        try {
            own = world.getClass().getMethod("copy").invoke(world);
            Object rivers = own.getClass().getMethod("rivers").invoke(own);
            Field mode = rivers.getClass().getField("hydrologyMode");
            mode.set(rivers, mode.getType().getField("FLAT").get(null));
        } catch (ReflectiveOperationException failure) {
            throw LegacyRtfInitialization.failure("RTF's preset cannot be read without REALISTIC hydrology for " + dimension + ": " + cause(failure));
        }
        VSSLogger.info("ReTerraForged generates " + dimension + " without the Overworld's REALISTIC rivers and lakes, and so does its prediction");
        var presets = new MappedRegistry<Object>(PRESETS, Lifecycle.stable());
        presets.register(PRESET, own, RegistrationInfo.BUILT_IN);
        var entries = new java.util.ArrayList<Registry<?>>();
        registries.registries().filter(entry -> !entry.key().equals(PRESETS)).forEach(entry -> entries.add(entry.value()));
        entries.add(presets.freeze());
        return new RegistryAccess.ImmutableRegistryAccess(entries);
    }

    /** bound follows RTF's own initializer: the Overworld, and since RTF 0.0.7 the levels sharing its noise settings. */
    static void initialize(Class<?> stateType, Object state, RegistryAccess registries, boolean bound, String dimension) {
        if (!stateType.isInstance(state)) throw LegacyRtfInitialization.failure("RTF RandomState mixin is not active");
        StateView view = new StateView(stateType, state);
        if (!bound) {
            LegacyRtfInitialization.nativeDimension(view);
            return;
        }
        // Newer RTF records ownership during the initial router walk, before optional functions.
        if (view.ownsRouter() && !view.hasMarkers()) return;
        if (registries == null) throw LegacyRtfInitialization.failure("required Overworld snapshot contains no registry access");
        HolderLookup.RegistryLookup<Object> presets = registries.lookupOrThrow(PRESETS);
        HolderLookup.RegistryLookup<Object> noises = registries.lookupOrThrow(NOISES);
        HolderLookup.RegistryLookup<DensityFunction> functions = registries.lookupOrThrow(Registries.DENSITY_FUNCTION);
        ClassLoader loader = stateType.getClassLoader();
        LegacyRtfInitialization.initialize(true, view, new LegacyRtfInitialization.Inputs<Object, Object>() {
            @Override public void visitAdditional() {
                functions.get(ADDITIONAL).ifPresent(set -> set.forEach(function -> view.wrap(function.value())));
            }
            @Override public void applyTerraBlender() {
                Object sampler = view.call("sampler");
                Class<?> climate = load(loader, "world.worldgen.terrablender.TBClimateSampler");
                if (!climate.isInstance(sampler) || !(boolean) invoke(load(loader, "world.worldgen.terrablender.TBCompat"), null, "isEnabled")) return;
                functions.get(UNIQUENESS).ifPresent(function -> invoke(climate, sampler, "setUniqueness", view.wrap(function.value())));
            }
            @Override public Object preset() { return presets.get(PRESET).map(Holder::value).orElse(null); }
            @Override public Object build(Object preset, long seed) {
                Class<?> config = load(loader, "config.PerformanceConfig");
                Object read;
                try {
                    Field path = config.getField("DEFAULT_FILE_PATH");
                    Method open = config.getMethod("read", java.nio.file.Path.class);
                    @SuppressWarnings("unchecked") DataResult<Object> result = (DataResult<Object>) open.invoke(null, path.get(null));
                    read = result
                            .resultOrPartial(error -> VSSLogger.warn("RTF performance config: " + error))
                            .orElseGet(() -> invoke(config, null, "makeDefault"));
                } catch (ReflectiveOperationException failure) {
                    throw LegacyRtfInitialization.failure("RTF performance config unavailable: " + failure);
                }
                int tileSize = (int) invoke(config, read, "tileSize");
                int batchCount = (int) invoke(config, read, "batchCount");
                boolean queue = (int) invoke(load(loader, "concurrent.ThreadPools"), null, "availableProcessors") > 4;
                Class<?> type = load(loader, "world.worldgen.GeneratorContext");
                boolean dry = Boolean.TRUE.equals(WITHOUT_HYDROLOGY.get());
                Object context = dry ? dryContext(type, preset, noises, seed, tileSize, batchCount, queue)
                        : generatorContext(type, preset, noises, seed, tileSize, batchCount, queue);
                String hydrology = dry ? "left out" : hydrology(context, preset);
                VSSLogger.info("Legacy RTF prediction context: seed=" + seed + ", tileSize=" + tileSize
                        + ", batchCount=" + batchCount + ", queue=" + queue + ", hydrology=" + hydrology);
                if (hydrology.equals(HYDROLOGY_WITHOUT_OVERLAY)) VSSLogger.warn("This world has RTF's REALISTIC hydrology, but no level of this game "
                        + "process holds it (a remote server keeps it to itself): predicted terrain shows none of its rivers and lakes");
                return context;
            }
        });
        VSSLogger.info("Legacy RTF prediction initialized: dimension=" + dimension + ", seed=" + view.seed()
                + ", preset=true, CellSamplerContext=" + view.hasMarkers());
    }

    /** VSS's prediction router reads the context; a marked router without a complete context is refused. */
    static void validateRouter(Class<?> stateType, Object state) {
        if (stateType.isInstance(state)) LegacyRtfInitialization.validate(new StateView(stateType, state));
    }

    /**
     * Hands a state with a generator context the biomes RTF 0.0.9 reads around a chunk to decide its ice, as RTF's own
     * initializer does. Without them RTF asks the biome manager of the surface stage, which may know that chunk alone.
     * Does nothing for the releases that keep no biome source.
     */
    static void biomeSource(Class<?> stateType, Object state, BiomeSource biomes) {
        var view = new StateView(stateType, state);
        Field kept = view.findField("biomeSource", BiomeSource.class);
        if (kept != null) view.set(kept, biomes);
        else if (LegacyRtfHydrology.released(stateType.getClassLoader())
                || java.util.Arrays.stream(stateType.getMethods()).anyMatch(method -> method.getName().equals("biomeSource")))
            VSSLogger.warnOnce("RTF's RandomState has no biomeSource field any more: the edge of ice on predicted rivers and lakes may differ");
    }

    /** The registry needs the full world seed even though terrain noise uses its low word. */
    private static Method contextFactory(Class<?> context, Object preset, Class<?> overlay) {
        Method selected = null;
        int best = 0;
        for (Method method : context.getMethods()) {
            boolean background = method.getName().equals("makeBackground");
            if (!background && (overlay != null || !method.getName().equals("makeCached"))) continue;
            if (!Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] p = method.getParameterTypes();
            if (p.length != (overlay == null ? 6 : 7) || !p[0].isInstance(preset) || p[1] != HolderGetter.class
                    || (p[2] != long.class && p[2] != int.class) || p[3] != int.class || p[4] != int.class
                    || p[5] != boolean.class || (overlay != null && p[6] != overlay)) continue;
            int rank = (p[2] == long.class ? 4 : 0) + (background ? 2 : 0) + (p[0] == preset.getClass() ? 1 : 0);
            if (selected == null || rank > best) {
                selected = method;
                best = rank;
            }
        }
        if (selected == null) throw LegacyRtfInitialization.failure("RTF GeneratorContext.makeBackground and makeCached are unavailable");
        return selected;
    }

    private static Object seedArgument(Method factory, long seed) {
        if (factory.getParameterTypes()[2] == long.class) return seed;
        return (int) seed;
    }
    private static final java.util.concurrent.atomic.AtomicBoolean CACHED_FALLBACK_LOGGED = new java.util.concurrent.atomic.AtomicBoolean();

    static Object generatorContext(Class<?> context, Object preset, Object noises, long seed, int tileSize, int batchCount, boolean queue) {
        Method factory = contextFactory(context, preset, null);
        if (!factory.getName().equals("makeBackground") && CACHED_FALLBACK_LOGGED.compareAndSet(false, true))
            VSSLogger.info("RTF GeneratorContext.makeBackground is absent in this ReTerraForged build; prediction builds its context with makeCached");
        try {
            return factory.invoke(null, preset, noises, seedArgument(factory, seed), tileSize, batchCount, queue);
        } catch (ReflectiveOperationException failure) {
            throw LegacyRtfInitialization.failure("RTF generator context could not be built: " + cause(failure));
        }
    }

    /**
     * A context of its own for the same world without its rivers and lakes. RTF shares the samples of a context between all threads.
     * Its previews read single columns and no tile, so RTF's store for 256 tiles is closed at once. It still answers then, holds on
     * to one tile at most, and may be closed again with the context.
     */
    private static Object dryContext(Class<?> context, Object preset, Object noises, long seed, int tileSize, int batchCount, boolean queue) {
        Class<?> overlayType = load(context.getClassLoader(), "world.worldgen.cell.fluvial.FluvialOverlay");
        Object overlay = LegacyRtfDryOverlay.create(overlayType);
        Method factory = contextFactory(context, preset, overlayType);
        Object dry;
        try {
            dry = factory.invoke(null, preset, noises, seedArgument(factory, seed), tileSize, batchCount, queue, overlay);
        } catch (ReflectiveOperationException failure) {
            throw LegacyRtfInitialization.failure("RTF dry context could not be built: " + cause(failure));
        }
        try {
            Object tiles = context.getField("cache").get(dry);
            tiles.getClass().getMethod("close").invoke(tiles);
        } catch (ReflectiveOperationException failure) {
            VSSLogger.warnOnce("RTF's tile cache for terrain without rivers stays open as long as its world: " + cause(failure));
        }
        return dry;
    }

    /** Whether the context was built {@link #WITHOUT_HYDROLOGY}. */
    static boolean leavesOutHydrology(Object context) { return LegacyRtfDryOverlay.isDry(overlay(context)); }

    /** Whether rivers and lakes of the context can still be undecided when they are read. */
    static boolean decidesLater(Object context) {
        Object overlay = overlay(context);
        if (overlay == null) return false;
        try {
            return Class.forName(PREFIX + "world.worldgen.cell.fluvial.FluvialOverlay$Lazy", false, context.getClass().getClassLoader()).isInstance(overlay);
        } catch (ClassNotFoundException renamed) {
            VSSLogger.warnOnce("ReTerraForged has no FluvialOverlay.Lazy any more: land whose rivers are undecided stays empty instead of being shown without them");
            return false;
        }
    }

    /** Null before RTF 0.0.9, with REALISTIC off, and where no level of this process holds the world's hydrology. */
    private static Object overlay(Object context) {
        try {
            return context.getClass().getMethod("fluvialOverlay").invoke(context);
        } catch (NoSuchMethodException earlierRelease) {
            return null;
        } catch (ReflectiveOperationException failure) {
            throw LegacyRtfInitialization.failure("RTF's hydrology cannot be read: " + cause(failure));
        }
    }

    static final String HYDROLOGY_WITHOUT_OVERLAY = "REALISTIC without overlay";

    /** For the log: "none" before RTF 0.0.9, the preset's mode, or that RTF found no overlay for a REALISTIC preset. */
    static String hydrology(Object context, Object preset) {
        Method overlay;
        try {
            overlay = context.getClass().getMethod("fluvialOverlay");
        } catch (NoSuchMethodException earlierRelease) {
            return "none";
        }
        try {
            Object rivers = preset.getClass().getMethod("rivers").invoke(preset);
            String mode = String.valueOf(rivers.getClass().getField("hydrologyMode").get(rivers));
            return mode.equals("REALISTIC") && overlay.invoke(context) == null ? HYDROLOGY_WITHOUT_OVERLAY : mode;
        } catch (ReflectiveOperationException unreadable) {
            return "unknown, " + cause(unreadable);
        }
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(PREFIX + name, false, loader);
        } catch (ClassNotFoundException missing) {
            throw LegacyRtfInitialization.failure("RTF class " + name + " is unavailable");
        }
    }

    private static Object invoke(Class<?> owner, Object target, String name, Object... arguments) {
        for (Method method : owner.getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != arguments.length) continue;
            try {
                return method.invoke(target, arguments);
            } catch (ReflectiveOperationException failure) {
                throw LegacyRtfInitialization.failure(owner.getSimpleName() + "." + name + " failed: " + cause(failure));
            }
        }
        throw LegacyRtfInitialization.failure(owner.getSimpleName() + "." + name + " is unavailable");
    }

    private static String cause(ReflectiveOperationException failure) {
        Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException invoked && invoked.getCause() != null
                ? invoked.getCause() : failure;
        if (cause instanceof RuntimeException runtime && cause.getMessage() != null && cause.getMessage().startsWith("VSS/RTF")) throw runtime;
        return String.valueOf(cause);
    }

    /**
     * The fields RTF's MixinRandomState merges into RandomState, read and written as RTF's own initializer does. Each is
     * looked up by itself: 0.0.9 renamed hasContext to ownsRouter and moved the preset into the context, and a release may
     * carry any of them.
     */
    private static final class StateView implements LegacyRtfInitialization.State<Object, Object> {
        private final Class<?> api;
        private final Object state;
        private final boolean ownsRouter;
        private final Field markers, seed, context;
        private final Field preset; // Null where only the context holds it.

        StateView(Class<?> api, Object state) {
            this.api = api;
            this.state = state;
            Field owner = findField("ownsRouter", boolean.class), marked = findField("hasContext", boolean.class);
            ownsRouter = owner != null;
            markers = marked != null ? marked : owner;
            if (markers == null) throw LegacyRtfInitialization.failure("RTF RandomState has neither hasContext nor ownsRouter");
            seed = field("seed", long.class);
            preset = findField("preset", null);
            context = field("generatorContext", null);
        }

        private Field field(String name, Class<?> type) {
            Field field = findField(name, type);
            if (field == null) throw LegacyRtfInitialization.failure("RTF RandomState field " + name + " is unavailable");
            return field;
        }

        private Field findField(String name, Class<?> type) {
            for (Class<?> owner = state.getClass(); owner != null; owner = owner.getSuperclass()) {
                try {
                    Field field = owner.getDeclaredField(name);
                    if (type != null && field.getType() != type) continue;
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException next) {
                    // RTF merges the field into RandomState; keep looking up the hierarchy.
                }
            }
            return null;
        }

        Object call(String name) {
            try {
                Method method = state.getClass().getMethod(name);
                return method.invoke(state);
            } catch (ReflectiveOperationException failure) {
                throw LegacyRtfInitialization.failure("RandomState." + name + " failed: " + cause(failure));
            }
        }

        DensityFunction wrap(DensityFunction function) {
            return (DensityFunction) invoke(api, state, "wrap", function);
        }

        private Object get(Field field) {
            try { return field.get(state); }
            catch (IllegalAccessException impossible) { throw new IllegalStateException(impossible); }
        }

        private void set(Field field, Object value) {
            try { field.set(state, value); }
            catch (IllegalAccessException impossible) { throw new IllegalStateException(impossible); }
        }

        @Override public boolean hasMarkers() { return (boolean) get(markers); }
        @Override public long seed() { return (long) get(seed); }
        @Override public boolean ownsRouter() { return ownsRouter; }
        @Override public Object preset() { return preset == null ? call("preset") : get(preset); }
        @Override public Object context() { return get(context); }
        @Override public void preset(Object value) { if (preset != null) set(preset, value); }
        @Override public void context(Object value) { set(context, value); }
        @Override public void clear() {
            set(markers, false);
            set(context, null);
            preset(null);
        }
    }
}
