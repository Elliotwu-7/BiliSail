package dev.bilisail.bilisail;

import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

final class CarMediaTaskQueue {
    private final ExecutorService executor;
    private final Consumer<Exception> onError;
    private Runnable pending;
    private boolean running;
    private boolean closed;

    CarMediaTaskQueue(ExecutorService executor, Consumer<Exception> onError) {
        this.executor = executor;
        this.onError = onError;
    }

    synchronized void submit(Runnable task) {
        if (closed) return;
        pending = task;
        schedule();
    }

    synchronized void close(Runnable cleanup) {
        if (closed) return;
        closed = true;
        pending = cleanup;
        schedule();
        executor.shutdown();
    }

    private void schedule() {
        if (running) return;
        running = true;
        executor.execute(this::drain);
    }

    private void drain() {
        while (true) {
            Runnable task;
            synchronized (this) {
                task = pending;
                pending = null;
                if (task == null) {
                    running = false;
                    return;
                }
            }
            try {
                task.run();
            } catch (Exception error) {
                onError.accept(error);
            }
        }
    }
}
