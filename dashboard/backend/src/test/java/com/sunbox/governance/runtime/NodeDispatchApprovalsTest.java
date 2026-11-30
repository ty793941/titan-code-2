package com.sunbox.governance.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeDispatchApprovalsTest {
    @TempDir
    Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void requiresLocalApprovalAndKeepsCenterSuppliedExecutionIdentityOnly() throws Exception {
        var approvals = new NodeDispatchApprovals(directory, "repo-1", "provider-1", "model-1", json);
        var dispatch = json.createObjectNode().put("task_id", "task-1").put("execution_id", "execution-1")
                .put("task_version", 4).put("repository_id", "repo-1").put("task_type", "implementation")
                .put("base_commit", "a".repeat(40)).put("model", "remote-untrusted");
        assertTrue(approvals.resolve(dispatch).isEmpty());
        Files.writeString(directory.resolve("task-1.txt"), "修正文案。");
        Files.writeString(directory.resolve("task-1.json"), """
                {"base_commit":"%s","worktree_path":"/local/worktree","branch_name":"task/task-1"}
                """.formatted("a".repeat(40)));
        var task = approvals.resolve(dispatch).orElseThrow();
        assertEquals("model-1", task.path("model").asText());
        assertEquals("execution-1", task.path("execution_id").asText());
        assertEquals("/local/worktree", task.path("worktree_path").asText());
        dispatch.put("base_commit", "b".repeat(40));
        assertThrows(IllegalArgumentException.class, () -> approvals.resolve(dispatch));
        dispatch.put("task_id", "../elsewhere");
        assertThrows(IllegalArgumentException.class, () -> approvals.resolve(dispatch));
    }
}
