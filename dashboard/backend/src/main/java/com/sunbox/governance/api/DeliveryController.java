package com.sunbox.governance.api;

import com.sunbox.governance.service.DeliveryService;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class DeliveryController {
    private final DeliveryService deliveries;
    private final Writes writes;

    public DeliveryController(DeliveryService deliveries, Writes writes) {
        this.deliveries = deliveries;
        this.writes = writes;
    }

    public record Candidate(@NotNull @Positive Integer version,
            @NotBlank @Pattern(regexp = "[0-9a-f]{40}|[0-9a-f]{64}") String candidateSha,
            @NotBlank @Size(max = 4000) String summary, @NotBlank @Size(max = 4000) String testPlan,
            @NotBlank @Size(max = 4000) String releaseNotes, @NotBlank @Size(max = 4000) String rollbackPlan)
            implements Requests.Versioned {}

    public record Quality(@NotNull @Positive Integer version,
            @NotNull @Pattern(regexp = "test|automation|review") String kind,
            @NotBlank @Size(max = 64) String executionId,
            @NotNull @Pattern(regexp = "passed|failed") String result,
            @NotBlank @Size(max = 512) String reportPath, @NotBlank @Size(max = 4000) String summary)
            implements Requests.Versioned {}

    public record Risk(@NotNull @Positive Integer version, @Size(max = 64) String bugId,
            @NotBlank @Size(max = 200) String title, @NotBlank @Size(max = 4000) String description,
            @NotBlank @Size(max = 4000) String mitigation) implements Requests.Versioned {}

    public record Decision(@NotNull @Positive Integer version,
            @NotNull @Pattern(regexp = "approve|reject") String decision, @NotBlank @Size(max = 1000) String reason)
            implements Requests.Versioned {}

    public record Transition(@NotNull @Positive Integer version, @Size(max = 1000) String reason)
            implements Requests.Versioned {}

    public record CiReport(@NotNull @Positive Integer version,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String runId,
            @NotNull @Positive Integer total, @NotNull @jakarta.validation.constraints.PositiveOrZero Integer failures,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9+/]{86}==") String signature) implements Requests.Versioned {}

    public record ReviewIssue(@NotNull @Positive Integer version, @NotBlank @Size(max = 64) String executionId,
            @NotBlank @Size(max = 200) String title, @NotBlank @Size(max = 4000) String detail,
            @NotNull @Pattern(regexp = "major|minor") String severity) implements Requests.Versioned {}

    public record ResolveIssue(@NotNull @Positive Integer version, @NotBlank @Size(max = 64) String executionId,
            @NotBlank @Size(max = 4000) String resolution) implements Requests.Versioned {}

    @PostMapping("/deliveries/{id}/ci-report")
    Map<String, Object> ciReport(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody CiReport body) {
        return writes.apply(auth, key, "delivery.ci:" + id, body,
                actor -> deliveries.ciReport(actor, id, body), actor -> deliveries.requireAction(actor, id, "ci_report"));
    }

    @PostMapping("/deliveries/{id}/review-issues")
    Map<String, Object> reviewIssue(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody ReviewIssue body) {
        return writes.apply(auth, key, "delivery.review.issue:" + id, body,
                actor -> deliveries.reviewIssue(actor, id, body), actor -> deliveries.requireAction(actor, id, "review_issue"));
    }

    @PostMapping("/deliveries/{id}/review-issues/{issueId}/resolve")
    Map<String, Object> resolveIssue(@PathVariable String id, @PathVariable String issueId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody ResolveIssue body) {
        return writes.apply(auth, key, "delivery.review.resolve:" + id + ":" + issueId, body,
                actor -> deliveries.resolveIssue(actor, id, issueId, body),
                actor -> deliveries.requireAction(actor, id, "review_issue"));
    }

    @GetMapping("/features/{featureId}/delivery")
    Map<String, Object> list(@PathVariable String featureId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return deliveries.list(writes.requireActor(auth), featureId);
    }

    @GetMapping("/deliveries/{id}")
    Map<String, Object> detail(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return deliveries.detail(writes.requireActor(auth), id);
    }

    @PostMapping("/features/{featureId}/deliveries")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@PathVariable String featureId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Candidate body) {
        return writes.apply(auth, key, "delivery.create:" + featureId, body,
                actor -> deliveries.create(actor, featureId, body), actor -> deliveries.requireOwner(actor, featureId));
    }

    @PostMapping("/deliveries/{id}/quality")
    Map<String, Object> quality(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Quality body) {
        return writes.apply(auth, key, "delivery.quality:" + id, body,
                actor -> deliveries.quality(actor, id, body), actor -> deliveries.requireWriter(actor, id));
    }

    @PostMapping("/deliveries/{id}/risk")
    Map<String, Object> risk(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Risk body) {
        return writes.apply(auth, key, "delivery.risk:" + id, body,
                actor -> deliveries.risk(actor, id, body), actor -> deliveries.requireAction(actor, id, "risk"));
    }

    @PostMapping("/deliveries/{id}/risk/{riskId}/decision")
    Map<String, Object> decideRisk(@PathVariable String id, @PathVariable String riskId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Decision body) {
        return writes.apply(auth, key, "delivery.risk.decision:" + id + ":" + riskId, body,
                actor -> deliveries.decideRisk(actor, id, riskId, body),
                actor -> deliveries.requireAction(actor, id, "approve"));
    }

    @PostMapping("/deliveries/{id}/{action:submit|approve|reject|integrate}")
    Map<String, Object> transition(@PathVariable String id, @PathVariable String action,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Transition body) {
        return writes.apply(auth, key, "delivery." + action + ":" + id, body,
                actor -> deliveries.transition(actor, id, action, body),
                actor -> deliveries.requireAction(actor, id, action));
    }
}
