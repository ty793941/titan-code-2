package com.sunbox.governance.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class OpenCodeAdapter implements AgentRuntime {
    enum Access { UNRESTRICTED, READ_ONLY, EDIT }

    private static final List<Map<String, String>> READ_ONLY_PERMISSIONS = List.of(
            Map.of("permission", "*", "pattern", "*", "action", "deny"),
            Map.of("permission", "read", "pattern", "*", "action", "allow"),
            Map.of("permission", "glob", "pattern", "*", "action", "allow"),
            Map.of("permission", "grep", "pattern", "*", "action", "allow"),
            Map.of("permission", "list", "pattern", "*", "action", "allow"),
            Map.of("permission", "external_directory", "pattern", "*", "action", "deny"));
    private static final List<Map<String, String>> EDIT_PERMISSIONS = editPermissions();
    private final URI base;
    private final String authorization;
    private final ObjectMapper json;
    private final List<Map<String, String>> permissions;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public OpenCodeAdapter(URI base, String username, String password, ObjectMapper json) {
        this(base, username, password, json, Access.UNRESTRICTED);
    }

    OpenCodeAdapter(URI base, String username, String password, ObjectMapper json, Access access) {
        if (!Set.of("http", "https").contains(base.getScheme())
                || !Set.of("localhost", "127.0.0.1", "[::1]").contains(base.getHost())
                || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("OpenCode 服务地址必须绑定本机");
        }
        this.base = base;
        this.json = json;
        this.permissions = switch (access) {
            case UNRESTRICTED -> List.of();
            case READ_ONLY -> READ_ONLY_PERMISSIONS;
            case EDIT -> EDIT_PERMISSIONS;
        };
        this.authorization = password == null || password.isEmpty() ? null : "Basic "
                + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static List<Map<String, String>> editPermissions() {
        var rules = new ArrayList<>(READ_ONLY_PERMISSIONS);
        rules.add(rules.size() - 1, Map.of("permission", "edit", "pattern", "*", "action", "allow"));
        return List.copyOf(rules);
    }

    @Override
    public Health health() throws IOException, InterruptedException {
        var health = call("/global/health", null, null);
        return new Health(health.path("healthy").asBoolean(), health.path("version").asText());
    }

    @Override
    public Session createSession(Path worktree, String title) throws IOException, InterruptedException {
        var body = permissions.isEmpty() ? Map.of("title", title)
                : Map.of("title", title, "permission", permissions);
        return verify(worktree, call("/session", worktree, body));
    }

    @Override
    public Session resumeSession(Path worktree, String sessionId) throws IOException, InterruptedException {
        var session = verify(worktree, call(route(sessionId), worktree, null));
        if (!session.id().equals(sessionId)) {
            throw new IOException("OpenCode 返回了不同的会话");
        }
        return session;
    }

    @Override
    public void send(Session session, Prompt prompt) throws IOException, InterruptedException {
        requireBound(session);
        call(route(session.id()) + "/prompt_async", session.directory(), Map.of(
                "messageID", prompt.messageId(),
                "model", Map.of("providerID", prompt.provider(), "modelID", prompt.model()),
                "parts", List.of(Map.of("type", "text", "text", prompt.text()))));
    }

    @Override
    public JsonNode messages(Session session) throws IOException, InterruptedException {
        requireBound(session);
        return call(route(session.id()) + "/message", session.directory(), null);
    }

    @Override
    public JsonNode status(Session session) throws IOException, InterruptedException {
        requireBound(session);
        return call("/session/status", session.directory(), null).path(session.id());
    }

    @Override
    public boolean interrupt(Session session) throws IOException, InterruptedException {
        requireBound(session);
        return call(route(session.id()) + "/abort", session.directory(), Map.of()).asBoolean();
    }

    @Override
    public EventSubscription subscribe(Session session) throws IOException, InterruptedException {
        requireBound(session);
        var response = http.send(request("/event", session.directory(), null)
                .header("Accept", "text/event-stream").build(), HttpResponse.BodyHandlers.ofInputStream());
        InputStream stream = response.body();
        if (response.statusCode() != 200
                || response.headers().firstValue("Content-Type").filter(type -> type.startsWith("text/event-stream")).isEmpty()) {
            stream.close();
            throw new IOException("OpenCode 事件订阅失败，HTTP " + response.statusCode());
        }
        return new Subscription(stream, session.id());
    }

    private void requireBound(Session session) throws IOException, InterruptedException {
        resumeSession(session.directory(), session.id());
    }

    private Session verify(Path worktree, JsonNode metadata) throws IOException {
        var id = metadata.path("id").asText();
        var directory = metadata.path("directory").asText();
        if (id.isBlank() || directory.isBlank() || !Path.of(directory).toRealPath().equals(worktree.toRealPath())) {
            throw new IOException("OpenCode 会话不属于当前任务工作区");
        }
        if (!permissions.isEmpty() && !metadata.path("permission").equals(json.valueToTree(permissions))) {
            throw new IOException("OpenCode 会话的工具权限与任务不一致");
        }
        return new Session(id, worktree.toRealPath());
    }

    private String route(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,256}")) {
            throw new IllegalArgumentException("OpenCode 会话编号无效");
        }
        return "/session/" + id;
    }

    private HttpRequest.Builder request(String route, Path directory, Object body) throws IOException {
        String query = directory == null ? "" : "?directory="
                + URLEncoder.encode(directory.toString(), StandardCharsets.UTF_8);
        var request = HttpRequest.newBuilder(base.resolve(route + query)).timeout(Duration.ofSeconds(10));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return body == null ? request.GET() : request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
    }

    private JsonNode call(String route, Path directory, Object body) throws IOException, InterruptedException {
        var response = http.send(request(route, directory, body).build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("OpenCode 请求失败，HTTP " + response.statusCode());
        }
        return response.body().length == 0 ? json.nullNode() : json.readTree(response.body());
    }

    private final class Subscription implements EventSubscription {
        private final BufferedReader reader;
        private final InputStream stream;
        private final String sessionId;

        private Subscription(InputStream stream, String sessionId) {
            this.stream = stream;
            this.reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            this.sessionId = sessionId;
        }

        @Override
        public Event next() throws IOException {
            var data = new StringBuilder();
            for (String line; (line = reader.readLine()) != null;) {
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).stripLeading());
                } else if (line.isEmpty() && !data.isEmpty()) {
                    var frame = json.readTree(data.toString());
                    data.setLength(0);
                    var properties = frame.path("properties");
                    if (sessionId.equals(properties.path("sessionID").asText())
                            || sessionId.equals(properties.path("info").path("sessionID").asText())
                            || sessionId.equals(properties.path("part").path("sessionID").asText())) {
                        return new Event(frame.path("type").asText(), properties);
                    }
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException {
            stream.close();
        }
    }
}
