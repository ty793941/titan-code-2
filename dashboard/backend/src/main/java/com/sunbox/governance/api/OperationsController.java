package com.sunbox.governance.api;

import com.sunbox.governance.service.OperationsService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{projectId}")
public class OperationsController {
    private final OperationsService operations;

    public OperationsController(OperationsService operations) {
        this.operations = operations;
    }

    @GetMapping("/operations")
    Map<String, Object> operations(@RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String projectId, @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(name = "unread_only", defaultValue = "false") boolean unreadOnly) {
        return operations.snapshot(authorization, projectId, q, limit, unreadOnly);
    }

    @PostMapping("/operations/notifications/{notificationId}/read")
    Map<String, Object> readNotification(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @PathVariable String projectId, @PathVariable String notificationId) {
        return operations.readNotification(authorization, key, projectId, notificationId);
    }

    @GetMapping("/assistant")
    Map<String, Object> assistant(@RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String projectId, @RequestParam(defaultValue = "") String question) {
        return operations.assistant(authorization, projectId, question);
    }
}
