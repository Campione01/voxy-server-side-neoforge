package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.PlayerFlight.Reason;
import net.minecraft.world.level.ChunkPos;

/** All speeds are measured from server positions, in blocks per game tick. */
final class FlightPolicy {
    static final int UNKNOWN = Integer.MAX_VALUE;
    static final int REFRESH = 5, MAX_AGE = 9, STABLE = 6;
    static final long NANOS_PER_TICK = 50_000_000L;
    private static final int ABOVE_CEILING_MARGIN_BLOCKS = 16;
    private static final double PLAYER_MIN_BLOCKS_PER_TICK = 1.5;
    private static final double UNPOWERED_MIN_BLOCKS_PER_TICK = 2.4;
    record Hull(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        // Union of the present hull, rider position and translated hull one tick ahead.
        // Include the physics edge even when it straddles a negative chunk boundary.
        Footprint swept(Course course) {
            return new Footprint(chunk(Math.min(minX, course.x) + Math.min(0, course.dx) - 2),
                    chunk(Math.min(minZ, course.z) + Math.min(0, course.dz) - 2),
                    chunk(Math.max(maxX, course.x) + Math.max(0, course.dx) + 2),
                    chunk(Math.max(maxZ, course.z) + Math.max(0, course.dz) + 2));
        }

        // Sable only protects an occupied ship on handoff when a player's center
        // intersects the expanded hull. Leave room for the next physics step.
        boolean carries(double x, double y, double z) {
            return x >= minX - 0.75 && x <= maxX + 0.75 && y >= minY - 0.75
                    && y <= maxY + 0.75 && z >= minZ - 0.75 && z <= maxZ + 0.75;
        }

        // During integrated physics the seat may already have advanced while the
        // cached world bounds still describe the previous step. Match either pose,
        // but never infer a displacement outside the supported flight envelope.
        Hull align(double x, double y, double z, double dx, double dz) {
            if (carries(x, y, z) || Math.hypot(dx, dz) > 16 || !carries(x - dx, y, z - dz)) return this;
            return new Hull(minX + dx, minY, minZ + dz, maxX + dx, maxY, maxZ + dz);
        }

        int radius(double x, double y, double z) {
            if (!(minX <= maxX && minY <= maxY && minZ <= maxZ
                    && minX - 4 <= x && x <= maxX + 4 && minY - 4 <= y && y <= maxY + 4
                    && minZ - 4 <= z && z <= maxZ + 4 && maxY - minY <= 96)) return -1;
            double extent = Math.max(Math.max(x - minX, maxX - x), Math.max(z - minZ, maxZ - z));
            return extent <= 47 ? (int)Math.ceil((extent + 1) / 16) : -1;
        }
    }

    private static int chunk(double coordinate) { return (int)Math.floor(coordinate) >> 4; }
    record Footprint(int minX, int minZ, int maxX, int maxZ) {}

    // Equipment which does not set a flight flag needs sustained level motion, well beyond a jump.
    static int playerWarmup(boolean powered) { return powered ? STABLE : 16; }

    static boolean aboveBuildHeight(double minY, int ceiling) {
        return minY > ceiling + ABOVE_CEILING_MARGIN_BLOCKS;
    }

    // A zero radius represents an unmounted player. A vehicle always has positive radius.
    record Course(int tick, double x, double bottom, double z, double dx, double dy, double dz, int radius) {
        double speed() { return Math.hypot(dx, dz); }

        Course atTick(int now) { return new Course(now, x, bottom, z, dx, dy, dz, radius); }

        boolean halfway(Scan scan) {
            Course start = scan.origin;
            return (x - start.x) * start.dx + (z - start.z) * start.dz
                    >= HORIZON * 0.5 * (start.dx * start.dx + start.dz * start.dz);
        }

        boolean eligible() {
            return radius >= 0 && radius <= 3 && speed() >= (radius == 0 ? PLAYER_MIN_BLOCKS_PER_TICK : 4.8) && speed() <= 16
                    && Math.abs(dy) <= 1.5 && Double.isFinite(bottom);
        }

        private static final int POSITION_Y_MARGIN_BLOCKS = 5;

