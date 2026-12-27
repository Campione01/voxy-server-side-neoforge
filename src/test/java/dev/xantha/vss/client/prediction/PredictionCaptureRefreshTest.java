package dev.xantha.vss.client.prediction;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import net.minecraft.world.level.Level;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
class PredictionCaptureRefreshTest {
    @Test void interruptedWideGridWaitsForNeighboursButHasABoundedRetry() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 1, 2, 3);
        refresh.changed(key, 1, true);
        assertTrue(refresh.defer(key, 50_000_001L));
        assertFalse(refresh.defer(key, 100_000_001L));
        for (long t = 60_000_001L; t < 500_000_001L; t += 60_000_000L) refresh.changed(key, t, true);
        assertFalse(refresh.defer(key, 500_000_001L));
        refresh.clear();
        refresh.changed(key, 510_000_001L, false);
        assertFalse(refresh.defer(key, 510_000_002L));
    }

    @org.junit.jupiter.api.BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @Test void burstsWaitForQuietButContinuousTrafficCannotStarveRefresh() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, -1, -2, 0);
        refresh.changed(key, 1);
        assertFalse(refresh.defer(key, 2), "an isolated edit updates immediately");
        refresh.changed(key, 20_000_001L);
        assertTrue(refresh.defer(key, 30_000_001L));
        assertFalse(refresh.defer(key, 120_000_001L), "refresh after 100 ms quiet");
        for (long t = 40_000_001L; t < 500_000_001L; t += 20_000_000L) refresh.changed(key, t);
        assertFalse(refresh.defer(key, 500_000_001L), "continuous traffic has a 500 ms maximum delay");
        refresh.started(key);
        refresh.changed(key, 510_000_001L);
        assertFalse(refresh.defer(key, 510_000_002L), "a new burst starts independently");
        refresh.changed(key, 520_000_001L);
        refresh.retain(java.util.Set.of());
        assertFalse(refresh.defer(key, 520_000_002L));
    }

    @Test void newCapturesDuringQueueWaitAreCoalescedBeforeTheWorkerSamples() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        refresh.changed(key, 1);
        refresh.started(key);
        refresh.changed(key, 20_000_001L);
        refresh.changed(key, 30_000_001L);
        assertTrue(refresh.defer(key, 50_000_001L));
        refresh.changed(key, 70_000_001L);
        assertTrue(refresh.defer(key, 150_000_001L));
        assertFalse(refresh.defer(key, 170_000_001L));
        refresh.started(key);
        refresh.changed(key, 190_000_001L);
        assertFalse(refresh.defer(key, 190_000_001L), "single edits stay immediate");
    }

    @Test void aStripWaitsForItsLastColumnButNotForever() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        long second = 1_000_000_000L;
        refresh.arrived(key, 0);
        assertTrue(refresh.defer(key, 4*second), "the first column waits for the others");
        refresh.arrived(key, 4*second);
        assertTrue(refresh.defer(key, 8*second));
        assertFalse(refresh.defer(key, 9*second), "nothing more came for 5 s");
        for (long t = 8; t < 20; t += 4) refresh.arrived(key, t*second);
        assertFalse(refresh.defer(key, 17*second), "15 s after the first column it is time");

        refresh.started(key);
        assertFalse(refresh.defer(key, 17*second));
        refresh.arrived(key, 18*second);
        assertFalse(refresh.defer(key, 18*second), "a build that was withdrawn does not wait all over again");
        refresh.started(key);
        refresh.settled(key);
        refresh.arrived(key, 20*second);
        assertTrue(refresh.defer(key, 24*second), "the next strip starts anew");
    }

    @Test void aChangeOfAnotherKindEndsTheStrip() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        long second = 1_000_000_000L;
        refresh.arrived(key, 0);
        refresh.changed(key, second);
        assertFalse(refresh.defer(key, second), "an edit goes at once");
        refresh.arrived(key, 2*second);
        assertFalse(refresh.strip(key));
        assertFalse(refresh.defer(key, 2*second), "a later column makes it no strip again");

        refresh.settled(key);
        refresh.arrived(key, 3*second);
        refresh.started(key);
        refresh.changed(key, 4*second);
        assertFalse(refresh.defer(key, 4*second), "a single edit stays immediate");

        refresh.settled(key);
        refresh.arrived(key, 5*second);
        assertTrue(refresh.strip(key));
        refresh.hurry(key);
        assertFalse(refresh.strip(key));
        assertFalse(refresh.waits(key, 5*second));
    }

    @Test void aStripIsOverForAWhileUntilItsBuildStarts() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 1);
        long quiet = PredictionCaptureRefresh.STRIP_QUIET_NANOS, max = PredictionCaptureRefresh.STRIP_MAX_NANOS;
        long children = PredictionCaptureRefresh.CHILDREN_MAX_NANOS;
        assertFalse(refresh.ended(key, 0));
        refresh.arrived(key, 0);
        assertFalse(refresh.ended(key, quiet-1), "it still waits for more columns");
        assertTrue(refresh.ended(key, quiet));
        assertTrue(refresh.ended(key, quiet+children-1));
        assertFalse(refresh.ended(key, quiet+children));
        for (long t = quiet/2; t <= max; t += quiet/2) refresh.arrived(key, t);
        assertTrue(refresh.ended(key, max));
        assertFalse(refresh.ended(key, max+children), "columns that keep coming do not prolong it");
        refresh.started(key);
        assertFalse(refresh.ended(key, max));

        refresh.settled(key);
        refresh.arrived(key, 0);
        refresh.changed(key, 1);
        assertFalse(refresh.ended(key, quiet+1), "an edit is no strip");
    }

    @Test void theRefusalOfAnotherRuleIsNotAskedForOnEveryTurn() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        long pause = PredictionCaptureRefresh.PAUSE_NANOS;
        assertFalse(refresh.waits(key, 0));
        refresh.refused(key, 0);
        assertTrue(refresh.waits(key, pause/2));
        assertFalse(refresh.defer(key, pause/2), "the pause is no rule of its own");
        refresh.refused(key, pause/2); // Asking meanwhile does not prolong it.
        assertFalse(refresh.waits(key, pause));

        refresh.refused(key, pause);
        refresh.changed(key, pause+1);
        assertFalse(refresh.waits(key, pause+2), "an edit is asked for at once");
        refresh.refused(key, pause+2);
        refresh.hurry(key);
        assertFalse(refresh.waits(key, pause+3));
        refresh.refused(key, pause+3);
        refresh.started(key);
        assertFalse(refresh.waits(key, pause+4));

        refresh.arrived(key, 0);
        refresh.refused(key, 1);
        assertFalse(refresh.waits(key, PredictionCaptureRefresh.STRIP_QUIET_NANOS), "its own refusal needs no pause");
    }
}
