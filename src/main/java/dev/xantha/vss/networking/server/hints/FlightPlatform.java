package dev.xantha.vss.networking.server.hints;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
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
        private static final int HANDOFF_TICKS = 20;
        private static final double COLLISION_MARGIN_BLOCKS = 1 + 1.0E-7; // BlockCollisions cursor
        final ServerLevel level;
        private final UUID id;
        private final HashMap<ChunkPos, Integer> held = new HashMap<>();
        private ServerPlayer owner;
        private int ordinaryTicks;
        private LinkedHashSet<ChunkPos> route = new LinkedHashSet<>();
        private final HashSet<ChunkPos> unfinished = new HashSet<>();
        private final ArrayDeque<Long> completions = new ArrayDeque<>();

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
            replace(path, now);
        }

        private void replace(LinkedHashSet<ChunkPos> path, int now) {
            held.keySet().removeIf(pos -> {
                if (path.contains(pos)) return false;
                remove(pos);
                return true;
            });
            for (var pos : path) renew(pos, now);
        }

        boolean following() { return owner != null; }

        // Entity.collide queries each whole step's enclosing box, including the two off-axis corners.
        private static LinkedHashSet<ChunkPos> swept(ServerPlayer player, FlightPolicy.Course course) {
            return swept(player, course, LOOKAHEAD);
        }

        void corridor(ServerPlayer player, FlightPolicy.Course course, int steps, int now) {
            replace(swept(player, course, steps), now);
        }

        private static LinkedHashSet<ChunkPos> swept(ServerPlayer player, FlightPolicy.Course course, int steps) {
            var path = new LinkedHashSet<ChunkPos>();
            double x = course.x(), z = course.z();
            path.add(new ChunkPos(chunk(x), chunk(z)));
            var box = player.getBoundingBox();
            double rx = box.getXsize() / 2 + COLLISION_MARGIN_BLOCKS;
            double rz = box.getZsize() / 2 + COLLISION_MARGIN_BLOCKS;
            int sx = course.dx() < 0 ? -1 : 1, sz = course.dz() < 0 ? -1 : 1;
            for (int step = 0; step < steps && path.size() < LIMIT; step++) {
                double nextX = x + course.dx(), nextZ = z + course.dz();
                int x0 = chunk(x - sx * rx), x1 = chunk(nextX + sx * rx);
                int z0 = chunk(z - sz * rz), z1 = chunk(nextZ + sz * rz);
                for (int ix = x0; ix != x1 + sx && path.size() < LIMIT; ix += sx)
                    for (int iz = z0; iz != z1 + sz && path.size() < LIMIT; iz += sz)
                        path.add(new ChunkPos(ix, iz));
                x = nextX;
                z = nextZ;
            }
            return path;
        }

        private static int chunk(double coordinate) { return (int)Math.floor(coordinate) >> 4; }
        void beforeDrop(ServerPlayer player, FlightPolicy.Course accepted, int now) {
            replace(swept(player, accepted), now);
        }

        boolean canFollow(ServerPlayer player) {
            return owner == player && player.level() == level && PlayerFlight.airborne(player);
        }

        // Ordinary loading can catch up for just one tick. Keep the owner for the next accepted move.
        boolean paused() { return held.isEmpty(); }
        int heldCount() { return held.size(); }

        private void pause() {
            release();
            route.clear();
            unfinished.clear();
        }

        void follow(ServerPlayer player, FlightPolicy.Course course, int now, boolean debug) {
            owner = player;
            if (debug) observe();
            if (level.isPositionEntityTicking(player.blockPosition())) {
                pause();
                return;
            }
            ordinaryTicks = 0;
            route = swept(player, course);
            replace(route, now);
            if (debug) {
                unfinished.retainAll(route);
                for (var pos : route) if (!ready(pos)) unfinished.add(pos);
            }
        }

        private boolean ready(ChunkPos pos) {
            return level.getChunkSource().getChunkNow(pos.x, pos.z) != null;
        }

        // Observe before changing routes, so a completed chunk behind the player is still counted.
        private void observe() {
            long now = PlayerFlight.nanoTime();
            while (!completions.isEmpty() && now - completions.getFirst() >= 1_000_000_000L)
                completions.removeFirst();
            unfinished.removeIf(pos -> {
                if (!ready(pos)) return false;
                completions.addLast(now);
                return true;
            });
        }

        String counts() {
            return " issued=" + held.size() + " ready=" + held.keySet().stream().filter(this::ready).count();
        }

        String progress() {
            observe();
            int ahead = 0;
            for (var pos : route) {
                if (!ready(pos)) break;
                if (!pos.equals(owner.chunkPosition())) ahead++;
            }
            return " landingAhead=" + ahead + " landingFullPerSecond=" + completions.size();
        }

        private void renew(ChunkPos pos, int now) {
            Integer last = held.get(pos);
            if (last != null && now - last < TTL / 2) return;
            level.getChunkSource().addRegionTicket(RECOVERY, pos, 0, id);
            held.put(pos, now);
        }

        boolean maintain(ServerPlayer player, int now) {
            if (!canFollow(player)) return false;
            // Count only at tick end, never once per packet.
            if (level.isPositionEntityTicking(player.blockPosition())) {
                if (!paused()) pause();
                return ++ordinaryTicks < HANDOFF_TICKS;
            }
            ordinaryTicks = 0;
            if (paused()) return true;
            if (!held.containsKey(player.chunkPosition())) pause();
            else for (var pos : route) renew(pos, now);
            return true;
        }

        private void remove(ChunkPos pos) { level.getChunkSource().removeRegionTicket(RECOVERY, pos, 0, id); }
        void release() {
            held.keySet().forEach(this::remove);
            held.clear();
        }
    }
}
