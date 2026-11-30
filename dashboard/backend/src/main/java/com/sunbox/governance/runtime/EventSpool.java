package com.sunbox.governance.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class EventSpool {
    record Event(String eventKey, long sequence, String executionId, String type,
            Map<String, String> payload, String occurredAt) {}
    record Gap(long first, long last) {}
    record Batch(List<Event> events, Gap gap) {}
    record State(long next, List<Event> events, Gap gap) {}

    private final Path file;
    private final int capacity;
    private final ObjectMapper mapper;
    private State state;

    EventSpool(Path file, int capacity, ObjectMapper mapper) throws IOException {
        if (capacity < 1) {
            throw new IllegalArgumentException("离线队列容量至少为 1");
        }
        this.file = file.toAbsolutePath();
        this.capacity = capacity;
        this.mapper = mapper;
        this.state = Files.exists(file) ? mapper.readValue(file.toFile(), State.class)
                : new State(1, List.of(), null);
    }

    synchronized Event append(String executionId, String type, Map<String, String> payload) throws IOException {
        var event = new Event(UUID.randomUUID().toString(), state.next(), executionId, type,
                Map.copyOf(payload), Instant.now().toString());
        var events = new ArrayList<>(state.events());
        events.add(event);
        Gap gap = state.gap();
        while (events.size() > capacity) {
            long removed = events.removeFirst().sequence();
            gap = new Gap(gap == null ? removed : gap.first(), removed);
        }
        store(new State(state.next() + 1, List.copyOf(events), gap));
        return event;
    }

    synchronized Batch batch() {
        return new Batch(List.copyOf(state.events()), state.gap());
    }

    synchronized void acknowledge(long through) throws IOException {
        if (through >= state.next()) {
            throw new IllegalArgumentException("服务端确认了尚未产生的事件");
        }
        Gap gap = state.gap();
        if (gap != null && through >= gap.first()) {
            gap = through >= gap.last() ? null : new Gap(through + 1, gap.last());
        }
        store(new State(state.next(),
                state.events().stream().filter(event -> event.sequence() > through).toList(), gap));
    }

    private void store(State updated) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        mapper.writeValue(temporary.toFile(), updated);
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        state = updated;
    }
}
