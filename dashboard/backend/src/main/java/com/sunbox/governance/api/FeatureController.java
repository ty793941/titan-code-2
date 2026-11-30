package com.sunbox.governance.api;

import java.util.Map;
import com.sunbox.governance.service.FeatureService;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/features")
public class FeatureController {
    private final FeatureService features;
    private final Writes writes;

    public FeatureController(FeatureService features, Writes writes) {
        this.features = features;
        this.writes = writes;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Requests.CreateFeature body) {
        return writes.apply(auth, key, "feature.create", body, actor -> features.create(actor, body),
                actor -> features.requireProjectOwner(actor, body.projectId()));
    }

    @PostMapping("/{featureId}/accept")
    Map<String, Object> accept(@PathVariable String featureId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Requests.Version body) {
        return writes.apply(auth, key, "feature.accept:" + featureId, body,
                actor -> features.accept(actor, featureId, body), actor -> features.owned(actor, featureId));
    }

    @PostMapping("/{featureId}/spec-revisions")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> submit(@PathVariable String featureId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Requests.SubmitRevision body) {
        return writes.apply(auth, key, "spec.submit:" + featureId, body,
                actor -> features.submit(actor, featureId, body), actor -> features.owned(actor, featureId));
    }

    @PostMapping("/{featureId}/spec-revisions/{revisionId}/decision")
    Map<String, Object> decide(@PathVariable String featureId, @PathVariable String revisionId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Requests.DecideRevision body) {
        return writes.apply(auth, key, "spec.decide:" + featureId + ":" + revisionId, body,
                actor -> features.decide(actor, featureId, revisionId, body),
                actor -> features.requireApprover(actor, featureId, revisionId));
    }
}
