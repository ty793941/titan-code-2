package com.sunbox.governance.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sunbox.governance.api.NodeExecutionController.BugResult;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Validator;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "governance.node.enabled", havingValue = "true")
public class LocalExecutionNode implements ApplicationRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(LocalExecutionNode.class);
    private final Environment env;
    private final ObjectMapper json;
    private final Validator validator;
    private final WorktreeValidator worktrees = new WorktreeValidator();
    private final java.util.concurrent.ScheduledExecutorService workers = Executors.newScheduledThreadPool(2);
    private DispatchWorkers dispatchWorkers;

    public LocalExecutionNode(Environment env, ObjectMapper json, Validator validator) {
        this.env = env;
        this.json = json;
        this.validator = validator;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        var center = new NodeCenterClient(URI.create(required("CENTER_URL")), required("ID"),
                required("DEVICE_TOKEN"), json);
        String approvalDir = env.getProperty("NODE_DISPATCH_APPROVALS_DIR");
        boolean pollingEnabled = approvalDir != null && !approvalDir.isBlank();
        var runtime = openCode(pollingEnabled ? OpenCodeAdapter.Access.EDIT : OpenCodeAdapter.Access.UNRESTRICTED);
        var spool = new EventSpool(Path.of(required("SPOOL_FILE")), 1_000, json);
        String memberToken = env.getProperty("NODE_MEMBER_TOKEN");
        if (memberToken != null && !memberToken.isBlank()) {
            center.register(memberToken, required("PROJECT_ID"), required("NAME"), capabilities(runtime));
        }

        center.heartbeat(capabilities(runtime));
        workers.scheduleWithFixedDelay(() -> synchronize(center, runtime, spool), 0, 10, TimeUnit.SECONDS);
        String taskFile = env.getProperty("NODE_TASK_FILE");
        if (pollingEnabled) {
            if (taskFile != null && !taskFile.isBlank()) {
                throw new IllegalArgumentException("节点只能选择一种任务来源");
            }
            var approvals = new NodeDispatchApprovals(Path.of(approvalDir), required("REPOSITORY_ID"),
                    required("MODEL_PROVIDER"), required("MODEL_ID"), json);
            dispatchWorkers = new DispatchWorkers(env.getProperty("NODE_MAX_CONCURRENT_TASKS"));
            var testingRuntime = openCode(OpenCodeAdapter.Access.READ_ONLY);
            workers.scheduleWithFixedDelay(() -> receiveDispatch(center, runtime, testingRuntime, spool, approvals),
                    0, 5, TimeUnit.SECONDS);
        } else if (taskFile != null && !taskFile.isBlank()) {
            var task = json.readTree(Path.of(taskFile).toFile());
            workers.execute(() -> executeTask(center, runtime, spool, task, null));
        }
    }

    private OpenCodeAdapter openCode(OpenCodeAdapter.Access access) {
        return new OpenCodeAdapter(URI.create(required("OPENCODE_URL")),
                env.getProperty("NODE_OPENCODE_USERNAME", "opencode"),
                env.getProperty("NODE_OPENCODE_PASSWORD"), json, access);
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
        if (dispatchWorkers != null) {
            dispatchWorkers.close();
        }
    }

    private Map<String, Object> capabilities(AgentRuntime runtime) {
        try {
            var health = runtime.health();
            return Map.of("runtime", "opencode", "version", health.version(), "ready", health.healthy());
        } catch (IOException error) {
            return Map.of("runtime", "opencode", "ready", false);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Map.of("runtime", "opencode", "ready", false);
        }
    }

    private void synchronize(NodeCenterClient center, AgentRuntime runtime, EventSpool spool) {
        try {
            center.heartbeat(capabilities(runtime));
            center.flush(spool);
        } catch (IOException error) {
            LOGGER.warn("node_sync_failed error_type={}", error.getClass().getSimpleName());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void receiveDispatch(NodeCenterClient center, AgentRuntime runtime, AgentRuntime testingRuntime, EventSpool spool,
            NodeDispatchApprovals approvals) {
        try {
            if (!dispatchWorkers.hasCapacity() || !runtime.health().healthy()) {
                return;
            }
            for (var dispatch : center.dispatches()) {
                if (!dispatchWorkers.hasCapacity()) {
                    return;
                }
                String dispatchId = field(dispatch, "dispatch_id");
                try {
                    var task = approvals.resolve(dispatch);
                    if (task.isEmpty()) {
                        continue;
                    }
                    var binding = binding(task.get());
                    Path worktree = validateWorktree(binding);
                    AgentRuntime assignedRuntime = java.util.Set.of("testing", "review").contains(field(task.get(), "task_type"))
                            ? testingRuntime : runtime;
                    dispatchWorkers.tryStart(field(task.get(), "task_id"), worktree, binding.branch(),
                            () -> executeDispatch(center, assignedRuntime, spool, dispatch, task.get(), worktree));
                } catch (IOException | IllegalArgumentException error) {
                    LOGGER.warn("node_dispatch_pending dispatch_id={} error_type={}",
                            dispatchId, error.getClass().getSimpleName());
                }
            }
        } catch (IOException | IllegalArgumentException error) {
            LOGGER.warn("node_dispatch_poll_failed error_type={}", error.getClass().getSimpleName());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void executeDispatch(NodeCenterClient center, AgentRuntime runtime, EventSpool spool,
            JsonNode dispatch, JsonNode task, Path worktree) {
        String dispatchId = field(dispatch, "dispatch_id");
        try {
            if (dispatch.path("acknowledged_at").isNull()) {
                center.acknowledgeDispatch(dispatchId, dispatch.path("version").asInt());
            }
            executeTask(center, runtime, spool, task, worktree);
        } catch (IOException error) {
            LOGGER.warn("node_dispatch_pending dispatch_id={} error_type={}",
                    dispatchId, error.getClass().getSimpleName());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private WorktreeValidator.Binding binding(JsonNode task) {
        return new WorktreeValidator.Binding(Path.of(required("REPOSITORY")),
                Path.of(field(task, "worktree_path")), field(task, "branch_name"), field(task, "base_commit"));
    }

    private Path validateWorktree(WorktreeValidator.Binding binding) throws IOException, InterruptedException {
        Path root = Path.of(required("WORKTREE_ROOT")).toRealPath();
        Path worktree = worktrees.validate(binding);
        if (!worktree.startsWith(root) || worktree.equals(root)) {
            throw new IllegalArgumentException("任务工作区位于节点授权目录之外");
        }
        return worktree;
    }

    private void executeTask(NodeCenterClient center, AgentRuntime runtime, EventSpool spool, JsonNode task,
            Path reservedWorktree) {
        String taskId = field(task, "task_id");
        String executionId = field(task, "execution_id");
        int version = task.path("task_version").asInt();
        String revision = task.path("spec_revision_id").asText(null);
        try {
            var binding = binding(task);
            Path worktree = validateWorktree(binding);
            if (reservedWorktree != null && !reservedWorktree.equals(worktree)) {
                throw new IllegalArgumentException("任务工作区与节点预留目录不一致");
            }
            String prompt = Files.readString(Path.of(field(task, "prompt_file")));
            String bugAction = reservedWorktree == null ? "" : task.path("bug_action").asText("");
            Path evidenceRepo = "fix".equals(bugAction) ? Path.of(required("BUG_EVIDENCE_REPOSITORY")) : null;
            if (!bugAction.isEmpty()) {
                prompt += bugInstructions(bugAction);
            }
            while (!Thread.currentThread().isInterrupted()) {
                if (!worktree.equals(validateWorktree(binding))) {
                    throw new IllegalArgumentException("任务工作区在领取前发生变化");
                }
                var claim = new HashMap<String, Object>(Map.of("execution_id", executionId, "task_version", version,
                        "worktree_path", worktree.toString(), "branch_name", binding.branch(),
                        "base_commit", binding.baseCommit()));
                if (revision != null) {
                    claim.put("spec_revision_id", revision);
                }
                String lease = center.claim(taskId, executionId, claim).path("lease_id").asText();
                var state = center.lease(taskId, lease);
                String outcome = state.path("execution_status").asText();
                if ("active".equals(state.path("status").asText())) {
                    outcome = executeAttempt(center, runtime, spool, task, binding, worktree, prompt,
                            taskId, executionId, lease, state, bugAction, evidenceRepo);
                }
                if (!"failed".equals(outcome)) {
                    return;
                }
                JsonNode retry = waitForRetry(center, taskId, executionId);
                if (!java.util.Set.of("scheduled", "running").contains(retry.path("status").asText())) {
                    return;
                }
                executionId = field(retry, "execution_id");
                version = retry.path("task_version").asInt();
                revision = retry.path("spec_revision_id").asText(null);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException error) {
            LOGGER.warn("node_task_stopped task_id={} execution_id={} error_type={}",
                    taskId, executionId, error.getClass().getSimpleName());
        }
    }

    private String executeAttempt(NodeCenterClient center, AgentRuntime runtime, EventSpool spool, JsonNode task,
            WorktreeValidator.Binding binding, Path worktree, String prompt, String taskId, String executionId,
            String lease, JsonNode state, String bugAction, Path evidenceRepo)
            throws IOException, InterruptedException {
        int version = state.path("version").asInt();
        if (!state.path("fresh").asBoolean()) {
            throw new IOException("已过期租约需要确认原执行已停止");
        }
        String externalId = state.path("external_session_id").asText(null);
        if (!bugAction.isEmpty() && externalId == null
                && (!worktrees.clean(worktree) || !binding.baseCommit().equals(worktrees.head(worktree)))) {
            var body = Map.<String, Object>of("version", version, "status", "failed", "reason", "invalid_bug_result");
            spool.append(executionId, "execution.failed", Map.of());
            finish(center, taskId, lease, body);
            return "failed";
        }
        var session = externalId == null ? runtime.createSession(worktree, taskId)
                : runtime.resumeSession(worktree, externalId);
        center.leaseAction(taskId, lease, "session", "session-" + version,
                Map.of("version", version, "external_session_id", session.id()));
        String messageId = "msg_" + UUID.nameUUIDFromBytes(executionId.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
        var request = new AgentRuntime.Prompt(messageId, field(task, "provider"), field(task, "model"), prompt);
        spool.append(executionId, "execution.started", Map.of());
        String status;
        String reason = null;
        JsonNode reply = null;
        JsonNode messages = null;
        try (var sse = Executors.newVirtualThreadPerTaskExecutor(); var stream = runtime.subscribe(session)) {
            messages = runtime.messages(session);
            if (!sent(messages, messageId)) {
                runtime.send(session, request);
            }
            var read = sse.submit(stream::next);
            Instant deadline = Instant.now().plus(Duration.ofMinutes(5));
            Instant renewAt = Instant.now().plusSeconds(25);
            while (true) {
                if (Instant.now().isAfter(renewAt)) {
                    var renewed = center.leaseAction(taskId, lease, "renew", "renew-" + version,
                            Map.of("version", version));
                    version = renewed.path("version").asInt();
                    renewAt = Instant.now().plusSeconds(25);
                }
                try {
                    messages = runtime.messages(session);
                } catch (HttpTimeoutException error) {
                    if (Instant.now().isAfter(deadline)) {
                        throw error;
                    }
                    // 查询超时后继续追踪同一会话，避免中断正在运行的工具调用。
                    continue;
                }
                reply = completedReply(messages, messageId);
                if (reply != null) {
                    var error = reply.path("info").path("error");
                    status = error.isMissingNode() || error.isNull() ? "succeeded"
                            : "MessageAbortedError".equals(error.path("name").asText()) ? "interrupted" : "failed";
                    if ("failed".equals(status)) {
                        reason = "runtime_error";
                    }
                    break;
                }
                if (Instant.now().isAfter(deadline)) {
                    if (!runtime.interrupt(session)) {
                        throw new IOException("无法确认 OpenCode 已停止");
                    }
                    status = "failed";
                    reason = "runtime_timeout";
                    break;
                }
                if (read == null) {
                    Thread.sleep(2_000);
                    continue;
                }
                try {
                    var event = read.get(2, TimeUnit.SECONDS);
                    if (event == null) {
                        read = null;
                    } else {
                        record(spool, executionId, event);
                        read = sse.submit(stream::next);
                    }
                } catch (TimeoutException ignored) {
                    // OpenCode 在空闲期间不会持续发送任务事件，循环仍会定期续租。
                } catch (ExecutionException error) {
                    read = null;
                    spool.append(executionId, "runtime.event_disconnected", Map.of());
                }
            }
        } catch (IOException error) {
            if (!runtime.interrupt(session)) {
                throw error;
            }
            status = "failed";
            reason = "runtime_error";
        }
        var body = new HashMap<String, Object>(Map.of("version", version, "status", status));
        if (reason != null) {
            body.put("reason", reason);
        }
        var usage = OpenCodeUsage.from(messages, request);
        if (usage != null && validator.validate(usage).isEmpty()) {
            body.put("usage", usage);
        }
        if ("succeeded".equals(status)) {
            if (bugAction.isEmpty()) {
                worktrees.validate(binding);
                String commit = worktrees.head(worktree);
                if (!commit.equals(binding.baseCommit()) || "HEAD".equals(binding.branch())) {
                    body.put("commit_sha", commit);
                }
            } else {
                try {
                    var result = bugResult(reply, bugAction);
                    String commit = worktrees.head(validateWorktree(binding));
                    if ("fix".equals(bugAction)) {
                        commit = worktrees.publishFix(binding, worktree, evidenceRepo, executionId);
                    } else if (!binding.baseCommit().equals(commit) || !worktrees.clean(worktree)) {
                        throw new IllegalArgumentException("只读执行后的工作区必须与派发基准一致");
                    }
                    body.put("commit_sha", commit);
                    body.put("bug_result", result);
                } catch (JsonProcessingException | IllegalArgumentException error) {
                    status = "failed";
                    body.put("status", status);
                    body.put("reason", "invalid_bug_result");
                }
            }
        }
        if (body.containsKey("bug_result")) {
            try {
                finish(center, taskId, lease, body);
            } catch (NodeCenterClient.CenterFailure error) {
                if (!error.resultRejected()) {
                    throw error;
                }
                LOGGER.warn("node_bug_result_rejected execution_id={} detail={}", executionId, error.getMessage());
                status = "failed";
                body.put("status", status);
                body.put("reason", "bug_result_rejected");
                body.remove("bug_result");
                body.remove("commit_sha");
                finish(center, taskId, lease, body);
            }
            spool.append(executionId, "execution." + status, Map.of());
        } else {
            spool.append(executionId, "execution." + status, Map.of());
            finish(center, taskId, lease, body);
        }
        return status;
    }

    private void finish(NodeCenterClient center, String taskId, String lease, Map<String, Object> body)
            throws IOException, InterruptedException {
        while (true) {
            try {
                center.leaseAction(taskId, lease, "finish", "finish-" + lease, body);
                return;
            } catch (NodeCenterClient.CenterFailure error) {
                if (!error.retryable()) {
                    throw error;
                }
            } catch (IOException error) {
                LOGGER.warn("node_finish_pending task_id={} lease_id={}", taskId, lease);
            }
            Thread.sleep(5_000);
        }
    }

    private JsonNode waitForRetry(NodeCenterClient center, String taskId, String executionId)
            throws IOException, InterruptedException {
        while (true) {
            var retry = center.retry(taskId, executionId);
            if (!"scheduled".equals(retry.path("status").asText()) || retry.path("ready").asBoolean()) {
                return retry;
            }
            Thread.sleep(2_000);
        }
    }

    private boolean sent(JsonNode messages, String messageId) {
        for (var message : messages) {
            if (messageId.equals(message.path("info").path("id").asText())) {
                return true;
            }
        }
        return false;
    }

    private JsonNode completedReply(JsonNode messages, String messageId) {
        for (var message : messages) {
            var info = message.path("info");
            if (!"assistant".equals(info.path("role").asText())
                    || !messageId.equals(info.path("parentID").asText())) {
                continue;
            }
            var error = info.path("error");
            if (!error.isMissingNode() && !error.isNull()) {
                return message;
            }
            if (info.path("time").path("completed").isNumber() && "stop".equals(info.path("finish").asText())) {
                return message;
            }
        }
        return null;
    }

    private String bugInstructions(String action) {
        return "\n\nAfter the task, reply with only the requested JSON object. Use these keys:\n" + switch (action) {
            case "report" -> """
                    {"report":{"title":"summary","reproduction_steps":"steps","expected_result":"expected value","actual_result":"observed value","evidence":"what you observed"}}
                    """;
            case "fix" -> """
                    {"fix":{"root_cause":"cause","fix_summary":"changes made","developer_test_result":"checks performed"}}
                    """;
            case "retest" -> """
                    {"retest":{"actual_result":"observed value","close_requested":true}}
                    Set close_requested to true only when you request closure after a passing retest.
                    """;
            default -> throw new IllegalArgumentException("未知 Bug 动作");
        };
    }

    private BugResult bugResult(JsonNode reply, String action) throws JsonProcessingException {
        var answer = new StringBuilder();
        for (var part : reply.path("parts")) {
            if ("text".equals(part.path("type").asText())) {
                answer.append(part.path("text").asText());
            }
        }
        String response = answer.toString().strip();
        if (response.startsWith("```json") && response.endsWith("```")) {
            response = response.substring(7, response.length() - 3).strip();
        }
        if (response.length() > 32_768) {
            throw new IllegalArgumentException("Bug 结果超过大小限制");
        }
        var result = json.readerFor(BugResult.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).<BugResult>readValue(response);
        if (result == null || !action.equals(result.action()) || !validator.validate(result).isEmpty()) {
            throw new IllegalArgumentException("Bug 结果与节点授权动作或字段约束不符");
        }
        return result;
    }

    private void record(EventSpool spool, String executionId, AgentRuntime.Event event) throws IOException {
        // 事件内容可能携带工具输出、提示词或凭证。仅上传运行时已知类型及有限状态。
        switch (event.type()) {
            case "session.status" -> {
                String state = event.properties().path("status").path("type").asText();
                if (java.util.Set.of("busy", "idle", "retry").contains(state)) {
                    spool.append(executionId, event.type(), Map.of("state", state));
                }
            }
            case "message.updated", "message.part.updated", "session.error", "session.idle", "session.diff" ->
                    spool.append(executionId, event.type(), Map.of());
            default -> { }
        }
    }

    private String required(String key) {
        String value = env.getProperty("NODE_" + key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少节点配置 NODE_" + key);
        }
        return value;
    }

    private String field(JsonNode data, String key) {
        String value = data.path(key).asText();
        if (value.isBlank()) {
            throw new IllegalArgumentException("缺少任务配置 " + key);
        }
        return value;
    }
}
