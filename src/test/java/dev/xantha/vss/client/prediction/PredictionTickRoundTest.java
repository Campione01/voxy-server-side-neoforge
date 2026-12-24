package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionTickRound.Job;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PredictionTickRoundTest {
    private final PredictionTickRound round = new PredictionTickRound();

    /** One tick that offers the jobs in this order. */
    private List<Job> tick(int places, Job... offers) {
        round.begin(places);
        var ran = new ArrayList<Job>();
        for (var job : offers) if (round.take(job)) ran.add(job);
        round.end();
        return ran;
    }

    @Test void everyRequestedJobRunsAtOnceOutsideASpreadTick() {
        for (var job : List.of(Job.PLAN, Job.DEMAND, Job.CLEANUP)) round.ask(job);
        assertTrue(round.take(Job.CLEANUP));
        assertTrue(round.take(Job.PLAN));
        assertFalse(round.take(Job.SCHEDULE), "nobody asked for it");
        assertTrue(round.take(Job.DEMAND));
        assertFalse(round.take(Job.DEMAND), "one request is one run");
    }

    @Test void aSpreadTickRunsTheJobThatWasAskedForFirst() {
        for (var job : Job.values()) round.ask(job);
        for (var expected : Job.values())
            assertEquals(List.of(expected), tick(1, Job.CLEANUP, Job.DEMAND, Job.SCHEDULE, Job.PLAN));
        assertEquals(List.of(), tick(1, Job.values()));
    }

    @Test void askingAgainKeepsTheFirstPlace() {
        round.ask(Job.SCHEDULE);
        round.ask(Job.PLAN);
        round.ask(Job.SCHEDULE);
        assertEquals(List.of(Job.SCHEDULE), tick(1, Job.PLAN, Job.SCHEDULE));
        round.ask(Job.SCHEDULE);
        assertEquals(List.of(Job.PLAN), tick(1, Job.SCHEDULE, Job.PLAN));
        assertEquals(List.of(Job.SCHEDULE), tick(1, Job.SCHEDULE, Job.PLAN));
    }

    @Test void aTickTakesAsManyJobsAsItHasPlaces() {
        for (var job : Job.values()) round.ask(job);
        assertEquals(List.of(), tick(0, Job.values()));
        assertEquals(List.of(Job.DEMAND, Job.PLAN), tick(2, Job.SCHEDULE, Job.DEMAND, Job.PLAN, Job.CLEANUP));
        assertEquals(List.of(Job.SCHEDULE, Job.CLEANUP), tick(2, Job.SCHEDULE, Job.DEMAND, Job.PLAN, Job.CLEANUP));
    }
}
