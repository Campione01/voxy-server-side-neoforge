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
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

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

    // Like getChunk(FULL, false), except that an outstanding FULL request must
    // still visit air shapes without blocking the movement packet.
    public static BlockGetter collisionChunk(ServerChunkCache chunks, int x, int z) {
        var loaded = chunks.getChunkNow(x, z);
        if (loaded != null) return loaded;
        return chunks.hasChunk(x, z) ? EmptyBlockGetter.INSTANCE : null;
    }

    public static boolean missing(ServerPlayer player, BlockPos pos) {
        return player.serverLevel().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null;
    }

    // Only the entity making this movement read can authorize it. Null delegates to the real operation.
    public static BlockState movementAir(Entity entity, Level level, BlockPos pos) {
        if (!empty(entity, level, pos, false)) return null;
        return (level.isOutsideBuildHeight(pos) ? Blocks.VOID_AIR : Blocks.AIR).defaultBlockState();
    }

    public static FluidState collisionFluid(Level level, BlockPos pos, Entity entity) {
        return empty(entity, level, pos, true) ? Fluids.EMPTY.defaultFluidState() : level.getFluidState(pos);
    }

    private static boolean empty(Entity entity, Level world, BlockPos pos, boolean fluid) {
        if (!(entity instanceof ServerPlayer player) || active.isEmpty() || player.level() != world
                || !(world instanceof ServerLevel level) || !level.getServer().isSameThread() || !skipping(player)
                || Math.abs(pos.getX() - player.getX()) > FlightRegions.HORIZONTAL_BLOCKS
                || Math.abs(pos.getZ() - player.getZ()) > FlightRegions.HORIZONTAL_BLOCKS
                || Math.abs(pos.getY() - player.getY()) > FlightRegions.VERTICAL_BLOCKS
                || Epitaph.inRoom()) return false;
        var status = FlightRegions.Status.EMPTY;
        if (!level.isOutsideBuildHeight(pos)) {
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            if (level.getChunkSource().getChunkNow(x, z) != null) return false;
            status = ((FlightRegions.Owner) level).vss$flightRegions().status(x, z);
        }
        if (VSSServerConfig.CONFIG.debugLogging) {
            Track track = tracks.get(player.getUUID());
            if (track != null) {
                if (status == FlightRegions.Status.VISITED) track.visited++;
                else if (status == FlightRegions.Status.UNCONFIRMED) track.unconfirmed++;
                else if (fluid) track.fluids++;
                else track.blocks++;
            }
        }
        return status == FlightRegions.Status.EMPTY;
    }

    // King Crimson may supply a virtual cell before Level ever asks for terrain.
    private static final class Epitaph {
        private static final java.util.function.BooleanSupplier IN_ROOM = find();

        static boolean inRoom() { return IN_ROOM.getAsBoolean(); }

        private static java.util.function.BooleanSupplier find() {
            try {
                var room = Class.forName("rotp.addons.kingcrimson.epitaph.sandbox.EpitaphSandbox", false,
                        PlayerFlight.class.getClassLoader());
                var depth = java.lang.invoke.MethodHandles.publicLookup().findStaticVarHandle(room, "depth", int.class);
                return () -> (int) depth.get() != 0;
            } catch (ClassNotFoundException absent) {
                return () -> false;
            } catch (ReflectiveOperationException | LinkageError failure) {
                VSSLogger.warnOnce("Skipping flight cell optimization: Epitaph depth unavailable: " + failure);
                return () -> true;
            }
        }
    }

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

    private enum Reason { WARMUP, BUDGET, MOTION, WAIT, UNKNOWN, STALE_OR_OFF_COURSE, CLEARANCE, TRANSIT, SKIP }

    private static final class Track {
        private static final int ABOVE_WORLD = Integer.MIN_VALUE;
        final ServerPlayer player;
        final ServerLevel level;
        final PlayerRequestState session;
        final boolean powered;
        final FlightPolicy.Motion motion;
        int stable, requested;
        int outsideMoves, blocks, fluids, visited, unconfirmed;
        Reason reason, interrupted;
        boolean wasSkipping;
        Scan scan;
        CompletableFuture<Scan> pending;

        Track(ServerPlayer player, ServerLevel level, PlayerRequestState session, boolean powered) {
            this.player = player;
            this.level = level;
            this.session = session;
            this.powered = powered;
            this.motion = new FlightPolicy.Motion(player.getX(), player.getY(), player.getZ());
        }

        void record(long nanos) {
            Course before = motion.latest();
            Window window = active.get(player.getUUID());
            motion.record(player.getX(), player.getY(), player.getZ(), powered, window != null, nanos);
            Course step = motion.latest();
            if (step == before || (window == null && interrupted == null)) return;
            if (window != null && VSSServerConfig.CONFIG.debugLogging && !window.course.near(step.x(), step.bottom(), step.z()))
                outsideMoves++;
            // A dive can invalidate the course before the next tick's scan is evaluated.
            if ((step.descending() || motion.braking()) && step.speed() <= 16)
                landing(player.getUUID(), level).approach(step, level.getServer().getTickCount());
        }

        // Validate each accepted segment against the existing course before renewing it.
        void moved() {
            Course before = motion.latest();
            record(System.nanoTime());
            Course step = motion.latest();
            UUID id = player.getUUID();
            if (step == before || !active.containsKey(id)) return;
            int now = level.getServer().getTickCount();
            Reason result = motion.rejected() ? Reason.MOTION : check(step, now, true, false);
            if (result == Reason.SKIP) active.put(id, new Window(player, level, step, powered));
            else {
                interrupted = result;
                if (step.low(scan)) landing(id, level).approach(step, now);
                restore(id);
            }
        }

        boolean above() {
            return FlightPolicy.aboveBuildHeight(player.getBoundingBox().minY, level.getMaxBuildHeight());
        }

        Reason check(Course last, int now, boolean holding, boolean tick) {
            boolean sky = above();
            if (sky) {
                pending = null;
                if (!holding || scan == null) scan = new Scan(last.atTick(now), ABOVE_WORLD);
                else if (scan.top() != ABOVE_WORLD) scan = new Scan(scan.origin(), ABOVE_WORLD);
            } else {
                if (scan != null && scan.top() == ABOVE_WORLD) scan = null;
                if (pending != null && pending.isDone()) {
                    scan = pending.getNow(null);
                    pending = null;
                }
                if (tick && pending == null && (scan == null || now - requested >= FlightPolicy.REFRESH)
                        && !request(last, now)) return Reason.WAIT;
            }
            if (scan == null) return Reason.WAIT;
            if (scan.top() == FlightPolicy.UNKNOWN) return Reason.UNKNOWN;
            if (!last.highEnough(scan)) return Reason.CLEARANCE;
            if (!(holding ? last.onPath(scan, now) : last.clear(scan))) return Reason.STALE_OR_OFF_COURSE;
            if (holding && pending == null && (last.halfway(scan)
                    || sky && now - scan.origin().tick() >= FlightPolicy.REFRESH)) {
                if (sky) scan = new Scan(last.atTick(now), ABOVE_WORLD);
                else if (!request(last, now)) requested = scan.origin().tick();
            }
            return Reason.SKIP;
        }

        boolean request(Course last, int now) {
            // Movement segments are numbered per packet, but scan age uses server ticks.
            requested = now;
            pending = FlightTerrain.predict(level, last.atTick(now));
            return pending != null;
        }

        Window advance(int now) {
            // Some equipment moves the player directly on the server.
            long nanos = System.nanoTime();
            record(nanos);
            boolean holding = active.containsKey(player.getUUID());
            Course last = motion.finish(now, holding, nanos);
            if (last == null || interrupted != null) {
                reason = interrupted == null ? Reason.MOTION : interrupted;
                interrupted = null;
                stable = 0;
                scan = null;
                pending = null;
                return null;
            }
            int required = FlightPolicy.playerWarmup(powered);
            stable = Math.min(required, stable + motion.samples());
            if (stable < required || (motion.samples() == 0 && !holding)) {
                reason = Reason.WARMUP;
                return null;
            }
            reason = check(last, now, holding, true);
            if (reason != Reason.SKIP) {
                if (holding && last.low(scan)) landing(player.getUUID(), level).approach(last, now);
                return null;
            }
            var box = player.getBoundingBox();
            var hull = new FlightPolicy.Hull(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            reason = Reason.CLEARANCE;
            if (box.getXsize() > 4 || box.getZsize() > 4 || box.getYsize() > 6
                    || !FlightTerrain.clearLoaded(level, hull, last)) return null;
            if (last.descending() || last.low(scan) || motion.braking())
                landing(player.getUUID(), level).approach(last, now);
            else release(player.getUUID());
            reason = Reason.SKIP;
            return new Window(player, level, last, powered);
        }
    }

    public static void moved(ServerPlayer player) {
        if (tracks.isEmpty()) return;
        Track track = tracks.get(player.getUUID());
        if (track != null && track.player == player && track.level == player.level()) {
            if (FlightTransit.blocksMove(player)) forget(player.getUUID());
            else track.moved();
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
        boolean paused = TerrainHintService.budget(1, FlightPlatform.tickNanos(server), config.generationPauseAboveMspt, 0) == 0;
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
                debug(player, Reason.MOTION, tracks.remove(id));
                restore(id);
                continue;
            }
            if (paused && !active.containsKey(id)) {
                Track stopped = tracks.remove(id);
                debug(player, stopped != null && stopped.interrupted != null ? stopped.interrupted : Reason.BUDGET, stopped);
                continue;
            }
            PlayerRequestState session = registry.get(id);
            if (session == null || !session.supportsPredictiveWorldgen()
                    || FlightTransit.blocksMove(player) || !allowsFlight(level, player)) {
                debug(player, Reason.TRANSIT, tracks.get(id));
                forget(id);
                continue;
            }
            boolean powered = powered(player);
            Track track = tracks.get(id);
            if (track == null || track.level != level || track.session != session || track.powered != powered) {
                restore(id);
                if (paused) {
                    debug(player, Reason.BUDGET, tracks.remove(id));
                    continue;
                }
                track = new Track(player, level, session, powered);
                tracks.put(id, track);
            }
            Window next;
            try {
                next = track.advance(server.getTickCount());
                debug(player, track.reason, track);
            } catch (RuntimeException | LinkageError failure) {
                if (failures++ == 0) VSSLogger.warn("Restoring player chunk loading after flight scan failure: " + failure);
                debug(player, Reason.UNKNOWN, track);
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

    private static void debug(ServerPlayer player, Reason reason, Track track) {
        if (!VSSServerConfig.CONFIG.debugLogging) return;
        String details = "";
        if (track != null && reason == Reason.MOTION && (track.wasSkipping || active.containsKey(player.getUUID()))) {
            var motion = track.motion;
            details = " idleTicks=" + motion.idleTicks() + " idleMillis=" + motion.idleMillis(System.nanoTime())
                    + " rejected=" + (motion.rejection() == FlightPolicy.Motion.Rejection.NONE
                    ? "AIRBORNE_OR_WORLD" : motion.rejection().name());
        }
        VSSLogger.debug("Player flight tick=" + player.serverLevel().getServer().getTickCount()
                + " player=" + player.getId() + " reason=" + reason
                + " outsideMoves=" + (track == null ? 0 : track.outsideMoves)
                + " skipBlocks=" + (track == null ? 0 : track.blocks)
                + " skipFluids=" + (track == null ? 0 : track.fluids)
                + " visited=" + (track == null ? 0 : track.visited)
                + " unconfirmed=" + (track == null ? 0 : track.unconfirmed) + details);
        if (track != null) {
            track.wasSkipping = reason == Reason.SKIP;
            track.outsideMoves = track.blocks = track.fluids = track.visited = track.unconfirmed = 0;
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
