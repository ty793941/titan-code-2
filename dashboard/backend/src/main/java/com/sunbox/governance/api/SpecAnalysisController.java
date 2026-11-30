package com.sunbox.governance.api;

import com.sunbox.governance.service.SpecAnalysisService;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/features/{featureId}/spec-analysis")
public class SpecAnalysisController {
    public record AnalyzeRequest(@NotBlank @Size(max = 64) String revisionId) {}

    private final SpecAnalysisService service;
    private final Writes writes;

    public SpecAnalysisController(SpecAnalysisService service, Writes writes) {
        this.service = service;
        this.writes = writes;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> analyze(@PathVariable String featureId, @Valid @RequestBody AnalyzeRequest body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return writes.apply(auth, key, "spec-analysis:" + featureId + ":" + body.revisionId(), body,
                actor -> service.analyze(actor, featureId, body.revisionId()),
                actor -> service.requireAccess(actor, featureId, body.revisionId()));
    }

    @GetMapping
    Map<String, Object> latest(@PathVariable String featureId,
            @RequestParam(name = "revision_id", required = false) String revisionId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        String actor = writes.requireActor(auth);
        return service.latest(actor, featureId, revisionId);
    }
}
