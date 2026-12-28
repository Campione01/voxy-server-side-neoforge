package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

/** On-foot flight only. Mounted physics and its terrain tickets belong to the vehicle integration. */
public final class PlayerFlight {
    private PlayerFlight() {}
    public interface Hook {
        boolean vss$allowsFlight(ServerPlayer player);
    }

    static boolean allowsFlight(ServerLevel level, ServerPlayer player) {
        if (!(level.getChunkSource().chunkMap instanceof Hook hook)) return false;
        try {
            return hook.vss$allowsFlight(player);
        } catch (RuntimeException | LinkageError failure) {
            if (failures++ == 0) VSSLogger.warn("Skipping flight after chunk policy lookup failed: " + failure);
            return false;
        }
    }
    private static final Map<UUID, Track> tracks = new HashMap<>();
    private static final Map<UUID, FlightPlatform.Landing> landings = new HashMap<>();
    private static final Map<UUID, Window> active = new ConcurrentHashMap<>();
    private static long entries, restores, failures;

    private record Window(ServerPlayer player, ServerLevel level, Course course, boolean powered) {
        boolean inTransit() {
            return level.getServer().isSameThread() && FlightTransit.blocksMove(player);
        }
    }

    // Async generation only reads the immutable window, never the live entity.
    public static boolean outside(UUID id, Level level) {
        if (active.isEmpty()) return false;
        Window window = active.get(id);
        return window != null && window.level == level && !window.inTransit();
    }

    public static boolean skipping(ServerPlayer player) {
        if (active.isEmpty()) return false;
        Window window = active.get(player.getUUID());
        return window != null && window.player == player && window.level == player.level()
                && !window.inTransit() && airborne(player) && window.powered == powered(player)
                && window.course.near(player.getX(), player.getY(), player.getZ());
    }

    private static boolean powered(ServerPlayer player) {
        return player.isFallFlying() || player.getAbilities().flying;
    }

    private static boolean airborne(ServerPlayer player) {
        return !player.noPhysics && !player.isPassenger() && !player.isSpectator() && player.isAlive() && !player.isRemoved()
                && !player.onGround() && !player.isSleeping() && !player.isSwimming()
                && !player.isInWater() && !player.isInLava();
    }

    private static final class Track {
        final ServerPlayer player;
        final ServerLevel level;
        final PlayerRequestState session;
        final boolean powered;
        final FlightPolicy.Motion motion;
        int stable, requested;
        Scan scan;
        CompletableFuture<Scan> pending;

        Track(ServerPlayer player, ServerLevel level, PlayerRequestState session, boolean powered) {
            this.player = player;
            this.level = level;
            this.session = session;
            this.powered = powered;
            this.motion = new FlightPolicy.Motion(player.getX(), player.getY(), player.getZ());
        }

        void record() {
            Course before = motion.latest();
            motion.record(player.getX(), player.getY(), player.getZ(), powered);
            Course step = motion.latest();
            // A dive can invalidate the course before the next tick's scan is evaluated.
            if (step != before && (step.descending() || motion.braking()) && step.speed() <= 16
                    && active.containsKey(player.getUUID()))
                landing(player.getUUID(), level).approach(step, level.getServer().getTickCount());
        }

        Window advance(int now) {
            // Some equipment moves the player directly on the server.
            record();
            Course last = motion.finish(now);
            if (last == null) {
                stable = 0;
                scan = null;
                pending = null;
                return null;
            }
            int required = FlightPolicy.playerWarmup(powered);
            stable = Math.min(required, stable + motion.samples());
            if (stable < required || (motion.samples() == 0 && !active.containsKey(player.getUUID()))) return null;
            if (pending != null && pending.isDone()) {
                scan = pending.getNow(null);
                pending = null;
            }
            if (pending == null && (scan == null || now - requested >= FlightPolicy.REFRESH)) {
                requested = now;
                pending = FlightTerrain.predict(level, last);
                if (pending == null) return null;
            }
            if (!last.canSkip(scan)) {
                if (active.containsKey(player.getUUID()) && last.low(scan))
                    landing(player.getUUID(), level).approach(last, now);
                return null;
            }
            var box = player.getBoundingBox();
            var hull = new FlightPolicy.Hull(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            if (box.getXsize() > 4 || box.getZsize() > 4 || box.getYsize() > 6
                    || !FlightTerrain.clearLoaded(level, hull, last)) return null;
            if (last.descending() || last.low(scan) || motion.braking())
                landing(player.getUUID(), level).approach(last, now);
            else release(player.getUUID());
            return new Window(player, level, last, powered);
        }
    }

