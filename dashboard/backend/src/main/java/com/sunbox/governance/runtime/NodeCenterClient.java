package com.sunbox.governance.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class NodeCenterClient {
    private final URI center;
    private final String node;
    private final String token;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    NodeCenterClient(URI center, String node, String token, ObjectMapper json) {
        id(node);
        if (center.getHost() == null || center.getUserInfo() != null || center.getQuery() != null
                || center.getFragment() != null || !Set.of("http", "https").contains(center.getScheme())) {
            throw new IllegalArgumentException("中心服务地址无效");
        }
        this.center = center;
        this.node = node;
        this.token = token;
        this.json = json;
    }

    void register(String memberToken, String project, String name, Map<String, Object> capabilities)
            throws IOException, InterruptedException {
        post("/api/nodes/register", memberToken, "register-" + node,
                Map.of("node_id", node, "project_id", project, "name", name,
                        "device_token", token, "capabilities", capabilities));
    }

    void heartbeat(Map<String, Object> capabilities) throws IOException, InterruptedException {
        int version = get(prefix() + "/runtime").path("version").asInt();
        send("/heartbeat", UUID.randomUUID().toString(), Map.of("version", version, "capabilities", capabilities));
    }

    void flush(EventSpool spool) throws IOException, InterruptedException {
        var batch = spool.batch();
        if (batch.gap() != null) {
            var gap = batch.gap();
            send("/event-gaps", "gap-" + gap.first() + "-" + gap.last(),
                    Map.of("first_sequence", gap.first(), "last_sequence", gap.last()));
            spool.acknowledge(gap.last());
        }
        for (var event : batch.events()) {
            String execution = id(event.executionId());
            send("/events/batch?executionId=" + execution, event.eventKey(), List.of(Map.of(
                    "event_key", event.eventKey(), "sequence_no", event.sequence(),
                    "event_type", event.type(), "payload", event.payload(), "occurred_at", event.occurredAt())));
            spool.acknowledge(event.sequence());
        }
    }

    JsonNode claim(String taskId, String executionId, Map<String, Object> body)
            throws IOException, InterruptedException {
        return send(task(taskId) + "/lease", "claim-" + id(executionId), body);
    }

    JsonNode lease(String taskId, String lease) throws IOException, InterruptedException {
        return get(prefix() + task(taskId) + "/lease/" + id(lease));
    }

    JsonNode leaseAction(String taskId, String lease, String action, String key, Object body)
            throws IOException, InterruptedException {
        return send(task(taskId) + "/lease/" + id(lease) + "/" + action, key, body);
    }

    JsonNode retry(String taskId, String executionId) throws IOException, InterruptedException {
        return get(prefix() + task(taskId) + "/retries/" + id(executionId));
    }

    JsonNode dispatches() throws IOException, InterruptedException {
        return get(prefix() + "/dispatches");
    }

    void acknowledgeDispatch(String dispatchId, int version) throws IOException, InterruptedException {
        send("/dispatches/" + id(dispatchId) + "/acknowledge", "ack-" + version, Map.of("version", version));
    }

    private String task(String taskId) {
        return "/tasks/" + id(taskId);
    }

    private String prefix() {
        return "/api/nodes/" + node;
    }

    private JsonNode get(String route) throws IOException, InterruptedException {
        return request(route, token, null, null);
    }

    private JsonNode send(String route, String key, Object body) throws IOException, InterruptedException {
        return post(prefix() + route, token, key, body);
    }

    private JsonNode post(String route, String credential, String key, Object body)
            throws IOException, InterruptedException {
        return request(route, credential, key, body);
    }

    private JsonNode request(String route, String credential, String key, Object body)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(center.resolve(route)).timeout(Duration.ofSeconds(8))
                .header("Authorization", "Bearer " + credential);
        if (body != null) {
            request.header("Idempotency-Key", key).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() / 100 != 2) {
            throw new CenterFailure(response.statusCode());
        }
        return response.body().length == 0 ? json.nullNode() : json.readTree(response.body());
    }

    private static String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("中心资源编号无效");
        }
        return value;
    }

    static final class CenterFailure extends IOException {
        private final int status;

        CenterFailure(int status) {
            super("中心节点请求失败，HTTP " + status);
            this.status = status;
        }

        boolean retryable() {
            return status >= 500 || status == 429;
        }

        boolean resultRejected() {
            return status == 403 || status == 409 || status == 422;
        }
    }
}
