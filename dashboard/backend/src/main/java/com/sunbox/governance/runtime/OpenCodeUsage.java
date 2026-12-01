package com.sunbox.governance.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.sunbox.governance.api.NodeExecutionController.Usage;
import java.math.BigDecimal;
import java.math.RoundingMode;

final class OpenCodeUsage {
    private OpenCodeUsage() {}

    static Usage from(JsonNode messages, AgentRuntime.Prompt prompt) {
        if (messages == null) {
            return null;
        }
        long input = 0;
        long output = 0;
        BigDecimal cost = BigDecimal.ZERO;
        boolean found = false;
        boolean costKnown = true;
        for (var message : messages) {
            var info = message.path("info");
            if (!"assistant".equals(info.path("role").asText())
                    || !prompt.messageId().equals(info.path("parentID").asText())
                    || !prompt.provider().equals(info.path("providerID").asText())
                    || !prompt.model().equals(info.path("modelID").asText())) {
                continue;
            }
            var steps = new java.util.ArrayList<JsonNode>();
            for (var part : message.path("parts")) {
                if ("step-finish".equals(part.path("type").asText())) {
                    steps.add(part);
                }
            }
            if (steps.isEmpty() && info.path("time").path("completed").isIntegralNumber()) {
                steps.add(info);
            }
            for (var step : steps) {
                var tokens = step.path("tokens");
                long read = tokens.path("input").asLong(-1);
                long written = tokens.path("output").asLong(-1);
                if (!tokens.path("input").isIntegralNumber() || !tokens.path("output").isIntegralNumber()
                        || !tokens.path("input").canConvertToLong() || !tokens.path("output").canConvertToLong()
                        || read < 0 || read > 1_000_000_000L || written < 0 || written > 1_000_000_000L) {
                    costKnown = false;
                    continue;
                }
                found = true;
                input += read;
                output += written;
                var charge = step.path("cost");
                // OpenCode 对没有定价的数据也会返回 0。仅汇总各步骤都提供正值的执行成本。
                if (charge.isNumber() && charge.decimalValue().signum() > 0) {
                    cost = cost.add(charge.decimalValue());
                } else {
                    costKnown = false;
                }
            }
        }
        if (!found || input > 1_000_000_000L || output > 1_000_000_000L) {
            return null;
        }
        cost = cost.setScale(10, RoundingMode.HALF_UP);
        BigDecimal estimatedCost = costKnown && cost.signum() > 0 && cost.precision() - cost.scale() <= 10 ? cost : null;
        return new Usage(prompt.provider(), prompt.model(), input, output, estimatedCost);
    }
}
