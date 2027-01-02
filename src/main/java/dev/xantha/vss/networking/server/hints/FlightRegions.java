package dev.xantha.vss.networking.server.hints;

import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.BitSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;

/** Owned by one level. A visit permanently overrides even a previously empty region. */
public final class FlightRegions {
    public interface Owner { FlightRegions vss$flightRegions(); }

    // Stored on this level for one server-thread tickNonPassenger call only.
    public static final class Tick {
        final ServerPlayer player;
        private final Thread thread = Thread.currentThread();
        int y = Integer.MIN_VALUE;

        public Tick(ServerPlayer player) { this.player = player; }
        public static int enterY(Tick tick, BlockPos pos) {
            return tick == null ? Integer.MIN_VALUE : tick.swapY(pos.getY());
        }
        public static void leaveY(Tick tick, int previous) {
            if (tick != null) tick.y = previous;
        }

        public int swapY(int next) {
            int old = y;
            y = next;
            return old;
        }
    }

    private Tick current;
    public Tick current() {
        Tick tick = current;
        return tick != null && tick.thread == Thread.currentThread() ? tick : null;
    }
    public void current(Tick tick) { current = tick; }

    enum Status { EMPTY, VISITED, UNCONFIRMED }
    static final int HORIZONTAL_BLOCKS = 16;
    // Beyond the world border. Never use a real preview key for the empty sections.
    private static final ChunkPos SENTINEL = new ChunkPos(2_000_000, 2_000_000);
    private LevelChunk air;

    LevelChunk air(ServerLevel level) {
        if (air == null) air = new LevelChunk(level, SENTINEL);
        return air;
    }

    static boolean near(double px, double pz, int x, int z) {
        return px >= (x << 4) - HORIZONTAL_BLOCKS && px <= (x << 4) + 15 + HORIZONTAL_BLOCKS
                && pz >= (z << 4) - HORIZONTAL_BLOCKS && pz <= (z << 4) + 15 + HORIZONTAL_BLOCKS;
    }
    private final FlightRegionCache cache = new FlightRegionCache();
    private final LongOpenHashSet visited = new LongOpenHashSet();

    FlightRegionCache cache() { return cache; }

    public synchronized void visit(long pos) {
        if (pos != SENTINEL.toLong()) visited.add(pos);
    }

    synchronized Status status(int x, int z) {
        if (visited.contains(ChunkPos.asLong(x, z))) return Status.VISITED;
        return cache.empty(x, z) ? Status.EMPTY : Status.UNCONFIRMED;
    }

    void prefetch(Path folder, FlightPolicy.Course course) { cache.prefetch(folder, course); }
}

// Background jobs must not retain the level through the sentinel chunk or the visit history.
final class FlightRegionCache {
    static final int SECTOR_BYTES = 4096;
    private record Region(BitSet empty, BitSet checked) {}
    private final Long2ObjectOpenHashMap<Region> regions = new Long2ObjectOpenHashMap<>();
    // The two height workers share completed points. Never keep the cache lock across RTF.
    private static final int MAX_TURN_POINTS = 512;
    private final Long2IntLinkedOpenHashMap heights = new Long2IntLinkedOpenHashMap();

    int knownHeight(int x, int z) {
        long key = ChunkPos.asLong(x, z);
        synchronized (heights) {
            return heights.containsKey(key) ? heights.getAndMoveToLast(key) : FlightPolicy.UNKNOWN;
        }
    }

    int turnHeight(int x, int z, FlightPolicy.Height sample) {
        int known = knownHeight(x, z);
        if (known != FlightPolicy.UNKNOWN) return known;
        int top = sample.at(x, z);
        if (top != FlightPolicy.UNKNOWN) synchronized (heights) {
            heights.putAndMoveToLast(ChunkPos.asLong(x, z), top);
            if (heights.size() > MAX_TURN_POINTS) heights.removeFirstInt();
        }
        return top;
    }

    synchronized boolean empty(int x, int z) {
        var region = regions.get(ChunkPos.asLong(x >> 5, z >> 5));
        return region != null && region.empty.get(index(x, z));
    }

    private static int index(int x, int z) { return (x & 31) + (z & 31) * 32; }

