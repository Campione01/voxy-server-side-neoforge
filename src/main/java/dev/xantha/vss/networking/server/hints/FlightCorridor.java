package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.config.VSSServerConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.TimeUnit;

/** Owns FULL tickets only. Never used to authorize an empty read or collision. */
final class FlightCorridor {
    // Cover the cold start even when a single row takes longer than a second.
    private static final int LEAD_TICKS = 60;
    private static final double TURN_LIMIT_DEGREES = 45;
    private static final long MAX_DURATION_NANOS = TimeUnit.SECONDS.toNanos(60);
    private final ServerPlayer player;
    private final ServerLevel level;
    private final boolean gliding;
    private final FlightPlatform.Landing tickets;
    private Course initial, previous, fastest;
    enum End { TURN, SPEED, HURT, COLLISION, TELEPORT, MODE, IDLE, TIMEOUT, SKIP, TRANSIT, WORLD, SCAN }
    private End ended;
    private long started;
    private boolean blocked;

    FlightCorridor(ServerPlayer player, ServerLevel level) {
        this.player = player;
        this.level = level;
        gliding = player.isFallFlying();
        tickets = new FlightPlatform.Landing(level, player.getUUID());
    }

    boolean active() { return previous != null; }
    boolean blocked() { return blocked; }

    boolean straight(Course step, Course prior) {
        return player.level() == level && PlayerFlight.airborne(player) && player.hurtTime == 0
                && !player.horizontalCollision && !player.verticalCollision && player.isFallFlying() == gliding
                && step.eligible() && step.follows(prior);
    }

    void start(Course step, long nanos) {
        initial = previous = fastest = step;
        started = nanos;
        queue(step);
    }

    void queue(Course step) {
        tickets.corridor(player, step, LEAD_TICKS, level.getServer().getTickCount());
    }

    void follow(Course step, End interrupted, long nanos) {
        End end = interrupted != null ? interrupted : endReason(step, nanos);
        if (end != null) {
            restore(end);
            return;
        }
        previous = step;
        if (step.speed() > fastest.speed()) fastest = step;
        queue(step);
    }

    private End endReason(Course step, long nanos) {
        if (player.hurtTime > 0) return End.HURT;
        if (player.horizontalCollision || player.verticalCollision) return End.COLLISION;
        if (player.level() != level || !PlayerFlight.airborne(player) || player.isFallFlying() != gliding) return End.MODE;
        if (nanos - started >= MAX_DURATION_NANOS) return End.TIMEOUT;
        if (!step.turnSpeed(fastest)) return End.SPEED;
        double cross = initial.dx() * step.dz() - initial.dz() * step.dx();
        double dot = initial.dx() * step.dx() + initial.dz() * step.dz();
        // Subtracting successive world positions can put an exact boundary turn just below the limit.
        if (Math.toDegrees(Math.atan2(Math.abs(cross), dot)) + 1.0e-6 >= TURN_LIMIT_DEGREES) return End.TURN;
        return step.follows(previous) ? null : End.TURN;
    }

    void restore(End reason) {
        if (!active()) return;
        stop(reason);
        if (player.level() == level && !player.isRemoved() && level.getServer().getPlayerList().getPlayer(player.getUUID()) == player)
            level.getChunkSource().move(player);
    }

    void stop(End reason) {
        if (active()) {
            tickets.release();
            if (VSSServerConfig.CONFIG.debugLogging) ended = reason;
        }
        initial = previous = fastest = null;
        blocked = reason != End.SKIP;
    }

    void inheritEnd(FlightCorridor old) { ended = old.ended; }

    String debug() {
        String state = active() ? " corridor=" + tickets.heldCount() : blocked ? " corridor=BLOCKED" : "";
        if (ended == null) return state;
        String result = state + " corridorEnd=" + ended;
        ended = null;
        return result;
    }
}
