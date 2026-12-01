package com.sunbox.governance.api;

import com.sunbox.governance.service.CollaborationService;
import com.sunbox.governance.service.CollaborationQueries;
import com.sunbox.governance.service.BugService;
import com.sunbox.governance.api.Requests.EventInput;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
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
@RequestMapping("/api")
public class CollaborationController {
    private final CollaborationService collaboration;
    private final Writes writes;
    private final BugService bugs;
    private final CollaborationQueries queries;

    public CollaborationController(CollaborationService collaboration, Writes writes, BugService bugs,
            CollaborationQueries queries) {
        this.collaboration = collaboration;
        this.writes = writes;
        this.bugs = bugs;
        this.queries = queries;
    }

    @PostMapping("/nodes/register")
    Map<String, Object> registerNode(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.RegisterNode body) {
        return writes.apply(auth, key, "node.register:" + body.nodeId(), body,
                actor -> collaboration.registerNode(actor, body),
                actor -> collaboration.requireProjectWrite(actor, body.projectId()));
    }

    @PostMapping("/nodes/{nodeId}/heartbeat")
    Map<String, Object> heartbeat(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.Heartbeat body) {
        return writes.applyNode(nodeId, key, "node.heartbeat", body,
                () -> collaboration.requireDevice(auth, nodeId), node -> collaboration.heartbeat(node, body));
    }

    @PostMapping("/projects/{projectId}/nodes/{nodeId}/lifecycle")
    Map<String, Object> nodeLifecycle(@PathVariable String projectId, @PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.NodeLifecycle body) {
        return writes.apply(auth, key, "node.lifecycle:" + nodeId, body,
                actor -> collaboration.changeNodeLifecycle(actor, projectId, nodeId, body),
                actor -> collaboration.requireNodeLifecycleManager(actor, projectId, nodeId));
    }

    @GetMapping("/nodes/{nodeId}/credential")
    Map<String, Object> nodeCredential(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return collaboration.credential(writes.requireActor(auth), nodeId);
    }

    @PostMapping("/nodes/{nodeId}/credential/rotate")
    Map<String, Object> rotateCredential(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.RotateNodeCredential body) {
        return writes.apply(auth, key, "node.credential.rotate:" + nodeId, body,
                actor -> collaboration.changeCredential(actor, nodeId, body.version(), Writes.digest(body.deviceToken())),
                actor -> collaboration.requireCredentialManager(actor, nodeId));
    }

    @PostMapping("/nodes/{nodeId}/credential/revoke")
    Map<String, Object> revokeCredential(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.Version body) {
        return writes.apply(auth, key, "node.credential.revoke:" + nodeId, body,
                actor -> collaboration.changeCredential(actor, nodeId, body.version(), null),
                actor -> collaboration.requireCredentialManager(actor, nodeId));
    }

    @PostMapping("/projects/{projectId}/agents")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> registerAgent(@PathVariable String projectId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.RegisterAgent body) {
        var normalized = new Requests.RegisterAgent(body.agentId(), projectId, body.role(), body.nodeId(), body.permissions());
        return writes.apply(auth, key, "agent.register:" + projectId, normalized,
                actor -> collaboration.registerAgent(actor, normalized),
                actor -> collaboration.requireProjectWrite(actor, projectId));
    }

    @PostMapping("/agents/{agentId}/nodes")
    Map<String, Object> authorizeNode(@PathVariable String agentId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.AuthorizeNode body) {
        return writes.apply(auth, key, "agent.authorize-node:" + agentId, body,
                actor -> collaboration.authorizeNode(actor, agentId, body), actor -> collaboration.requireAgentOwner(actor, agentId));
    }

    @PostMapping("/agents/{agentId}/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> createSession(@PathVariable String agentId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.CreateSession body) {
        return writes.apply(auth, key, "session.create:" + agentId, body,
                actor -> collaboration.createSession(actor, agentId, body), actor -> collaboration.requireAgentOwner(actor, agentId));
    }

    @PostMapping("/agents/{agentId}/sessions/{sessionId}/resume")
    Map<String, Object> resume(@PathVariable String agentId, @PathVariable String sessionId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.Version body) {
        return writes.apply(auth, key, "session.resume:" + agentId + ":" + sessionId, body,
                actor -> collaboration.resumeSession(actor, agentId, sessionId, body),
                actor -> collaboration.requireSessionOwner(actor, agentId, sessionId));
    }

