package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionGridWait.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

class PredictionGridTimingTest {
    private VSSClientConfig saved;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void enable() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.farDiagnostics = true;
    }
    @AfterEach void restore() { VSSClientConfig.CONFIG = saved; }

    private static final class Fixture implements Producer {
        final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD,1,2,3);
        final Stamp stamp = new Stamp(key,null,null,1,2,3,4,5,1,1,false,false);
        final PredictionMemoryBudget memory = new PredictionMemoryBudget(32L << 20,0,() -> Long.MAX_VALUE,System::nanoTime);
        final ArrayList<String> lines = new ArrayList<>();
        long now = 10;
        int reads;
        final PredictionGridWait waits = new PredictionGridWait(this,() -> { reads++; return now; },lines::add);
        boolean early;

        public AutoCloseable open(Object cache,boolean transfer) { return () -> {}; }
        public Object describe(Object scope,int x,int z) { return scope; }
        public boolean ready(Object request) { return false; }
        public Notice subscribe(Object request,long id,Consumer<Notice> sink,BooleanSupplier surrender,
                                Consumer<Object> consume) {
            if (early) {
                now = 20;
                sink.accept(new Notice(null,"READY",id,1,2,3));
            }
            boolean pending = surrender.getAsBoolean();
            if (!pending) consume.accept(this);
            return new Notice(null,pending ? "PENDING" : "CONSUMED",id,1,2,3);
        }
        public String resume(Object request,Notice notice,Consumer<Object> consume) { throw new AssertionError(); }
        public void detach(Notice ticket,boolean timeout) {}

        Attempt attempt() {
            return waits.new Attempt(stamp,PredictionCpuBudget.fixed(1),new PredictionSuspendedSamples(),
                    memory,0,0,false,false,new ClientColumnSample[1],null);
        }
        Ticket park() throws Exception {
            try (var attempt = attempt()) {
                assertThrows(Yield.class,() -> attempt.read(this,0,0,0,() -> true));
                var ticket = attempt.next;
                now = 30;
                waits.released(ticket);
                ticket.released = true;
                waits.parked.put(key,ticket);
                return ticket;
            }
        }
        String onlyLine(Ticket ticket) {
            assertEquals(0L,memory.usedBytes());
            assertEquals(1,lines.size());
            String line = lines.getFirst();
            assertTrue(line.contains("ticketId=" + ticket.mailbox.id + " "),line);
            return line;
        }
    }

    @Test void earlyNoticeAndRepeatedSweepSettleOnlyOnce() throws Exception {
        var f = new Fixture();
        f.early = true;
        var t = f.park();
        f.now = 35;
        t.mailbox.accept(new Notice(null,"FAILED",t.mailbox.id,1,2,3));
        f.now = 40;
        assertTrue(f.waits.wake(t,f.now));
        f.now = 55;
        assertFalse(f.waits.wake(t,f.now));
        assertTrue(f.lines.isEmpty());
        f.now = 70;
        assertSame(t,f.waits.take(f.stamp));
        assertNull(f.waits.take(f.stamp));
        f.waits.cancel(f.key);
        String line = f.onlyLine(t);
        assertTrue(line.endsWith("status=READY submitNanos=10 releaseNanos=30 notifyNanos=20"
                + " readyNanos=40 takeNanos=70 cancelNanos=null readyQueueNanos=30"),line);
    }

    @Test void cancelWhileQueuedStopsTheReadyClock() throws Exception {
        var f = new Fixture();
        var t = f.park();
        f.now = 50;
        t.mailbox.accept(new Notice(null,"READY",t.mailbox.id,1,2,3));
        f.now = 60;
        assertTrue(f.waits.wake(t,f.now));
        f.now = 75;
        f.waits.clear();
        assertNull(f.waits.take(f.stamp));
        String line = f.onlyLine(t);
        assertTrue(line.endsWith("notifyNanos=50 readyNanos=60 takeNanos=null cancelNanos=75 readyQueueNanos=15"),line);
    }

    @Test void timeoutIgnoresLateDeliveryAndDoesNotInventReadyTime() throws Exception {
        var f = new Fixture();
        var t = f.park();
        assertTrue(f.waits.wake(t,t.deadline));
        f.now = t.deadline + 1;
        t.mailbox.accept(new Notice(null,"READY",t.mailbox.id,1,2,3));
        assertSame(t,f.waits.take(f.stamp));
        String line = f.onlyLine(t);
        assertTrue(line.contains("status=TIMEOUT submitNanos=10 releaseNanos=30 notifyNanos=null readyNanos=null"),line);
        assertTrue(line.endsWith("readyQueueNanos=null"),line);
    }

    @Test void synchronousClaimDoesNotAlsoSettleAParkedTicket() throws Throwable {
        var f = new Fixture();
        f.early = true;
        try (var attempt = f.attempt()) {
            assertSame(f,attempt.read(f,0,0,0,() -> false));
            assertNull(attempt.next);
        }
        assertTrue(f.lines.isEmpty());
        assertEquals(0L,f.memory.usedBytes());
    }

    @Test void disabledDoesNotReadTheTimingClockOrReport() throws Exception {
        VSSClientConfig.CONFIG.farDiagnostics = false;
        var f = new Fixture();
        f.early = true;
        var t = f.park();
        assertTrue(f.waits.wake(t,40));
        assertSame(t,f.waits.take(f.stamp));
        assertEquals(0,f.reads);
        assertTrue(f.lines.isEmpty());
    }
}
