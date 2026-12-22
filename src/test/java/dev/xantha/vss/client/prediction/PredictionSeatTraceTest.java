package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.regex.Pattern;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PredictionSeatTraceTest {
    private VSSClientConfig saved;
    private PredictionTileKey tile;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void enable() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        PredictionSeatTrace.flush();
        VSSClientConfig.CONFIG.farDiagnostics = true;
        tile = new PredictionTileKey(Level.OVERWORLD, -22, 6, 4);
    }

    @AfterEach void reset() {
        VSSClientConfig.CONFIG.farDiagnostics = false;
        PredictionSeatTrace.flush();
        VSSClientConfig.CONFIG = saved;
    }

    @Test void reservationTransfersToOneRealLeaseAcrossBatches() {
        var budget = PredictionCpuBudget.fixed(1);
        var ticket = budget.tryReserve(true);
        assertEquals("", PredictionSeatTrace.drain(1, true));
        try (ticket; var lease = ticket.acquire(true)) {
            assertNull(budget.tryAcquire(true));
            PredictionSeatTrace.tag(lease, tile, "wide");
            PredictionSeatTrace.segment(lease, true);
            var start = PredictionSeatTrace.drain(2, false);
            assertFalse(start.contains("leaseEnd("), start);
            PredictionSeatTrace.segment(lease, false);
            PredictionSeatTrace.first(tile);
            lease.close();
            lease.close();
            assertEquals("", PredictionSeatTrace.drain(3, false));
            var finish = PredictionSeatTrace.drain(4, true);
            var a = lease.trace;
            assertTrue(a.id > 0);
            assertEquals(1, a.seat);
            String suffix = a.id + ",1," + Thread.currentThread().threadId() + ",wide,minecraft:overworld/-22/6/4";
            long began = time(start, "leaseStart", suffix);
            long region = time(start, "wideStart", suffix);
            long done = time(finish, "wideEnd", suffix);
            long published = time(finish, "first", suffix);
            long ended = time(finish, "leaseEnd", suffix);
            assertTrue(began <= region && region <= done && done <= published && published <= ended);
            assertEquals("", PredictionSeatTrace.drain(5, true));
        }
    }

    @Test void retagsAndSeatReuseNeverAttributeAnotherWorkersPublication() throws Exception {
        var budget = PredictionCpuBudget.fixed(2);
        try (var first = budget.tryAcquire(true); var other = budget.tryAcquire(false)) {
            PredictionSeatTrace.tag(first, tile, "terrain");
            PredictionSeatTrace.tag(other, null, "snow");
            var key = new PredictionTileKey(Level.NETHER, -22, 6, 4);
            PredictionSeatTrace.tag(other, key, "snow");
            PredictionSeatTrace.first(tile);
            Thread worker = Thread.ofPlatform().start(() -> PredictionSeatTrace.first(key));
            worker.join();
            first.close();
            try (var next = budget.tryAcquire(true)) {
                assertEquals(first.trace.seat, next.trace.seat);
                assertNotEquals(other.trace.seat, next.trace.seat);
                assertNotEquals(first.trace.id, next.trace.id);
                var line = PredictionSeatTrace.drain(1, true);
                long thread = Thread.currentThread().threadId();
                String id = other.trace.id + "," + other.trace.seat + "," + thread + ",snow,";
                time(line, "leaseStart", id + "-");
                time(line, "tag", id + "minecraft:the_nether/-22/6/4");
                time(line, "first", "0,0," + thread + ",unleased,minecraft:overworld/-22/6/4");
                time(line, "first", "0,0," + worker.threadId() + ",unleased,minecraft:the_nether/-22/6/4");
            }
        }
    }

    @Test void fullBatchCountsLostEventsAndKeepsLodRefusalsSeparate() {
        for (int i = 0; i < PredictionSeatTrace.MAX_EVENTS + 3; i++) PredictionSeatTrace.first(tile);
        var other = new PredictionTileKey(Level.OVERWORLD, 0, 1, 3);
        PredictionSeatTrace.refused(tile, PredictionSeatTrace.COVERAGE);
        PredictionSeatTrace.refused(tile, PredictionSeatTrace.TURN);
        PredictionSeatTrace.refused(tile, PredictionSeatTrace.TURN);
        PredictionSeatTrace.refused(other, PredictionSeatTrace.SLOT);
        PredictionSeatTrace.refused(other, PredictionSeatTrace.BYTES);
        String line = PredictionSeatTrace.drain(1, true);
        assertTrue(line.contains("clipped=3 refused(coverage/turn/slot/bytes) L3=0/0/1/1 L4=1/2/0/0"), line);
        assertEquals(PredictionSeatTrace.MAX_EVENTS, line.split(" first\\(").length - 1);
        assertEquals("", PredictionSeatTrace.drain(2, true));
    }

    @Test void disablingDropsOnlyTraceStateAndAnOldCloseCannotFreeANewSeat() {
        var budget = PredictionCpuBudget.fixed(2);
        try (var old = budget.tryAcquire(true)) {
            PredictionSeatTrace.refused(tile, PredictionSeatTrace.TURN);
            String before = budget.diagnostics();
            VSSClientConfig.CONFIG.farDiagnostics = false;
            PredictionSeatTrace.report(1);
            try (var off = budget.tryAcquire(true)) {
                assertNull(off.trace);
                PredictionSeatTrace.first(tile);
            }
            assertEquals(before, budget.diagnostics());
            VSSClientConfig.CONFIG.farDiagnostics = true;
            assertEquals("", PredictionSeatTrace.drain(2, true));
            try (var fresh = budget.tryAcquire(true)) {
                old.close();
                PredictionSeatTrace.tag(fresh, tile, "terrain");
                fresh.close();
                String line = PredictionSeatTrace.drain(3, true);
                time(line, "leaseEnd", fresh.trace.id + ",1," + Thread.currentThread().threadId()
                        + ",terrain,minecraft:overworld/-22/6/4");
            }
        }
    }

    private static long time(String line, String event, String suffix) {
        var matcher = Pattern.compile(" " + event + "\\((-?\\d+)," + Pattern.quote(suffix) + "\\)").matcher(line);
        assertTrue(matcher.find(), line);
        long nanos = Long.parseLong(matcher.group(1));
        assertFalse(matcher.find(), line);
        return nanos;
    }
}