        boolean belowWindow(double y) { return bottom - y > POSITION_Y_MARGIN_BLOCKS; }

        boolean near(double px, double py, double pz) {
            // During doTick vanilla simulates gravity before returning to the accepted
            // position. Its transient fall can approach four blocks even in level flight
            // driven by equipment. Keep this tolerance inside the eight-block scan pad.
            // Actual descent is checked separately on every accepted motion segment.
            return Math.abs(px - x) <= 18 && Math.abs(pz - z) <= 18 && Math.abs(py - bottom) <= POSITION_Y_MARGIN_BLOCKS;
        }

        boolean steadyPlayer(Course old, boolean powered) {
            return steadyPlayer(old, powered, false);
        }

        boolean steadyPlayer(Course old, boolean powered, boolean holding) {
            return playerRejection(old, powered, holding) == Motion.Rejection.NONE;
        }

        private Motion.Rejection playerRejection(Course old, boolean powered, boolean holding) {
            if (radius != 0 || old == null || old.radius != 0 || tick - old.tick != 1)
                return Motion.Rejection.DISCONTINUOUS;
            if (!(dy >= -0.5 && dy <= 1) || !Double.isFinite(bottom)) return Motion.Rejection.VERTICAL;
            if (!eligible()) return Motion.Rejection.SPEED;
            var rejection = followRejection(old, holding);
            if (rejection != Motion.Rejection.NONE || powered) return rejection;
            return unpoweredRejection(old);
        }

        // A change of direction alone must not mask knockback or a short ballistic arc.
        Motion.Rejection unpoweredRejection(Course old) {
            if (!(speed() >= UNPOWERED_MIN_BLOCKS_PER_TICK)) return Motion.Rejection.SPEED;
            return Math.abs(dy) <= 0.25 && Math.abs(dy - old.dy) <= 0.08
                    ? Motion.Rejection.NONE : Motion.Rejection.VERTICAL;
        }

        boolean follows(Course old) {
            return follows(old, false);
        }

        private boolean follows(Course old, boolean holding) {
            return followRejection(old, holding) == Motion.Rejection.NONE;
        }

        private static final double SPEED_TOLERANCE = 0.25;

        boolean turnSpeed(Course window) {
            return eligible() && speed() >= window.speed() * (1 - SPEED_TOLERANCE);
        }

        private Motion.Rejection followRejection(Course old, boolean holding) {
            if (old == null || !old.eligible()) return Motion.Rejection.SPEED;
            double speed = speed(), prior = old.speed();
            if (!(dx * old.dx + dz * old.dz >= 0.985 * speed * prior)) return Motion.Rejection.DIRECTION;
            return (holding && speed >= prior) || Math.abs(prior - speed) <= prior * SPEED_TOLERANCE
                    ? Motion.Rejection.NONE : Motion.Rejection.SPEED;
        }

        // FULL is two ticket levels outside ENTITY_TICKING. Keep a real margin around the hull.
        int ticketDistance() { return radius + 4; }

        // Keep the forward FULL square inside server view distance, with overlap
        // between the two ENTITY_TICKING regions even at maximum speed.
        int leadTicks(int view) {
            int chunks = Math.min(view - ticketDistance(), 2 * (ticketDistance() - 2));
            return Math.max(0, Math.min(20, (int)Math.floor(16.0 * chunks / Math.max(Math.abs(dx), Math.abs(dz)))));
        }

        // Only skip normal tickets above the full margin. Over a ridge keep loading
        // terrain, and stop bypassing even untouched cells below the lower margin.
        private static final int SKIP_CLEARANCE_BLOCKS = 112, RIDGE_CLEARANCE_BLOCKS = 48;
        private static final int LATERAL_BLOCKS = 16;
        private double clearance(Scan scan) { return bottom + Math.min(dy, 0) * 40 - scan.top; }

        boolean canSkip(Scan scan) {
            return clear(scan) && highEnough(scan);
        }

