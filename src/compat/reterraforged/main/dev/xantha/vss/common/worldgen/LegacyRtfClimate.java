package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import dev.xantha.vss.common.VSSLogger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.function.IntSupplier;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.RandomState;

/** RTF chooses land on the server from the placements of all mods. Its own snapshot preserves that choice for prediction. */
public final class LegacyRtfClimate {
    public static final String FIELD = "vss_rtf_managed_climate";
    private static final String CAVES = "caves";
    private static final String PACKAGE = "raccoonman.reterraforged.world.worldgen.biome.territory.";
    private static final Api API = Api.find();

    private LegacyRtfClimate() { }

    /** Absent on older hosts and unmanaged dimensions. RTF also marks samplers where it controls only cave humidity. */
    public static JsonElement capture(RandomState state) throws ReflectiveOperationException {
        if (API == null || managed(state.sampler()) == null) return null;
        Object surface = API.surfaceOf.invoke(null, state);
        if (surface == null) return new JsonPrimitive(CAVES);
        Object snapshot = API.snapshot.invoke(surface);
        return API.codec.encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow();
    }

    /** After the prediction state has its own cells, random factory and TerraBlender uniqueness, before its sampler is copied. */
    public static void restore(JsonObject root, RandomState state, RegistryAccess registries) throws ReflectiveOperationException {
        JsonElement data = root.get(FIELD);
        if (data == null) return;
        if (API == null) throw new IllegalStateException("The server uses RTF managed biomes but the client lacks their API");
        if (data.isJsonPrimitive() && CAVES.equals(data.getAsString())) {
            API.bindCaves.invoke(null, state);
        } else {
            Object snapshot = API.codec.parse(JsonOps.INSTANCE, data).getOrThrow();
            Object surface = API.fromSnapshot.invoke(null, snapshot, registries.lookupOrThrow(Registries.BIOME));
            API.bind.invoke(surface, state);
        }
        if (managed(state.sampler()) == null) throw new IllegalStateException("RTF did not bind the prediction climate");
    }

    /** SurfaceBiomes.carry also copies TerraBlender uniqueness, before RTF builds the samplers for the rest of the chain. */
    public static boolean carry(Climate.Sampler source, Climate.Sampler target) {
        if (managed(source) == null) return false;
        try {
            API.carry.invoke(null, source, target);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot carry the RTF climate to prediction", failure);
        }
        if (managed(target) == null) throw new IllegalStateException("RTF did not carry the prediction climate");
        return true;
    }

    /** VSS routing sources are outside RTF's MultiNoiseBiomeSource hook. Ask the same owner, passing the entire chain. */
    public static Object managed(Climate.Sampler sampler) {
        if (API == null) return null;
        try {
            return (Object) API.of.invokeExact(sampler);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read the RTF climate", failure);
        }
    }

    @SuppressWarnings("unchecked")
    public static Holder<Biome> biome(Object climate, int x, int y, int z, BiomeResolver chain) {
        try {
            return (Holder<Biome>) API.biome.invokeExact(climate, x, y, z, chain);
        } catch (RuntimeException | Error failure) {
            throw failure; // Preserve deferred terrain work and cancellation at the cache boundary.
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot resolve the RTF biome", failure);
        }
    }

    /** Resolve the same cell sampler that ManagedClimate uses, once per cache. */
    public static IntSupplier tileChanges(Climate.Sampler sampler) {
        Object climate = managed(sampler);
        if (climate == null) return null;
        try {
            Object cells = API.cells.invoke(climate);
            if (cells == null) return null;
            MethodHandle changes = API.changes.bindTo(cells);
            return () -> {
                try { return (int) changes.invokeExact(); }
                catch (RuntimeException | Error failure) { throw failure; }
                catch (Throwable failure) { throw new IllegalStateException("Cannot read RTF tile changes", failure); }
            };
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("Cannot find RTF climate cells", failure); }
    }

