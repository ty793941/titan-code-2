package com.sunbox.governance.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeRuntimeTest {
    @TempDir
    Path root;

    @Test
    void validatesLinkedWorktreeRepositoryCommitAndBranch() throws Exception {
        Path repository = Files.createDirectory(root.resolve("repository"));
        Path worktree = root.resolve("second-worktree");
        git(repository, "init", "-q");
        git(repository, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                "commit", "--allow-empty", "-qm", "baseline");
        String commit = git(repository, "rev-parse", "HEAD");
        git(repository, "worktree", "add", "-qb", "task/TASK-1", worktree.toString(), commit);

        var validator = new WorktreeValidator();
        var target = new WorktreeValidator.Binding(repository, worktree, "task/TASK-1", commit);
        assertEquals(worktree.toRealPath(), validator.validate(target));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                new WorktreeValidator.Binding(repository, worktree, "task/TASK-2", commit)));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                new WorktreeValidator.Binding(repository, repository, "task/TASK-1", commit)));
    }

    @Test
    void recoversUnacknowledgedEventsAndRecordsOverflow() throws Exception {
        Path file = root.resolve("events.json");
        var spool = new EventSpool(file, 2, new ObjectMapper());
        var first = spool.append("EXEC-1", "execution.started", Map.of());
        spool.append("EXEC-1", "session.status", Map.of("state", "busy"));
        spool.append("EXEC-1", "execution.completed", Map.of());

        var restarted = new EventSpool(file, 2, new ObjectMapper());
        assertEquals(1, first.sequence());
        assertEquals(2, restarted.batch().events().getFirst().sequence());
        assertEquals(new EventSpool.Gap(1, 1), restarted.batch().gap());

        restarted.acknowledge(2);
        var last = new EventSpool(file, 2, new ObjectMapper()).batch();
        assertEquals(3, last.events().getFirst().sequence());
        assertEquals(null, last.gap());
    }

    private String git(Path directory, String... arguments) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("git", "-C", directory.toString()));
        command.addAll(java.util.List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output.strip();
    }
}
