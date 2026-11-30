package com.sunbox.governance.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;

public interface AgentRuntime {
    record Health(boolean healthy, String version) {}
    record Session(String id, Path directory) {}
    record Prompt(String messageId, String provider, String model, String text) {}
    record Event(String type, JsonNode properties) {}

    interface EventSubscription extends AutoCloseable {
        Event next() throws IOException;
        @Override
        void close() throws IOException;
    }

    Health health() throws IOException, InterruptedException;
    Session createSession(Path worktree, String title) throws IOException, InterruptedException;
    Session resumeSession(Path worktree, String sessionId) throws IOException, InterruptedException;
    void send(Session session, Prompt prompt) throws IOException, InterruptedException;
    JsonNode messages(Session session) throws IOException, InterruptedException;
    JsonNode status(Session session) throws IOException, InterruptedException;
    EventSubscription subscribe(Session session) throws IOException, InterruptedException;
    boolean interrupt(Session session) throws IOException, InterruptedException;
}