        // A burst advances along the sampled line faster than the server clock. Never
        // extrapolate beyond the last sampled point or shift the line to follow a turn.
        Reason path(Scan scan, int now, long elapsedNanos) {
            Course start = scan.origin;
            int age = now - start.tick;
            if (!follows(start, true)) return Reason.COURSE;
            double offsetX = x - start.x, offsetZ = z - start.z;
            double along = (offsetX * start.dx + offsetZ * start.dz) / start.speed();
            double lateral = (offsetX * start.dz - offsetZ * start.dx) / start.speed();
            if (!(along >= 0)) return Reason.COURSE;
            if (!(Math.abs(lateral) <= LATERAL_BLOCKS)) return Reason.LATERAL;
            if (scan.line != null) return scan.top == UNKNOWN ? Reason.AHEAD : Reason.SKIP;
            if (along > AHEAD_STEPS * start.speed()) return Reason.AHEAD;
            return age < 0 || (age > MAX_AGE && elapsedNanos > MAX_AGE * NANOS_PER_TICK)
                    ? Reason.STALE : Reason.SKIP;
        }

        boolean sameFlight(Course before) {
            return bottom == before.bottom && dy == before.dy && dy >= 0 && eligible() && follows(before, true);
        }

        boolean highEnough(Scan scan) {
            return dy >= -0.5 && clearance(scan) >= SKIP_CLEARANCE_BLOCKS;
        }

        boolean overRidge(Scan scan) {
            return dy >= -0.5 && clearance(scan) >= RIDGE_CLEARANCE_BLOCKS;
        }

        boolean overRidge(Scan scan, FlightRtf rtf) {
            if (!overRidge(scan)) return false;
            if (highEnough(scan) || rtf == FlightRtf.NONE) return true;
            double endX = x + HORIZON * dx, endZ = z + HORIZON * dz;
            return !rtf.intersects((int)Math.floor(Math.min(x, endX)) - LATERAL_BLOCKS,
                    (int)Math.floor(Math.min(z, endZ)) - LATERAL_BLOCKS,
                    (int)Math.ceil(Math.max(x, endX)) + LATERAL_BLOCKS,
                    (int)Math.ceil(Math.max(z, endZ)) + LATERAL_BLOCKS);
        }

        boolean descending() { return dy < -0.25; }
        boolean low(Scan scan) {
            return scan != null && scan.top != UNKNOWN && clearance(scan) < SKIP_CLEARANCE_BLOCKS;
        }

        boolean clear(Scan scan) {
            if (scan == null || scan.top == UNKNOWN || !eligible()) return false;
            Course start = scan.origin;
            int age = tick - start.tick;
            if (age < 0 || age > MAX_AGE || !follows(start) || radius > start.radius) return false;
            if (Math.hypot(x - start.x - age * start.dx, z - start.z - age * start.dz) > 16) return false;
            return bottom + Math.min(0, dy) * 20 >= scan.top + 96.0;
        }
    }

    // Positions are sampled after vanilla has accepted a movement packet. A 30 FPS client
    // can deliver two positions together, followed by a server tick without a packet.
    static final class Motion {
        enum Rejection { NONE, EMPTY, SPEED, DIRECTION, VERTICAL, DISCONTINUOUS, BURST }

        private Course segment;
        // Client input can arrive in four-position bursts. A gap can preserve a
        // confirmed course briefly, but never contributes evidence for entering it.
        private static final int BURST = 4;
        private static final double BRAKING_SPEED_LOSS_FRACTION = 0.10;
        private static final long HELD_IDLE_NANOS = 2_000_000_000L;
        private int count, idle, previousTick, samples, idleLimit = BURST;
        private Rejection pending = Rejection.NONE, last = Rejection.NONE;
        private boolean hasPosition, timed, lastBurst, vertical;
        private long lastPositionNanos;
        private long lastFinishNanos, extra, carry;
        private int consistent;
        private Course heading;
        private int slowing;
        private double speedBeforeSlowing;
        private boolean crossingMinimum;

        Motion(double x, double y, double z) {
            segment = new Course(0, x, y, z, 0, 0, 0, 0);
        }

        void record(double x, double y, double z, boolean powered) {
            record(x, y, z, powered, false);
        }

        void record(double x, double y, double z, boolean powered, boolean holding) {
            record(x, y, z, powered, holding, 0L);
        }

