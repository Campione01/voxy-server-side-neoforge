package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.hints.FlightCorridor.End;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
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

    /** Marks a server cache or optional collision reader with all its flight hooks installed. */
    public interface WaitHook {}

    // Check the merged types once at first use, never during mixin selection.
    private static final class Lithium {
        static final boolean READY = ready();

        private static boolean ready() {
            if (!net.neoforged.fml.ModList.get().isLoaded("lithium")) return true;
            return marked("movement.ChunkAwareBlockCollisionSweeper", "nextSection()Z")
                    && marked("LithiumEntityCollisions", "getCollisionShapeBelowEntityFallback");
        }

        private static boolean marked(String reader, String site) {
            String name = "net.caffeinemc.mods.lithium.common.entity." + reader;
            String reason = "missing flight collision hook";
            try {
                if (WaitHook.class.isAssignableFrom(Class.forName(name, false, PlayerFlight.class.getClassLoader())))
                    return true;
            } catch (ClassNotFoundException | LinkageError failure) {
                reason = failure.toString();
            }
            VSSLogger.warn("[vss] hook unavailable: player-flight-wait -> " + name + "#" + site
                    + " (" + reason + "; flight skipping disabled)");
            return false;
        }
    }

    static boolean allowsFlight(ServerLevel level, ServerPlayer player) {
        var chunks = level.getChunkSource();
        if (!(chunks instanceof WaitHook) || !(chunks.chunkMap instanceof Hook hook) || !Lithium.READY) return false;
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
    private static long entries, restores, resumes, failures;
    private static final long RESCAN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long RESCAN_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long SINGLE_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    // A track can be replaced within the same sliding interval.
    private static final Map<UUID, ArrayDeque<RescanWait>> rescanWaits = new HashMap<>();
    private static long rescans, rescanNanos, rescanSuccesses;
    private static final int MAX_READERS = 16;
    private static final int MAX_REFUSED_READERS = 64;
    private static final HashSet<String> readers = new HashSet<>();
    private static final HashSet<String> refusedReaders = new HashSet<>();
    private static int fluidDetails;

    private record RescanWait(long endNanos, long waitedNanos) {
        boolean expired(long now) { return now - endNanos >= RESCAN_INTERVAL_NANOS; }

        long charge(long now) {
            return Math.min(waitedNanos, RESCAN_INTERVAL_NANOS - (now - endNanos));
        }
    }

    /** Collision lookup for a skipping player. A missing ticket is not evidence of empty terrain. */
    public static BlockGetter collisionChunk(ServerPlayer player, int x, int z) {
        var level = player.serverLevel();
        var chunks = level.getChunkSource();
        var loaded = chunks.getChunkNow(x, z);
        if (loaded != null) return loaded;
        if (!emptyColumn(player, level, x, z)) return level.getChunk(x, z);
        return chunks.hasChunk(x, z) ? EmptyBlockGetter.INSTANCE : null;
    }

    public static boolean missing(ServerPlayer player, BlockPos pos) {
        return player.serverLevel().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null;
    }

    public static boolean ridgeAir(ServerPlayer player, int x, int z) {
        if (!flying(player, true)) return false;
        var level = player.serverLevel();
        return emptyColumn(player, level, x, z) && level.getChunkSource().getChunkNow(x, z) == null;
    }

    private static boolean emptyColumn(ServerPlayer player, ServerLevel level, int x, int z) {
        return FlightRegions.near(player.getX(), player.getZ(), x, z)
                && level.getServer().isSameThread() && !Epitaph.inRoom()
                && ((FlightRegions.Owner) level).vss$flightRegions().status(x, z) == FlightRegions.Status.EMPTY;
    }

    public static boolean ridgeFeet(ServerPlayer player) {
        if (active.isEmpty()) return false;
        var pos = player.blockPosition();
        return ridgeAir(player, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static LevelChunk coldRead(ServerLevel level, int x, int z) {
        var regions = coldRegion(level, x, z, false);
        return regions == null ? null : regions.air(level);
    }

    public static boolean coldBiome(ServerLevel level, int x, int z) {
        return coldRegion(level, x, z, true) != null;
    }

    /** Keep completed biome data even when the visible chunk does not yet have a FULL ticket. */
    public static boolean coldBiome(ServerLevel level, int x, int z, net.minecraft.server.level.ChunkHolder visible) {
        return (visible == null || visible.getChunkIfPresentUnchecked(
                net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES) == null) && coldBiome(level, x, z);
    }

    private static FlightRegions coldRegion(ServerLevel level, int x, int z, boolean biome) {
        if (active.isEmpty()) return denied("INACTIVE");
        if (!level.getServer().isSameThread()) return denied("OFF_THREAD");
        if (Epitaph.inRoom()) return denied("EPITAPH");
        var regions = ((FlightRegions.Owner) level).vss$flightRegions();
        var tick = biome ? null : regions.current();
        ServerPlayer nearby = null;
        boolean playerChunk = false;
        boolean expand = false;
        if (tick != null) {
            nearby = tick.player;
            if (level != nearby.level() || !skipping(nearby)) return denied("NO_NEARBY_FLIGHT");
            var pos = nearby.chunkPosition();
            playerChunk = x == pos.x && z == pos.z;
            Track track = tracks.get(nearby.getUUID());
            if (Math.abs(x - pos.x) > 1 || Math.abs(z - pos.z) > 1) {
                if (track != null && VSSServerConfig.CONFIG.debugLogging) track.tickRange++;
                return denied("TICK_RANGE");
            }
            expand = track != null && track.player == nearby && track.scan != null
                    && tickHeight(nearby.getY(), tick.y, track.scan.top(), level.getMaxBuildHeight());
            // Outside the proof only the pre-existing, non-stream feet rule can still apply.
            if (!expand && !playerChunk) {
                if (track != null && VSSServerConfig.CONFIG.debugLogging) track.tickHeight++;
                return denied("TICK_HEIGHT");
            }
        } else for (var window : active.values()) {
            var player = window.player;
            if (level != window.level || !FlightRegions.near(player.getX(), player.getZ(), x, z)
                    || !flying(player, window.ridge)) continue;
            nearby = player;
            if (biome) break;
            var pos = player.chunkPosition();
            playerChunk = pos.x == x && pos.z == z;
            if (playerChunk) break;
        }
        if (nearby == null) return denied("NO_NEARBY_FLIGHT");
        if (level.getChunkSource().getChunkNow(x, z) != null) return denied("LOADED");
        var status = regions.status(x, z);
        if (status != FlightRegions.Status.EMPTY) return denied(status.name());
        if (FlightReads.previewing(level, x, z)) return denied("ROAD_PREVIEW");
        boolean debug = VSSServerConfig.CONFIG.debugLogging;
        var reader = biome ? FlightReads.biomeCaller(debug && readers.size() < MAX_READERS)
                : expand ? FlightReads.tickCaller(playerChunk) : FlightReads.caller(playerChunk);
        if (reader == null) return null;
        if (debug) {
            Track track = tracks.get(nearby.getUUID());
            if (track != null) {
                if (biome) track.biomeReads++;
                else track.cold++;
                if (tick != null) track.tickReads++;
            }
            if (readers.size() < MAX_READERS) {
                String name = reader.getClassName() + "#" + reader.getMethodName();
                if (readers.add(name)) VSSLogger.debug("Player flight cold reader=" + name);
            }
        }
        return regions;
    }

    static boolean tickHeight(double feet, int y, int top, int buildLimit) {
        return Math.abs(y - feet) <= 8 && (top == Track.ABOVE_WORLD ? y >= buildLimit : y > top);
    }

    private static FlightRegions denied(String reason) {
        if (VSSServerConfig.CONFIG.debugLogging) refused(null, null, reason);
        return null;
    }

    static StackWalker.StackFrame refused(StackWalker.StackFrame reader, StackWalker.StackFrame cause, String reason) {
        if (VSSServerConfig.CONFIG.debugLogging && refusedReaders.size() < MAX_REFUSED_READERS) {
            String name = reader == null ? "-" : reader.getClassName() + "#" + reader.getMethodName();
            String by = cause == null ? reason : reason + ":" + cause.getClassName() + "#" + cause.getMethodName();
            if (refusedReaders.add(name + " " + by))
                VSSLogger.debug("Player flight refused reader=" + name + " by=" + by + " above=" + FlightReads.context(reader));
        }
        return null;
    }

    // Only the entity making this movement read can authorize it. Null delegates to the real operation.
    public static BlockState movementAir(Entity entity, Level level, BlockPos pos) {
        if (!empty(entity, level, pos, false)) return null;
        return (level.isOutsideBuildHeight(pos) ? Blocks.VOID_AIR : Blocks.AIR).defaultBlockState();
    }

    public static FluidState collisionFluid(Level level, BlockPos pos, Entity entity) {
        return empty(entity, level, pos, true) ? Fluids.EMPTY.defaultFluidState() : level.getFluidState(pos);
    }

    public static BlockState frictionBlock(Level level, BlockPos pos, Entity entity) {
        BlockState air = movementAir(entity, level, pos);
        return air != null ? air : level.getBlockState(pos);
    }

    private static boolean empty(Entity entity, Level world, BlockPos pos, boolean fluid) {
        if (active.isEmpty() && (!fluid || !VSSServerConfig.CONFIG.debugLogging)) return false;
        if (!(entity instanceof ServerPlayer player) || player.level() != world
                || !(world instanceof ServerLevel level) || !level.getServer().isSameThread()) return false;
        if (active.isEmpty() || !(skipping(player) || flying(player, true)))
            return realRead(player, pos, fluid, "WINDOW");
        if (Math.abs(pos.getX() - player.getX()) > FlightRegions.HORIZONTAL_BLOCKS
                || Math.abs(pos.getZ() - player.getZ()) > FlightRegions.HORIZONTAL_BLOCKS)
            return realRead(player, pos, fluid, "POSITION");
        if (Epitaph.inRoom()) return realRead(player, pos, fluid, "EPITAPH");
        var status = FlightRegions.Status.EMPTY;
        if (!level.isOutsideBuildHeight(pos)) {
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            if (level.getChunkSource().getChunkNow(x, z) != null) return realRead(player, pos, fluid, "LOADED");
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
        return status == FlightRegions.Status.EMPTY || realRead(player, pos, fluid, status.name());
    }

    private static boolean realRead(ServerPlayer player, BlockPos pos, boolean fluid, String reason) {
        if (!fluid || !VSSServerConfig.CONFIG.debugLogging || fluidDetails >= MAX_REFUSED_READERS) return false;
        var id = player.getUUID();
        var track = tracks.get(id);
        if (track == null) return false;
        var window = active.get(id);
        var course = window == null ? null : window.course;
        if (course == null && track.interrupted == null && !track.wasSkipping) return false;
        if (reason.equals("WINDOW")) {
            reason = window == null ? "INACTIVE" : window.player != player || window.level != player.level() ? "WORLD"
                    : window.inTransit() ? "TRANSIT" : !airborne(player) ? "AIRBORNE"
                    : window.powered != powered(player) ? "POWER" : "NEAR";
        }
        int tick = player.serverLevel().getServer().getTickCount();
        if (track.fluidTick == tick && reason.equals(track.fluidReason)) return false;
        track.fluidTick = tick;
        track.fluidReason = reason;
        fluidDetails++;
        VSSLogger.debug("Player flight fluid tick=" + player.serverLevel().getServer().getTickCount()
                + " window=" + (window == null ? "NONE" : window.ridge ? "RIDGE" : "SKIP")
                + " offset=" + (course == null ? "-" : (player.getX() - course.x()) + ","
                + (player.getY() - course.bottom()) + "," + (player.getZ() - course.z()))
                + " cell=" + (pos.getX() - player.getX()) + "," + (pos.getZ() - player.getZ())
                + " refused=" + reason + " lost=" + track.interrupted);
        return false;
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

    private record Window(ServerPlayer player, ServerLevel level, Course course, boolean powered, boolean ridge) {
        boolean inTransit() {
            return level.getServer().isSameThread() && FlightTransit.blocksMove(player);
        }
    }

    // Async generation only reads the immutable window, never the live entity.
    public static boolean outside(UUID id, Level level) {
        if (active.isEmpty()) return false;
        Window window = active.get(id);
        return window != null && !window.ridge && window.level == level && !window.inTransit();
    }

    public static boolean skipping(ServerPlayer player) {
        return flying(player, false);
    }

    public static boolean suppressTickets(ServerPlayer player) {
        return skipping(player) || inCorridor(player);
    }

    public static boolean inCorridor(ServerPlayer player) {
        Track track = tracks.get(player.getUUID());
        return track != null && track.player == player && track.level == player.level() && track.corridor.active();
    }

    // NeoForge tests an inflated box for availability, but samples the deflated half-open box.
    public static boolean fluidColumns(ServerPlayer player, Level level) {
        var box = player.getBoundingBox().deflate(0.001);
        return contactChunks(player, level, Mth.floor(box.minX), Mth.floor(box.minZ),
                Mth.ceil(box.maxX) - 1, Mth.ceil(box.maxZ) - 1);
    }

    // Only the contact loop may proceed. Each read still needs its own air proof.
    public static boolean contactChunks(ServerPlayer player, Level level, int minX, int minZ, int maxX, int maxZ) {
        if (!(level instanceof ServerLevel server) || !server.getServer().isSameThread()
                || player.level() != level || !inCorridor(player)) return false;
        for (int x = minX >> 4; x <= maxX >> 4; x++) {
            for (int z = minZ >> 4; z <= maxZ >> 4; z++) {
                if (server.getChunkSource().getChunkNow(x, z) == null && !ridgeAir(player, x, z))
                    server.getChunk(x, z);
            }
        }
        return true;
    }

    // setPosRaw has moved the entity, but this position has not passed packet validation yet.
    public static void beforeRiderLoad(ServerPlayer player) {
        if (active.isEmpty()) return;
        var id = player.getUUID();
        var window = active.get(id);
        if (window == null || window.player != player || window.level != player.level()
                || !window.course.belowWindow(player.getY()) || !window.level.getServer().isSameThread()
                || window.inTransit() || !airborne(player)) return;
        var track = tracks.get(id);
        if (track != null && track.teleportOrigin == null)
            landing(id, window.level).beforeDrop(player, window.course, window.level.getServer().getTickCount());
    }

    static boolean ridge(ServerPlayer player) {
        return flying(player, true);
    }

    private static boolean flying(ServerPlayer player, boolean ridge) {
        if (active.isEmpty()) return false;
        Window window = active.get(player.getUUID());
        return window != null && window.ridge == ridge && window.player == player && window.level == player.level()
                && !window.inTransit() && airborne(player) && window.powered == powered(player)
                && window.course.near(player.getX(), player.getY(), player.getZ());
    }

    private static boolean powered(ServerPlayer player) {
        return player.isFallFlying() || player.getAbilities().flying;
    }

    static boolean airborne(ServerPlayer player) {
        return !player.noPhysics && !player.isPassenger() && !player.isSpectator() && player.isAlive() && !player.isRemoved()
                && !player.onGround() && !player.isSleeping() && !player.isSwimming()
                && !player.isInWater() && !player.isInLava();
    }

    enum Reason { WARMUP, MOTION, WAIT, UNKNOWN, STALE, AHEAD, LATERAL, COURSE, CLEARANCE, TRANSIT, SKIP, RIDGE }

    private static void publish(UUID id, Window next) {
        if (!next.ridge) tracks.get(id).corridor.stop(End.SKIP);
        Window old = active.put(id, next);
        if (old == null) {
            entries++;
            var landing = landings.get(id);
            if (landing != null && landing.following()) release(id);
        }
        // ChunkMap only re-evaluates skipPlayer on move, including transitions within a section.
        if (old == null || old.ridge != next.ridge) next.level.getChunkSource().move(next.player);
    }

    static long nanoTime() { return System.nanoTime(); }

    private static final class Track {
        private static final int ABOVE_WORLD = Integer.MIN_VALUE;
        private static final long RESUME_NANOS = 10_000_000_000L;
        final ServerPlayer player;
        final ServerLevel level;
        final PlayerRequestState session;
        final boolean powered;
        final FlightPolicy.Motion motion;
        final FlightRtf rtf;
        final FlightCorridor corridor;
        int stable, requested, turnSample, fanSample, fluidTick;
        String fluidReason;
        boolean triedBatch;
        int retryStep;
        Course teleportOrigin;
        int outsideMoves, blocks, fluids, visited, unconfirmed, cold, biomeReads;
        int tickReads, tickHeight, tickRange;
        Reason reason, interrupted;
        boolean wasSkipping;
        Course resume;
        long lostNanos, scanNanos, requestedNanos;
        Scan scan, turnScan;
        String turnRefused, left;
        CompletableFuture<Scan> pending;

        Track(ServerPlayer player, ServerLevel level, PlayerRequestState session, boolean powered) {
            this.player = player;
            this.level = level;
            this.session = session;
            this.powered = powered;
            this.motion = new FlightPolicy.Motion(player.getX(), player.getY(), player.getZ());
            this.corridor = new FlightCorridor(player, level);
            this.rtf = FlightRtf.of(level.getChunkSource().randomState());
        }

        boolean recovering(long nanos) {
            if (resume != null && (player.hurtTime > 0 || nanos - lostNanos >= RESUME_NANOS)) cancelRecovery();
            return resume != null;
        }

        void cancelRecovery() {
            resume = null;
            stable = 0;
            discard();
        }

        void retire() {
            corridor.restore(player.level() != level ? End.WORLD : End.MODE);
            discard();
        }

        void discard() {
            if (scan != null) scan.stop();
            scan = null;
            discardPending();
            turnScan = null;
            turnSample = 0;
        }

        void discardPending() {
            // A published first section can already have a running extension.
            if (pending != null && !pending.cancel(false) && !pending.isCompletedExceptionally())
                pending.getNow(null).stop();
            pending = null;
        }

        void lost(Reason cause, Course step) {
            Window window = active.get(player.getUUID());
            if (cause == Reason.CLEARANCE && scan != null) {
                Reason path = step.path(scan, level.getServer().getTickCount(), nanoTime() - scanNanos);
                if (path == Reason.COURSE || path == Reason.LATERAL) return;
            }
            // Held movement already accepts bursts. Only attribute an overrun to backlog
            // when this very batch exceeded the ordinary packet limit.
            if (window == null || !(cause == Reason.STALE || cause == Reason.UNKNOWN
                    || cause == Reason.CLEARANCE && scan != null && scan.top() != FlightPolicy.UNKNOWN && !step.overRidge(scan, rtf)
                    || cause == Reason.AHEAD && motion.burst())
                    || !step.sameFlight(window.course)) return;
            // Never resume on a scan that was in flight when the player lost the window.
            cancelRecovery();
            resume = window.course;
            lostNanos = nanoTime();
        }

        void record(long nanos, boolean acceptedMove) {
            Course before = motion.latest();
            Window window = active.get(player.getUUID());
            motion.record(player.getX(), player.getY(), player.getZ(), powered, window != null || recovering(nanos), nanos);
            Course step = motion.latest();
            if (corridor.active())
                corridor.follow(step, teleportOrigin != null ? End.TELEPORT : powered(player) != powered ? End.MODE
                        : motion.idleExpired(nanos) ? End.IDLE : null, nanos);
            if (window == null && (teleportOrigin != null || player.hurtTime > 0)) motion.restart();
            if (resume != null && (motion.rejected() || !step.sameFlight(resume))) cancelRecovery();
            if (step == before) return;
            if (window == null) {
                var landing = landings.get(player.getUUID());
                if (landing != null && landing.following()) {
                    if (!landing.canFollow(player)) release(player.getUUID());
                    else if (acceptedMove || !landing.paused())
                        landing.follow(player, step, level.getServer().getTickCount(), VSSServerConfig.CONFIG.debugLogging);
                }
                return;
            }
            if (window != null && step.eligible() && !above() && step.tick() - fanSample >= FlightPolicy.REFRESH) {
                double angle = Math.atan2(before.dx() * step.dz() - before.dz() * step.dx(),
                        before.dx() * step.dx() + before.dz() * step.dz());
                if (Math.abs(angle) >= Math.toRadians(0.5) && step.follows(before)) {
                    FlightTerrain.anticipate(level, step, angle);
                    fanSample = step.tick();
                }
            }
            // Both packet moves and tick-only equipment must prove the new heading
            // before we let Motion accept a segment it rejected for direction.
            if (window != null && motion.rejection() == FlightPolicy.Motion.Rejection.DIRECTION
                    && (powered || step.unpoweredRejection(before) == FlightPolicy.Motion.Rejection.NONE)
                    && rescan(step, level.getServer().getTickCount(), Reason.COURSE, pending) == Reason.RIDGE)
                motion.acceptTurn();
            if (window != null && VSSServerConfig.CONFIG.debugLogging && !window.course.near(step.x(), step.bottom(), step.z()))
                outsideMoves++;
        }

        // Validate each accepted segment against the existing course before renewing it.
        void moved() {
            Course before = motion.latest();
            long nanos = nanoTime();
            record(nanos, true);
            Course step = motion.latest();
            UUID id = player.getUUID();
            if (step == before) return;
            if (!active.containsKey(id)) {
                int required = FlightPolicy.playerWarmup(powered);
                boolean batch = motion.warmed(required);
                if (batch || (!motion.burst() && motion.continuousBatch() && !motion.rejected()
                        && (stable >= required || resume != null)
                        && (scan != null || pending != null && pending.isDone())))
                    enterBatch(step, batch, nanos);
                return;
            }
            int now = level.getServer().getTickCount();
            Reason result = motion.rejected() ? Reason.MOTION : check(step, now, true, false, nanos);
            route(step, result, nanos);
            if (result == Reason.SKIP || result == Reason.RIDGE) {
                if (!corridor.blocked() && !corridor.active() && (step.descending() || motion.braking()) && step.speed() <= 16)
                    landing(id, level).approach(step, now);
                publish(id, new Window(player, level, step, powered, result == Reason.RIDGE));
            } else {
                // A later packet in the same tick may already have reopened the window.
                if (VSSServerConfig.CONFIG.debugLogging && left == null) left = exitReason(result);
                interrupted = result;
                lost(result, step);
                motion.restart();
                restore(id);
            }
        }

        String exitReason(Reason cause) {
            if (cause != Reason.MOTION) return cause.name();
            var rejection = motion.rejection();
            return rejection == FlightPolicy.Motion.Rejection.NONE ? "AIRBORNE_OR_WORLD" : rejection.name();
        }

        boolean above() {
            return FlightPolicy.aboveBuildHeight(player.getBoundingBox().minY, level.getMaxBuildHeight());
        }

        void route(Course step, Reason result, long nanos) {
            if (result != Reason.RIDGE && result != Reason.CLEARANCE) {
                if (corridor.active() && result != Reason.SKIP) corridor.stop(End.SCAN);
                return;
            }
            Window old = active.get(player.getUUID());
            if (old == null || corridor.active() || corridor.blocked() || !step.low(scan) || turnSample != 0
                    || teleportOrigin != null || !corridor.straight(step, old.course)
                    || step.path(scan, level.getServer().getTickCount(), nanos - scanNanos) != Reason.SKIP
                    || !clearLoaded(step)) return;
            release(player.getUUID());
            corridor.start(step, nanos);
        }

        // This position already passed handleMovePlayer. No credit for a packet rejected by vanilla.
        void enterBatch(Course step, boolean batch, long nanos) {
            var config = VSSServerConfig.CONFIG;
            if (!config.playerFlightSkip || !TerrainHintService.enabled(config) || !config.enableMissingTerrainHints
                    || !config.enableChunkGeneration || !session.supportsPredictiveWorldgen()
                    || !airborne(player) || powered(player) != powered || player.hurtTime > 0 || teleportOrigin != null
                    || !allowsFlight(level, player) || !clearLoaded(step)) return;
            int now = level.getServer().getTickCount();
            // A completed line is still checked at this position, never at its submission point.
            if (pending != null && pending.isCompletedExceptionally()) discardPending();
            boolean ready = (scan != null || pending != null && pending.isDone())
                    && check(step.atTick(now), now, false, false, nanos) == Reason.SKIP;
            if (!ready) {
                if (!batch) return;
                if (triedBatch) {
                    if (step.tick() >= retryStep && pending == null) {
                        retryStep = step.tick() + FlightPath.ROW_STEPS;
                        request(step, now, nanos);
                    }
                    return;
                }
                triedBatch = true;
                retryStep = step.tick() + FlightPath.ROW_STEPS;
                discard();
                if (rescan(step, now, Reason.WAIT, null) != Reason.SKIP) {
                    discard();
                    return;
                }
            }
            motion.acceptTurn();
            stable = FlightPolicy.playerWarmup(powered);
            resume = null;
            interrupted = null;
            publish(player.getUUID(), new Window(player, level, step, powered, false));
        }

        boolean missingAhead(Course last) {
            var chunks = level.getChunkSource();
            var box = player.getBoundingBox();
            double halfX = box.getXsize() / 2, halfZ = box.getZsize() / 2;
            for (int i = 0; i < FlightPolicy.HORIZON; i++) {
                double x = last.x() + i * last.dx(), z = last.z() + i * last.dz();
                int minX = (int)Math.floor(x + Math.min(0, last.dx()) - halfX) >> 4;
                int minZ = (int)Math.floor(z + Math.min(0, last.dz()) - halfZ) >> 4;
                int maxX = ((int)Math.ceil(x + Math.max(0, last.dx()) + halfX) - 1) >> 4;
                int maxZ = ((int)Math.ceil(z + Math.max(0, last.dz()) + halfZ) - 1) >> 4;
                for (int cx = minX; cx <= maxX; cx++) for (int cz = minZ; cz <= maxZ; cz++)
                    if (chunks.getChunkNow(cx, cz) == null) return true;
            }
            return false;
        }

        Reason check(Course last, int now, boolean holding, boolean tick, long nanos) {
            var previous = pending;
            Reason result = evaluate(last, now, holding, tick, nanos);
            if (holding && (!tick || motion.idleTicks() == 0)
                    && (result == Reason.STALE || result == Reason.AHEAD || result == Reason.UNKNOWN
                    || result == Reason.COURSE || result == Reason.LATERAL))
                result = rescan(last, now, result, previous);
            // Count accepted positions since the turn, not earlier packets in this batch.
            if (result == Reason.SKIP && turnSample != 0) {
                if (scan == turnScan || motion.latest().tick() - turnSample < FlightPolicy.playerWarmup(powered))
                    return Reason.RIDGE;
                turnScan = null;
                turnSample = 0;
            }
            return result;
        }

        Reason refused(boolean turn, String cause, Reason result) {
            if (turn) turnRefused = cause;
            return result;
        }

        Reason rescan(Course last, int now, Reason result, CompletableFuture<Scan> previous) {
            boolean turn = result == Reason.COURSE || result == Reason.LATERAL;
            if (turn) {
                corridor.restore(End.TURN);
                rtf.stopDirection();
            }
            if (result != Reason.WAIT && !(skipping(player) || ridge(player))) return refused(turn, "WINDOW", result);
            if (turn) {
                if (last.dy() < 0) return refused(true, "DESCENT", result);
                if (!last.turnSpeed(active.get(player.getUUID()).course)) return refused(true, "SPEED", result);
                if (player.hurtTime > 0) return refused(true, "HURT", result);
                if (teleportOrigin != null) return refused(true, "TELEPORT", result);
            }
            if (result != Reason.WAIT && !clearLoaded(last)) return refused(turn, "OBSTACLE", Reason.CLEARANCE);
            if (above()) {
                skyScan(last.atTick(now));
                scanNanos = nanoTime();
                if (!turn) return Reason.SKIP;
                turnScan = scan;
                turnSample = motion.latest().tick();
                return Reason.RIDGE;
            }

            long start = nanoTime();
            rescanWaits.values().removeIf(history -> history.isEmpty() || history.getLast().expired(start));
            var waits = rescanWaits.computeIfAbsent(player.getUUID(), id -> new ArrayDeque<>());
            while (!waits.isEmpty() && waits.getFirst().expired(start)) waits.removeFirst();
            long remaining = RESCAN_WAIT_NANOS;
            for (var wait : waits) remaining -= wait.charge(start);
            boolean wait = missingAhead(last);
            long limit = wait ? Math.min(SINGLE_WAIT_NANOS, remaining) : 0;
            long deadline = start + limit;
            boolean success = false;
            rescans++;
            try {
                // A regular refresh submitted by this very check already starts at the current position.
                if (pending != null && (turn || pending == previous || limit > 0)) discardPending();
                if (pending == null && !request(last, now, start, turn, limit > 0 ? deadline : 0))
                    return refused(turn, "QUEUE", result);
                long left = deadline - nanoTime();
                if (!pending.isDone() && left <= 0)
                    return refused(turn, wait ? "BUDGET" : "NOT_READY", result);
                Scan fresh = pending.get(Math.max(0, left), TimeUnit.NANOSECONDS);
                if (fresh.top() == FlightPolicy.UNKNOWN) return refused(turn, "UNKNOWN", result);
                if (scan != null) scan.stop();
                scan = fresh;
                pending = null;
                scanNanos = requestedNanos;
                if (!last.overRidge(scan, rtf)) return turn ? refused(true, "CLEARANCE", result) : Reason.CLEARANCE;
                Reason path = last.path(scan, now, nanoTime() - scanNanos);
                success = path == Reason.SKIP;
                if (success) rescanSuccesses++;
                if (success && turn) {
                    turnScan = fresh;
                    turnSample = motion.latest().tick();
                    return Reason.RIDGE;
                }
                if (!success && turn) return refused(true, path.name(), path);
                return success && !last.highEnough(scan) ? Reason.RIDGE : path;
            } catch (TimeoutException | CancellationException unavailable) {
                return refused(turn, unavailable instanceof TimeoutException ? "TIMEOUT" : "CANCELLED", result);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return refused(turn, "INTERRUPTED", result);
            } catch (ExecutionException failed) {
                if (failures++ == 0) VSSLogger.warn("Restoring player chunk loading after flight rescan failure: " + failed.getCause());
                return refused(turn, "FAILED", result);
            } finally {
                long end = nanoTime();
                rescanNanos += end - start;
                if (limit > 0 && end > start) waits.addLast(new RescanWait(end, end - start));
                discardPending();
            }
        }

        boolean clearLoaded(Course last) {
            var box = player.getBoundingBox();
            var hull = new FlightPolicy.Hull(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            if (box.getXsize() > 4 || box.getZsize() > 4 || box.getYsize() > 6) return false;
            return FlightTerrain.clearLoaded(level, hull, last);
        }

        void skyScan(Course origin) {
            if (scan != null) scan.stop();
            scan = new Scan(origin, ABOVE_WORLD);
            FlightTerrain.prefetch(level, origin);
        }

        Reason evaluate(Course last, int now, boolean holding, boolean tick, long nanos) {
            boolean sky = above();
            if (sky) {
                discardPending();
                if (!holding || scan == null) {
                    skyScan(last.atTick(now));
                    scanNanos = nanos;
                } else if (scan.top() != ABOVE_WORLD) skyScan(scan.origin());
            } else {
                if (scan != null && scan.top() == ABOVE_WORLD) scan = null;
                if (scan != null) scan = scan.at(last);
                if (pending != null && pending.isDone()) {
                    Scan next = pending.getNow(null).at(last);
                    pending = null;
                    // An inconclusive refresh cannot extend the lifetime or reach of the last good scan.
                    if (next.top() == FlightPolicy.UNKNOWN && holding && scan != null) {
                        next.stop();
                        if (scan.top() != FlightPolicy.UNKNOWN && !last.overRidge(scan, rtf)) return Reason.CLEARANCE;
                        Reason prior = last.path(scan, now, nanos - scanNanos);
                        if (prior == Reason.COURSE || prior == Reason.LATERAL) return prior;
                        if (prior != Reason.SKIP) return Reason.UNKNOWN;
                    } else {
                        if (scan != null) scan.stop();
                        scan = next;
                        scanNanos = requestedNanos;
                    }
                }
                if (tick && pending == null && (scan == null || now - requested >= FlightPolicy.REFRESH
                        && (scan.line() == null || scan.line().refresh(last)))
                        && !request(last, now, nanos) && (scan == null || scan.line() == null)) return Reason.WAIT;
            }
            if (scan == null) return Reason.WAIT;
            if (scan.line() != null && scan.top() == FlightPolicy.UNKNOWN)
                return last.path(scan, now, nanos - scanNanos);
            if (scan.top() == FlightPolicy.UNKNOWN) return Reason.UNKNOWN;
            if (!(holding ? last.overRidge(scan, rtf) : last.highEnough(scan))) return Reason.CLEARANCE;
            if (holding || resume != null || scan.line() != null) {
                Reason path = last.path(scan, now, holding ? nanos - scanNanos : Long.MAX_VALUE);
                if (path != Reason.SKIP) return path;
            } else if (!last.clear(scan)) {
                Reason path = last.path(scan, now, Long.MAX_VALUE);
                return path == Reason.SKIP ? Reason.COURSE : path;
            }
            if (holding && pending == null && scan.line() == null && (last.halfway(scan)
                    || sky && now - scan.origin().tick() >= FlightPolicy.REFRESH)) {
                if (sky) {
                    skyScan(last.atTick(now));
                    scanNanos = nanos;
                } else if (!request(last, now, nanos)) requested = scan.origin().tick();
            }
            return last.highEnough(scan) ? Reason.SKIP : Reason.RIDGE;
        }

        boolean request(Course last, int now, long nanos) {
            return request(last, now, nanos, false, 0);
        }

        boolean request(Course last, int now, long nanos, boolean turn, long deadline) {
            // Movement segments are numbered per packet, but scan age uses server ticks.
            requested = now;
            requestedNanos = nanos;
            Course at = last.atTick(now);
            pending = !turn && rtf != FlightRtf.NONE ? FlightTerrain.predict(level, at, false, deadline, rtf)
                    : deadline != 0 ? FlightTerrain.predict(level, at, turn, deadline)
                    : turn ? FlightTerrain.predict(level, at, true) : FlightTerrain.predict(level, at);
            return pending != null;
        }

        Window advance(int now) {
            // Some equipment moves the player directly on the server.
            long nanos = nanoTime();
            record(nanos, false);
            boolean holding = active.containsKey(player.getUUID());
            boolean restartWarmup = motion.interruptedBurst();
            Course last = motion.finish(now, holding || resume != null, nanos,
                    holding && teleportOrigin == null && player.hurtTime == 0);
            if (!holding && motion.burst() && (player.hurtTime > 0 || teleportOrigin != null || triedBatch)) last = null;
            triedBatch = false;
            if (last == null || interrupted != null) {
                if (last == null && resume != null) cancelRecovery();
                reason = interrupted == null ? Reason.MOTION : interrupted;
                interrupted = null;
                stable = 0;
                discard();
                return null;
            }
            int required = FlightPolicy.playerWarmup(powered);
            if (!holding && stable == 0 && motion.samples() > 0 && above()) FlightTerrain.prefetch(level, last);
            stable = Math.min(required, (restartWarmup ? 0 : stable) + motion.samples());
            // A held flight already checks each movement packet. Warmup gates entry only.
            if (!holding && ((resume == null && stable < required) || motion.samples() == 0)) {
                reason = Reason.WARMUP;
                return null;
            }
            reason = check(last, now, holding, true, nanos);
            if (holding) route(last, reason, nanos);
            if (reason != Reason.SKIP && reason != Reason.RIDGE) {
                if (holding) {
                    lost(reason, last);
                    if (resume == null) stable = 0;
                } else if (resume != null && (reason == Reason.LATERAL || reason == Reason.COURSE))
                    cancelRecovery();
                return null;
            }
            if (!clearLoaded(last)) {
                corridor.restore(End.COLLISION);
                reason = Reason.CLEARANCE;
                if (resume != null) cancelRecovery();
                return null;
            }
            Course ridgeStart = reason == Reason.SKIP && scan.line() != null && !corridor.active()
                    && corridor.straight(last, scan.origin())
                    ? scan.line().upcomingRidge(last) : null;
            if (ridgeStart != null)
                landing(player.getUUID(), level).corridor(player, ridgeStart, FlightPolicy.HORIZON, now);
            else if (!corridor.active() && !corridor.blocked() && (last.descending() || last.low(scan) || motion.braking()))
                landing(player.getUUID(), level).approach(last, now);
            else release(player.getUUID());
            if (resume != null) {
                resume = null;
                stable = required;
                resumes++;
            }
            return new Window(player, level, last, powered, reason == Reason.RIDGE);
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

    public static void blocked(ServerPlayer player) {
        Track track = tracks.get(player.getUUID());
        if (track != null && track.player == player) track.corridor.restore(End.COLLISION);
    }

    // A short teleport along the same heading can look just like another accepted step.
    public static void teleported(ServerPlayer player) {
        release(player.getUUID());
        Track track = tracks.get(player.getUUID());
        if (track != null && track.player == player) {
            track.corridor.restore(End.TELEPORT);
            if (track.resume != null) track.cancelRecovery();
            track.teleportOrigin = track.motion.latest();
            track.motion.restart();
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
                    && (landing.following() ? landing.maintain(player, server.getTickCount()) : active.containsKey(id))) return false;
            landing.release();
            return true;
        });
        if (!config.playerFlightSkip || !TerrainHintService.enabled(config) || !config.enableMissingTerrainHints
                || !config.enableChunkGeneration || registry.isEmpty()) {
            reset();
            return;
        }
        tracks.entrySet().removeIf(e -> {
            if (players.getPlayer(e.getKey()) == e.getValue().player) return false;
            e.getValue().retire();
            active.remove(e.getKey());
            return true;
        });
        for (var player : players.getPlayers()) {
            UUID id = player.getUUID();
            Level world = player.level();
            Track track = tracks.get(id);
            if (!airborne(player) || !(world instanceof ServerLevel level)
                    || level.dimension() != Level.OVERWORLD || level.dimensionType().hasCeiling()) {
                if (track != null) track.retire();
                tracks.remove(id);
                debug(player, Reason.MOTION, track);
                restore(id);
                continue;
            }
            PlayerRequestState session = registry.get(id);
            if (session == null || !session.supportsPredictiveWorldgen()
                    || FlightTransit.blocksMove(player) || !allowsFlight(level, player)) {
                if (track != null) track.corridor.restore(End.TRANSIT);
                debug(player, Reason.TRANSIT, track);
                forget(id);
                continue;
            }
            boolean powered = powered(player);
            if (track == null || track.level != level || track.session != session || track.powered != powered) {
                Track old = track;
                if (track != null) track.retire();
                restore(id, false);
                track = new Track(player, level, session, powered);
                if (old != null) track.corridor.inheritEnd(old.corridor);
                tracks.put(id, track);
            }
            Window next;
            try {
                next = track.advance(server.getTickCount());
            } catch (RuntimeException | LinkageError failure) {
                if (failures++ == 0) VSSLogger.warn("Restoring player chunk loading after flight scan failure: " + failure);
                debug(player, Reason.UNKNOWN, track);
                track.retire();
                tracks.remove(id);
                restore(id);
                continue;
            }
            if (next == null) restore(id);
            else publish(id, next);
            debug(player, track.reason, track);
            // Keep the veto until restore has also declined the post-teleport route.
            if (track.teleportOrigin != null && track.motion.latest() != track.teleportOrigin) track.teleportOrigin = null;
        }
    }

    private static void debug(ServerPlayer player, Reason reason, Track track) {
        if (!VSSServerConfig.CONFIG.debugLogging) return;
        boolean holding = reason == Reason.SKIP || reason == Reason.RIDGE;
        String left = track == null ? null : track.left;
        if (track != null && left == null && !holding && (track.wasSkipping || active.containsKey(player.getUUID())))
            left = track.exitReason(reason);
        String details = "";
        if (track != null && reason == Reason.MOTION) {
            var motion = track.motion;
            details = " idleTicks=" + motion.idleTicks() + " idleMillis=" + motion.idleMillis(System.nanoTime())
                    + " rejected=" + track.exitReason(reason);
        }
        var landing = landings.get(player.getUUID());
        if (landing != null && landing.following()) details += landing.progress();
        VSSLogger.debug("Player flight tick=" + player.serverLevel().getServer().getTickCount()
                + " player=" + player.getId() + " reason=" + reason
                + " outsideMoves=" + (track == null ? 0 : track.outsideMoves)
                + " skipBlocks=" + (track == null ? 0 : track.blocks)
                + " skipFluids=" + (track == null ? 0 : track.fluids)
                + " coldReads=" + (track == null ? 0 : track.cold)
                + " biomeReads=" + (track == null ? 0 : track.biomeReads)
                + " tickReads=" + (track == null ? 0 : track.tickReads)
                + " tickHeight=" + (track == null ? 0 : track.tickHeight)
                + " tickRange=" + (track == null ? 0 : track.tickRange)
                + " visited=" + (track == null ? 0 : track.visited)
                + " unconfirmed=" + (track == null ? 0 : track.unconfirmed) + " resumes=" + resumes
                + " rescans=" + rescans + " rescanMillis=" + TimeUnit.NANOSECONDS.toMillis(rescanNanos)
                + " rescanSuccesses=" + rescanSuccesses + details
                + " left=" + (left == null ? "NONE" : left)
                + (track != null && track.turnRefused != null ? " turnRefused=" + track.turnRefused : "")
                + (track != null ? track.corridor.debug() : ""));
        if (track != null) {
            track.turnRefused = null;
            track.left = null;
            track.wasSkipping = holding;
            track.outsideMoves = track.blocks = track.fluids = track.visited = track.unconfirmed = track.cold = track.biomeReads = 0;
            track.tickReads = track.tickHeight = track.tickRange = 0;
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
        Track track = tracks.get(id);
        if (track != null) track.rtf.stopDirection();
        restores++;
        if (old.player.level() == old.level && !old.player.isRemoved()
                && old.level.getServer().getPlayerList().getPlayer(id) == old.player
                && allowsFlight(old.level, old.player)) {
            // Queue the route before move() restores the ordinary player tickets or any later
            // reader waits for the first chunk. Only accepted server positions can extend it.
            if (recover && track != null && !track.corridor.active() && !track.corridor.blocked()
                    && track.player == old.player && track.teleportOrigin == null
                    && !old.inTransit() && airborne(old.player)) {
                var path = landing(id, old.level);
                int now = old.level.getServer().getTickCount();
                path.follow(old.player, track.motion.latest(), now, VSSServerConfig.CONFIG.debugLogging);
                if (VSSServerConfig.CONFIG.debugLogging)
                    VSSLogger.debug("Player flight exit tick=" + now + " player=" + old.player.getId() + path.counts());
            } else release(id);
            old.level.getChunkSource().move(old.player);
        }
    }

    static void forget(UUID id) {
        Track track = tracks.get(id);
        if (track != null) track.retire();
        tracks.remove(id);
        release(id);
        restore(id, false);
    }

    public static void loggedOut(UUID id) {
        rescanWaits.remove(id);
    }

    static void reset() {
        tracks.values().forEach(Track::retire);
        if (!active.isEmpty()) for (UUID id : java.util.List.copyOf(active.keySet())) restore(id, false);
        landings.values().forEach(FlightPlatform.Landing::release);
        landings.clear();
        tracks.clear();
        rescanWaits.clear();
        readers.clear();
        refusedReaders.clear();
        fluidDetails = 0;
    }

    static String diagnostics() {
        return " playerFlight=" + active.size() + " playerFlightEntries=" + entries
                + " playerFlightRestores=" + restores + " playerFlightResumes=" + resumes + " playerFlightFailures=" + failures;
    }
}
