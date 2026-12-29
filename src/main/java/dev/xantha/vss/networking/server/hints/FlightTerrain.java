package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.storage.LevelResource;

/** One bounded sampler shared by vehicles and individual players. */
final class FlightTerrain {
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                var thread = new Thread(task, "vss-flight-height");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY);
                return thread;
            });

    static boolean clearLoaded(ServerLevel level, FlightPolicy.Hull hull, Course last) {
        var footprint = hull.swept(last);
        int low = Math.max(0, level.getSectionIndex((int)Math.floor(hull.minY()) - 8));
        int high = Math.min(level.getSectionsCount() - 1, level.getSectionIndex((int)Math.ceil(hull.maxY()) + 8));
        for (int x = footprint.minX(); x <= footprint.maxX(); x++) {
            for (int z = footprint.minZ(); z <= footprint.maxZ(); z++) {
                var chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) continue;
                for (int y = low; y <= high; y++)
                    if (!chunk.getSection(y).hasOnlyAir()) return false;
            }
        }
        return true;
    }

    private static Path folder(ServerLevel level, Course course) {
        return course.radius() == 0 && level.dimension() == Level.OVERWORLD
                ? level.getServer().getWorldPath(LevelResource.ROOT).resolve("region") : null;
    }

    // Above build height Lithium still requests a chunk before checking the block Y.
    static void prefetch(ServerLevel level, Course course) {
        Path folder = folder(level, course);
        if (folder == null) return;
        var regions = ((FlightRegions.Owner) level).vss$flightRegions();
        try {
            WORKER.execute(() -> regions.prefetch(folder, course));
        } catch (RejectedExecutionException busy) {
            // Unconfirmed cells take the normal path until the next refresh.
        }
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course) {
        return predict(level, course, false);
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course, boolean turn) {
        var generator = TerrainHintService.noiseGenerator(level.getChunkSource().getGenerator());
        if (generator == null) return null;
        var random = level.getChunkSource().randomState();
        var heights = LevelHeightAccessor.create(FlightPlatform.minY(level), level.getHeight());
        long deadline = System.nanoTime() + 200_000_000L;
        try {
            var scan = new CompletableFuture<Scan>();
            var folder = folder(level, course);
            WORKER.execute(() -> {
                Scan result;
                try {
                    FlightPolicy.Height sample = (x, z) -> {
                        var point = TerrainHintSampler.estimatePoint(x, z, generator, random, heights);
                        return point == null ? FlightPolicy.UNKNOWN : Math.max(point.floor(), point.liquidY());
                    };
                    var regions = turn && course.speed() >= FlightPolicy.MIN_GRID_SPEED_BLOCKS_PER_TICK
                            ? ((FlightRegions.Owner) level).vss$flightRegions() : null;
                    FlightPolicy.Height bounded = (x, z) -> {
                        if (scan.isCancelled() || System.nanoTime() - deadline >= 0) return FlightPolicy.UNKNOWN;
                        return regions == null ? sample.at(x, z) : regions.turnHeight(x, z, sample);
                    };
                    result = turn ? FlightPolicy.turnScan(course, bounded) : FlightPolicy.scan(course, bounded);
                } catch (Throwable failure) {
                    scan.completeExceptionally(failure);
                    return;
                }
                // Readers need the header when they see a usable scan. An unknown height need not wait for it.
                if (result.top() == FlightPolicy.UNKNOWN && !scan.complete(result)) return;
                try {
                    if (folder != null && !scan.isCancelled())
                        ((FlightRegions.Owner) level).vss$flightRegions().prefetch(folder, course);
                } finally {
                    if (result.top() != FlightPolicy.UNKNOWN) scan.complete(result);
                }
            });
            return scan;
        } catch (RejectedExecutionException busy) {
            return null;
        }
    }
}