    private record Api(MethodHandle of, MethodHandle biome, MethodHandle cells, MethodHandle changes,
                       Method surfaceOf, Method snapshot, Method fromSnapshot,
                       Method bindCaves, Method bind, Method carry, Codec<Object> codec) {
        private static Method method(Class<?> owner, String name, boolean isStatic, Class<?> result, Class<?>... args)
                throws ReflectiveOperationException {
            Method method = owner.getMethod(name, args);
            if (Modifier.isStatic(method.getModifiers()) != isStatic || method.getReturnType() != result)
                throw new NoSuchMethodException(owner.getName() + "#" + name + MethodType.methodType(result, args).descriptorString());
            MethodHandles.publicLookup().unreflect(method);
            return method;
        }

        @SuppressWarnings("unchecked")
        static Api find() {
            var loader = LegacyRtfClimate.class.getClassLoader();
            String target = PACKAGE + "ManagedClimate";
            try {
                Class<?> climate;
                try {
                    climate = Class.forName(target, false, loader);
                } catch (ClassNotFoundException absent) {
                    return null; // RTF absent or predating managed climate.
                }
                target = PACKAGE + "SurfaceBiomes";
                Class<?> surface = Class.forName(target, false, loader);
                target = surface.getName() + "$Snapshot";
                Class<?> snapshot = Class.forName(target, false, loader);
                var lookup = MethodHandles.publicLookup();
                var of = MethodType.methodType(climate, Climate.Sampler.class);
                var biome = MethodType.methodType(Holder.class, int.class, int.class, int.class, BiomeResolver.class);
                target = snapshot.getName() + "#CODEC";
                var field = snapshot.getField("CODEC");
                if (!Modifier.isStatic(field.getModifiers()) || field.getType() != Codec.class)
                    throw new NoSuchFieldException(target);
                target = climate.getName() + "#of" + of.descriptorString();
                MethodHandle owner = lookup.findStatic(climate, "of", of).asType(of.changeReturnType(Object.class));
                target = climate.getName() + "#biome" + biome.descriptorString();
                MethodHandle resolve = lookup.findVirtual(climate, "biome", biome).asType(biome.insertParameterTypes(0, Object.class));
                target = surface.getName();
                Method surfaceOf = method(surface, "of", true, surface, RandomState.class);
                Method save = method(surface, "snapshot", false, snapshot);
                Method restore = method(surface, "of", true, surface, snapshot, HolderGetter.class);
                Method bind = method(surface, "bind", false, void.class, RandomState.class);
                Method carry = method(surface, "carry", true, void.class, Climate.Sampler.class, Climate.Sampler.class);
                target = climate.getName();
                Method bindCaves = method(climate, "bindCaves", true, void.class, RandomState.class);
                target = climate.getName() + "$Place";
                Class<?> place = Class.forName(target, false, loader);
                target = "raccoonman.reterraforged.world.worldgen.densityfunction.CellSampler";
                Class<?> cell = Class.forName(target, false, loader);
                var changes = lookup.findVirtual(cell, "tileChanges", MethodType.methodType(int.class));
                var cells = lookup.findStatic(cell, "of", MethodType.methodType(cell, DensityFunction.class));
                target = climate.getName() + "#place";
                var territory = MethodHandles.filterReturnValue(lookup.findVirtual(climate, "place", MethodType.methodType(place)),
                        lookup.findVirtual(place, "territory", MethodType.methodType(DensityFunction.class)));
                target = snapshot.getName() + "#CODEC";
                var codec = (Codec<Object>) field.get(null);
                if (codec == null) throw new NoSuchFieldException(target);
                return new Api(owner, resolve, MethodHandles.filterReturnValue(territory, cells), changes,
                        surfaceOf, save, restore, bindCaves, bind, carry, codec);
            } catch (ReflectiveOperationException | LinkageError | SecurityException failure) {
                VSSLogger.warnOnce("[vss] hook unavailable: rtf-managed-climate -> " + target.replace('.', '/')
                        + " (" + failure + ")");
                return null;
            }
        }
    }
}