    @PostMapping("/agents/{agentId}/sessions/{sessionId}/lifecycle")
    Map<String, Object> sessionLifecycle(@PathVariable String agentId, @PathVariable String sessionId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.SessionLifecycle body) {
        return writes.apply(auth, key, "session.lifecycle:" + agentId + ":" + sessionId, body,
                actor -> collaboration.changeSessionLifecycle(actor, agentId, sessionId, body),
                actor -> collaboration.requireSessionOwner(actor, agentId, sessionId));
    }

    @PostMapping("/agents/{agentId}/sessions/{sessionId}/executions")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> execution(@PathVariable String agentId, @PathVariable String sessionId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.CreateExecution body) {
        return writes.apply(auth, key, "execution.create:" + agentId + ":" + sessionId, body,
                actor -> collaboration.createExecution(actor, agentId, sessionId, body),
                actor -> collaboration.requireSessionOwner(actor, agentId, sessionId));
    }

    @PostMapping("/nodes/{nodeId}/events/batch")
    Map<String, Object> events(@PathVariable String nodeId, @RequestParam(required = false) String executionId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody EventInput[] body) {
        return writes.applyNode(nodeId, key, "events.batch:" + (executionId == null ? "node" : executionId), body,
                () -> collaboration.requireDevice(auth, nodeId),
                node -> collaboration.recordEvents(node, executionId, Arrays.asList(body)));
    }

    @PostMapping("/features/{featureId}/issues")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> bug(@PathVariable String featureId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.CreateBug body) {
        return writes.apply(auth, key, "bug.create:" + featureId, body,
                actor -> bugs.create(actor, featureId, body), actor -> bugs.authorizeCreate(actor, featureId, body.testerAgentId()));
    }

    @GetMapping({"/issues/{bugId}/iterations", "/bugs/{bugId}/iterations"})
    List<Map<String, Object>> iterations(@PathVariable String bugId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return bugs.iterations(writes.requireActor(auth), bugId);
    }

    @PostMapping("/issues/{bugId}/iterations/{iterationId}/submit-fix")
    Map<String, Object> submitFix(@PathVariable String bugId, @PathVariable String iterationId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.SubmitFix body) {
        return writes.apply(auth, key, "bug.fix:" + bugId + ":" + iterationId, body,
                actor -> bugs.submitFix(actor, bugId, iterationId, body), actor -> bugs.authorizeFix(actor, bugId, iterationId));
    }

    @PostMapping("/issues/{bugId}/iterations/{iterationId}/submit-retest")
    Map<String, Object> submitRetest(@PathVariable String bugId, @PathVariable String iterationId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.SubmitRetest body) {
        return writes.apply(auth, key, "bug.retest:" + bugId + ":" + iterationId, body,
                actor -> bugs.submitRetest(actor, bugId, iterationId, body), actor -> bugs.authorizeRetest(actor, bugId, iterationId));
    }

    @PostMapping("/issues/{bugId}/close")
    Map<String, Object> close(@PathVariable String bugId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody Requests.Version body) {
        return writes.apply(auth, key, "bug.close:" + bugId, body,
                actor -> bugs.close(actor, bugId, body), actor -> bugs.authorizeClose(actor, bugId));
    }

    @GetMapping({"/issues/{bugId}", "/bugs/{bugId}"})
    Map<String, Object> bugDetail(@PathVariable String bugId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return bugs.detail(writes.requireActor(auth), bugId);
    }

    @GetMapping("/{kind:issues|bugs|handoffs|executions|sessions|nodes|retries|agents}")
    Map<String, Object> list(@PathVariable String kind, @RequestParam("project_id") String projectId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return queries.list(writes.requireActor(auth), kind, projectId, limit);
    }

    @GetMapping("/{kind:tasks|issues|bugs|handoffs|sessions|executions}/{id}/timeline")
    Map<String, Object> timeline(@PathVariable String kind, @PathVariable String id,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return queries.timeline(writes.requireActor(auth), kind, id, limit);
    }

    @GetMapping("/agents/{agentId}/runtime-sessions")
    Map<String, Object> agentSessions(@PathVariable String agentId, @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return queries.agentSessions(writes.requireActor(auth), agentId, limit);
    }
}
