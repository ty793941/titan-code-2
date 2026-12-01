package com.sunbox.governance.api;

import com.sunbox.governance.service.TaskLeaseService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.math.BigDecimal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/nodes/{nodeId}")
public class NodeExecutionController {
    private static final String SHA = "[0-9a-f]{40}|[0-9a-f]{64}";
    private final TaskLeaseService leases;

    public NodeExecutionController(TaskLeaseService leases) {
        this.leases = leases;
    }

    public record Claim(@NotBlank @Size(max = 64) String executionId,
            @NotNull @Positive Integer taskVersion, @Size(max = 64) String specRevisionId,
            @NotBlank @Size(max = 1024) String worktreePath, @NotBlank @Size(max = 256) String branchName,
            @NotBlank @Pattern(regexp = SHA) String baseCommit) {}

    public record SessionBinding(@NotNull @Positive Integer version,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,256}") String externalSessionId) {}

    public record Finish(@NotNull @Positive Integer version,
            @NotBlank @Pattern(regexp = "succeeded|failed|interrupted") String status,
            @Pattern(regexp = SHA) String commitSha,
            @Pattern(regexp = "runtime_timeout|runtime_error|interrupted|invalid_bug_result|bug_result_rejected") String reason,
            @Valid BugResult bugResult, @Valid Usage usage) {}

    public record Usage(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_./:@-]{1,120}") String providerId,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_./:@-]{1,200}") String modelId,
            @NotNull @PositiveOrZero @Max(1000000000L) Long inputTokens,
            @NotNull @PositiveOrZero @Max(1000000000L) Long outputTokens,
            @DecimalMin(value = "0", inclusive = false) @Digits(integer = 10, fraction = 10)
            BigDecimal estimatedCostUsd) {}

    public record BugResult(@Valid BugReport report, @Valid BugFix fix, @Valid BugRetest retest) {
        @com.fasterxml.jackson.annotation.JsonIgnore
        public String action() {
            if (report != null && fix == null && retest == null) {
                return "report";
            }
            if (fix != null && report == null && retest == null) {
                return "fix";
            }
            if (retest != null && report == null && fix == null) {
                return "retest";
            }
            return "";
        }
    }

    public record BugReport(@NotBlank @Size(max = 240) String title,
            @NotBlank @Size(max = 4000) String reproductionSteps,
            @NotBlank @Size(max = 4000) String expectedResult,
            @NotBlank @Size(max = 4000) String actualResult,
            @NotBlank @Size(max = 4000) String evidence) {}

    public record BugFix(@NotBlank @Size(max = 4000) String rootCause,
            @NotBlank @Size(max = 4000) String fixSummary,
            @NotBlank @Size(max = 4000) String developerTestResult) {}

    public record BugRetest(@NotBlank @Size(max = 4000) String actualResult,
            @NotNull Boolean closeRequested) {}

    public record Gap(@NotNull @Positive Long firstSequence, @NotNull @Positive Long lastSequence) {}

    @GetMapping("/runtime")
    Map<String, Object> runtime(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return leases.deviceState(auth, nodeId);
    }

    @GetMapping("/tasks/{taskId}/retries/{executionId}")
    Map<String, Object> nextRetry(@PathVariable String nodeId, @PathVariable String taskId,
            @PathVariable String executionId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return leases.nextRetry(auth, nodeId, taskId, executionId);
    }

    @PostMapping("/tasks/{taskId}/lease")
    Map<String, Object> claim(@PathVariable String nodeId, @PathVariable String taskId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Claim body) {
        return leases.claim(auth, key, nodeId, taskId, body);
    }

    @GetMapping("/tasks/{taskId}/lease/{leaseId}")
    Map<String, Object> lease(@PathVariable String nodeId, @PathVariable String taskId,
            @PathVariable String leaseId, @RequestHeader(value = "Authorization", required = false) String auth) {
        return leases.leaseState(auth, nodeId, taskId, leaseId);
    }

    @PostMapping("/tasks/{taskId}/lease/{leaseId}/session")
    Map<String, Object> bind(@PathVariable String nodeId, @PathVariable String taskId, @PathVariable String leaseId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody SessionBinding body) {
        return leases.bind(auth, key, nodeId, taskId, leaseId, body);
    }

    @PostMapping("/tasks/{taskId}/lease/{leaseId}/renew")
    Map<String, Object> renew(@PathVariable String nodeId, @PathVariable String taskId, @PathVariable String leaseId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.Version body) {
        return leases.renew(auth, key, nodeId, taskId, leaseId, body);
    }

    @PostMapping("/tasks/{taskId}/lease/{leaseId}/finish")
    Map<String, Object> finish(@PathVariable String nodeId, @PathVariable String taskId, @PathVariable String leaseId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Finish body) {
        return leases.finish(auth, key, nodeId, taskId, leaseId, body);
    }

    @PostMapping("/event-gaps")
    Map<String, Object> gap(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Gap body) {
        return leases.recordGap(auth, key, nodeId, body);
    }
}
