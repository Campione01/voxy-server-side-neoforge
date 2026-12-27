package dev.xantha.vss.client.prediction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import net.minecraft.core.RegistryAccess;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;

/** Registry used by VSS-compatible terrain mods to provide predictive samplers. */
public final class PredictionTerrainBackends {
    private static final List<PredictionTerrainBackend> BACKENDS = new CopyOnWriteArrayList<>();

    private static final java.util.concurrent.atomic.AtomicLong FAILED_OPENS = new java.util.concurrent.atomic.AtomicLong();

    static {
        // Client registration precedes world loading, including the integrated server.
        ClientSurfaceResolver.installDensityWarnings();
    }

    private PredictionTerrainBackends() {
    }

    /**
     * How often a backend threw instead of giving or declining a sampler. The next one is asked then, so an empty
     * result only means that no backend knows the dimension if this did not change.
     */
    static long failedOpens() { return FAILED_OPENS.get(); }

    public static void register(PredictionTerrainBackend backend) {
        if (backend == null) throw new IllegalArgumentException("backend is null");
        BACKENDS.removeIf(existing -> existing.id().equals(backend.id()));
        BACKENDS.add(backend);
        BACKENDS.sort(Comparator.comparingInt(PredictionTerrainBackend::priority).reversed());
    }
    public static void unregister(String id) { BACKENDS.removeIf(backend -> backend.id().equals(id)); }

    public static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
                                                      RegistryAccess registries) {
        return open(profile, seed, registries, null);
    }

    public static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
                                                      RegistryAccess registries,
                                                      ClientWorldgenRegistries worldgen) {
        return open(profile, seed, registries, worldgen, null);
    }
    static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
            RegistryAccess registries, ClientWorldgenRegistries worldgen, RustWorldgenDocument.SharedInputs inputs) {
        // Direct callers have no session token: cancellation must propagate.
        return open(profile, seed, registries, worldgen, inputs, null);
    }

    static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed, RegistryAccess registries,
            ClientWorldgenRegistries worldgen, RustWorldgenDocument.SharedInputs inputs,
            BooleanSupplier active) {
        LinkageError unavailable = null;
        String unavailableId = null;
        for (PredictionTerrainBackend backend : BACKENDS) {
            if (active != null) ClientWorldgenProfileDecoder.checkActive(active);
            String id = backend.getClass().getName();
            ClientTerrainSampler sampler;
            try {
                id = backend.id();
                sampler = backend.open(profile, seed, registries, worldgen, inputs).orElse(null);
            } catch (java.util.concurrent.CancellationException cancelled) {
                if (active == null || Thread.currentThread().isInterrupted() || !active.getAsBoolean()) throw cancelled;
                FAILED_OPENS.incrementAndGet();
                ClientWorldgenProfileDecoder.warn(profile.levelKey(), "backend-open",
                        id + " cancelled its attempt while the profile was current", cancelled);
                continue;
            } catch (RuntimeException | LinkageError failure) {
                FAILED_OPENS.incrementAndGet();
                // Try all providers before reporting a terminal error for a profile with no Java snapshot.
                if (failure instanceof LinkageError linkage && active != null && profile.generatorRawSize() == 0
                        && unavailable == null) {
                    unavailable = linkage;
                    unavailableId = id;
                } else {
                    ClientWorldgenProfileDecoder.warn(profile.levelKey(), "backend-open", id + " could not open", failure);
                }
                continue;
            } catch (Error failure) {
                throw PredictionFailureState.withBackend(id, failure);
            }
            if (sampler == null) continue;
            try {
                if (active != null) ClientWorldgenProfileDecoder.checkActive(active);
                if (unavailable != null)
                    ClientWorldgenProfileDecoder.warn(profile.levelKey(), "backend-open", unavailableId + " could not open", unavailable);
                sampler.terrainBackendOverride(id);
                return Optional.of(sampler);
            } catch (RuntimeException | Error failure) {
                PredictionResources.releaseSampler(sampler);
                throw failure;
            }
        }
        if (active != null) ClientWorldgenProfileDecoder.checkActive(active);
        if (unavailable != null) throw PredictionFailureState.withBackend(unavailableId, unavailable);
        return Optional.empty();
    }

    public static List<PredictionTerrainBackend> snapshot() {
        return List.copyOf(new ArrayList<>(BACKENDS));
    }
}
