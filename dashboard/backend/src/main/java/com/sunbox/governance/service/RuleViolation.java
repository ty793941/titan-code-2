package com.sunbox.governance.service;

import java.util.LinkedHashMap;
import java.util.Map;

public class RuleViolation extends RuntimeException {
    private final int status;
    private final Map<String, String> detail = new LinkedHashMap<>();

    public RuleViolation(int status, String code, String message) {
        this(status, code, message, null);
    }

    public RuleViolation(int status, String code, String message, String field) {
        super(message);
        this.status = status;
        detail.put("code", code);
        detail.put("message", message);
        if (field != null) {
            detail.put("field", field);
        }
    }

    public int status() {
        return status;
    }

    public Map<String, String> detail() {
        return detail;
    }
}
