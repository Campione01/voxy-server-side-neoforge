package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionGridWait.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

class PredictionGridWaitTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final class Fake implements Producer {
        final Object tile = new Object();
        volatile Consumer<Notice> sink;
        volatile Notice token;
        volatile boolean early, hot, cold;
        volatile String returning = "CONSUMED";
        int requests, reads, closes;
        final CountDownLatch detached = new CountDownLatch(1);
        public AutoCloseable open(Object cache, boolean transfer) {
            cold = transfer;
            return () -> closes++;
        }
        public Object describe(Object scope,int x,int z) { return scope; }
        public boolean ready(Object request) { return hot; }
        public Notice subscribe(Object request,long id,Consumer<Notice> listener, BooleanSupplier surrender,
                                Consumer<Object> consume) {
            requests++;
            sink = listener;
            token = new Notice(null,"PENDING",id,10,20,requests);
            if (!surrender.getAsBoolean()) {
                consume.accept(tile);
                return new Notice(null,"CONSUMED",id,0,0,0);
            }
            if (early) send("READY");
            return token;
        }
        void send(String status) {
            sink.accept(new Notice(tile,status,token.id(),10,20,token.generation()));
        }
        public String resume(Object request, Notice notice, Consumer<Object> consume) {
            assertSame(tile,notice.raw());
            assertTrue(token.matches(notice));
            reads++;
            if (returning.equals("CONSUMED")) consume.accept(tile);
            return returning;
        }
        public void detach(Notice token,boolean timeout) { detached.countDown(); }
    }

    private static final class Fixture implements AutoCloseable {
        final Fake fake = new Fake();
        final PredictionCpuBudget cpu = PredictionCpuBudget.fixed(1);
        final PredictionMemoryBudget memory = new PredictionMemoryBudget(768L << 20,0,()->Long.MAX_VALUE,System::nanoTime,1);
        final PredictionGridWait waits = new PredictionGridWait(fake);
        final PredictionTileManager manager;
        final PredictionTileKey key;
        final AtomicInteger synchronous = new AtomicInteger();
        boolean pressure;
        final FreeTerraForgedSamples cache = new FreeTerraForgedSamples(8192);
        final ThreadPoolExecutor executor;
        Fixture() throws Exception {
            var profile=PredictionTeleportLoadingTest.PROFILE;
            var sampler=new ClientTerrainSampler(profile.seed(),profile) {
                @Override boolean supportsLodGrid() { return true; }
                @Override boolean sampleLodGridRequest(int x,int z,int step,int size,ClientColumnSample[] samples,
                                                       boolean preview,BooleanSupplier valid) {
                    if (pressure) cpu.localGenerationLimit(1,true);
                    return FreeTerraForgedGrid.sample(x,z,step,size,size,samples,0,size,valid,
                            (bx,bz) -> cache.get(bx,bz,()-> {
                                try {
                                    var answer = PredictionGridWait.read(fake,bx,bz);
                                    if (answer == null) synchronous.incrementAndGet();
                                    else assertSame(fake.tile,answer);
                                } catch (RuntimeException | Error e) { throw e; }
                                catch (Throwable e) { throw new AssertionError(e); }
                                return PredictionVoxelFixtures.sample(64);
                            }));
                }
            };
            manager = new PredictionTileManager(Level.OVERWORLD,sampler,memory,null,cpu);
            executor = (ThreadPoolExecutor)get(manager,"executor");
            try { set(manager,"gridWait",waits); }
            catch (NoSuchFieldException old) { /* Baseline executes the same read synchronously. */ }
            set(manager,"unifiedVoxy",true);
            set(manager,"admissionBatch",true);
            key = new PredictionTileKey(Level.OVERWORLD,0,0,manager.layout().levelCount()-1);
            keys(manager,"desiredKeys").add(key);
            keys(manager,"terrainLeaves").add(key);
            keys(manager,"voxyDetailTargets").add(key);
            residents(manager).put(key,PredictionVoxelCacheTest.tile(key,8,false));
        }
        void run() throws Exception {
            invoke(manager,"enqueue",key,0,0,false,false);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while (manager.pendingCount()!=0 && System.nanoTime()<until) Thread.sleep(1);
            assertEquals(0,manager.pendingCount());
        }
        void drain() throws Exception { invoke(manager,"drainGrids",Long.MAX_VALUE); }
        void parked() throws Exception {
            run();
            assertEquals(1,waits.yielded.sum(),"a pending filtered read must exit the fixed pool");
            assertEquals(1,waits.parked.size());
            assertEquals(0,memory.activeBuildCount());
            assertEquals(0,((AtomicInteger)get(manager,"activeDetailBuilds")).get());
            assertEquals(0,((AtomicInteger)get(manager,"activeSurfaceBuilds")).get());
            assertTrue(cpu.diagnostics().contains("active=0,detail=0,localGeneration=" + (pressure ? 1 : 0)
                    + ",queued=0,reserved=0"), cpu.diagnostics());
            assertEquals(8,residents(manager).get(key).cellAxis(),"no partial publication");
            assertEquals(0,synchronous.get());
        }
        @Override public void close() { manager.close(); cache.close(); }
    }

    @Test void lateReceiptReleasesWorkerAndSurvivesRefusal() throws Exception {
        try (var f=new Fixture()) {
            f.parked();
            var second = new CountDownLatch(1);
            f.executor.execute(new PredictionTask(null,0,0,second::countDown));
            assertTrue(second.await(3,TimeUnit.SECONDS));
            f.drain();
            var t = f.waits.parked.get(f.key);
            assertFalse(t.ready);
            f.fake.send("READY"); f.fake.send("READY");
            assertFalse(t.ready, "the producer cannot admit work");
            f.drain();
            assertTrue(t.ready);
            f.drain();
            assertEquals(1,Collections.frequency((Collection<?>)get(f.manager,"voxyDetailWork"),f.key));
            try (var busy=f.cpu.tryAcquire(true)) {
                assertNotNull(busy);
                f.run();
                assertSame(t,f.waits.parked.get(f.key));
            }
            f.fake.hot=true;
            f.run();
            assertEquals(1,f.fake.reads);
            assertEquals(1,f.fake.requests);
            assertTrue(f.waits.parked.isEmpty());
            assertEquals(1L,get(f.manager,"generationEnqueues"));
            assertEquals(1,f.waits.resumed.sum());
            assertEquals(0,f.manager.failedTileCount());
            assertTrue(residents(f.manager).get(f.key).cellAxis()>8);
        }
    }

    @Test void earlyReceiptAndRepeatedDeliveryNeverPublishTwice() throws Exception {
        try (var f=new Fixture()) {
            f.fake.early=true;
            f.parked();
            var ticket=f.waits.parked.get(f.key);
            assertTrue(f.fake.cold);
            assertEquals(1,f.fake.closes);
            f.fake.send("FAILED");
            f.drain();
            assertTrue(ticket.ready);
            assertEquals("READY",ticket.result().status());
            f.fake.returning="EVICTED";
            f.run();
            assertEquals(1,f.fake.reads);
            assertEquals(1,f.fake.requests);
            assertEquals(0,f.synchronous.get());
            assertEquals(8,residents(f.manager).get(f.key).cellAxis());
        }
    }

    @Test void failuresTimeoutAndCancellationAreDistinct() throws Exception {
        for (String mode:List.of("FAILED","CLOSED","EVICTED","replace","pause","navigate","close","expire")) {
            try (var f=new Fixture()) {
                f.parked();
                var t=f.waits.parked.get(f.key);
                switch(mode) {
                    case "replace" -> residents(f.manager).put(f.key,PredictionVoxelCacheTest.tile(f.key,64,true));
                    case "pause" -> f.manager.setPaused(true);
                    case "navigate" -> invoke(f.manager,"abandonOldViewWork");
                    case "close" -> f.manager.close();
                    case "expire" -> {
                        assertTrue(f.waits.wake(t,t.deadline));
                        assertTrue(t.fallback);
                        f.run();
                        assertTrue(f.synchronous.get()>0);
                    }
                    default -> f.fake.send(mode);
                }
                if (!mode.equals("close")) f.drain();
                assertTrue(f.waits.parked.isEmpty(),mode);
                assertTrue(f.fake.detached.await(5,TimeUnit.SECONDS),mode);
                f.fake.send("READY");
                assertEquals(0,f.fake.reads);
                assertEquals(1,f.fake.requests);
                assertEquals(mode.equals("FAILED") ? 1 : 0,f.waits.failed.sum());
            }
        }
    }

    @Test void evictedRechecksFallbackAndInFlightOnly() throws Exception {
        try (var f = new Fixture()) {
            f.pressure = true;
            f.parked();
            assertFalse(f.fake.cold, "real generation waiting: only attach to an existing producer");
            var first = f.fake.sink;
            var old = f.fake.token;
            f.fake.send("EVICTED");
            f.drain();
            f.cpu.observeLocalGeneration(false,0);
            f.pressure = false;
            f.run();
            assertEquals(2,f.fake.requests);
            var second = f.waits.parked.get(f.key);
            assertNotNull(second);
            first.accept(new Notice(null,"READY",old.id(),10,20,old.generation()));
            f.drain();
            assertFalse(second.ready);
            f.fake.send("EVICTED");
            f.drain();
            f.run();
            assertEquals(2,f.fake.requests, "two lost generations must not arm a third transfer");
            assertTrue(f.synchronous.get() > 0);
            assertTrue(f.waits.parked.isEmpty());
            assertTrue(residents(f.manager).get(f.key).cellAxis()>8);
        }
    }

    @Test void capacityAndAbaAreBoundedAcrossManagers() {
        var cpu=PredictionCpuBudget.fixed(12);
        var pool=new PredictionSuspendedSamples();
        var memory=new PredictionMemoryBudget(32L<<20,0,()->Long.MAX_VALUE,System::nanoTime,1);
        var held=new ArrayList<PredictionSuspendedSamples.Hold>();
        for(int i=0;i<8;i++) {
            var hold=pool.reserveGrid(cpu,memory,new ClientColumnSample[10],i<2);
            assertNotNull(hold);
            held.add(hold);
            if(i==1) assertNull(pool.reserveGrid(cpu,memory,new ClientColumnSample[10],true));
        }
        assertNull(new PredictionSuspendedSamples().reserveGrid(cpu,memory,new ClientColumnSample[10],false));
        held.forEach(PredictionSuspendedSamples.Hold::close);
        assertEquals(0L,memory.usedBytes());
        var old = new Mailbox(new AtomicBoolean());
        var fresh = new Mailbox(new AtomicBoolean());
        var late = new Notice(null,"READY",old.id,1,2,3);
        fresh.accept(late);
        assertNull(fresh.terminal.get());
        assertFalse(late.matches(new Notice(null,"PENDING",old.id,1,2,4)));
        assertFalse(late.matches(new Notice(null,"PENDING",old.id,2,2,3)));
    }
}
