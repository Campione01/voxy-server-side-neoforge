package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** World-owned immutable columns, shared by LODs. A cancelled query never becomes a cached answer. */
final class FreeTerraForgedSamples implements AutoCloseable {
    private final int capacity;
    private final Long2ObjectLinkedOpenHashMap<ClientColumnSample> answers = new Long2ObjectLinkedOpenHashMap<>(256);
    private final ConcurrentHashMap<Long, CompletableFuture<ClientColumnSample>> pending = new ConcurrentHashMap<>();
    private final LongAdder hits = new LongAdder(), loads = new LongAdder(), waits = new LongAdder();
    private final LongAdder evictions = new LongAdder(), failures = new LongAdder();
    private final LongAdder loadNanos = new LongAdder(), waitNanos = new LongAdder();
    private boolean closed;

    FreeTerraForgedSamples(int capacity) { this.capacity = capacity; }

    ClientColumnSample cached(int x, int z) {
        long key = (long) x << 32 | z & 0xffffffffL;
        synchronized (answers) {
            check();
            var cached = answers.getAndMoveToLast(key);
            if (cached != null) hits.increment();
            return cached;
        }
    }

    // A synchronous reader that has joined must receive the original result
    // (or error). A reader that loses the race retries against the new owner.
    private final class Flight extends CompletableFuture<ClientColumnSample> implements BooleanSupplier {
        private final long key;
        private boolean shared, withdrawn;
        private volatile CompletableFuture<Void> progress;

        Flight(long key) { this.key = key; }

        synchronized boolean yieldOrShare() {
            if (withdrawn) return false;
            // Publish the signal before testing completion. A grid follower must
            // recheck the owner on wake and must not prevent a cold handoff.
            if (progress == null) progress = new CompletableFuture<>();
            if (!isDone()) PredictionGridWait.yieldIfPending(progress);
            shared = true;
            return true;
        }

        void signalProgress() {
            var signal = progress;
            if (signal != null) signal.complete(null);
        }

        @Override public synchronized boolean getAsBoolean() {
            if (shared || withdrawn || isDone() || !pending.remove(key, this)) return false;
            withdrawn = true;
            signalProgress();
            return true;
        }
    }

    ClientColumnSample get(int x, int z, Supplier<ClientColumnSample> query) {
        long key = (long) x << 32 | z & 0xffffffffL;
        CompletableFuture<ClientColumnSample> future;
        while (true) {
            var hit = cached(x, z);
            if (hit != null) return hit;
            future = LegacyGridWait.accepts(x, z) ? new Flight(key) : new CompletableFuture<>();
            var previous = pending.putIfAbsent(key, future);
            if (previous == null) break;
            if (previous instanceof Flight flight && !flight.yieldOrShare()) continue;
            long started = System.nanoTime();
            boolean yielded = false;
            try { return PredictionBackendReadiness.await(previous); }
            catch (PredictionGridWait wait) {
                yielded = true;
                throw wait;
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error error) throw error;
                throw failure;
            } finally {
                if (!yielded) {
                    waits.increment();
                    waitNanos.add(System.nanoTime() - started);
                }
            }
        }
        try {
            // An answer may have been published between the first lookup and becoming the owner.
            ClientColumnSample result;
            synchronized (answers) { check(); result = answers.getAndMoveToLast(key); }
            if (result == null) {
                long started = System.nanoTime();
                if (future instanceof Flight flight) LegacyGridWait.owner(flight);
                try { result = query.get(); loads.increment(); }
                finally {
                    if (future instanceof Flight) LegacyGridWait.owner(null);
                    loadNanos.add(System.nanoTime() - started);
                }
            } else hits.increment();
            synchronized (answers) {
                check(); answers.putAndMoveToLast(key, result);
                while (answers.size() > capacity) { answers.removeFirst(); evictions.increment(); }
            }
            future.complete(result);
            return result;
        } catch (LegacyGridWait.Yield handoff) {
            // Only a withdrawn flight can yield. The old finally must not
            // remove a replacement flight for the same coordinates.
            if (future instanceof Flight flight && flight.withdrawn) throw handoff;
            var failure = new IllegalStateException("Unowned column handoff", handoff);
            future.completeExceptionally(failure);
            throw failure;
        } catch (RuntimeException | Error failure) {
            failures.increment();
            future.completeExceptionally(failure); throw failure;
        } finally {
            pending.remove(key, future);
            if (future instanceof Flight flight) flight.signalProgress();
        }
    }

    private void check() {
        if (closed || Thread.currentThread().isInterrupted()) throw new CancellationException("FTF column query cancelled");
    }
    java.util.Map<String, Long> performanceSnapshot() {
        synchronized (answers) {
            return java.util.Map.of("entries", (long) answers.size(), "hits", hits.sum(), "loads", loads.sum(),
                    "waits", waits.sum(), "evictions", evictions.sum(),
                    "loadNanos", loadNanos.sum(), "waitNanos", waitNanos.sum());
        }
    }

    String diagnostics() {
        synchronized (answers) {
            return "entries=" + answers.size() + ",capacity=" + capacity + ",hits=" + hits.sum()
                    + ",loads=" + loads.sum() + ",waits=" + waits.sum()
                    + ",evictions=" + evictions.sum() + ",failures=" + failures.sum();
        }
    }
    @Override public void close() {
        synchronized (answers) { closed = true; answers.clear(); }
        pending.forEach((key, future) -> {
            future.completeExceptionally(new CancellationException("FTF sampler closed"));
            if (future instanceof Flight flight) flight.signalProgress();
        });
    }
}
