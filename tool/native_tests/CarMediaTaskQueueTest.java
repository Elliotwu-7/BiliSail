package dev.bilisail.bilisail;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class CarMediaTaskQueueTest {
    public static void main(String[] arguments) throws Exception {
        coalescesPendingWork();
        cleanupIsLastAndClosesQueue();
        runsOffCallerThreadAndSurvivesFailure();
        System.out.println("CarMediaTaskQueue: 3 tests passed");
    }

    private static void coalescesPendingWork() {
        TestExecutor executor = new TestExecutor();
        List<Integer> calls = new ArrayList<>();
        CarMediaTaskQueue queue = new CarMediaTaskQueue(executor, error -> {
            throw new AssertionError(error);
        });
        for (int index = 0; index < 1000; index++) {
            final int value = index;
            queue.submit(() -> calls.add(value));
        }
        require(executor.tasks.size() == 1, "unbounded executor backlog");
        require(calls.isEmpty(), "work ran on caller");
        executor.tasks.remove(0).run();
        require(calls.equals(List.of(999)), "latest payload not selected");
        queue.submit(() -> calls.add(1000));
        executor.tasks.remove(0).run();
        require(calls.equals(List.of(999, 1000)), "queue failed to restart");
    }

    private static void cleanupIsLastAndClosesQueue() {
        TestExecutor executor = new TestExecutor();
        List<String> calls = new ArrayList<>();
        CarMediaTaskQueue queue = new CarMediaTaskQueue(executor, error -> {
            throw new AssertionError(error);
        });
        queue.submit(() -> calls.add("obsolete"));
        queue.close(() -> calls.add("cleanup"));
        queue.submit(() -> calls.add("late"));
        queue.close(() -> calls.add("duplicate"));
        executor.tasks.remove(0).run();
        require(calls.equals(List.of("cleanup")), "stale work survived close");
        require(executor.isShutdown(), "worker not shut down");
    }

    private static void runsOffCallerThreadAndSurvivesFailure() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        List<String> calls = new ArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        CarMediaTaskQueue queue = new CarMediaTaskQueue(executor, error -> calls.add("error"));
        try {
            queue.submit(() -> {
                require(Thread.currentThread() != caller, "worker ran inline");
                started.countDown();
                try {
                    require(release.await(5, TimeUnit.SECONDS), "release timeout");
                } catch (InterruptedException error) {
                    throw new RuntimeException(error);
                }
                calls.add("running");
                CarMediaTaskQueueTest.<RuntimeException>raise(new IOException("synthetic"));
            });
            require(started.await(5, TimeUnit.SECONDS), "worker did not start");
            queue.submit(() -> calls.add("stale"));
            queue.close(() -> calls.add("cleanup"));
            release.countDown();
            require(executor.awaitTermination(5, TimeUnit.SECONDS), "worker did not stop");
            require(calls.equals(List.of("running", "error", "cleanup")), "cleanup ordering failed");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static <Failure extends Throwable> void raise(Throwable error) throws Failure {
        throw (Failure) error;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class TestExecutor extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();
        private boolean shutdown;
        @Override public void execute(Runnable task) { tasks.add(task); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown && tasks.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }
    }
}
