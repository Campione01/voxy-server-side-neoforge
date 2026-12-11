package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/** Terminal worker failures for the current profile. The client thread still owns manager teardown. */
final class PredictionFailureState {
    record Failure(String backend, String reason) {
        @Override public String toString() { return backend + " (" + reason + ')'; }
    }

    @FunctionalInterface
    interface Initialization { void run() throws Exception; }

    private final Map<ResourceKey<Level>, Failure> dimensions = new ConcurrentHashMap<>();
    private volatile Failure registryFailure;

    Failure get(ResourceKey<Level> dimension) {
        if (dimension == null) return null;
        return registryFailure != null ? registryFailure : dimensions.get(dimension);
    }

    void remember(ResourceKey<Level> dimension, Failure failure) {
        dimensions.putIfAbsent(dimension, failure);
    }

    void run(ResourceKey<Level> dimension, BooleanSupplier current, Initialization initialization) throws Exception {
        try {
            initialization.run();
        } catch (Error failure) {
            fail(dimension, "dimension-decode", "profile", current, failure);
        }
    }

    void failRegistry(ResourceKey<Level> dimension, BooleanSupplier current, Error failure) {
        Failure detail = fail(dimension, "registry-prepare", "registries", current, failure);
        if (detail != null) registryFailure = detail;
    }

    Failure fail(ResourceKey<Level> dimension, String stage, String backend, BooleanSupplier current, Error failure) {
        if (failure instanceof VirtualMachineError) throw failure;
        if (!current.getAsBoolean()) return null;
        Error cause = failure;
        if (failure instanceof BackendError tagged) {
            backend = tagged.backend;
            cause = (Error) tagged.getCause();
        }
        String reason = cause.getClass().getSimpleName();
        if (cause.getMessage() != null && !cause.getMessage().isBlank())
            reason += ": " + cause.getMessage().replace('\r', ' ').replace('\n', ' ');
        var detail = new Failure(backend, reason);
        if (dimensions.putIfAbsent(dimension, detail) == null) {
            VSSLogger.warn("VSS prediction failed: dimension=" + dimension.location() + ", backend="
                    + backend + ", stage=" + stage + ", reason=" + reason, cause);
        }
        return detail;
    }

    static Error withBackend(String backend, Error failure) {
        return failure instanceof VirtualMachineError || failure instanceof BackendError
                ? failure : new BackendError(backend, failure);
    }

    static String backend(ClientTerrainSampler sampler) {
        String overridden = sampler.terrainBackendOverride();
        if (overridden != null) return overridden;
        if (sampler instanceof RustTerrainSampler) return "rust";
        if (sampler instanceof PredictionFlatTerrainSampler) return "vss:flat_layers";
        if (sampler instanceof PredictionCacheSampler) return "disk-cache";
        if (sampler instanceof PredictionLodSampler) return sampler.predictionBackendDiagnostics();
        return "java";
    }

    private static final class BackendError extends Error {
        private final String backend;

        BackendError(String backend, Error cause) {
            super(cause);
            this.backend = backend;
        }
    }
}
