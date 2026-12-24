package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;

/** Cache identity and palette only. This context must never generate terrain. */
final class PredictionCacheSampler extends ClientTerrainSampler {
    private final BiomeSource routing;
    private PredictionDiskCache prepared;
    private ClientTerrainSampler verifiedReplacement;
    private final List<Holder<Biome>> holders;
    private final List<String> biomes;
    private final JsonObject templates;
    private final boolean floating;

    PredictionCacheSampler(DimensionProfile profile, BiomeSource source, JsonObject templates) {
        super(profile.seed(), profile);
        routing = source;
        holders = List.copyOf(source.possibleBiomes());
        biomes = holders.stream().map(b -> b.unwrapKey()
                .map(key -> key.location().toString()).orElse("")).toList();
        this.templates = templates;
        floating = profile.levelKey().equals(net.minecraft.world.level.Level.END)
                && !BetterEndCompat.isBetterEndSource(source);
    }

    // The actual generator source is already wrapped by the pack's biome-chain hook at this point.
    // Keep the draft private until the independently bound production sampler confirms every input.
    static final class Warmup implements AutoCloseable {
        private static final ThreadLocal<Warmup> CURRENT = new ThreadLocal<>();
        private final PredictionCacheStorage storage;
        private final int x, z;
        private final boolean located;
        private final java.util.concurrent.CompletionStage<net.minecraft.core.BlockPos> joined;
        private final Warmup previous;
        private java.util.concurrent.CompletableFuture<PredictionCacheSampler> task;
        private boolean terraBlender;

        /**
         * At login, before the client is told where the player stands.
         *
         * @param saved where the world was left, null if unknown: the cache is then opened without reading ahead
         * @param joined the server's answer, which starts or corrects the read-ahead whenever it comes
         */
        Warmup(PredictionCacheStorage storage, net.minecraft.core.BlockPos saved,
               java.util.concurrent.CompletionStage<net.minecraft.core.BlockPos> joined) {
            this(storage, saved == null ? 0 : saved.getX(), saved == null ? 0 : saved.getZ(), saved != null, joined);
        }

        Warmup(PredictionCacheStorage storage, int x, int z) { this(storage, x, z, true, null); }

        private Warmup(PredictionCacheStorage storage, int x, int z, boolean located,
                       java.util.concurrent.CompletionStage<net.minecraft.core.BlockPos> joined) {
            this.storage = storage;
            this.x = x;
            this.z = z;
            this.located = located;
            this.joined = joined;
            previous = CURRENT.get();
            CURRENT.set(this);
        }

        static void terraBlender(boolean entering) {
            var current = CURRENT.get();
            if (current != null) current.terraBlender = entering;
        }

        static void routed(DimensionProfile profile, BiomeSource source, JsonObject templates,
                           JsonObject generator, JsonObject registries, String featureNumbering) {
            var current = CURRENT.get();
            if (current == null || !current.terraBlender || current.task != null || current.storage == null
                    || !dev.xantha.vss.config.VSSClientConfig.CONFIG.rememberTerrain) return;
            var seed = current.storage.base().resolve(profile.dimension().getNamespace())
                    .resolve(profile.dimension().getPath()).resolve("seed-" + Long.toUnsignedString(profile.seed(), 16));
            if (!java.nio.file.Files.isDirectory(seed, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
            current.task = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                var draft = new PredictionCacheSampler(profile, source, templates);
                try {
                    draft.terrainBackendOverride("terrablender");
                    draft.bindFeatureNumbering(featureNumbering);
                    draft.bindDimensionType(generator);
                    PredictionBackendSelection.bind(draft, generator, registries);
                    draft.prepared = current.storage.openExisting(draft);
                    if (draft.prepared != null && current.located) draft.prepared.prime(current.x, current.z);
                    if (draft.prepared != null && current.joined != null) draft.prepared.primeAt(current.joined);
                    return draft;
                } catch (Throwable failure) {
                    // Any failure, including an Error, releases the opened cache; a failing cleanup never hides it.
                    try { draft.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
                    throw failure;
                }
            }, job -> Thread.ofPlatform().daemon().name("vss-cache-prepare").start(job));
        }

        // A recoverable failure is reported once and ends the warmup like a miss; other errors propagate.
        private PredictionCacheSampler draft() {
            try {
                return task.join();
            } catch (java.util.concurrent.CompletionException failed) {
                task = null;
                var cause = failed.getCause();
                if (cause instanceof Error error && !(cause instanceof LinkageError)) throw error;
                dev.xantha.vss.common.VSSLogger.warn("VSS early cache: preparation failed, continuing without read-ahead: "
                        + cause);
                return null;
            }
        }

        // The pack assigns a per-dimension serial even to provisional namespace choices.
        // Complete the provisional binding first so the live sampler always owns the last serial.
        static void beforeBinding() {
            var current = CURRENT.get();
            if (current != null && current.task != null) current.draft();
        }

        static void verified(ClientTerrainSampler full, java.util.function.BiConsumer<
                net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, ClientTerrainSampler> cacheReady) {
            var current = CURRENT.get();
            if (current == null || current.task == null || cacheReady == null) return;
            var draft = current.draft();
            if (draft == null || draft.prepared == null || !draft.matches(full)
                    || !dev.xantha.vss.config.VSSClientConfig.CONFIG.rememberTerrain) {
                if (draft != null) draft.close();
                current.task = null;
                return;
            }
            draft.verifiedReplacement = full;
            draft.prepared.sealReadAhead();
            cacheReady.accept(full.profile().levelKey(), draft);
            current.task = null; // callback owns the sampler
        }

        @Override public void close() {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
            if (task != null) {
                var draft = draft();
                if (draft != null) draft.close();
            }
        }
    }

    boolean matches(ClientTerrainSampler full) {
        if (verifiedReplacement == full) return true;
        var context = full.decorationContext();
        return profile().equals(full.profile())
                && (terrainBackendOverride() == null || terrainBackendOverride().equals(full.terrainBackendOverride())
                    && routing == context.biomeSourceContext())
                && java.util.Objects.equals(predictionCacheNamespace(), full.predictionCacheNamespace())
                && java.util.Objects.equals(featureNumbering(), context.featureNumbering())
                && biomes.equals(full.cacheBiomes()) && templates.equals(context.structureTemplates())
                && java.util.Arrays.equals(PredictionVoxelCache.identity(this), PredictionVoxelCache.identity(full));
    }

    PredictionDiskCache takePrepared() {
        var disk = prepared;
        prepared = null;
        return disk;
    }

    @Override public void close() {
        verifiedReplacement = null;
        if (prepared != null) takePrepared().close();
        super.close();
    }

    @Override Holder<Biome> cacheBiomeHolder(int index) {
        return index >= 0 && index < holders.size() ? holders.get(index) : null;
    }
    @Override List<String> cacheBiomes() { return biomes; }
    @Override JsonObject structureTemplates() { return templates; }
    @Override boolean floatingTerrain() { return floating; }
    @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
    @Override public int surfaceY(int x, int z) { throw new IllegalStateException("Cache context cannot generate terrain"); }
    @Override public ClientColumnSample sample(int x, int z) { throw new IllegalStateException("Cache context cannot generate terrain"); }
}
