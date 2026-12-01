package com.sunbox.governance.api;

import com.sunbox.governance.service.FeatureService;
import com.sunbox.governance.service.TaskService;
import com.sunbox.governance.service.TaskService.Role;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class TaskController {
    private final TaskService tasks;
    private final FeatureService features;
    private final Writes writes;

    public TaskController(TaskService tasks, FeatureService features, Writes writes) {
        this.tasks = tasks;
        this.features = features;
        this.writes = writes;
    }

    @FunctionalInterface
    private interface Action<T> {
        Map<String, Object> run(String actor, String taskId, T body);
    }

    private <T> Map<String, Object> execute(String auth, String key, String action, String taskId, T body,
            Action<T> callback, Role role) {
        return writes.apply(auth, key, "task." + action + ":" + taskId, body,
                actor -> callback.run(actor, taskId, body), actor -> tasks.authorize(actor, taskId, role));
    }

    @PostMapping("/features/{featureId}/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@PathVariable String featureId, @Valid @RequestBody Requests.CreateTask body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return writes.apply(auth, key, "task.create:" + featureId, body,
                actor -> tasks.create(actor, featureId, body), actor -> features.owned(actor, featureId));
    }

    @PostMapping("/tasks/{taskId}/reassign")
    Map<String, Object> assign(@PathVariable String taskId, @Valid @RequestBody Requests.AssignTask body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "assign", taskId, body, tasks::assign, Role.OWNER);
    }

    @PostMapping("/handoffs/{handoffId}/respond")
    Map<String, Object> respond(@PathVariable String handoffId, @Valid @RequestBody Requests.RespondHandoff body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return writes.apply(auth, key, "handoff.respond:" + handoffId, body,
                actor -> tasks.respond(actor, handoffId, body), actor -> tasks.authorizeHandoff(actor, handoffId));
    }

    @PostMapping("/handoffs/{handoffId}/{action:timeout|takeover|unblock}")
    Map<String, Object> manageHandoff(@PathVariable String handoffId, @PathVariable String action,
            @Valid @RequestBody Requests.HandoffAction body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return writes.apply(auth, key, "handoff." + action + ":" + handoffId, body,
                actor -> tasks.manageHandoff(actor, handoffId, action, body),
                actor -> tasks.authorizeHandoffManagement(actor, handoffId));
    }

    @PostMapping("/tasks/{taskId}/start")
    Map<String, Object> start(@PathVariable String taskId, @Valid @RequestBody Requests.Version body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "start", taskId, body, tasks::start, Role.ASSIGNEE);
    }

    @PostMapping("/tasks/{taskId}/evidence")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> evidence(@PathVariable String taskId, @Valid @RequestBody Requests.Evidence body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "evidence", taskId, body, tasks::evidence, Role.ASSIGNEE);
    }

    @PostMapping("/tasks/{taskId}/submit")
    Map<String, Object> submit(@PathVariable String taskId, @Valid @RequestBody Requests.SubmitTask body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "submit", taskId, body, tasks::submit, Role.ASSIGNEE);
    }

    @PostMapping("/tasks/{taskId}/verify")
    Map<String, Object> verify(@PathVariable String taskId, @Valid @RequestBody Requests.VerifyTask body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "verify", taskId, body, tasks::verify, Role.VERIFIER);
    }

    @PostMapping("/tasks/{taskId}/confirm-integration")
    Map<String, Object> confirm(@PathVariable String taskId, @Valid @RequestBody Requests.ConfirmTask body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "confirm", taskId, body, tasks::confirm, Role.OWNER);
    }

    @PostMapping("/tasks/{taskId}/cancel")
    Map<String, Object> cancel(@PathVariable String taskId, @Valid @RequestBody Requests.CancelTask body,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return execute(auth, key, "cancel", taskId, body, tasks::cancel, Role.OWNER);
    }
}
