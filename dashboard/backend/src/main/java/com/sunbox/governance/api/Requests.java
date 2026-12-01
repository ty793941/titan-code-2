package com.sunbox.governance.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;

public final class Requests {
    private static final String SHA = "^([a-f0-9]{40}|[a-f0-9]{64})$";

    private Requests() {}

    public interface Versioned {
        Integer version();
    }

    public record CreateFeature(
            @NotBlank @Size(max = 64) String projectId,
            @NotBlank @Size(max = 64) String ownerMemberId,
            @NotBlank @Size(max = 200) String title,
            String description,
            @Pattern(regexp = "urgent|high|normal|low") String priority,
            @Size(max = 64) String repositoryId,
            @Size(max = 512) String specDirectory) {
        public CreateFeature {
            projectId = trim(projectId);
            ownerMemberId = trim(ownerMemberId);
            title = trim(title);
            repositoryId = trim(repositoryId);
            specDirectory = trim(specDirectory);
            if (priority == null) {
                priority = "normal";
            }
        }
    }

    private static String trim(String value) {
        return value == null ? null : value.strip();
    }

    public record Version(@NotNull @Positive Integer version) implements Versioned {}

    public record SubmitRevision(@NotNull @Positive Integer version,
            @NotBlank @Size(max = 64) String repositoryId,
            @NotBlank @Pattern(regexp = SHA) String commitSha,
            @NotBlank @Size(max = 512) String specPath,
            @NotBlank @Size(max = 512) String planPath,
            @NotBlank @Size(max = 512) String tasksPath) implements Versioned {}

    public record DecideRevision(@NotNull @Positive Integer version,
            @NotNull @Pattern(regexp = "approve|reject") String decision,
            @Size(max = 1000) String reason) implements Versioned {}

    public record CreateTask(
            @NotBlank @Size(max = 200) String title,
            @NotNull @Pattern(regexp = "specification|planning|implementation|bug_fix|testing|review|delivery") String taskType,
            @NotBlank @Size(max = 1000) String acceptanceCriteria,
            @Size(max = 64) String specRevisionId) {}

    public record AssignTask(@NotNull @Positive Integer version,
            @Size(max = 64) String assigneeMemberId,
            @Size(max = 64) String assignedAgentId,
            @Size(max = 64) String verifierMemberId,
            @NotBlank @Size(max = 1000) String acceptanceCriteria,
            @Size(max = 1000) String reason,
            java.time.OffsetDateTime dueAt) implements Versioned {}

    public record RespondHandoff(@NotNull @Positive Integer version,
            @NotNull @Pattern(regexp = "ACCEPT|REJECT_ASSIGNMENT|REQUEST_INFO|BLOCKED") String response,
            @Size(max = 1000) String reason) implements Versioned {}

    public record Evidence(@NotNull @Positive Integer version,
            @NotBlank @Pattern(regexp = SHA) String commitSha) implements Versioned {}

    public record SubmitTask(@NotNull @Positive Integer version,
            @NotBlank @Size(max = 1000) String summary,
            @NotNull @Size(min = 1, max = 20) List<@NotBlank @Size(max = 64) String> evidenceIds) implements Versioned {}

    public record VerifyTask(@NotNull @Positive Integer version,
            @NotNull @Positive Integer resultVersion,
            @NotNull @Pattern(regexp = "accept|rework") String decision,
            @Size(max = 1000) String reason) implements Versioned {}

    public record ConfirmTask(@NotNull @Positive Integer version,
            @NotNull @Positive Integer resultVersion) implements Versioned {}

    public record RegisterNode(@NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String nodeId,
            @NotBlank @Size(max = 200) String name,
            @NotBlank @Size(max = 64) String projectId,
            @NotNull java.util.Map<String, Object> capabilities,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{32,128}") String deviceToken) {}

    public record Heartbeat(@NotNull @Positive Integer version,
            java.util.Map<String, Object> capabilities) implements Versioned {}

    public record NodeLifecycle(@NotNull @Positive Integer version,
            @NotNull @Pattern(regexp = "drain|enable|disable") String action,
            @Size(max = 1000) String reason) implements Versioned {}

    public record RotateNodeCredential(@NotNull @Positive Integer version,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{32,128}") String deviceToken) {}

    public record HandoffAction(@NotNull @Positive Integer version,
            @Size(max = 64) String assigneeMemberId,
            @NotBlank @Size(max = 1000) String reason) implements Versioned {}

    public record RegisterAgent(@Size(max = 64) String agentId,
            @Size(max = 64) String projectId,
            @NotBlank @Pattern(regexp = "requirement-analyst|architect|developer|tester|reviewer|delivery-manager|collaboration-coordinator") String role,
            @Size(max = 64) String nodeId,
            java.util.List<String> permissions) {}

    public record AuthorizeNode(@NotNull @Positive Integer version,
            @NotBlank @Size(max = 64) String nodeId,
            java.util.List<String> permissions) implements Versioned {}

    public record CreateSession(@NotBlank @Size(max = 64) String taskId,
            @Size(max = 64) String nodeId,
            @Size(max = 256) String externalSessionId,
            @Size(max = 1000) String recoverySummary) {}

    public record SessionLifecycle(@NotNull @Positive Integer version,
            @NotNull @Pattern(regexp = "pause|close") String action) implements Versioned {}

    public record CancelTask(@NotNull @Positive Integer version,
            @NotBlank @Size(max = 1000) String reason) implements Versioned {}

    public record CreateExecution(@NotNull @Positive Integer version,
            @Size(max = 64) String runtimeProviderId) implements Versioned {}

    public record EventInput(@NotBlank @Size(max = 95) String eventKey,
            @NotNull @Positive Long sequenceNo,
            @NotBlank @Size(max = 80) String eventType,
            java.util.Map<String, Object> payload,
            java.time.OffsetDateTime occurredAt) {}

    public record CreateBug(@NotBlank @Size(max = 240) String title,
            @NotBlank @Size(max = 4000) String reproductionSteps,
            String description, String expectedResult, String actualResult,
            String environment, @NotBlank @Pattern(regexp = SHA) String testedCommitSha,
            @NotBlank @Size(max = 64) String testerAgentId,
            @NotNull @Size(min = 1, max = 20) List<@NotBlank @Size(max = 4000) String> evidence) {}

    public record SubmitFix(@NotNull @Positive Integer version,
            @NotBlank @Size(max = 64) String executionId,
            @NotBlank @Pattern(regexp = SHA) String commitSha,
            @NotBlank @Size(max = 4000) String rootCause,
            @NotBlank @Size(max = 4000) String fixSummary,
            @NotBlank @Size(max = 4000) String developerTestResult) implements Versioned {}

    public record SubmitRetest(@NotNull @Positive Integer version,
            @NotBlank @Size(max = 64) String executionId,
            @NotNull Boolean passed, @NotBlank @Pattern(regexp = SHA) String commitSha,
            @NotBlank @Size(max = 4000) String retestResult,
            @Size(max = 4000) String rejectionReason) implements Versioned {}
}
