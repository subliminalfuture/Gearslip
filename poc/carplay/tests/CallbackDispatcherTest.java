/* SPDX-License-Identifier: GPL-3.0-only */
package app.gearslip.carplay;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Regression coverage for Android delivering callbacks during and after teardown. */
public final class CallbackDispatcherTest {
    private static int checks;
    public static void main(String[] args) {
        List<Throwable> failures = new ArrayList<>();
        int[] ran = {0};
        ArrayDeque<Runnable> queue = new ArrayDeque<>();
        CallbackDispatcher queued = new CallbackDispatcher(queue::add, failures::add);
        queued.execute(() -> ran[0]++);
        queued.close();
        queue.remove().run();
        queued.execute(() -> ran[0]++);
        yes(ran[0] == 0 && queue.isEmpty(), "Ignore queued and newly arriving callbacks after close");

        ExecutorService stopped = Executors.newSingleThreadExecutor();
        stopped.shutdownNow();
        CallbackDispatcher rejected = new CallbackDispatcher(stopped, failures::add);
        rejected.execute(() -> ran[0]++);
        yes(failures.size() == 1 && failures.get(0) instanceof java.util.concurrent.RejectedExecutionException,
                "Report active executor rejection without crashing Android's callback thread");
        rejected.close();
        rejected.execute(() -> ran[0]++);
        yes(failures.size() == 1, "Late callbacks after executor shutdown are harmless");

        CallbackDispatcher direct = new CallbackDispatcher(Runnable::run, failures::add);
        direct.execute(() -> { throw new IllegalStateException("callback failure"); });
        direct.execute(() -> { throw new NoSuchMethodError("API unavailable"); });
        direct.execute(() -> ran[0]++);
        yes(failures.size() == 3 && failures.get(1) instanceof IllegalStateException
                && failures.get(2) instanceof NoSuchMethodError, "Route callback and API errors to session failure");
        yes(ran[0] == 1, "Deliver callbacks during an active session");
        direct.close();
        System.out.println("Callback dispatcher checks passed: " + checks);
    }
    private static void yes(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
    }
}
