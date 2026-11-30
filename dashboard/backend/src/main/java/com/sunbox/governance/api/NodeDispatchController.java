package com.sunbox.governance.api;

import com.sunbox.governance.service.NodeDispatchService;
import com.sunbox.governance.service.Writes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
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
public class NodeDispatchController {
    private final NodeDispatchService dispatches;
    private final Writes writes;

    public NodeDispatchController(NodeDispatchService dispatches, Writes writes) {
        this.dispatches = dispatches;
        this.writes = writes;
    }

    public record Publish(@NotBlank @Size(max = 64) String executionId,
            @NotNull @Positive Integer taskVersion,
            @NotBlank @Pattern(regexp = "[0-9a-f]{40}|[0-9a-f]{64}") String baseCommit) {}

    @PostMapping("/tasks/{taskId}/node-dispatches")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> publish(@PathVariable String taskId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Publish body) {
        return writes.apply(auth, key, "dispatch.publish:" + taskId, body,
                actor -> dispatches.publish(actor, taskId, body),
                actor -> dispatches.requirePublisher(actor, taskId));
    }

    @GetMapping("/nodes/{nodeId}/dispatches")
    List<Map<String, Object>> poll(@PathVariable String nodeId,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return dispatches.poll(auth, nodeId);
    }

    @PostMapping("/nodes/{nodeId}/dispatches/{dispatchId}/acknowledge")
    Map<String, Object> acknowledge(@PathVariable String nodeId, @PathVariable String dispatchId,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @Valid @RequestBody Requests.Version body) {
        return dispatches.acknowledge(auth, key, nodeId, dispatchId, body);
    }
}
