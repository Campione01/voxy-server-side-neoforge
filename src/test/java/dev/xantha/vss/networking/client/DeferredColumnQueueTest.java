package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.client.DeferredColumnQueue.Need;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DeferredColumnQueueTest {

    @Test
    void disjointJumpRechecksOnlyQueuedColumns() throws Exception {
        var queue = new DeferredColumnQueue(2200);
        var index = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Object>() {
            int lookups;
            @Override public Object get(long key) {
                lookups++;
                return super.get(key);
            }
        };
        var columns = DeferredColumnQueue.class.getDeclaredField("columns");
        columns.setAccessible(true);
        columns.set(queue, index);
        queue.recenter(0, 0);
        long leaving = position(1, 0), entering = position(10000, 0);
        queue.park(leaving, false, Need.GENERATION, 0L);
        queue.park(entering, false, Need.READ, 0L);
        // More entries than both squares combined would normally select the strip walk.
        for (int x = 0; x < 2198; x++) queue.park(position(x, 50), false, Need.SYNC, 0L);
        index.lookups = 0;
        queue.reconsiderBoundary(0, 0, 10000, 0, 16, 33L * 33);
        assertTrue(index.lookups <= queue.size(), "lookups: " + index.lookups);
        assertIterableEquals(List.of(leaving, entering), queue.pass(1L).next(10, 0));
    }

    @Test
    void duplicateNormalDefersKeepSingleQueuedEntry() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        queue.defer(1L);
        queue.defer(1L);

        assertEquals(1, queue.size());
        assertEquals(1, queue.queuedEntries());
        assertIterableEquals(List.of(1L), queue.pollClosestCandidates(10));
    }

    @Test
    void urgentDefersMoveColumnToFront() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        long normal = position(1, 0);
        long urgent = position(8, 0);
        queue.recenter(0, 0);
        queue.defer(normal);
        queue.defer(urgent, true);

        assertIterableEquals(List.of(urgent, normal), queue.pollClosestCandidates(10));
    }

    @Test
    void capacityEvictsFurthestNormalColumn() {
        DeferredColumnQueue queue = new DeferredColumnQueue(2);

        long near = position(1, 0);
        long far = position(8, 0);
        long middle = position(4, 0);
        queue.recenter(0, 0);
        queue.defer(near);
        queue.defer(far);
        queue.defer(middle);

        assertTrue(queue.contains(near));
        assertTrue(queue.contains(middle));
        assertFalse(queue.contains(far));
        assertIterableEquals(List.of(near, middle), queue.pollClosestCandidates(10));
    }

    @Test
    void removedColumnsAreSkippedWhenPollingCandidates() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        queue.defer(1L);
        queue.remove(1L);

        assertIterableEquals(List.of(), queue.pollClosestCandidates(10));
        assertEquals(0, queue.queuedEntries());
    }

    @Test
    void requeueAddsAnotherQueueEntryForExistingColumn() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        queue.defer(1L);
        assertIterableEquals(List.of(1L), queue.pollClosestCandidates(10));
        queue.requeue(1L, false);

        assertTrue(queue.contains(1L));
        assertIterableEquals(List.of(1L), queue.pollClosestCandidates(10));
    }

    @Test
    void repeatedRequeueKeepsOnePhysicalQueueEntry() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long packed = position(3, 4);
        queue.recenter(0, 0);

        for (int i = 0; i < 1_000; i++) {
            queue.requeue(packed, false);
        }

        assertEquals(1, queue.size());
        assertEquals(1, queue.queuedEntries());
        assertIterableEquals(List.of(packed), queue.pollClosestCandidates(10));
        assertEquals(0, queue.queuedEntries());
    }

    @Test
    void recenterChangesPollOrder() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long west = position(-8, 0);
        long east = position(8, 0);

        queue.recenter(0, 0);
        queue.defer(west);
        queue.defer(east);

        queue.recenter(10, 0);

        assertIterableEquals(List.of(east, west), queue.pollClosestCandidates(10));
    }

    @Test
    void urgentColumnsAreProtectedFromNormalEviction() {
        DeferredColumnQueue queue = new DeferredColumnQueue(2);
        long urgentFar = position(32, 0);
        long normalNear = position(1, 0);
        long incomingNear = position(0, 0);

        queue.recenter(0, 0);
        queue.defer(urgentFar, true);
        queue.defer(normalNear);
        queue.defer(incomingNear);

        assertTrue(queue.contains(urgentFar));
        assertFalse(queue.contains(normalNear));
        assertTrue(queue.contains(incomingNear));
    }

    @Test
    void fullQueueRejectsNewNormalColumnWhenItIsFurthest() {
        DeferredColumnQueue queue = new DeferredColumnQueue(2);
        long near = position(1, 0);
        long middle = position(4, 0);
        long far = position(8, 0);

        queue.recenter(0, 0);
        queue.defer(near);
        queue.defer(middle);
        queue.defer(far);

        assertTrue(queue.contains(near));
        assertTrue(queue.contains(middle));
        assertFalse(queue.contains(far));
        assertIterableEquals(List.of(near, middle), queue.pollClosestCandidates(10));
    }

    @Test
    void urgentPollingKeepsNormalCandidatesForTheNextBatch() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long normal = position(1, 0);
        long urgent = position(4, 0);

        queue.recenter(0, 0);
        queue.defer(normal);
        queue.defer(urgent, true);

        assertIterableEquals(List.of(urgent), queue.pollClosestCandidates(1));
        assertTrue(queue.contains(normal));
        assertIterableEquals(List.of(normal), queue.pollClosestCandidates(10));
    }

    @Test
    void flightReordersAtLastCenterIncludingEditsAndEviction() {
        var queue = new DeferredColumnQueue(4);
        queue.recenter(0, 0);
        queue.defer(position(-500, 0));
        queue.defer(position(2, 0));
        queue.defer(position(505, 2));
        queue.defer(position(501, 0));
        assertIterableEquals(List.of(position(2, 0)), queue.pollClosestCandidates(1));
        queue.recenter(30, 0);
        queue.remove(position(505, 2));
        queue.recenter(500, 0);
        queue.defer(position(2, 0), true);
        queue.defer(position(503, 0));
        queue.defer(position(502, 0));
        assertFalse(queue.contains(position(-500, 0)));
        assertEquals(4, queue.queuedEntries());
        assertIterableEquals(List.of(position(2, 0), position(501, 0), position(502, 0), position(503, 0)),
                queue.pollClosestCandidates(8));
        queue.requeue(position(501, 0), false);
        queue.compact();
        queue.recenter(-10, 0);
        assertEquals(4, queue.pollClosestCandidates(8).size());
        assertEquals(0, queue.queuedEntries());
    }

    @Test
    void waitingColumnsAreOnlyOfferedWhenThereIsRoomForTheirNeed() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long far = position(8, 0);
        long near = position(1, 0);
        long probe = position(4, 0);
        queue.recenter(0, 0);
        queue.park(far, false, Need.GENERATION, 0L);
        queue.park(near, false, Need.GENERATION, 0L);
        queue.park(probe, false, Need.PROBE, 0L);

        assertIterableEquals(List.of(), queue.pass(1L).next(10, 0));
        assertEquals(3, queue.queuedEntries());
        assertIterableEquals(List.of(probe), queue.pass(1L).next(10, Need.PROBE.bit));
        assertIterableEquals(List.of(near), queue.pass(1L).next(1, Need.GENERATION.bit));
        assertIterableEquals(List.of(far), queue.pass(1L).next(10, Need.GENERATION.bit));
    }

    @Test
    void aPassGoesOnBehindTheColumnsItPassed() {
        DeferredColumnQueue queue = new DeferredColumnQueue(64);
        queue.recenter(0, 0);
        for (int ring = 1; ring <= 40; ring++) queue.park(position(ring, 0), false, Need.GENERATION, 0L);
        for (int ring = 50; ring <= 52; ring++) queue.defer(position(ring, 0));

        var pass = queue.pass(1L);
        assertIterableEquals(List.of(position(50, 0)), pass.next(1, 0));
        assertIterableEquals(List.of(position(51, 0), position(52, 0)), pass.next(32, 0));
        assertIterableEquals(List.of(), pass.next(32, 0));
        assertEquals(40, pass.parked());
    }

    @Test
    void aColumnThatWaitsForItsTimeIsOfferedFromThenOn() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long late = position(4, 0);
        long early = position(4, 1);
        queue.recenter(0, 0);
        queue.parkUntil(late, false, 900L);
        queue.parkUntil(early, false, 500L);
        queue.park(position(4, 2), false, Need.GENERATION, 0L);

        assertIterableEquals(List.of(), queue.pass(499L).next(10, 0));
        assertIterableEquals(List.of(early), queue.pass(500L).next(10, 0));
        assertIterableEquals(List.of(), queue.pass(899L).next(10, 0));
        assertIterableEquals(List.of(late), queue.pass(900L).next(10, 0));
    }

    @Test
    void aWaitingColumnIsLookedAtWhenItIsOfferedAgain() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long normal = position(1, 0);
        long urgent = position(8, 0);
        queue.recenter(0, 0);
        queue.park(normal, false, Need.GENERATION, 0L);
        queue.parkUntil(urgent, true, 1_000L);
        assertIterableEquals(List.of(), queue.pass(1L).next(10, 0));

        queue.defer(normal);
        queue.defer(urgent, true);
        assertIterableEquals(List.of(urgent, normal), queue.pass(1L).next(10, 0));
    }

    @Test
    void aColumnThatIsNoLongerUrgentWaitsBehindNearerOnes() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long near = position(1, 0);
        long far = position(8, 0);
        queue.recenter(0, 0);
        queue.defer(far, true);
        assertIterableEquals(List.of(far), queue.pass(1L).next(10, 0));
        queue.park(far, false, Need.GENERATION, 1L);
        queue.park(near, false, Need.GENERATION, 1L);

        assertIterableEquals(List.of(near, far), queue.pass(1L).next(10, Need.GENERATION.bit));
    }

    @Test
    void aColumnKeepsItsPlaceInTheRingWhateverItIsPutBackFor() {
        for (Need need : Need.values()) {
            DeferredColumnQueue queue = new DeferredColumnQueue(64);
            queue.recenter(0, 0);
            List<Long> ring = new ArrayList<>(); // Every second column, because neighbours can go first.
            for (int z = -32; z <= 32; z += 2) ring.add(position(32, z));
            Collections.shuffle(ring, new Random(need.ordinal()));
            for (long packed : ring) queue.defer(packed);

            long now = 1L;
            for (int looked = 5; looked <= 20; looked += 5) {
                var next = queue.pass(now).next(looked, need.bit);
                assertIterableEquals(ring.subList(0, looked), next, need.name());
                for (long packed : next) {
                    if (need == Need.FRESH) queue.requeue(packed, false);
                    else if (need == Need.LATER) queue.parkUntil(packed, false, now + 1L);
                    else queue.park(packed, false, need, now);
                }
                now += DeferredColumnQueue.REVIEW_NANOS;
            }
            assertIterableEquals(ring, queue.pass(now).next(64, need.bit), need.name());
        }
    }

    @Test
    void onlyItsRingLetsANeighbourOfTheLastStartGoFirst() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long older = position(8, -4), beside = position(8, 1), next = position(8, 2);
        long nearer = position(7, -7), urgent = position(20, 0), probe = position(8, -1);
        queue.recenter(0, 0);
        for (long packed : List.of(older, next, beside, nearer)) queue.park(packed, false, Need.GENERATION, 0L);
        queue.park(probe, false, Need.PROBE, 0L);
        queue.defer(urgent, true);
        queue.generationStarted(position(8, 0));

        var pass = queue.pass(1L);
        assertIterableEquals(List.of(urgent, nearer, beside, next, older, probe),
                pass.next(10, Need.GENERATION.bit | Need.PROBE.bit));
        queue.requeue(older, false);
        queue.requeue(beside, false);
        assertIterableEquals(List.of(older, beside), queue.pass(1L).next(10, Need.PROBE.bit),
                "a scan that cannot start generation has no reason to change the order");
    }

    @Test
    void aMoveKeepsWhatColumnsWaitForAndReconsiderDropsIt() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long west = position(-8, 0);
        long east = position(8, 0);
        queue.recenter(0, 0);
        queue.park(west, false, Need.GENERATION, 0L);
        queue.park(east, false, Need.GENERATION, 0L);

        queue.recenter(10, 0);
        assertIterableEquals(List.of(), queue.pass(1L).next(10, 0));
        assertIterableEquals(List.of(east), queue.pass(1L).next(1, Need.GENERATION.bit));
        queue.remove(east);
        queue.reconsider();
        assertIterableEquals(List.of(west), queue.pass(1L).next(10, 0));
    }

    @Test
    void columnsNobodyOffersAgainAreReviewedInTurn() {
        DeferredColumnQueue queue = new DeferredColumnQueue(64);
        queue.recenter(0, 0);
        for (int ring = 1; ring <= 40; ring++) queue.park(position(ring, 0), false, Need.GENERATION, 0L);
        assertIterableEquals(List.of(), queue.pass(DeferredColumnQueue.REVIEW_NANOS - 1L).next(64, 0));

        long now = DeferredColumnQueue.REVIEW_NANOS;
        Set<Long> looked = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            var next = queue.pass(now).next(64, 0);
            assertTrue(next.size() <= DeferredColumnQueue.REVIEWS_PER_PASS);
            looked.addAll(next);
            for (long packed : next) queue.park(packed, false, Need.GENERATION, now);
        }
        assertEquals(40, looked.size());
    }

    private static long position(int cx, int cz) {
        return PositionUtil.packPosition(cx, cz);
    }

    @Test void detachedMembersAreRestoredExactlyOnceAcrossPartialPolls() {
        var queue = new DeferredColumnQueue(3);
        queue.recenter(0, 0);
        queue.defer(1L);
        queue.defer(2L);
        queue.defer(3L);
        var batch = new it.unimi.dsi.fastutil.longs.LongArrayList();
        queue.pollInto(1, batch);
        queue.pollInto(2, batch);
        assertEquals(3, queue.size());
        assertEquals(0, queue.queuedEntries());
        queue.remove(2L);
        queue.restoreDeferred(batch, k -> k == 3L);
        queue.restoreDeferred(batch, k -> false);
        assertEquals(2, queue.queuedEntries());
        assertIterableEquals(List.of(3L, 1L), queue.pollClosestCandidates(3));
        queue.recenter(6, 1);
        queue.restoreDeferred(batch, k -> true);
        assertEquals(2, queue.pollClosestCandidates(3).size());
        assertFalse(queue.contains(2L));
    }
}
