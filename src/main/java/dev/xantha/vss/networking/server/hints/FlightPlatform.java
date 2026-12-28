package dev.xantha.vss.networking.server.hints;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.UUID;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.TicketType;

final class FlightPlatform {
    private static final int TTL = 8;
    private static final TicketType<UUID> RECOVERY = TicketType.create("vss_player_flight", UUID::compareTo, TTL);

    static long tickNanos(MinecraftServer server) { return server.getAverageTickTimeNanos(); }
    static int minY(ServerLevel level) { return level.getMinBuildHeight(); }

    // One FULL ticket per crossed chunk. A radius of one would already load three across.
    static final class Landing {
        private static final int LOOKAHEAD = 20, LIMIT = 32;
        final ServerLevel level;
        private final UUID id;
        private final HashMap<ChunkPos, Integer> held = new HashMap<>();

        Landing(ServerLevel level, UUID id) { this.level = level; this.id = id; }

        // Walk grid boundaries in order, including chunks crossed between two positions.
        void approach(FlightPolicy.Course course, int now) {
            var path = new LinkedHashSet<ChunkPos>();
            double x = course.x() / 16, z = course.z() / 16;
            int cx = (int)Math.floor(x), cz = (int)Math.floor(z);
            path.add(new ChunkPos(cx, cz));
            double dx = course.dx() * LOOKAHEAD / 16, dz = course.dz() * LOOKAHEAD / 16;
            int endX = (int)Math.floor(x + dx), endZ = (int)Math.floor(z + dz);
            int sx = Integer.compare(endX, cx), sz = Integer.compare(endZ, cz);
            while (path.size() < LIMIT && (cx != endX || cz != endZ)) {
                double tx = cx == endX ? Double.POSITIVE_INFINITY : (cx + (sx > 0 ? 1 : 0) - x) / dx;
                double tz = cz == endZ ? Double.POSITIVE_INFINITY : (cz + (sz > 0 ? 1 : 0) - z) / dz;
                if (tx <= tz) cx += sx;
                if (tz <= tx) cz += sz;
                path.add(new ChunkPos(cx, cz));
            }
            held.keySet().removeIf(pos -> {
                if (path.contains(pos)) return false;
                remove(pos);
                return true;
            });
            for (var pos : path) renew(pos, now);
        }

        void renew(ChunkPos pos, int now) {
            Integer last = held.get(pos);
            if (last != null && now - last < TTL / 2) return;
            level.getChunkSource().addRegionTicket(RECOVERY, pos, 0, id);
            held.put(pos, now);
        }

        boolean contains(ChunkPos pos) { return held.containsKey(pos); }

        boolean awaiting(ChunkPos feet, boolean grounded, int now) {
            if (!contains(feet)) return false;
            var chunks = level.getChunkSource();
            if (grounded ? chunks.getChunkNow(feet.x, feet.z) != null
                    : held.keySet().stream().allMatch(pos -> chunks.getChunkNow(pos.x, pos.z) != null)) return false;
            for (var pos : held.keySet()) renew(pos, now);
            return true;
        }

        private void remove(ChunkPos pos) { level.getChunkSource().removeRegionTicket(RECOVERY, pos, 0, id); }
        void release() {
            held.keySet().forEach(this::remove);
            held.clear();
        }
    }
}
