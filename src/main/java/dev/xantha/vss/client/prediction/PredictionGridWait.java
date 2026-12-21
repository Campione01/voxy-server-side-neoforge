package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Optional Legacy adapter. Only an immutable grid and a notification token may leave the worker. */
final class PredictionGridWait {
    interface Reader {
        Object read(Object cache, int x, int z, int index, BooleanSupplier surrender) throws Throwable;
    }

    static final class Yield extends RuntimeException {
        Yield() { super(null, null, false, false); }
    }

    private static final class Column implements AutoCloseable {
        final Reader reader;
        int index = -1, x, z;
        boolean attempted;
        BooleanSupplier surrender;
        Column(Reader reader) { this.reader = reader; }
        @Override public void close() { LOCAL.remove(); }
    }

    private static final ThreadLocal<Column> LOCAL = new ThreadLocal<>();
    static AutoCloseable install(Reader reader) {
        if (LOCAL.get() != null) throw new IllegalStateException("Nested filtered grid");
        var column = new Column(reader);
        LOCAL.set(column);
        return column;
    }
    static boolean resumingGrid(ClientColumnSample[] samples) {
        var c = LOCAL.get();
        return c != null && c.reader instanceof Attempt a && a.prior != null && a.grid == samples;
    }

    static boolean active() {
        var c = LOCAL.get();
        return c != null && c.index < 0;
    }
    static void beginColumn(int index, int x, int z) {
        var c = LOCAL.get();
        c.index = index;
        c.x = x;
        c.z = z;
        c.attempted = false;
    }
    static void endColumn() {
        var c = LOCAL.get();
        c.index = -1;
        c.surrender = null;
    }
    static boolean accepts(int x, int z) {
        var c = LOCAL.get();
        return c != null && c.index >= 0 && c.x == x && c.z == z && !c.attempted && c.surrender == null;
    }
    static void owner(BooleanSupplier surrender) { LOCAL.get().surrender = surrender; }
    static Object read(Object cache, int x, int z) throws Throwable {
        var c = LOCAL.get();
        if (c == null || c.index < 0 || c.surrender == null || c.attempted) return null;
        // Do not transfer a neighbour read, or a later read inside a surface rule.
        c.attempted = true;
        return x == c.x && z == c.z ? c.reader.read(cache,x,z,c.index,c.surrender) : null;
    }

    record Notice(Object raw, String status, long id, long context, long key, long generation, Long notifiedNanos) {
        Notice(Object raw, String status, long id, long context, long key, long generation) {
            this(raw,status,id,context,key,generation,null);
        }
        boolean matches(Notice ticket) {
            return id == ticket.id && context == ticket.context && key == ticket.key
                    && generation == ticket.generation;
        }
    }

    interface Producer {
        AutoCloseable open(Object cache, boolean transfer) throws Throwable;
        Object describe(Object scope, int x, int z) throws Throwable;
        boolean ready(Object request) throws Throwable;
        Notice subscribe(Object request, long id, Consumer<Notice> sink, BooleanSupplier surrender,
                         Consumer<Object> consume) throws Throwable;
        String resume(Object request, Notice notice, Consumer<Object> consume) throws Throwable;
        void detach(Notice ticket, boolean timeout);
    }