    public static void moved(ServerPlayer player) {
        if (tracks.isEmpty()) return;
        Track track = tracks.get(player.getUUID());
        if (track != null && track.player == player && track.level == player.level()) {
            if (FlightTransit.blocksMove(player)) forget(player.getUUID());
            else track.record();
        }
    }

    static void tick(MinecraftServer server, PlayerRequestRegistry registry) {
        var config = VSSServerConfig.CONFIG;
        var players = server.getPlayerList();
        landings.entrySet().removeIf(entry -> {
            UUID id = entry.getKey();
            var landing = entry.getValue();
            var player = players.getPlayer(id);
            if (player != null && player.level() == landing.level && player.isAlive() && !player.isRemoved()
                    && !player.isSpectator() && !FlightTransit.blocksMove(player)
                    && (active.containsKey(id) || landing.awaiting(player.chunkPosition(), player.onGround(), server.getTickCount()))) return false;
            landing.release();
            return true;
        });
        if (!config.playerFlightSkip || !TerrainHintService.enabled(config) || !config.enableMissingTerrainHints
                || !config.enableChunkGeneration || registry.isEmpty()) {
            reset();
            return;
        }
        if (TerrainHintService.budget(1, FlightPlatform.tickNanos(server), config.generationPauseAboveMspt, 0) == 0) {
            for (UUID id : java.util.List.copyOf(active.keySet())) restore(id);
            tracks.clear();
            return;
        }
        tracks.entrySet().removeIf(e -> {
            if (players.getPlayer(e.getKey()) == e.getValue().player) return false;
            active.remove(e.getKey());
            return true;
        });
        for (var player : players.getPlayers()) {
            UUID id = player.getUUID();
            Level world = player.level();
            if (!airborne(player) || !(world instanceof ServerLevel level)
                    || level.dimension() != Level.OVERWORLD || level.dimensionType().hasCeiling()) {
                tracks.remove(id);
                restore(id);
                continue;
            }
            PlayerRequestState session = registry.get(id);
            if (session == null || !session.supportsPredictiveWorldgen()
                    || FlightTransit.blocksMove(player) || !allowsFlight(level, player)) {
                forget(id);
                continue;
            }
            boolean powered = powered(player);
            Track track = tracks.get(id);
            if (track == null || track.level != level || track.session != session || track.powered != powered) {
                restore(id);
                track = new Track(player, level, session, powered);
                tracks.put(id, track);
            }
            Window next;
            try {
                next = track.advance(server.getTickCount());
            } catch (RuntimeException | LinkageError failure) {
                if (failures++ == 0) VSSLogger.warn("Restoring player chunk loading after flight scan failure: " + failure);
                tracks.remove(id);
                restore(id);
                continue;
            }
            if (next == null) restore(id);
            else if (active.put(id, next) == null) {
                entries++;
                level.getChunkSource().move(player);
            }
        }
    }

    private static FlightPlatform.Landing landing(UUID id, ServerLevel level) {
        return landings.computeIfAbsent(id, ignored -> new FlightPlatform.Landing(level, id));
    }

    private static void release(UUID id) {
        var old = landings.remove(id);
        if (old != null) old.release();
    }

    private static void restore(UUID id) { restore(id, true); }

    private static void restore(UUID id, boolean recover) {
        Window old = active.remove(id);
        if (old == null) return;
        restores++;
        if (old.player.level() == old.level && !old.player.isRemoved()
                && old.level.getServer().getPlayerList().getPlayer(id) == old.player
                && allowsFlight(old.level, old.player)) {
            old.level.getChunkSource().move(old.player);
            if (recover && !old.inTransit() && old.player.isAlive() && !old.player.noPhysics && !old.player.isSpectator()) {
                var feet = old.player.chunkPosition();
                var path = landings.get(id);
                if (path != null && !path.contains(feet)) release(id);
                landing(id, old.level).renew(feet, old.level.getServer().getTickCount());
            }
        }
    }

    static void forget(UUID id) {
        tracks.remove(id);
        release(id);
        restore(id, false);
    }

    static void reset() {
        if (!active.isEmpty()) for (UUID id : java.util.List.copyOf(active.keySet())) restore(id, false);
        landings.values().forEach(FlightPlatform.Landing::release);
        landings.clear();
        tracks.clear();
    }

    static String diagnostics() {
        return " playerFlight=" + active.size() + " playerFlightEntries=" + entries
                + " playerFlightRestores=" + restores + " playerFlightFailures=" + failures;
    }
}
