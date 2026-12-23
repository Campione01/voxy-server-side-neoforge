package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Version-specific filtered storage. Pooled legacy tiles never escape a query. */
final class FreeTerraForgedCells implements AutoCloseable {
    private final Object context, cache;
    private final MethodHandle provide, lookup;
    private final boolean tiled;
    /** Null where cells come from the filtered storage. */
    private final LegacyRtfLoneCells lone;
    private final java.util.concurrent.atomic.LongAdder storageReads = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder storageNanos = new java.util.concurrent.atomic.LongAdder();

    java.util.Map<String, Long> performanceSnapshot() {
        return java.util.Map.of("requests", storageReads.sum(), "nanos", storageNanos.sum());
    }

    private Object readStorage(int x, int z) throws Throwable {
        boolean timed = PredictionPerformanceMonitor.active();
        long started = timed ? System.nanoTime() : 0L;
        // At this point the filtered read is mandatory. A handoff exits before
        // lookup and is not a completed storage read. Never provide twice.
        Object supplied = tiled ? LegacyGridWait.read(cache, x, z) : null;
        if (!timed) return supplied != null ? supplied : (Object) provide.invokeExact(x >> 4, z >> 4);
        try { return supplied != null ? supplied : (Object) provide.invokeExact(x >> 4, z >> 4); }
        finally {
            storageReads.increment();
            storageNanos.add(System.nanoTime() - started);
        }
    }
    private final FreeTerraForgedRegions regions = new FreeTerraForgedRegions();

    FreeTerraForgedCells(Object context) throws ReflectiveOperationException {
        this.context = context;
        lone = FreeTerraForgedCompat.leavesOutHydrology(context) ? new LegacyRtfLoneCells(context) : null;
        var handles = MethodHandles.publicLookup();
        var type = context.getClass();
        var loader = type.getClassLoader();
        String prefix = FreeTerraForgedVariant.fromClass(type).worldgenClass("");
        boolean legacy;
        try { type.getField("cache"); legacy = true; }
        catch (NoSuchFieldException chunkCache) { legacy = false; }
        tiled = legacy;
        cache = type.getField(tiled ? "cache" : "filteredChunkCache").get(context);
        var method = cache.getClass().getMethod(tiled ? "provideAtChunk" : "getFilteredChunk", int.class, int.class);
        provide = handles.unreflect(method).bindTo(cache)
                .asType(MethodType.methodType(Object.class, int.class, int.class));
        lookup = (tiled ? handles.unreflect(method.getReturnType().getMethod("lookup", int.class, int.class))
                : handles.unreflect(loader.loadClass(prefix + "cell.filter.ChunkFilterGrid")
                    .getMethod("getPaddedCell", method.getReturnType(), int.class, int.class)))
                .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
    }

    boolean tiled() { return tiled; }

    ClientTerrainSampler.SamplingScope request() {
        // Legacy tile arrays return to an upstream pool and must never be pinned.
        return tiled ? () -> {} : regions.request(context);
    }

    String diagnostics() { return regions.diagnostics(); }

    Object cellAt(int x, int z) {
        try {
            if (lone != null) return lone.cellAt(x, z);
            long key = (long) (x >> 4) << 32 | (z >> 4) & 0xffffffffL;
            Object storage = tiled ? null : FreeTerraForgedRegions.get(context, key);
            if (storage == null) {
                storage = readStorage(x, z);
                if (!tiled) FreeTerraForgedRegions.put(context, key, storage);
            }
            return (Object) lookup.invokeExact(storage, tiled ? x : x & 15, tiled ? z : z & 15);
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("FreeTerraForged filtered cell query failed", failure); }
    }

    @Override public void close() throws ReflectiveOperationException {
        if (tiled) {
            if (FreeTerraForgedVariant.fromClass(context.getClass()) == FreeTerraForgedVariant.LEGACY) {
                // Overlay-aware RTF owns a generator lease in addition to the tile cache.
                try {
                    context.getClass().getMethod("fluvialOverlay");
                    try {
                        context.getClass().getMethod("close").invoke(context);
                        return;
                    } catch (NoSuchMethodException renamed) {
                        dev.xantha.vss.common.VSSLogger.warnOnce("ReTerraForged has no GeneratorContext.close() any more: "
                                + "river maps, erosion tables and landscapes of worlds that are gone stay in memory");
                    }
                } catch (NoSuchMethodException legacy) {
                    // Earlier releases expose only the original tile-cache lifecycle.
                }
            }
            FreeTerraForgedCompat.releaseTileCache(cache);
        } else context.getClass().getMethod("close").invoke(context);
    }
}
