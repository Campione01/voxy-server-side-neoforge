package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.LegacyRtfHydrology;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.reflect.Method;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.RandomState;

/** One player's flight. Only height workers submit tiles, never the server thread. */
final class FlightRtf {
    private static final int EXTRA_TICKS = 60;
    static final FlightRtf NONE = new FlightRtf(null);
    private final Tiles tiles;
    private final LongOpenHashSet queued = new LongOpenHashSet();
    private volatile int direction;

    private FlightRtf(Tiles tiles) {
        this.tiles = tiles;
    }

    static FlightRtf of(RandomState state) {
        if (state == null) return NONE;
        try {
            for (Class<?> type = state.getClass(); type != null; type = type.getSuperclass()) {
                for (var api : type.getInterfaces()) {
                    if (!api.getName().equals(LegacyRtfHydrology.STATE)) continue;
                    Object context = api.getMethod("generatorContext").invoke(state);
                    if (context == null) return NONE;
                    return new FlightRtf(Tiles.of(context));
                }
            }
        } catch (ReflectiveOperationException | LinkageError failure) {
            VSSLogger.warnOnce("RTF flight context unavailable: " + failure);
        }
        return NONE;
    }

    private record Tiles(Object cache, Method chunkToTile, Method queueAtChunk) {
        static Tiles of(Object context) {
            try {
                Object cache = context.getClass().getField("cache").get(context);
                if (cache == null) return null;
                return new Tiles(cache, cache.getClass().getMethod("chunkToTile", int.class),
                        cache.getClass().getMethod("queueAtChunk", int.class, int.class));
            } catch (ReflectiveOperationException | LinkageError failure) {
                VSSLogger.warnOnce("RTF flight queue unavailable: " + failure);
                return null;
            }
        }
    }

    int direction() { return direction; }

    void stopDirection() {
        if (tiles != null) direction++;
    }

    void queueAhead(FlightPath line, Course start, int from, int through, int heading) {
        if (tiles == null) return;
        try {
            for (int step = from == 0 ? 0 : from + EXTRA_TICKS + FlightPath.ROW_STEPS;
                 step <= through + EXTRA_TICKS; step += FlightPath.ROW_STEPS) {
                for (int lane = -1; lane <= 1; lane++) {
                    if (line.stopped || heading != direction) return;
                    long point = FlightPolicy.point(start, step, lane);
                    int x = ChunkPos.getX(point) >> 4, z = ChunkPos.getZ(point) >> 4;
                    long tile = ChunkPos.asLong((int)tiles.chunkToTile.invoke(tiles.cache, x),
                            (int)tiles.chunkToTile.invoke(tiles.cache, z));
                    synchronized (queued) {
                        if (!queued.add(tile)) continue;
                    }
                    // TileCache itself gates this on queue and the lifetime of its owner.
                    tiles.queueAtChunk.invoke(tiles.cache, x, z);
                }
            }
        } catch (ReflectiveOperationException | LinkageError failure) {
            VSSLogger.warnOnce("RTF flight queue failed: " + failure);
        }
    }
}
