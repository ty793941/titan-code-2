package com.sunbox.governance.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DispatchWorkersTest {
    @TempDir
    Path root;

    @Test
    void defaultAllowsOnlyOneTask() throws Exception {
        try (var workers = new DispatchWorkers(null)) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            assertTrue(workers.tryStart("task-a", root.resolve("a"), "task/a", hold(started, release)));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertFalse(workers.tryStart("task-b", root.resolve("b"), "task/b", () -> {}));
            release.countDown();
        }
    }

    @Test
    void twoIndependentTasksOverlapAndConflictsWait() throws Exception {
        try (var workers = new DispatchWorkers("2")) {
            var first = new CountDownLatch(1);
            var both = new CountDownLatch(2);
            var releaseFirst = new CountDownLatch(1);
            var releaseSecond = new CountDownLatch(1);
            var replacement = new CountDownLatch(1);
            var worktreeA = root.resolve("a");
            var worktreeB = root.resolve("b");

            assertTrue(workers.tryStart("task-a", worktreeA, "task/a", () -> {
                first.countDown();
                hold(both, releaseFirst).run();
            }));
            assertTrue(first.await(2, TimeUnit.SECONDS));
            assertFalse(workers.tryStart("task-a", worktreeB, "task/b", () -> {}));
            assertFalse(workers.tryStart("task-b", worktreeA, "task/b", () -> {}));
            assertFalse(workers.tryStart("task-b", worktreeA.resolve("nested"), "task/b", () -> {}));
            assertFalse(workers.tryStart("task-b", worktreeB, "task/a", () -> {}));
            assertTrue(workers.tryStart("task-b", worktreeB, "task/b", hold(both, releaseSecond)));
            assertTrue(both.await(2, TimeUnit.SECONDS));
            assertFalse(workers.tryStart("task-c", root.resolve("c"), "task/c", () -> {}));

            releaseFirst.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!workers.tryStart("task-c", root.resolve("c"), "task/c", replacement::countDown)
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(replacement.await(2, TimeUnit.SECONDS));
            releaseSecond.countDown();
        }
    }

    @Test
    void rejectsValuesOutsideSupportedRange() {
        assertThrows(IllegalArgumentException.class, () -> new DispatchWorkers("0"));
        assertThrows(IllegalArgumentException.class, () -> new DispatchWorkers("3"));
    }

    private static Runnable hold(CountDownLatch started, CountDownLatch release) {
        return () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        };
    }
}
