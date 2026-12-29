package dev.xantha.vss.networking.server.session;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.WorldgenSectionCache;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

/**
 * Server-side cache equivalent to the WorldgenSyncHolder.  Registry
 * encoding is cached per requested dimension and worldgen lifetime, not once
 * per player login or refresh broadcast.
 */
public final class WorldgenProfileHolder {
    private static MinecraftServer owner;
    private static final java.util.LinkedHashMap<ResourceKey<Level>, WorldgenProfileS2CPayload>
            payloads = new java.util.LinkedHashMap<>(8, .75f, true);
    /** What the last build left, for a reader that must not wait for the class lock a build holds. */
    private record Finished(MinecraftServer owner, java.util.Map<ResourceKey<Level>, WorldgenProfileS2CPayload> payloads) { }
    private static volatile Finished finished;

    private WorldgenProfileHolder() {
    }

    public static synchronized WorldgenProfileS2CPayload payloadFor(
            MinecraftServer server, long revision) {
        return payloadFor(server, revision, null);
    }
    public static synchronized WorldgenProfileS2CPayload payloadFor(MinecraftServer server, long revision,
            ResourceKey<Level> dimension) {
        if (server == null) {
            throw new IllegalArgumentException("server cannot be null");
        }
        if (!server.isSameThread()) throw new IllegalStateException("Worldgen capture requires the server thread");
        if (owner != server) { payloads.clear(); owner = server; }
        WorldgenProfileS2CPayload cached = cachedFor(server, revision, dimension);
        if (cached != null) return cached;
        long started = System.nanoTime();
        WorldgenProfileS2CPayload built = WorldgenProfileCache.build(server, revision, dimension);
        long millis = (System.nanoTime() - started) / 1_000_000L;
        owner = server;
        payloads.put(dimension, built);
        // Bounded by payload bytes, not by four dimensions: with more dimensions in rotation every arrival was a build.
        while (WorldgenProfileCache.overBound(payloads)) payloads.remove(payloads.keySet().iterator().next());
        finished = new Finished(server, new java.util.HashMap<>(payloads));
        WorldgenProfileCache.summary(dimension, millis, built, payloads);
        VSSLogger.info("VSS built worldgen profile for " + built.dimensions().size()
                + " dimensions in " + ((System.nanoTime() - started) / 1_000_000L) + " ms");
        return built;
    }

    /** Lookup only: a handshake must never invoke registry codecs on a miss. */
    static synchronized WorldgenProfileS2CPayload cachedFor(MinecraftServer server, long revision,
                                                            ResourceKey<Level> dimension) {
        if (owner != server) return null;
        WorldgenProfileS2CPayload cached = payloads.get(dimension);
        if (cached != null && cached.revision() != revision) {
            // Rate/generation toggles change revision; only reload/clear changes worldgen inputs.
            cached = new WorldgenProfileS2CPayload(cached.formatVersion(), cached.seed(), revision,
                    cached.registriesCompression(), cached.registriesRawSize(), cached.registries(), cached.dimensions());
            payloads.put(dimension, cached);
        }
        return cached;
    }

    /**
     * A profile this server has already built, or null. Any thread; never builds and never waits for a build.
     * The revision is that of the build, so compare the content with {@link WorldgenProfileS2CPayload#sameWorldgen}.
     */
    static WorldgenProfileS2CPayload finishedFor(MinecraftServer server, ResourceKey<Level> dimension) {
        Finished current = finished;
        return current == null || current.owner() != server ? null : current.payloads().get(dimension);
    }

    /** Invalidate the changed level and the aggregate that includes it, keeping the other levels and shared sections. */
    public static synchronized boolean invalidate(ResourceKey<Level> dimension) {
        if (dimension == null) return false;
        boolean dropped = payloads.remove(dimension) != null;
        if (payloads.remove(null) == null && !dropped) return false;
        finished = new Finished(owner, new java.util.HashMap<>(payloads));
        return true;
    }

    public static synchronized void clear() {
        WorldgenSectionCache.clear();
        owner = null;
        payloads.clear();
        finished = null;
        StructureTemplateService.clear();
        WorldgenTemplateCatalog.clear();
    }
}
