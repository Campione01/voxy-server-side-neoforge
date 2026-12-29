package dev.xantha.vss.networking.server.hints;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.BitSet;
import net.minecraft.world.level.ChunkPos;

/** Owned by one level. A visit permanently overrides even a previously empty region. */
public final class FlightRegions {
    public interface Owner { FlightRegions vss$flightRegions(); }
    enum Status { EMPTY, VISITED, UNCONFIRMED }
    static final int HORIZONTAL_BLOCKS = 16, VERTICAL_BLOCKS = 8;
    private static final int SECTOR_BYTES = 4096;
    private final LongOpenHashSet visited = new LongOpenHashSet();
    private final Long2ObjectOpenHashMap<BitSet> empty = new Long2ObjectOpenHashMap<>();

    // C2ME can construct chunks on several threads. Never hold this lock across file I/O.
    public synchronized void visit(long pos) {
        visited.add(pos);
    }

    synchronized Status status(int x, int z) {
        if (visited.contains(ChunkPos.asLong(x, z))) return Status.VISITED;
        var locations = empty.get(ChunkPos.asLong(x >> 5, z >> 5));
        return locations != null && locations.get((x & 31) + (z & 31) * 32)
                ? Status.EMPTY : Status.UNCONFIRMED;
    }

    private static int region(double coordinate) { return (int)Math.floor(coordinate) >> 9; }

    void prefetch(Path folder, FlightPolicy.Course course) {
        double endX = course.x() + course.dx() * FlightPolicy.HORIZON;
        double endZ = course.z() + course.dz() * FlightPolicy.HORIZON;
        int x0 = region(Math.min(course.x(), endX) - HORIZONTAL_BLOCKS);
        int z0 = region(Math.min(course.z(), endZ) - HORIZONTAL_BLOCKS);
        int x1 = region(Math.max(course.x(), endX) + HORIZONTAL_BLOCKS);
        int z1 = region(Math.max(course.z(), endZ) + HORIZONTAL_BLOCKS);
        for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
            long key = ChunkPos.asLong(x, z);
            synchronized (this) { if (empty.containsKey(key)) continue; }
            BitSet bits = readHeader(folder.resolve("r." + x + "." + z + ".mca"));
            if (bits != null) synchronized (this) { empty.put(key, bits); }
        }
    }

    private static BitSet readHeader(Path file) {
        var locations = new BitSet(1024);
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < 2 * SECTOR_BYTES || size % SECTOR_BYTES != 0) return null;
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
