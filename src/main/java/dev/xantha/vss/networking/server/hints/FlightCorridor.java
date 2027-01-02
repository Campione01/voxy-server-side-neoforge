package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.TimeUnit;

/** Owns FULL tickets only. Never used to authorize an empty read or collision. */
final class FlightCorridor {
    // Cover the cold start even when a single row takes longer than a second.
    private static final int LEAD_TICKS = 60;
    private static final long MAX_DURATION_NANOS = TimeUnit.SECONDS.toNanos(60);
    private final ServerPlayer player;
    private final ServerLevel level;
    private final boolean gliding;
    private final FlightPlatform.Landing tickets;
    private Course previous, fastest;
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
        previous = fastest = step;
        started = nanos;
        queue(step);
    }

    void queue(Course step) {
        tickets.corridor(player, step, LEAD_TICKS, level.getServer().getTickCount());
    }

    void follow(Course step, boolean interrupted, long nanos) {
        if (interrupted || nanos - started >= MAX_DURATION_NANOS || !straight(step, previous) || !step.turnSpeed(fastest)) {
            restore();
        } else {
            previous = step;
            if (step.speed() > fastest.speed()) fastest = step;
            queue(step);
        }
    }

    void restore() {
        if (!active()) return;
        stop(true);
        if (player.level() == level && !player.isRemoved() && level.getServer().getPlayerList().getPlayer(player.getUUID()) == player)
            level.getChunkSource().move(player);
    }

    void stop(boolean block) {
        if (active()) tickets.release();
        previous = fastest = null;
        blocked = block;
    }
}