        void record(double x, double y, double z, boolean powered, boolean holding, long nowNanos) {
            Course old = segment;
            if (x == old.x && y == old.bottom && z == old.z) return;
            lastPositionNanos = nowNanos;
            hasPosition = true;
            segment = new Course(old.tick + 1, x, y, z, x - old.x, y - old.bottom, z - old.z, 0);
            double previousSpeed = old.speed();
            if (segment.speed() + 1.0e-6 < previousSpeed) {
                if (slowing == 0) speedBeforeSlowing = previousSpeed;
                slowing++;
                crossingMinimum = segment.speed() - (previousSpeed - segment.speed())
                        < (powered ? PLAYER_MIN_BLOCKS_PER_TICK : UNPOWERED_MIN_BLOCKS_PER_TICK);
            } else {
                slowing = 0;
            }
            count++;
            // A delayed server tick earns one additional position per missed client tick.
            // finish() consumes the interval, including time spent handling its packets.
            if (timed) extra = carry + missed(nowNanos);
            Rejection current = segment.playerRejection(old, powered, holding);
            if (current == Rejection.VERTICAL) vertical = true;
            if (!holding && count > BURST + extra) current = Rejection.BURST;
            if (current != Rejection.NONE || segment.dy < 0) restart();
            else {
                if (consistent == 0 || !segment.follows(heading)) {
                    heading = segment;
                    consistent = 0;
                }
                consistent++;
            }
            if (pending == Rejection.NONE) pending = current;
            idleLimit = holding ? Math.clamp(count, BURST, MAX_AGE) : BURST;
        }

        int samples() { return samples; }
        boolean idleExpired(long nanos) { return count == 0 && nanos - lastPositionNanos > HELD_IDLE_NANOS; }
        boolean rejected() { return pending != Rejection.NONE; }
        void acceptTurn() { if (pending == Rejection.DIRECTION && !vertical) pending = Rejection.NONE; }
        boolean burst() { return count == 0 ? lastBurst : count > BURST; }
        boolean continuousBatch() { return consistent == count; }
        boolean interruptedBurst() { return count > BURST && !continuousBatch(); }
        boolean warmed(int required) {
            return !vertical && (pending == Rejection.NONE || pending == Rejection.DIRECTION)
                    && count > BURST && count <= BURST + extra && consistent >= required;
        }
        void restart() { consistent = 0; }
        private long missed(long now) { return Math.max(0, (now - lastFinishNanos) / NANOS_PER_TICK - 1); }
        Rejection rejection() { return count == 0 ? last : pending; }
        int idleTicks() { return count == 0 ? idle : 0; }
        long idleMillis(long nowNanos) { return hasPosition ? (nowNanos - lastPositionNanos) / 1_000_000L : -1; }
        Course latest() { return segment; }
        boolean braking() {
            return slowing >= 2 && (crossingMinimum
                    || segment.speed() <= speedBeforeSlowing * (1 - BRAKING_SPEED_LOSS_FRACTION));
        }

        Course finish(int now) {
            return finish(now, false, 0L);
        }

        Course finish(int now, boolean holding, long nowNanos) {
            return finish(now, holding, nowNanos, holding);
        }

        Course finish(int now, boolean holding, long nowNanos, boolean keepWindow) {
            // A stall after packet processing can strand its packets until the next tick.
            // Carry only the unused part of this tick; a previous carry cannot roll over again.
            long earned = timed ? missed(nowNanos) : 0;
            carry = Math.max(0, earned - Math.max(0, count - BURST - carry));
            lastFinishNanos = nowNanos;
            timed = true;
            if (count == 0) extra = 0;
            boolean continuous = now - previousTick == 1;
            previousTick = now;
            if (count != 0) idle = 0;
            else if (idle < Integer.MAX_VALUE) idle++;
            // No new position means no new warmup credit. An existing window still needs a valid scan.
            last = pending;
            if (last == Rejection.NONE) {
                if (!continuous) last = Rejection.DISCONTINUOUS;
                else if (keepWindow ? idle > 0 && nowNanos - lastPositionNanos > HELD_IDLE_NANOS
                        : idle >= idleLimit && (!holding || nowNanos - lastPositionNanos >= idleLimit * NANOS_PER_TICK))
                    last = Rejection.EMPTY;
                else if (!segment.eligible()) last = Rejection.SPEED;
            }
            boolean ready = last == Rejection.NONE;
            if (!ready) idleLimit = BURST;
            lastBurst = count > BURST;
            samples = !ready ? 0 : lastBurst ? consistent : count;
            consistent = 0;
            vertical = false;
            pending = Rejection.NONE;
            count = 0;
            if (!ready) return null;
            return segment.atTick(now);
        }
    }

