package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import dev.xantha.vss.networking.server.hints.FlightSamples.Priority;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.storage.LevelResource;

/** One bounded sampler shared by vehicles and individual players. */
final class FlightTerrain {
    private static final long WORK_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final int TURN_STEPS = 12;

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
        var regions = ((FlightRegions.Owner) level).vss$flightRegions().cache();
        FlightSamples.submit(Priority.NEAR, 1, ignored -> regions.prefetch(folder, course));
    }

    private static FlightPolicy.Height sampler(ServerLevel level) {
        var generator = TerrainHintService.noiseGenerator(level.getChunkSource().getGenerator());
        if (generator == null) return null;
        var random = level.getChunkSource().randomState();
        var heights = LevelHeightAccessor.create(FlightPlatform.minY(level), level.getHeight());
        return (x, z) -> {
            var point = TerrainHintSampler.estimatePoint(x, z, generator, random, heights);
            return point == null ? FlightPolicy.UNKNOWN : Math.max(point.floor(), point.liquidY());
        };
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course) {
        return predict(level, course, false);
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course, boolean turn) {
        return predict(level, course, turn, 0);
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course, boolean turn, long deadline) {
        return predict(level, course, turn, deadline, FlightRtf.NONE);
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course, boolean turn, long deadline, FlightRtf rtf) {
        boolean urgent = deadline != 0;
        var sample = sampler(level);
        if (sample == null) return null;
        var result = new CompletableFuture<Scan>();
        if (course.radius() != 0) {
            long until = System.nanoTime() + WORK_NANOS;
            var vehicle = FlightSamples.submit(Priority.NEAR, 1, i -> result.complete(FlightPolicy.scan(course,
                    (x, z) -> result.isCancelled() || System.nanoTime() - until >= 0 ? FlightPolicy.UNKNOWN : sample.at(x, z))));
            if (vehicle == null) return null;
            vehicle.whenComplete((v, failure) -> { if (failure != null) result.completeExceptionally(failure); });
            return result;
        }
        var regions = ((FlightRegions.Owner) level).vss$flightRegions().cache();
        var folder = folder(level, course);
        Priority priority = urgent ? Priority.URGENT : Priority.NEAR;
        long until = urgent ? deadline : System.nanoTime() + WORK_NANOS;
        if (!turn) {
            var line = new FlightPath(course, rtf);
            result.whenComplete((scan, failure) -> {
                if (result.isCancelled()) FlightSamples.stop(line);
            });
            return extend(course, line, 0, regions, folder, sample, result, priority, until) ? result : null;
        }
        // The fan is only a prefetch. Require every point of the actual strip at its actual speed.
        var missing = new LongLinkedOpenHashSet();
        var known = FlightPolicy.turnScan(course, (x, z) -> {
            int value = regions.knownHeight(x, z);
            if (value == FlightPolicy.UNKNOWN) missing.add(ChunkPos.asLong(x, z));
            return value == FlightPolicy.UNKNOWN ? Integer.MIN_VALUE : value;
        });
        if (missing.isEmpty()) {
            prefetch(level, course);
            return CompletableFuture.completedFuture(known);
        }
        long[] keys = missing.toLongArray();
        var work = FlightSamples.submit(priority, keys.length, i -> {
            if (!result.isCancelled() && System.nanoTime() - until < 0)
                regions.turnHeight(ChunkPos.getX(keys[i]), ChunkPos.getZ(keys[i]), sample);
        }, () -> {
            if (result.isCancelled()) return;
            if (folder != null) regions.prefetchHeaders(folder, course);
            result.complete(System.nanoTime() - until >= 0 ? new Scan(course, FlightPolicy.UNKNOWN)
                    : FlightPolicy.turnScan(course, regions::knownHeight));
            if (folder != null && !result.isCancelled()) regions.inspect(folder, course);
        });
        if (work == null) return null;
        if (urgent) result.whenComplete((scan, failure) -> {
            if (result.isCancelled()) FlightSamples.cancel(work);
        });
        work.exceptionally(failure -> { result.completeExceptionally(failure); return null; });
        return result;
    }

    private static boolean extend(Course start, FlightPath line, int offset, FlightRegionCache regions, Path folder,
                                  FlightPolicy.Height sample, CompletableFuture<Scan> result, Priority priority, long until) {
        int end = FlightPath.nextEnd(offset, priority == Priority.URGENT);
        long[] points = line.points(end);
        int[] heights = new int[points.length];
        var work = FlightSamples.submit(line, priority, points.length, i -> {
            if (line.stopped || result.isCancelled() || System.nanoTime() - until >= 0) {
                heights[i] = FlightPolicy.UNKNOWN;
                return;
            }
            heights[i] = regions.turnHeight(ChunkPos.getX(points[i]), ChunkPos.getZ(points[i]), sample);
        }, () -> {
            if (line.stopped || result.isCancelled()) return;
            var segments = new ArrayList<Course>(2);
            if (folder != null) {
                for (int ahead = offset / FlightPolicy.HORIZON * FlightPolicy.HORIZON; ahead < end && !line.stopped; ahead += FlightPolicy.HORIZON) {
                    var segment = new Course(start.tick(), start.x() + ahead * start.dx(),
                            start.bottom(), start.z() + ahead * start.dz(), start.dx(), start.dy(), start.dz(), 0);
                    regions.prefetchHeaders(folder, segment);
                    segments.add(segment);
                }
            }
            if (line.stopped) return;
            line.append(heights);
            if (offset == 0) {
                Scan first = line.view(start);
                if (!result.complete(first) || first.top() == FlightPolicy.UNKNOWN) return;
            }
            line.queueAhead(offset, end);
            // An unchecked record still requires a real read. Keep decompression off the scan deadline.
            for (Course segment : segments) {
                if (line.stopped) return;
                regions.inspect(folder, segment);
            }
            if (!line.stopped && end < FlightPath.LENGTH
                    && !extend(start, line, end, regions, folder, sample, result, Priority.FAR, System.nanoTime() + WORK_NANOS))
                line.stopped = true;
        });
        if (work == null) return false;
        work.exceptionally(failure -> {
            line.stopped = true;
            if (!result.completeExceptionally(failure))
                dev.xantha.vss.common.VSSLogger.warnOnce("Flight lookahead failed: " + failure);
            return null;
        });
        return true;
    }

    // Project the measured rotation over the next part of the curve. Only populate the world-local point cache.
    static void anticipate(ServerLevel level, Course step, double angle) {
        var sample = sampler(level);
        if (sample == null) return;
        var regions = ((FlightRegions.Owner) level).vss$flightRegions().cache();
        Path folder = folder(level, step);
        var points = turnPoints(step, angle);
        long until = System.nanoTime() + WORK_NANOS;
        var task = FlightSamples.submit(Priority.TURN, points.length, i -> {
            if (System.nanoTime() - until >= 0) return;
            if (i == 0 && folder != null) regions.prefetch(folder, step);
            regions.turnHeight(ChunkPos.getX(points[i]), ChunkPos.getZ(points[i]), sample);
        });
        if (task != null) task.exceptionally(failure -> {
            dev.xantha.vss.common.VSSLogger.warnOnce("Flight turn prefetch failed: " + failure);
            return null;
        });
    }

    static long[] turnPoints(Course step, double angle) {
        var points = new LongLinkedOpenHashSet();
        double x = step.x(), z = step.z(), dx = step.dx(), dz = step.dz();
        double cos = Math.cos(angle), sin = Math.sin(angle);
        for (int i = 0; i <= TURN_STEPS; i++) {
            var next = new Course(step.tick(), x, step.bottom(), z, dx, step.dy(), dz, 0);
            FlightPolicy.turnScan(next, (px, pz) -> { points.add(ChunkPos.asLong(px, pz)); return 0; });
            double rotated = dx * cos - dz * sin;
            dz = dx * sin + dz * cos;
            dx = rotated;
            x += dx;
            z += dz;
        }
        return points.toLongArray();
    }
}
