package com.sunbox.governance.api;

import java.util.Map;
import com.sunbox.governance.repository.Store;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final Store store;

    public HealthController(Store store) {
        this.store = store;
    }

    @GetMapping("/health/live")
    Map<String, String> live() {
        return Map.of("status", "ok");
    }

    @GetMapping("/health/ready")
    ResponseEntity<Map<String, String>> ready() {
        try {
            store.one("SELECT 1 FROM feature LIMIT 0");
            return ResponseEntity.ok(Map.of("status", "ready", "database", "ok"));
        } catch (DataAccessException error) {
            return ResponseEntity.status(503).body(Map.of("status", "unavailable", "database", "unavailable"));
        }
    }
}
