/* SPDX-License-Identifier: GPL-3.0-only */
package app.gearslip.carplay;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Android may deliver NSD callbacks after unregistering. Teardown must remain harmless. */
final class CallbackDispatcher implements Executor, AutoCloseable {
    private final Executor executor;
    private final Consumer<Throwable> failure;
    private volatile boolean closed;
    CallbackDispatcher(Executor executor, Consumer<Throwable> failure) {
        this.executor = executor; this.failure = failure;
    }
    @Override public void execute(Runnable command) {
        if (closed) return;
        try {
            executor.execute(() -> {
                if (closed) return;
                try { command.run(); }
                catch (RuntimeException | LinkageError error) { if (!closed) failure.accept(error); }
            });
        } catch (RejectedExecutionException error) { if (!closed) failure.accept(error); }
    }
    @Override public void close() { closed = true; }
}
