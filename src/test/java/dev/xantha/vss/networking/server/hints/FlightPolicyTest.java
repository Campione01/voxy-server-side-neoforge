package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FlightPolicyTest {
    final Course start = new Course(10, -0.5, 220, -0.5, 8, 0, 0, 1);
    final Scan safe = new Scan(start, 120);

    @Test void segmentProofAdvancesWithoutAClockOrAnEarlyMountain() {
        var origin = new Course(1, 0, 560, 0, 7, 0, 0, 0);
        var line = new FlightPath(origin);
        int[] heights = new int[line.points(FlightPath.LENGTH).length];
        java.util.Arrays.fill(heights, 400);
        heights[3 * 8 + 1] = 512; // middle lane at step 40
        line.append(heights);
        assertTrue(origin.highEnough(line.view(origin)));
        var ridge = new Course(21, 140, 560, 0, 7, 0, 0, 0);
        assertEquals(512, line.view(ridge).top());
        assertTrue(ridge.overRidge(line.view(ridge)));
        assertFalse(ridge.highEnough(line.view(ridge)));
        var caughtUp = new Course(61, 420, 560, 0, 7, 0, 0, 0);
        assertTrue(caughtUp.highEnough(line.view(caughtUp)));
        assertEquals(PlayerFlight.Reason.SKIP, caughtUp.path(line.view(caughtUp), 61, 3_000_000_000L));
        var beyond = new Course(62, 427, 560, 0, 7, 0, 0, 0);
        assertEquals(PlayerFlight.Reason.AHEAD, beyond.path(line.view(beyond), 62, 3_050_000_000L));
        var unknown = new FlightPath(origin);
        heights[3 * 5] = FlightPolicy.UNKNOWN;
        unknown.append(heights);
        assertEquals(FlightPolicy.UNKNOWN, unknown.view(ridge).top());
    }

    @Test void turnFanCoversTheProjectedArcButDoesNotAuthorizeTheOppositeTurn() {
        var c = new Course(3, 4, 560, -5, 7, 0, 0, 0);
        double angle = Math.toRadians(2);
        var keys = new java.util.HashSet<Long>();
        for (long point : FlightTerrain.turnPoints(c, angle)) assertTrue(keys.add(point));
        double x = c.x(), z = c.z();
        Height sampled = (u,v) -> keys.contains(net.minecraft.world.level.ChunkPos.asLong(u,v)) ? 80 : FlightPolicy.UNKNOWN;
        for (int n = 1; n <= 9; n++) {
            double dx = 7 * Math.cos(n * angle), dz = 7 * Math.sin(n * angle);
            var step = new Course(3+n, x+=dx, 560, z+=dz, dx, 0, dz, 0);
            assertEquals(80, FlightPolicy.turnScan(step, sampled).top());
        }
        assertEquals(FlightPolicy.UNKNOWN, FlightPolicy.turnScan(
                new Course(4, 4, 560, -5, 0, 0, -7, 0), sampled).top());
    }

    @Test void elapsedTimeDoesNotFundTwoBursts() {
        var m = new Motion(0, 560, 0);
        m.record(7, 560, 0, true, false, 1);
        m.finish(1, false, 1);
        for (int n = 2; n <= 10; n++) m.record(n * 7, 560, 0, true, false, 300_000_001L);
        assertTrue(m.warmed(6));
        assertNotNull(m.finish(2, false, 300_000_001L));
        for (int n = 11; n <= 15; n++) m.record(n * 7, 560, 0, true, false, 300_000_001L);
        assertEquals(Motion.Rejection.BURST, m.rejection());
    }

    @Test void urgentPointsPassQueuedSpeculativeWork() throws Exception {
        var busy = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.Semaphore(0);
        var order = new java.util.concurrent.atomic.AtomicInteger();
        var first = FlightSamples.submit(FlightSamples.Priority.FAR, 2, n -> {
            busy.countDown();
            assertEquals(Thread.NORM_PRIORITY, Thread.currentThread().getPriority());
            try { release.acquire(); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        });
        java.util.concurrent.CompletableFuture<Void> far, urgent;
        try {
            assertTrue(busy.await(3, java.util.concurrent.TimeUnit.SECONDS));
            far = FlightSamples.submit(FlightSamples.Priority.FAR, 1, n -> order.compareAndSet(0, 2));
            urgent = FlightSamples.submit(FlightSamples.Priority.URGENT, 1, n -> order.compareAndSet(0, 1));
            release.release();
            urgent.get(3, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            release.release(2);
        }
        java.util.concurrent.CompletableFuture.allOf(first, far, urgent).get(3, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, order.get());
    }

    @Test void skipRequiresExtraClearanceAndStopsOnApproach() {
        assertFalse(start.canSkip(safe));
        assertTrue(start.canSkip(new Scan(start, 108)));
        assertFalse(start.canSkip(new Scan(start, FlightPolicy.UNKNOWN)));
        assertFalse(start.canSkip(null));
        var descending = new Course(11, 7.5, 219, -0.5, 8, -1, 0, 1);
        assertFalse(descending.canSkip(new Scan(start, 32)));
        assertFalse(new Course(20, 79.5, 220, -0.5, 8, 0, 0, 1).canSkip(new Scan(start, 60)));
        assertFalse(new Course(11, 0, 220, 8, 0, 0, 8, 1).canSkip(new Scan(start, 60)));
    }

    @Test void movingSeatMayLeadCachedHullByOnePhysicsStep() {
        var hull = new Hull(-3, 250, -3, 3, 253, 3);
        assertTrue(hull.align(6, 252, 0, 6, 0).carries(6, 252, 0));
        assertTrue(hull.align(-16, 252, 0, -16, 0).carries(-16, 252, 0));
        assertSame(hull, hull.align(0, 252, 0, 6, 0));
        assertSame(hull, hull.align(30, 252, 0, 30, 0));
        assertSame(hull, hull.align(14, 252, 0, 6, 0));
    }

    @Test void handoffRequiresPassengerInsideSableProtectionBounds() {
        var hull = new Hull(-3, 250, -3, 3, 252, 3);
        assertTrue(hull.carries(0, 252.6, 0));
        assertFalse(hull.carries(0, 253, 0));
        assertFalse(hull.carries(4, 251, 0));
        assertFalse(hull.carries(Double.NaN, 251, 0));
    }

    @Test void straightCruiseRequiresFreshLocalEvidence() {
        assertTrue(new Course(19, 71.5, 220, -0.5, 8, 0, 0, 1).clear(safe));
        assertFalse(new Course(20, 79.5, 220, -0.5, 8, 0, 0, 1).clear(safe));
        assertFalse(new Course(11, 100, 220, -0.5, 8, 0, 0, 1).clear(safe));
        assertFalse(start.clear(null));
        assertFalse(start.clear(new Scan(start, FlightPolicy.UNKNOWN)));
    }

    @Test void brakingTurningDescendingAndLargerHullRestore() {
        assertFalse(new Course(11, 3, 220, 0, 3, 0, 0, 1).clear(safe));
        assertFalse(new Course(11, 0, 220, 8, 0, 0, 8, 1).clear(safe));
        assertFalse(new Course(11, 8, 219, 0, 8, -1, 0, 1).clear(safe));
        assertFalse(new Course(11, 8, 218, 0, 8, -2, 0, 1).clear(new Scan(start, 40)));
        assertFalse(new Course(11, 8, 220, 0, 8, 0, 0, 2).clear(safe));
        assertFalse(new Course(11, 30, 220, 0, 30, 0, 0, 1).eligible());
    }

    @Test void scanIncludesLateralEdgesAndNegativeCoordinates() {
        assertTrue(start.clear(FlightPolicy.scan(start, (x,z) -> 120)));
        assertFalse(start.clear(FlightPolicy.scan(start, (x,z) -> x == 159 && z == -17 ? 125 : 100)));
        assertFalse(start.clear(FlightPolicy.scan(start, (x,z) -> x == -1 && z == 15 ? FlightPolicy.UNKNOWN : 64)));
    }

    @Test void sweptFootprintIncludesWingTipsSeatAndNextTick() {
        var west = new Course(3, 0, 220, 2, -16, 0, 0, 2);
        assertEquals(new Footprint(-3, -1, 1, 0), new Hull(-15, 220, -1, 16, 230, 4).swept(west));
        var east = new Course(3, 15.5, 224, 2, 6, 0, 0, 1);
        assertEquals(new Footprint(0, 0, 1, 0), new Hull(8, 220, 2, 13, 226, 12).swept(east));
    }

    @Test void leadIsBoundedByViewAndOverlappingTickingRegions() {
        assertEquals(10, start.leadTicks(10));
        assertEquals(12, start.leadTicks(32));
        assertEquals(0, start.leadTicks(5));
        var diagonal = new Course(10, -0.5, 220, -0.5, -6, -0.5, 6, 1);
        assertEquals(13, diagonal.leadTicks(10));
        for (int view = 6; view <= 32; view++) {
            int ahead = diagonal.leadTicks(view);
            assertTrue((int)Math.ceil(ahead * 6.0 / 16) + diagonal.ticketDistance() <= view);
        }
    }

    @Test void hullIncludesSeatOffsetAndHasBoundedCost() {
        assertEquals(1, new Hull(-5, 100, -5, 5, 104, 5).radius(0, 102, 0));
        assertEquals(3, new Hull(-20, 100, -5, 20, 104, 5).radius(18, 102, 0));
        assertEquals(-1, new Hull(-90, 100, -5, 5, 104, 5).radius(0, 102, 0));
        assertEquals(-1, new Hull(-5, 100, -5, 5, 104, 5).radius(300, 102, 0));
        assertEquals(-1, new Hull(Double.NaN, 100, -5, 5, 104, 5).radius(0, 102, 0));
        assertEquals(5, start.ticketDistance());
    }
    @Test void batchedMovementKeepsSpeedButIdleTicksDoNotCountTowardEntry() {
        var motion = new FlightPolicy.Motion(0, 240, 0);
        assertNull(motion.finish(12));
        motion.record(6, 240, 0, true);
        assertNull(motion.finish(13));
        motion.record(12, 240, 0, true);
        motion.record(18, 240, 0, true);
        assertEquals(6, motion.finish(14).speed());
        assertEquals(2, motion.samples());
        for (int tick = 15; tick <= 17; tick++) {
            assertEquals(6, motion.finish(tick).speed());
            assertEquals(0, motion.samples());
        }
        assertNull(motion.finish(18));
    }

    @Test void fourPositionBurstIsBounded() {
        var motion = new FlightPolicy.Motion(0, 240, 0);
        motion.record(3, 240, 0, false);
        motion.finish(5);
        for (int i = 2; i <= 5; i++) motion.record(i * 3, 240, 0, false);
        assertEquals(3, motion.finish(6).speed());
        assertEquals(4, motion.samples());
        for (int i = 6; i <= 10; i++) motion.record(i * 3, 240, 0, false);
        assertNull(motion.finish(7));
        assertEquals(0, motion.samples());
        assertEquals(Motion.Rejection.BURST, motion.rejection());
    }

    private static Motion heldMotion(int tick, int packets, long nanos) {
        var motion = new Motion(0, 240, 0);
        motion.record(6, 240, 0, true, false, nanos - 50_000_000L);
        assertNull(motion.finish(tick - 1, false, nanos - 50_000_000L));
        for (int i = 1; i <= packets; i++)
            motion.record((i + 1) * 6, 240, 0, true, true, nanos);
        assertNotNull(motion.finish(tick, true, nanos));
        assertEquals(packets, motion.samples());
        return motion;
    }

    @Test void b4aCatchUpTicksDoNotExhaustAnActiveWindow() {
        // B4A debug lines 118288-92 give tick times, not packet times.
        // Seed a movement just before the first tick and replay all five as empty.
        int[] millis = {441, 447, 455, 459, 467};
        var motion = heldMotion(5562, 1, 441_000_000L);
        for (int i = 0; i < millis.length; i++) {
            long nanos = millis[i] * 1_000_000L;
            motion.record(12, 240, 0, true, true, nanos);
            assertEquals(6, motion.finish(5563 + i, true, nanos).speed());
            assertEquals(i + 1, motion.idleTicks());
            assertEquals(0, motion.samples());
            assertEquals(Motion.Rejection.NONE, motion.rejection());
        }
        assertEquals(26, motion.idleMillis(467_000_000L));
        motion.record(18, 240, 0, true, true, 491_000_000L);
        assertNotNull(motion.finish(5568, true, 492_000_000L));
        assertEquals(0, motion.idleTicks());
        assertEquals(1, motion.idleMillis(492_000_000L));
        assertEquals(1, motion.samples());
    }

    @Test void realStopAtTwentyTpsMatchesTheTickOnlyLimit() {
        for (int packets : new int[]{1, 5, 10}) {
            int limit = Math.clamp(packets, 4, 9);
            var motion = heldMotion(10, packets, 0L);
            var tickOnly = heldMotion(10, packets, 0L);
            for (int idle = 1; idle <= limit; idle++) {
                long nanos = idle * 50_000_000L;
                Course course = motion.finish(10 + idle, true, nanos);
                assertEquals(tickOnly.finish(10 + idle), course);
                assertEquals(idle == limit, course == null);
                assertEquals(idle, motion.idleTicks());
                assertEquals(50L * idle, motion.idleMillis(nanos));
                assertEquals(0, motion.samples());
            }
            assertEquals(Motion.Rejection.EMPTY, motion.rejection());
        }
    }

    @Test void heldStopNeedsBothLimitsAndEntryStillUsesOnlyTicks() {
        var delayed = heldMotion(10, 1, 0L);
        assertNotNull(delayed.finish(11, true, 300_000_000L));
        assertEquals(1, delayed.idleTicks());
        var held = heldMotion(10, 5, 0L);
        var entering = heldMotion(10, 1, 0L);
        for (int tick = 11; tick <= 14; tick++) {
            assertNotNull(held.finish(tick, true, (tick - 10) * 50_000_000L));
            assertEquals(tick == 14, entering.finish(tick, false, tick * 1_000_000L) == null);
        }
        assertEquals(Motion.Rejection.EMPTY, entering.rejection());
        assertNotNull(held.finish(15, true, 249_999_999L));
        assertNull(held.finish(16, true, 250_000_000L));
        assertEquals(6, held.idleTicks());
        assertEquals(Motion.Rejection.EMPTY, held.rejection());
    }

    @Test void catchUpDoesNotMaskBrakingTurnsVerticalMotionOrTickGaps() {
        assertRejectedStep(15, 240, 0, Motion.Rejection.SPEED);
        assertRejectedStep(12, 240, 6, Motion.Rejection.DIRECTION);
        assertRejectedStep(18, 238, 0, Motion.Rejection.VERTICAL);
        assertRejectedStep(18, 241.1, 0, Motion.Rejection.VERTICAL);
        var motion = heldMotion(10, 1, 0L);
        assertNull(motion.finish(12, true, 1_000_000L));
        assertEquals(Motion.Rejection.DISCONTINUOUS, motion.rejection());
    }

    private static void assertRejectedStep(double x, double y, double z, Motion.Rejection reason) {
        var motion = heldMotion(10, 1, 0L);
        motion.record(x, y, z, true, true, 1_000_000L);
        assertTrue(motion.rejected());
        assertEquals(reason, motion.rejection());
        motion.record(x, y - 3, z, true, false, 2_000_000L);
        assertNull(motion.finish(11, false, 3_000_000L));
        assertEquals(reason, motion.rejection());
        assertEquals(0, motion.samples());
        assertEquals(0, motion.idleTicks());
        assertEquals(1, motion.idleMillis(3_000_000L));
        assertFalse(motion.rejected());
    }

    @Test void cannotHideTurnOrTeleportInsidePacketBatch() {
        var motion = new FlightPolicy.Motion(0, 240, 0);
        motion.record(6, 240, 0, true);
        motion.finish(10);
        motion.record(6, 240, 6, true);
        motion.record(12, 240, 6, true);
        assertNull(motion.finish(11));
        motion.record(80, 240, 6, true);
        motion.record(86, 240, 6, true);
        assertNull(motion.finish(12));
        motion.record(92, 240, 6, true);
        assertNull(motion.finish(14));
    }

    private static Course player(int tick, double dx, double dy, double dz) {
        return new Course(tick, tick * dx, 250, tick * dz, dx, dy, dz, 0);
    }

    @Test void glidingAndEquipmentHaveDifferentEvidenceRequirements() {
        assertTrue(player(2, 1.6, -0.3, 0).steadyPlayer(player(1, 1.6, -0.3, 0), true));
        assertFalse(player(2, 1.6, -0.3, 0).steadyPlayer(player(1, 1.6, -0.3, 0), false));
        assertTrue(player(2, 3, 0, 0).steadyPlayer(player(1, 3, 0, 0), false));
        assertFalse(player(2, 3, -0.2, 0).steadyPlayer(player(1, 3, 0, 0), false));
        assertTrue(FlightPolicy.playerWarmup(false) > FlightPolicy.playerWarmup(true));
        assertFalse(new Course(2, 6, 250, 0, 3, 0, 0, 1).eligible());
    }

    @Test void playerRejectsGapsTurnsTeleportsBrakingAndRapidDescent() {
        var p = player(1, 6, 0, 0);
        assertFalse(player(3, 6, 0, 0).steadyPlayer(p, true));
        assertFalse(player(2, 0, 0, 6).steadyPlayer(p, true));
        assertFalse(player(2, 50, 0, 0).steadyPlayer(p, true));
        assertFalse(player(2, 3, 0, 0).steadyPlayer(p, true));
        assertFalse(player(2, 6, -0.6, 0).steadyPlayer(p, true));
        assertFalse(p.near(100, 250, 0));
        assertTrue(p.near(6, 246.08, 0));
        assertFalse(p.near(6, 244, 0));
        assertFalse(p.near(6, 240, 0));
        assertTrue(p.near(12, 250, 0));
    }

    @Test void playerScanChecksBothSidesOfPathAndFutureHeight() {
        var p = player(1, 2, -0.5, 0);
        assertTrue(p.canSkip(FlightPolicy.scan(p, (x,z) -> 118)));
        assertFalse(p.canSkip(FlightPolicy.scan(p, (x,z) -> z == -4 ? 119 : 60)));
        assertFalse(p.canSkip(FlightPolicy.scan(p, (x,z) -> z == 4 ? FlightPolicy.UNKNOWN : 60)));
        assertFalse(player(11, 2, 0, 0).canSkip(new Scan(p, 30)));
    }
}