    private static final int REGION_BLOCKS = 512;
    private static int region(double coordinate) { return Math.floorDiv((int)Math.floor(coordinate), REGION_BLOCKS); }

    void prefetch(Path folder, FlightPolicy.Course course) {
        prefetchHeaders(folder, course);
        inspect(folder, course);
    }

    void prefetchHeaders(Path folder, FlightPolicy.Course course) {
        double endX = course.x() + course.dx() * FlightPolicy.HORIZON;
        double endZ = course.z() + course.dz() * FlightPolicy.HORIZON;
        int x0 = region(Math.min(course.x(), endX) - FlightRegions.HORIZONTAL_BLOCKS);
        int z0 = region(Math.min(course.z(), endZ) - FlightRegions.HORIZONTAL_BLOCKS);
        int x1 = region(Math.max(course.x(), endX) + FlightRegions.HORIZONTAL_BLOCKS);
        int z1 = region(Math.max(course.z(), endZ) + FlightRegions.HORIZONTAL_BLOCKS);
        for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
            prefetch(folder, x, z);
        }
        // Load only the next region across the first boundary ahead, not an extra ring.
        double tx = course.dx() == 0 ? Double.POSITIVE_INFINITY
                : ((course.dx() > 0 ? x1 + 1 : x0) * REGION_BLOCKS - endX) / course.dx();
        double tz = course.dz() == 0 ? Double.POSITIVE_INFINITY
                : ((course.dz() > 0 ? z1 + 1 : z0) * REGION_BLOCKS - endZ) / course.dz();
        int x = tx <= tz ? (course.dx() > 0 ? x1 + 1 : x0 - 1) : region(endX + course.dx() * tz);
        int z = tz <= tx ? (course.dz() > 0 ? z1 + 1 : z0 - 1) : region(endZ + course.dz() * tx);
        prefetch(folder, x, z);
    }

    void inspect(Path folder, FlightPolicy.Course course) {
        // Read only records within reach of a flight read, not the rest of each region.
        int reach = FlightRegions.HORIZONTAL_BLOCKS >> 4;
        int lastX = Integer.MIN_VALUE, lastZ = Integer.MIN_VALUE;
        for (int step = 0; step <= FlightPolicy.HORIZON; step++) {
            int cx = (int)Math.floor(course.x() + step * course.dx()) >> 4;
            int cz = (int)Math.floor(course.z() + step * course.dz()) >> 4;
            if (lastX == cx && lastZ == cz) continue;
            lastX = cx;
            lastZ = cz;
            for (int rx = cx - reach; rx <= cx + reach; rx++)
                for (int rz = cz - reach; rz <= cz + reach; rz++) inspect(folder, rx, rz);
        }
    }

    private void inspect(Path folder, int x, int z) {
        int index = index(x, z);
        Region region;
        synchronized (this) {
            region = regions.get(ChunkPos.asLong(x >> 5, z >> 5));
            if (region == null || region.empty.get(index) || region.checked.get(index)) return;
            region.checked.set(index);
        }
        Path file = folder.resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
        if (FlightRegionRecord.unfinished(file, x, z, index)) {
            synchronized (this) { region.empty.set(index); }
        }
    }

    private void prefetch(Path folder, int x, int z) {
        long key = ChunkPos.asLong(x, z);
        synchronized (this) { if (regions.containsKey(key)) return; }
        BitSet bits = readHeader(folder.resolve("r." + x + "." + z + ".mca"));
        if (bits != null) synchronized (this) { regions.putIfAbsent(key, new Region(bits, new BitSet())); }
    }

    private static BitSet readHeader(Path file) {
        var locations = new BitSet(1024);
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            // RegionFile pads the final sector on close. Its location table is usable before then.
            if (size == 0) {
                locations.set(0, 1024);
                return locations;
            }
            if (size < 2 * SECTOR_BYTES) return null;
            var header = ByteBuffer.allocate(SECTOR_BYTES);
            while (header.hasRemaining()) if (channel.read(header) <= 0) return null;
            for (int i = 0; i < 1024; i++) if (header.getInt(i * 4) == 0) locations.set(i);
        } catch (NoSuchFileException absent) {
            locations.set(0, 1024);
        } catch (IOException unavailable) {
            // An unreadable header is not evidence of absence. Retry on a later scan.
            return null;
        }
        return locations;
    }
}