    record Scan(Course origin, int top, FlightPath line) {
        Scan(Course origin, int top) { this(origin, top, null); }
        Scan at(Course step) { return line == null ? this : line.view(step); }
        void stop() { if (line != null) FlightSamples.stop(line); }
    }
    @FunctionalInterface interface Height { int at(int x, int z); }

    // A sparse forward estimate can veto cruise. It never supplies collision data.
    static final int HORIZON = 20;
    // Checks run after movement. Reserve two steps for the next packet at the usual +25% speed.
    // Held flight can accelerate faster, so this is a margin, not a hard speed bound.
    static final int END_MARGIN_STEPS = 2;
    private static final int AHEAD_STEPS = HORIZON - END_MARGIN_STEPS;
    private static final double PLAYER_SIDE_BLOCKS = 4.0;
    static final double MIN_GRID_SPEED_BLOCKS_PER_TICK = 2.3;

    // Visit the fixed grid cells intersecting the entire swept strip. The bounding
    // box tests X/Z, then the two course axes separate the corners of the boxes.
    // Half a cell diagonal must fit inside half the five-step line spacing at any heading.
    static Scan turnScan(Course c, Height height) {
        double speed = c.speed();
        if (speed < MIN_GRID_SPEED_BLOCKS_PER_TICK) return scan(c, height);
        int spacing = speed < 3.4 ? 8 : 12;
        double half = spacing * 0.5, length = speed * HORIZON;
        double ux = c.dx / speed, uz = c.dz / speed;
        double endX = c.x + HORIZON * c.dx, endZ = c.z + HORIZON * c.dz;
        double padX = half + PLAYER_SIDE_BLOCKS * Math.abs(uz);
        double padZ = half + PLAYER_SIDE_BLOCKS * Math.abs(ux);
        double reach = half * (Math.abs(ux) + Math.abs(uz));
        int x0 = spacing * (int)Math.ceil((Math.min(c.x, endX) - padX) / spacing);
        int z0 = spacing * (int)Math.ceil((Math.min(c.z, endZ) - padZ) / spacing);
        int top = Integer.MIN_VALUE;
        for (int x = x0; x <= Math.max(c.x, endX) + padX; x += spacing) {
            for (int z = z0; z <= Math.max(c.z, endZ) + padZ; z += spacing) {
                double along = (x - c.x) * ux + (z - c.z) * uz;
                double side = (x - c.x) * uz - (z - c.z) * ux;
                if (along < -reach || along > length + reach || Math.abs(side) > PLAYER_SIDE_BLOCKS + reach) continue;
                top = Math.max(top, height.at(x, z));
                if (top == UNKNOWN) return new Scan(c, UNKNOWN);
            }
        }
        return new Scan(c, top);
    }

    static Scan scan(Course c, Height height) {
        int top = Integer.MIN_VALUE;
        for (int ahead = 0; ahead <= HORIZON; ahead += FlightPath.ROW_STEPS) {
            for (int lane = -1; lane <= 1; lane++) {
                long point = point(c, ahead, lane);
                top = Math.max(top, height.at(ChunkPos.getX(point), ChunkPos.getZ(point)));
                if (top == UNKNOWN) return new Scan(c, UNKNOWN);
            }
        }
        return new Scan(c, top);
    }

    static long point(Course c, int ahead, int lane) {
        double side = (c.radius == 0 ? PLAYER_SIDE_BLOCKS : 16.0 * c.radius) / c.speed();
        int x = (int)Math.floor(c.x + c.dx * ahead - lane * c.dz * side);
        int z = (int)Math.floor(c.z + c.dz * ahead + lane * c.dx * side);
        return ChunkPos.asLong(x, z);
    }
}
