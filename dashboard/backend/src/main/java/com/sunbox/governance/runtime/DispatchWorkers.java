package com.sunbox.governance.runtime;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class DispatchWorkers implements AutoCloseable {
    private record Reservation(String taskId, Path worktree, String branch) {
        boolean conflictsWith(Reservation other) {
            return taskId.equals(other.taskId) || worktree.startsWith(other.worktree)
                    || other.worktree.startsWith(worktree) || (!"HEAD".equals(branch) && branch.equals(other.branch));
        }
    }

    private final int limit;
    private final List<Reservation> active = new ArrayList<>();
    private final ExecutorService executor;
    private boolean closed;

    DispatchWorkers(String configuredLimit) {
        limit = switch (configuredLimit == null ? "1" : configuredLimit.strip()) {
            case "1" -> 1;
            case "2" -> 2;
            default -> throw new IllegalArgumentException("NODE_MAX_CONCURRENT_TASKS 须为 1 或 2");
        };
        executor = Executors.newFixedThreadPool(limit);
    }

    synchronized boolean hasCapacity() {
        return !closed && active.size() < limit;
    }

    synchronized boolean tryStart(String taskId, Path canonicalWorktree, String branch, Runnable action) {
        var reservation = new Reservation(taskId, canonicalWorktree, branch);
        if (!hasCapacity() || active.stream().anyMatch(reservation::conflictsWith)) {
            return false;
        }
        active.add(reservation);
        executor.execute(() -> {
            try {
                action.run();
            } finally {
                release(reservation);
            }
        });
        return true;
    }

    private synchronized void release(Reservation reservation) {
        active.remove(reservation);
    }

    @Override
    public synchronized void close() {
        closed = true;
        executor.shutdownNow();
    }
}
