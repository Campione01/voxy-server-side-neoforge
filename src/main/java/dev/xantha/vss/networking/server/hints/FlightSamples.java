package dev.xantha.vss.networking.server.hints;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/** Pick the next point, not the next full route. A cold RTF lookup already in flight cannot be preempted. */
final class FlightSamples {
    enum Priority {
        URGENT, NEAR, TURN, FAR;

        Priority group() { return this == FAR ? TURN : this; }
    }
    private static final int WORKERS = 2, QUEUED = 4, NEAR_RESERVE = 1;
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(WORKERS, WORKERS, 10, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> {
                var thread = new Thread(task, "vss-flight-height");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY);
                return thread;
            });
    static { POOL.allowCoreThreadTimeOut(true); }

    private static final ArrayList<FlightSamples> queue = new ArrayList<>();
    private static int runners;
    private final Priority priority;
    private final FlightPath line;
    private final IntConsumer sample;
    private final Runnable finish;
    private final CompletableFuture<Void> done = new CompletableFuture<>();
    private final int size;
    private final AtomicInteger remaining;
    private int next;

    private FlightSamples(FlightPath line, Priority priority, int size, IntConsumer sample, Runnable finish) {
        this.line = line;
        this.priority = priority;
        this.size = size;
        this.sample = sample;
        this.finish = finish;
        remaining = new AtomicInteger(size);
    }

    static CompletableFuture<Void> submit(Priority priority, int size, IntConsumer sample) {
        return submit(priority, size, sample, () -> {});
    }

    static CompletableFuture<Void> submit(Priority priority, int size, IntConsumer sample, Runnable finish) {
        return submit(null, priority, size, sample, finish);
    }

    static void stop(FlightPath line) {
        synchronized (queue) {
            line.stopped = true;
            queue.removeIf(job -> job.line == line);
        }
    }

    static void cancel(CompletableFuture<Void> work) {
        synchronized (queue) {
            queue.removeIf(job -> job.done == work);
        }
        work.cancel(false);
    }

    static CompletableFuture<Void> submit(FlightPath line, Priority priority, int size, IntConsumer sample, Runnable finish) {
        var job = new FlightSamples(line, priority, size, sample, finish);
        synchronized (queue) {
            if (line != null && line.stopped) return null;
            // TURN and FAR share capacity but retain their distinct dispatch priorities.
            int limit = switch (priority) {
                case URGENT -> WORKERS;
                case NEAR -> NEAR_RESERVE;
                case TURN, FAR -> QUEUED;
            };
            for (var queued : queue)
                if (queued.priority.group() == priority.group() && --limit == 0) return null;
            int i = 0;
            while (i < queue.size() && queue.get(i).priority.compareTo(priority) <= 0) i++;
            queue.add(i, job);
            while (runners < WORKERS) {
                runners++;
                POOL.execute(FlightSamples::drain);
            }
        }
        return job.done;
    }

    private static void drain() {
        while (true) {
            FlightSamples job;
            int point;
            synchronized (queue) {
                if (queue.isEmpty()) {
                    runners--;
                    return;
                }
                job = queue.getFirst();
                point = job.next++;
                if (job.next == job.size || job.done.isDone()) queue.removeFirst();
            }
            if (job.done.isDone()) continue;
            try {
                job.sample.accept(point);
                if (job.remaining.decrementAndGet() == 0) {
                    job.finish.run();
                    job.done.complete(null);
                }
            } catch (Throwable failure) {
                job.done.completeExceptionally(failure);
            }
        }
    }
}
