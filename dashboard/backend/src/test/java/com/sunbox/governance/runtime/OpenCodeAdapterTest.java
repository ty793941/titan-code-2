package com.sunbox.governance.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenCodeAdapterTest {
    @TempDir
    Path directory;

    @Test
    void exchangesRealHttpRequestsAndFiltersEventsBySession() throws Exception {
        Path worktree = Files.createDirectory(directory.resolve("work tree"));
        Path unrelated = Files.createDirectory(directory.resolve("another worktree"));
        var json = new ObjectMapper();
        var prompt = new AtomicReference<String>();
        var method = new AtomicReference<String>();
        var authorized = new AtomicReference<String>();
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var route = exchange.getRequestURI().getPath();
            switch (route) {
                case "/global/health" -> respond(exchange, "application/json",
                        "{\"healthy\":true,\"version\":\"1.19.6\"}");
                case "/session", "/session/ses_active" -> respond(exchange, "application/json",
                        json.writeValueAsString(Map.of("id", "ses_active", "directory", worktree.toString())));
                case "/session/ses_active/prompt_async" -> {
                    prompt.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    method.set(exchange.getRequestMethod());
                    authorized.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    query.set(exchange.getRequestURI().getQuery());
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                }
                case "/session/ses_active/abort" -> respond(exchange, "application/json", "true");
                case "/session/ses_active/message" -> respond(exchange, "application/json", "[]");
                case "/session/status" -> respond(exchange, "application/json",
                        "{\"ses_active\":{\"type\":\"busy\"}}");
                case "/event" -> respond(exchange, "text/event-stream", """
                        : heartbeat

                        data: {"type":"session.idle","properties":{"sessionID":"ses_elsewhere"}}

                        data: {"type":"session.status",
                        data: "properties":{"sessionID":"ses_active","status":{"type":"busy"}}}

                        """);
                default -> exchange.sendResponseHeaders(404, -1);
            }
        });
        server.start();
        try {
            var runtime = new OpenCodeAdapter(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "opencode", "example-secret", json);
            assertEquals(new AgentRuntime.Health(true, "1.19.6"), runtime.health());
            var session = runtime.createSession(worktree, "测试");
            assertEquals(session, runtime.resumeSession(worktree, session.id()));
            assertThrows(IOException.class, () -> runtime.resumeSession(unrelated, session.id()));
            try (var subscription = runtime.subscribe(session)) {
                runtime.send(session, new AgentRuntime.Prompt("msg_example", "provider", "model", "测试请求"));
                assertEquals("session.status", subscription.next().type());
            }
            assertEquals("POST", method.get());
            assertTrue(authorized.get().startsWith("Basic "));
            assertTrue(query.get().startsWith("directory="));
            assertEquals("测试请求", json.readTree(prompt.get()).path("parts").get(0).path("text").asText());
            assertEquals("busy", runtime.status(session).path("type").asText());
            assertTrue(runtime.messages(session).isEmpty());
            assertTrue(runtime.interrupt(session));
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        try (var stream = exchange.getResponseBody()) {
            stream.write(bytes);
        }
    }

    @Test
    void testingDispatchCannotCreateOrResumeAnEditableSession() throws Exception {
        var json = new ObjectMapper();
        var permission = new AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/session", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                permission.set(json.readTree(exchange.getRequestBody()).path("permission"));
            }
            respond(exchange, "application/json", json.writeValueAsString(Map.of(
                    "id", "ses_testing", "directory", directory.toString(), "permission", permission.get())));
        });
        server.start();
        try {
            var address = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var tester = new OpenCodeAdapter(address, "opencode", null, json, OpenCodeAdapter.Access.READ_ONLY);
            var developer = new OpenCodeAdapter(address, "opencode", null, json, OpenCodeAdapter.Access.EDIT);
            var session = tester.createSession(directory, "复测");
            assertTrue(permission.get().isArray());
            for (var entry : permission.get()) {
                if ("allow".equals(entry.path("action").asText())) {
                    assertTrue(List.of("read", "glob", "grep", "list").contains(entry.path("permission").asText()));
                }
            }
            assertEquals(session, tester.resumeSession(directory, session.id()));
            assertThrows(IOException.class, () -> developer.resumeSession(directory, session.id()));
            developer.createSession(directory, "修复");
            assertThrows(IOException.class, () -> tester.resumeSession(directory, session.id()));
        } finally {
            server.stop(0);
        }
    }
}
