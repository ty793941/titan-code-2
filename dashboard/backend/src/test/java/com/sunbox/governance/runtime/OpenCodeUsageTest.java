package com.sunbox.governance.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class OpenCodeUsageTest {
    private static final AgentRuntime.Prompt PROMPT = new AgentRuntime.Prompt("current", "vendor", "model", "");
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void totalsCompletedStepsOnceAndIgnoresOtherPrompts() throws Exception {
        var history = json.readTree("""
                [{"info":{"role":"assistant","parentID":"old","providerID":"vendor","modelID":"model"},
                  "parts":[{"type":"step-finish","tokens":{"input":500,"output":500}, "cost":2}]},
                 {"info":{"role":"assistant","parentID":"current","providerID":"vendor","modelID":"model",
                    "tokens":{"input":100,"output":20},"cost":0.1,"time":{"completed":1}},
                  "parts":[{"type":"step-finish","tokens":{"input":10,"output":2},"cost":0.000001},
                    {"type":"step-finish","tokens":{"input":30,"output":3},"cost":0.000002}]}]
                """);
        var usage = OpenCodeUsage.from(history, PROMPT);
        assertEquals(40L, usage.inputTokens());
        assertEquals(5L, usage.outputTokens());
        assertEquals(new BigDecimal("0.0000030000"), usage.estimatedCostUsd());
    }

    @Test
    void unpricedStepKeepsTokenEvidenceWithoutClaimingAnExecutionCost() throws Exception {
        var history = json.readTree("""
                [{"info":{"role":"assistant","parentID":"current","providerID":"vendor","modelID":"model"},
                  "parts":[{"type":"step-finish","tokens":{"input":10,"output":2},"cost":0.000001},
                    {"type":"step-finish","tokens":{"input":30,"output":3},"cost":0}]}]
                """);
        var usage = OpenCodeUsage.from(history, PROMPT);
        assertEquals(40L, usage.inputTokens());
        assertEquals(5L, usage.outputTokens());
        assertNull(usage.estimatedCostUsd());
    }
}
