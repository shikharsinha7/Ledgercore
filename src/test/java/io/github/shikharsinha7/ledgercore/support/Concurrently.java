package io.github.shikharsinha7.ledgercore.support;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

/**
 * Runs the same task on N threads that all start at the same instant. A {@link CyclicBarrier} holds every thread
 * until the last one is ready, then releases them together, so they really collide instead of trickling in one after
 * another as threads get created.
 */
public final class Concurrently {

    private Concurrently() {
    }

    /**
     * Runs {@code task.apply(i)} for i = 0..threads-1, all released together, and returns the results in thread order.
     * If any thread threw, fails with every error attached: in these tests a thrown exception is never an acceptable
     * outcome (a business refusal is a result, not an exception).
     */
    public static <T> List<T> run(int threads, IntFunction<T> task) {
        return run(threads, Duration.ofSeconds(60), task);
    }

    /** The same, for longer runs: waits up to {@code timeout} for the threads to finish. */
    public static <T> List<T> run(int threads, Duration timeout, IntFunction<T> task) {
        CyclicBarrier startTogether = new CyclicBarrier(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int thread = i;
                futures.add(executor.submit(() -> {
                    startTogether.await(10, TimeUnit.SECONDS);
                    return task.apply(thread);
                }));
            }
            List<T> results = new ArrayList<>();
            AssertionError failures = null;
            for (Future<T> future : futures) {
                try {
                    results.add(future.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
                } catch (Exception e) {
                    if (failures == null) {
                        failures = new AssertionError("a thread threw instead of returning a result");
                    }
                    failures.addSuppressed(e);
                }
            }
            if (failures != null) {
                throw failures;
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }
}
