package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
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
        Object surface = API.surface.getMethod("of", RandomState.class).invoke(null, state);
        if (surface == null) return new JsonPrimitive(CAVES);
        Object snapshot = API.surface.getMethod("snapshot").invoke(surface);
        return API.codec().encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow();
    }

    /** After the prediction state has its own cells, random factory and TerraBlender uniqueness, before its sampler is copied. */
    public static void restore(JsonObject root, RandomState state, RegistryAccess registries) throws ReflectiveOperationException {
        JsonElement data = root.get(FIELD);
        if (data == null) return;
        if (API == null) throw new IllegalStateException("The server uses RTF managed biomes but the client lacks their API");
        if (data.isJsonPrimitive() && CAVES.equals(data.getAsString())) {
            API.climate.getMethod("bindCaves", RandomState.class).invoke(null, state);
        } else {
            Object snapshot = API.codec().parse(JsonOps.INSTANCE, data).getOrThrow();
            Object surface = API.surface.getMethod("of", API.snapshot, HolderGetter.class)
                    .invoke(null, snapshot, registries.lookupOrThrow(Registries.BIOME));
            API.surface.getMethod("bind", RandomState.class).invoke(surface, state);
        }
        if (managed(state.sampler()) == null) throw new IllegalStateException("RTF did not bind the prediction climate");
    }

    /** SurfaceBiomes.carry also copies TerraBlender uniqueness, before RTF builds the samplers for the rest of the chain. */
    public static boolean carry(Climate.Sampler source, Climate.Sampler target) {
        if (managed(source) == null) return false;
        try {
            API.surface.getMethod("carry", Climate.Sampler.class, Climate.Sampler.class).invoke(null, source, target);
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

    private record Api(Class<?> climate, Class<?> surface, Class<?> snapshot, MethodHandle of, MethodHandle biome) {
        @SuppressWarnings("unchecked")
        Codec<Object> codec() throws ReflectiveOperationException {
            return (Codec<Object>) snapshot.getField("CODEC").get(null);
        }

        static Api find() {
            var loader = LegacyRtfClimate.class.getClassLoader();
            Class<?> climate;
            try {
                climate = Class.forName(PACKAGE + "ManagedClimate", false, loader);
            } catch (ClassNotFoundException absent) {
                return null;
            }
            try {
                Class<?> surface = Class.forName(PACKAGE + "SurfaceBiomes", false, loader);
                Class<?> snapshot = Class.forName(surface.getName() + "$Snapshot", false, loader);
                var lookup = MethodHandles.publicLookup();
                var of = MethodType.methodType(climate, Climate.Sampler.class);
                var biome = MethodType.methodType(Holder.class, int.class, int.class, int.class, BiomeResolver.class);
                return new Api(climate, surface, snapshot,
                        lookup.findStatic(climate, "of", of).asType(of.changeReturnType(Object.class)),
                        lookup.findVirtual(climate, "biome", biome).asType(biome.insertParameterTypes(0, Object.class)));
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("RTF managed climate API is incomplete", failure);
            }
        }
    }
}