    private static final class Legacy implements Producer {
        private final Method open, describe, peek, subscribe, consume, cancel, expire;
        private final Method status, ticket, epoch, key, generation;
        Legacy() throws ReflectiveOperationException {
            String name = "com.localcompat.vssrtfcompat.LegacyTileNotify";
            var loader = PredictionGridWait.class.getClassLoader();
            var bridge = Class.forName(name, false, loader);
            var decision = Class.forName(name + "$Decision", false, loader);
            open = bridge.getMethod("openScope", Object.class, boolean.class);
            describe = bridge.getMethod("describeNext", Object.class, int.class, int.class, boolean.class);
            peek = bridge.getMethod("peekReady", Object.class);
            subscribe = bridge.getMethod("trySubscribe", Object.class, long.class, Consumer.class,
                    BooleanSupplier.class, Consumer.class);
            consume = bridge.getMethod("consumeReady", Object.class, Object.class, Consumer.class);
            cancel = bridge.getMethod("unsubscribe", Object.class);
            expire = bridge.getMethod("expire", Object.class);
            status = decision.getMethod("status");
            ticket = decision.getMethod("ticketId");
            epoch = decision.getMethod("contextEpoch");
            key = decision.getMethod("key");
            generation = decision.getMethod("generation");
            decision.getMethod("readyNanos");
        }
        private static Object call(Method method, Object... args) throws Throwable {
            try { return method.invoke(null, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        }
        private Notice notice(Object value) throws ReflectiveOperationException {
            return new Notice(value, (String)status.invoke(value), (long)ticket.invoke(value),
                    (long)epoch.invoke(value), (long)key.invoke(value), (long)generation.invoke(value));
        }
        public AutoCloseable open(Object cache, boolean transfer) throws Throwable {
            return (AutoCloseable) call(open,cache,transfer);
        }
        public Object describe(Object scope, int x, int z) throws Throwable {
            return call(describe,scope,x,z,true);
        }
        public boolean ready(Object request) throws Throwable { return (boolean)call(peek,request); }
        public Notice subscribe(Object request, long id, Consumer<Notice> sink, BooleanSupplier surrender,
                                Consumer<Object> accept) throws Throwable {
            Consumer<Object> receiver = raw -> {
                try { sink.accept(notice(raw)); }
                catch (ReflectiveOperationException | RuntimeException ignored) { /* deadline sweep owns recovery */ }
            };
            return notice(call(subscribe,request,id,receiver,surrender,accept));
        }
        public String resume(Object request, Notice notice, Consumer<Object> accept) throws Throwable {
            return (String) call(consume,request,notice.raw,accept);
        }
        public void detach(Notice subscription, boolean timeout) {
            try { call(timeout ? expire : cancel,subscription.raw); }
            catch (Throwable failure) {
                if (failure instanceof VirtualMachineError fatal) throw fatal;
                VSSLogger.warn("VSS Legacy wait detach failed: " + failure);
            }
        }
    }

    private static Producer resolve() {
        try {
            var api = new Legacy();
            VSSLogger.info("VSS Legacy grid wait API available");
            return api;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            VSSLogger.info("VSS Legacy grid wait API unavailable; using synchronous reads");
            return null;
        }
    }
    static final Producer DEFAULT = resolve();

    private static final AtomicLong IDS = new AtomicLong();
    private static final long DEADLINE = 5_000_000_000L;
    final Producer producer;
    final Map<PredictionTileKey, Ticket> parked = new LinkedHashMap<>(); // manager monitor
    final LongAdder yielded = new LongAdder(), resumed = new LongAdder(), timedOut = new LongAdder(),
            stale = new LongAdder(), failed = new LongAdder(), refused = new LongAdder();
    final AtomicBoolean notified = new AtomicBoolean();
    private final LongSupplier clock;
    private final Consumer<String> report;
    PredictionGridWait(Producer producer) { this(producer,System::nanoTime,VSSLogger::warn); }
    PredictionGridWait(Producer producer, LongSupplier clock, Consumer<String> report) {
        this.producer = producer;
        this.clock = clock;
        this.report = report;
    }

    private static boolean diagnostics() {
        var config = VSSClientConfig.CONFIG;
        return config != null && config.farDiagnostics;
    }

    record Stamp(PredictionTileKey key, ClientTerrainSampler sampler, VssLodLayout layout,
                 long navigation, long revision, long capture, int settings,
                 long base, int axis, int step, boolean basic, boolean preview) {}

    // No request, scope, pooled tile, worker, or manager in the producer's callback.
    static final class Mailbox implements Consumer<Notice> {
        final long id = IDS.incrementAndGet();
        final AtomicReference<Notice> terminal = new AtomicReference<>();
        private final AtomicBoolean notified;
        private final LongSupplier clock;
        Mailbox(AtomicBoolean notified) { this(notified,null); }
        Mailbox(AtomicBoolean notified, LongSupplier clock) {
            this.notified = notified;
            this.clock = clock;
        }
        @Override public void accept(Notice notice) {
            if (notice == null || notice.id != id) return;
            // Publish the timestamp in the same CAS as the notice, including a callback inside subscribe.
            if (clock != null && diagnostics()) notice = new Notice(notice.raw,notice.status,notice.id,
                    notice.context,notice.key,notice.generation,clock.getAsLong());
            if (terminal.compareAndSet(null, notice)) notified.set(true);
        }
    }

    private static final class Timing {
        final long submitted;
        Long released, ready;
        Timing(long submitted) { this.submitted = submitted; }
    }

    static final class Ticket {
        final Stamp stamp;
        final long enqueue, deadline;
        final int priority, index, stalls;
        final boolean renderer;
        final Mailbox mailbox;
        final ClientColumnSample[] samples;
        final PredictionSuspendedSamples.Hold hold;
        Notice subscription;
        private Timing timing;
        boolean released, ready, fallback;
        Ticket(Stamp stamp, long enqueue, int priority, boolean renderer, int index, Ticket prior,
               ClientColumnSample[] samples, PredictionSuspendedSamples.Hold hold, Mailbox mailbox) {
            this.stamp = stamp;
            this.enqueue = enqueue;
            this.priority = priority;
            this.renderer = renderer;
            this.index = index;
            this.samples = samples;
            this.hold = hold;
            this.mailbox = mailbox;
            deadline = prior == null ? System.nanoTime()+DEADLINE : prior.deadline;
            stalls = prior != null && prior.index == index ? prior.stalls+1 : 1;
        }
        Notice result() {
            var value = mailbox.terminal.get();
            return value != null && value.matches(subscription) ? value : null;
        }
    }

    // A terminal eviction or a lost race at consumeReady requires a new demand
    // decision. Retain only the cursor across those decisions, never the payload.
    private record Lost(Stamp stamp,int index,int strikes,long deadline) {}
    private final LinkedHashMap<PredictionTileKey,Lost> lost = new LinkedHashMap<>();

    synchronized void lost(Stamp stamp, int index, long deadline) {
        var old = lost.get(stamp.key());
        int strikes = old != null && old.stamp.equals(stamp) && old.index==index ? old.strikes+1 : 1;
        lost.put(stamp.key(),new Lost(stamp,index,strikes,deadline));
        if (lost.size()>8) lost.pollFirstEntry();
    }

    private synchronized Lost previousLoss(Stamp stamp) {
        var value = lost.get(stamp.key());
        return value != null && value.stamp.equals(stamp) ? value : null;
    }

    private void detach(Ticket t, boolean timeout) {
        var token = t.subscription;
        if (token != null) {
            // The manager owns its queues, the adapter owns its subscription lock.
            // Never call into the adapter while holding the manager monitor.
            PredictionClientPreparation.WORKER.execute(() -> producer.detach(token,timeout));
        }
    }

    void cancel(PredictionTileKey key) {
        Ticket t = parked.remove(key);
        if (t == null) return;
        discard(t);
    }
    void discard(Ticket t) {
        t.hold.close();
        settle(t,false);
        if (!t.fallback) detach(t,false);
        stale.increment();
    }
    void clear() {
        synchronized (this) { lost.clear(); }
        while (!parked.isEmpty()) cancel(parked.keySet().iterator().next());
        notified.set(false);
    }

    // The manager releases build resources even when the ticket is already obsolete.
    void released(Ticket t) {
        if (t.timing != null && diagnostics()) t.timing.released = clock.getAsLong();
    }

    // Only the manager settles a pending subscription. A synchronous claim never parks a grid.
    private void settle(Ticket t, boolean taken) {
        var timing = t.timing;
        if (timing == null) return;
        t.timing = null;
        if (!diagnostics()) return;
        var notice = t.fallback ? null : t.result();
        long end = clock.getAsLong();
        var key = t.stamp.key();
        report.accept("VSS grid wait: ticketId=" + t.mailbox.id + " dimension=" + key.dimension().location()
                + " key=" + key.tileX() + "/" + key.tileZ() + "/" + key.lod()
                + " status=" + (t.fallback ? "TIMEOUT" : notice == null ? "PENDING" : notice.status)
                + " submitNanos=" + timing.submitted + " releaseNanos=" + timing.released
                + " notifyNanos=" + (notice == null ? null : notice.notifiedNanos)
                + " readyNanos=" + timing.ready + " takeNanos=" + (taken ? end : null)
                + " cancelNanos=" + (taken ? null : end)
                + " readyQueueNanos=" + (timing.ready == null ? null : end - timing.ready));
    }

    // Owner sweep. RELEASED is set only after pending and every build resource have gone.
    boolean wake(Ticket t, long now) {
        if (!t.released || t.ready) return false;
        Notice notice = t.result();
        if (notice == null && now - t.deadline < 0) return false;
        if (notice != null && "EVICTED".equals(notice.status)) lost(t.stamp,t.index,t.deadline);
        if (notice == null) {
            timedOut.increment();
            t.fallback = true;
            detach(t,true);
        }
        t.ready = true;
        if (t.timing != null && notice != null && "READY".equals(notice.status) && diagnostics())
            t.timing.ready = clock.getAsLong();
        return true;
    }

    Ticket take(Stamp stamp) {
        Ticket t = parked.get(stamp.key());
        if (t == null) return null;
        if (!stamp.equals(t.stamp) || !t.ready) {
            cancel(stamp.key());
            return null;
        }
        parked.remove(stamp.key());
        t.hold.close();
        settle(t,true);
        resumed.increment();
        return t;
    }

    Map<String,Long> stats() {
        return Map.of("yielded",yielded.sum(),"resumed",resumed.sum(),"timeouts",timedOut.sum(),
                "stale",stale.sum(),"failed",failed.sum(),"capacity",refused.sum(),"outstanding",(long)parked.size());
    }

    /** One worker invocation. A synchronous consumption belongs to this stack only. */
    final class Attempt implements Reader, AutoCloseable {
        final Stamp stamp;
        private final PredictionCpuBudget cpu;
        private final PredictionSuspendedSamples pool;
        private final PredictionMemoryBudget memory;
        private final long enqueue;
        private final int priority;
        private final boolean renderer, far;
        private final ClientColumnSample[] grid;
        private final Ticket prior;
        private final Lost loss;
        private boolean consumed, transfer;
        private Object boundCache;
        private AutoCloseable scope;
        private final AutoCloseable installed;
        Ticket next;

        Attempt(Stamp stamp, PredictionCpuBudget cpu, PredictionSuspendedSamples pool,
                PredictionMemoryBudget memory, long enqueue, int priority, boolean renderer,
                boolean far, ClientColumnSample[] grid, Ticket prior) {
            this.stamp = stamp;
            this.cpu = cpu;
            this.pool = pool;
            this.memory = memory;
            this.enqueue = enqueue;
            this.priority = priority;
            this.renderer = renderer;
            this.far = far;
            this.grid = grid;
            this.prior = prior;
            this.loss = previousLoss(stamp);
            installed = install(this);
        }

        @Override public Object read(Object cache, int x, int z, int index, BooleanSupplier surrender) throws Throwable {
            if (prior != null && prior.fallback) return null;
            if (loss != null && prior == null && (loss.strikes >= 2 || System.nanoTime() >= loss.deadline))
                return null;
            if (boundCache == null) {
                boundCache = cache;
                transfer = cpu.allowColdTransfer(far);
                scope = producer.open(cache,transfer);
            }
            boolean resuming = !consumed && prior != null && prior.index == index;
            if (scope == null || boundCache != cache) {
                if (resuming) throw new Withdraw("CLOSED");
                return null;
            }
            Object request = producer.describe(scope,x,z);
            if (request == null) {
                if (resuming) throw new Withdraw("CLOSED");
                return null;
            }
            // The original column may now be supplied by a capture or another owner.
            if (resuming) {
                consumed = true;
                Object[] tile = new Object[1];
                String status = producer.resume(request,prior.result(), value -> tile[0] = value);
                if ("CONSUMED".equals(status)) return Objects.requireNonNull(tile[0]);
                if ("EVICTED".equals(status)) lost(stamp,index,prior.deadline);
                throw new Withdraw(status);
            }
            if (prior != null && (prior.stalls >= 2 || System.nanoTime()-prior.deadline >= 0)) return null;
            if (producer.ready(request)) return null;
            var hold = pool.reserveGrid(cpu,memory,grid,far);
            if (hold == null) { refused.increment(); return null; }
            try {
                var mailbox = new Mailbox(notified,diagnostics() ? clock : null);
                var ticket = new Ticket(stamp,enqueue,priority,renderer,index,prior,grid,hold,mailbox);
                Object[] tile = new Object[1];
                long submitted = mailbox.clock == null ? 0L : clock.getAsLong();
                Notice result = producer.subscribe(request,mailbox.id,mailbox,surrender,value -> tile[0] = value);
                switch (result.status) {
                    case "PENDING" -> {
                        if (mailbox.clock != null) ticket.timing = new Timing(submitted);
                        ticket.subscription = result;
                        next = ticket;
                        throw new Yield();
                    }
                    case "CONSUMED" -> { return Objects.requireNonNull(tile[0]); }
                    case "BYPASS", "READY", "BUSY" -> { return null; }
                    case "EVICTED", "CLOSED" -> {
                        if ("EVICTED".equals(result.status)) lost(stamp,index,ticket.deadline);
                        throw new Withdraw(result.status);
                    }
                    default -> throw new IllegalStateException("Legacy filtered request " + result.status);
                }
            } finally {
                if (next == null) hold.close();
            }
        }
        @Override public void close() throws Exception {
            try { installed.close(); }
            finally { if (scope != null) scope.close(); }
        }
    }

    static final class Withdraw extends java.util.concurrent.CancellationException {
        Withdraw(String reason) { super(reason); }
    }
}
