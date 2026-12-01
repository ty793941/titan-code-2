package com.sunbox.governance.service;

import static com.sunbox.governance.repository.Store.number;
import static com.sunbox.governance.repository.Store.text;

import com.sunbox.governance.api.NodeExecutionController.Claim;
import com.sunbox.governance.api.NodeExecutionController.Finish;
import com.sunbox.governance.api.NodeExecutionController.Gap;
import com.sunbox.governance.api.NodeExecutionController.SessionBinding;
import com.sunbox.governance.api.Requests.Version;
import com.sunbox.governance.repository.Store;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskLeaseService {
    private final Store store;
    private final Writes writes;
    private final CollaborationService collaboration;
    private final NodeDispatchService dispatches;
    private final BugService bugs;

    public TaskLeaseService(Store store, Writes writes, CollaborationService collaboration,
            NodeDispatchService dispatches, BugService bugs) {
        this.store = store;
        this.writes = writes;
        this.collaboration = collaboration;
        this.dispatches = dispatches;
        this.bugs = bugs;
    }

    @Transactional
    public Map<String, Object> claim(String auth, String key, String nodeId, String taskId, Claim body) {
        return run(auth, key, nodeId, "claim:" + taskId, body, node -> {
            if (!"online".equals(node.get("status")) || store.one("""
                    SELECT 1 FROM execution_node WHERE node_id = ?
                        AND last_heartbeat_at > now() - interval '60 seconds'
                    """, nodeId) == null) {
                throw conflict("node_offline", "节点需要有效心跳才能领取任务");
            }
            var task = task(node, taskId);
            if (number(task, "version") != body.taskVersion()) {
                throw conflict("version_conflict", "任务版本已变化");
            }
            verifyBaseline(task, body.specRevisionId());
            var execution = store.one("""
                    SELECT e.*, s.external_session_id, a.role AS agent_role FROM agent_execution e
                    JOIN agent_session s ON s.session_id = e.session_id
                    JOIN agent a ON a.agent_id = e.agent_id
                    WHERE e.execution_id = ? AND e.task_id = ? AND e.node_id = ?
                      AND s.task_id = e.task_id AND s.node_id = e.node_id AND s.agent_id = e.agent_id
                      AND a.project_id = ? AND a.member_id = ?
                      AND a.status <> 'disabled' AND (
                          a.node_id = e.node_id OR EXISTS (
                              SELECT 1 FROM agent_node_authorization n WHERE n.agent_id = a.agent_id AND n.node_id = e.node_id
                          )
                      )
                    FOR UPDATE OF e, s
                    """, body.executionId(), taskId, nodeId, node.get("project_id"), node.get("member_id"));
            if (execution == null || !Set.of("running", "queued").contains(text(execution, "status"))
                    || !Objects.equals(task.get("assigned_agent_id"), execution.get("agent_id"))) {
                throw conflict("execution_not_available", "执行尝试未分派给当前任务和节点");
            }
            if (TaskService.testerWriteTask(execution.get("agent_role"), task.get("task_type"))) {
                throw new RuleViolation(403, "tester_write_task_forbidden", "测试 Agent 不能执行实施或修复任务");
            }
            dispatches.requireAcknowledged(nodeId, taskId, body);
            if (store.one("""
                    SELECT 1 FROM retry_job WHERE execution_id = ? AND status = 'scheduled' AND next_run_at > now()
                    """, body.executionId()) != null) {
                throw conflict("retry_backoff", "等待重试退避结束");
            }
            if (store.one("""
                    SELECT 1 FROM task_execution_lease l
                    JOIN agent_execution e ON e.execution_id = l.execution_id
                    WHERE l.task_id = ? AND l.status = 'active'
                      AND (l.expires_at > now() OR e.status = 'running')
                    """, taskId) != null) {
                throw conflict("lease_conflict", "任务已有有效租约或原执行尚未确认停止");
            }
            store.execute("""
                    UPDATE task_execution_lease SET status = 'expired', ended_at = now(), version = version + 1
                    WHERE task_id = ? AND status = 'active'
                    """, taskId);
            var existing = store.one("""
                    SELECT * FROM worktree WHERE status = 'active' AND
                        (task_id = ? OR (node_id = ? AND (path = ? OR (branch_name = ? AND branch_name <> 'HEAD'))))
                    LIMIT 1 FOR UPDATE
                    """, taskId, nodeId, body.worktreePath(), body.branchName());
            String worktreeId = "WT-" + UUID.randomUUID();
            if (existing != null) {
                if (!taskId.equals(existing.get("task_id")) || !nodeId.equals(existing.get("node_id"))
                        || !body.worktreePath().equals(existing.get("path"))
                        || !body.branchName().equals(existing.get("branch_name"))
                        || !body.baseCommit().equals(existing.get("base_commit"))
                        || !Objects.equals(existing.get("agent_id"), execution.get("agent_id"))) {
                    throw conflict("worktree_conflict", "Git Worktree 或任务分支已绑定到其他执行范围");
                }
                worktreeId = text(existing, "worktree_id");
            } else {
                store.execute("""
                        INSERT INTO worktree(worktree_id, task_id, agent_id, node_id, path, branch_name, base_commit)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, worktreeId, taskId, execution.get("agent_id"), nodeId,
                        body.worktreePath(), body.branchName(), body.baseCommit());
            }
            var lease = store.one("""
                    INSERT INTO task_execution_lease(lease_id, task_id, node_id, execution_id, worktree_id,
                        spec_revision_id, status, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'active', now() + interval '60 seconds')
                    RETURNING *
                    """, "LEASE-" + UUID.randomUUID(), taskId, nodeId, body.executionId(), worktreeId, body.specRevisionId());
            store.execute("UPDATE agent_execution SET status = 'running' WHERE execution_id = ?", body.executionId());
            store.execute("""
                    UPDATE retry_job SET status = 'running' WHERE execution_id = ? AND status = 'scheduled'
                    """, body.executionId());
            lease.put("external_session_id", execution.get("external_session_id"));
            lease.put("session_id", execution.get("session_id"));
            lease.put("attempt", execution.get("attempt"));
            audit(lease, "node.lease_claimed", Map.of("worktree_id", worktreeId));
            return lease;
        });
    }

    @Transactional
    public Map<String, Object> bind(String auth, String key, String nodeId, String taskId, String leaseId,
            SessionBinding body) {
        return run(auth, key, nodeId, "bind:" + leaseId, body, node -> {
            var lease = activeLease(node, taskId, leaseId, body.version(), false);
            var session = store.one("""
                    UPDATE agent_session s SET external_session_id = ?, status = 'running',
                        last_resumed_at = CASE WHEN s.external_session_id IS NULL THEN s.last_resumed_at ELSE now() END,
                        updated_at = now(), version = version + 1
                    FROM agent_execution e WHERE e.execution_id = ? AND s.session_id = e.session_id
                        AND (s.external_session_id IS NULL OR s.external_session_id = ?)
                    AND NOT EXISTS (
                        SELECT 1 FROM agent_session other WHERE other.node_id = e.node_id
                            AND other.external_session_id = ? AND other.session_id <> s.session_id
                    )
                    RETURNING s.session_id, s.version, s.status
                    """, body.externalSessionId(), lease.get("execution_id"), body.externalSessionId(),
                    body.externalSessionId());
            if (session == null) {
                throw conflict("session_binding_conflict", "执行已经绑定到另一个 OpenCode 会话");
            }
            audit(lease, "node.session_bound", Map.of("session_id", session.get("session_id")));
            return session;
        });
    }

    @Transactional
    public Map<String, Object> renew(String auth, String key, String nodeId, String taskId, String leaseId, Version body) {
        return run(auth, key, nodeId, "renew:" + leaseId, body, node -> {
            var lease = activeLease(node, taskId, leaseId, body.version(), false);
            var task = task(node, taskId);
            verifyBaseline(task, text(lease, "spec_revision_id"));
            return store.one("""
                    UPDATE task_execution_lease SET version = version + 1, expires_at = now() + interval '60 seconds'
                    WHERE lease_id = ? RETURNING *
                    """, leaseId);
        });
    }

    @Transactional
    public Map<String, Object> finish(String auth, String key, String nodeId, String taskId, String leaseId, Finish body) {
        return run(auth, key, nodeId, "finish:" + leaseId, body, node -> {
            var lease = activeLease(node, taskId, leaseId, body.version(), true);
            Map<String, Object> iteration = null;
            Map<String, Object> task = null;
            String baseCommit = null;
            if (body.bugResult() != null) {
                iteration = bugs.lockAgentIteration(taskId);
                task = task(node, taskId);
                baseCommit = verifyBugResult(node, lease, task, body);
            }
            var execution = store.one("""
                    UPDATE agent_execution SET status = ?, commit_sha = ?, error = ?, finished_at = now()
                    WHERE execution_id = ? AND status = 'running' RETURNING *
                    """, body.status(), body.commitSha(), body.reason(), lease.get("execution_id"));
            if (execution == null) {
                throw conflict("execution_already_finished", "执行尝试已结束");
            }
            if (body.usage() != null) {
                var usage = body.usage();
                if (!"opencode".equals(execution.get("runtime_provider_id"))) {
                    throw new RuleViolation(422, "invalid_execution_usage", "模型用量须来自 OpenCode 执行", "usage");
                }
                store.execute("""
                        INSERT INTO agent_execution_usage(execution_id, provider_id, model_id, input_tokens,
                            output_tokens, estimated_cost_usd) VALUES (?, ?, ?, ?, ?, ?)
                        """, execution.get("execution_id"), usage.providerId(), usage.modelId(), usage.inputTokens(),
                        usage.outputTokens(), usage.estimatedCostUsd());
            }
            String sessionState = switch (body.status()) {
                case "succeeded" -> "available";
                case "interrupted" -> "interrupted";
                default -> "failed";
            };
            store.execute("""
                    UPDATE agent_session SET status = ?, version = version + 1, updated_at = now()
                    WHERE session_id = ?
                    """, sessionState, execution.get("session_id"));
            if (body.commitSha() != null) {
                store.execute("UPDATE worktree SET head_commit = ? WHERE worktree_id = ?",
                        body.commitSha(), lease.get("worktree_id"));
            }
            store.execute("""
                    UPDATE retry_job SET status = ? WHERE execution_id = ? AND status = 'running'
                    """, "succeeded".equals(body.status()) ? "succeeded" : "failed", execution.get("execution_id"));
            if ("failed".equals(body.status())) {
                scheduleRetry(execution, body.reason());
            }
            var finished = store.one("""
                    UPDATE task_execution_lease SET status = 'completed', ended_at = now(), version = version + 1
                    WHERE lease_id = ? RETURNING *
                    """, leaseId);
            audit(lease, "node.execution_finished", Map.of("status", body.status()));
            if (body.bugResult() != null) {
                finished.put("bug_id", bugs.applyAgentResult(text(node, "member_id"), task, execution, iteration,
                        body.bugResult(), baseCommit));
            }
            return finished;
        });
    }

    private String verifyBugResult(Map<String, Object> node, Map<String, Object> lease, Map<String, Object> task,
            Finish body) {
        String action = body.bugResult().action();
        if (action.isEmpty() || !"succeeded".equals(body.status()) || body.commitSha() == null || body.reason() != null) {
            throw new RuleViolation(422, "invalid_bug_result", "成功执行须提交单一 Bug 动作和 Git 提交");
        }
        String revision = text(lease, "spec_revision_id");
        verifyBaseline(task, revision);
        if (revision != null && (!revision.equals(task.get("current_spec_revision_id"))
                || !revision.equals(task.get("spec_revision_id")) || !"approved".equals(task.get("revision_status")))) {
            throw conflict("stale_spec_revision", "Bug 动作必须使用当前批准的规范");
        }
        var authorized = store.one("""
                SELECT w.base_commit, w.branch_name
                FROM agent_execution e JOIN agent_session s ON s.session_id = e.session_id
                JOIN worktree w ON w.worktree_id = ? AND w.task_id = e.task_id
                    AND w.agent_id = e.agent_id AND w.node_id = e.node_id
                JOIN agent a ON a.agent_id = e.agent_id
                JOIN node_task_dispatch d ON d.task_id = e.task_id AND d.node_id = e.node_id
                JOIN agent_execution original ON original.execution_id = d.execution_id AND original.session_id = s.session_id
                WHERE e.execution_id = ? AND e.agent_id = ? AND a.member_id = ?
                    AND a.project_id = ? AND a.role = ? AND a.status <> 'disabled'
                    AND e.runtime_provider_id = 'opencode' AND s.external_session_id IS NOT NULL
                    AND d.acknowledged_at IS NOT NULL AND d.task_version = ?
                    AND d.base_commit = w.base_commit AND d.spec_revision_id IS NOT DISTINCT FROM ?
                    AND (a.node_id = e.node_id OR EXISTS (SELECT 1 FROM agent_node_authorization n
                        WHERE n.agent_id = e.agent_id AND n.node_id = e.node_id))
                """, lease.get("worktree_id"), lease.get("execution_id"), task.get("assigned_agent_id"),
                node.get("member_id"), node.get("project_id"), "fix".equals(action) ? "developer" : "tester",
                task.get("version"), revision);
        if (authorized == null) {
            throw new RuleViolation(403, "bug_action_not_allowed", "需要已有派发及绑定会话的有效 Agent 执行");
        }
        String base = text(authorized, "base_commit");
        boolean detached = "HEAD".equals(authorized.get("branch_name"));
        if ("fix".equals(action) ? detached || base.equals(body.commitSha())
                : !detached || !base.equals(body.commitSha())) {
            throw new RuleViolation(422, "invalid_bug_worktree", "Bug 动作的提交或 Worktree 与派发基准不符");
        }
        return base;
    }

    @Transactional
    public Map<String, Object> recordGap(String auth, String key, String nodeId, Gap body) {
        return run(auth, key, nodeId, "event-gap", body, node -> {
            if (body.lastSequence() < body.firstSequence()) {
                throw new RuleViolation(422, "invalid_event_gap", "事件缺口的结束序号不能小于开始序号");
            }
            store.execute("""
                    INSERT INTO node_event_gap(node_id, first_sequence, last_sequence) VALUES (?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """, nodeId, body.firstSequence(), body.lastSequence());
            return Map.of("status", "manual", "through", body.lastSequence());
        });
    }

    private void scheduleRetry(Map<String, Object> failed, String reason) {
        int attempt = number(failed, "attempt");
        String nextId = attempt < 3 ? "EXEC-" + UUID.randomUUID() : text(failed, "execution_id");
        if (attempt < 3) {
            store.execute("""
                    INSERT INTO agent_execution(execution_id, session_id, agent_id, task_id, node_id,
                        runtime_provider_id, attempt, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'queued')
                    """, nextId, failed.get("session_id"), failed.get("agent_id"), failed.get("task_id"),
                    failed.get("node_id"), failed.get("runtime_provider_id"), attempt + 1);
        }
        store.execute("""
                INSERT INTO retry_job(retry_id, task_id, execution_id, previous_execution_id, attempt, reason,
                    status, next_run_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now() + make_interval(secs => ?))
                """, "RETRY-" + UUID.randomUUID(), failed.get("task_id"), nextId, failed.get("execution_id"),
                attempt < 3 ? attempt + 1 : attempt, Objects.requireNonNullElse(reason, "runtime_error"),
                attempt < 3 ? "scheduled" : "manual", 5 * attempt);
    }

    private Map<String, Object> activeLease(Map<String, Object> node, String taskId, String leaseId, int version,
            boolean allowExpired) {
        var lease = store.one("""
                SELECT l.*, l.expires_at > now() AS fresh
                FROM task_execution_lease l
                WHERE l.lease_id = ? AND l.task_id = ? AND l.node_id = ? AND l.status = 'active' FOR UPDATE OF l
                """, leaseId, taskId, node.get("node_id"));
        if (lease == null || (!allowExpired && !Boolean.TRUE.equals(lease.get("fresh")))) {
            throw conflict("invalid_lease", "任务租约无效或已过期");
        }
        if (number(lease, "version") != version) {
            throw conflict("version_conflict", "节点租约版本已变化");
        }
        return lease;
    }

    private Map<String, Object> task(Map<String, Object> node, String taskId) {
        var task = store.one("""
                SELECT t.*, f.current_spec_revision_id, r.status AS revision_status, f.status AS feature_status
                FROM task t JOIN feature f ON f.feature_id = t.feature_id
                LEFT JOIN feature_spec_revision r ON r.revision_id = f.current_spec_revision_id
                WHERE t.task_id = ? AND f.project_id = ? AND t.assignee_member_id = ?
                FOR UPDATE OF t, f
                """, taskId, node.get("project_id"), node.get("member_id"));
        if (task == null) {
            throw new RuleViolation(403, "task_role_required", "节点成员无权执行任务");
        }
        if (Set.of("cancelled", "delivered").contains(text(task, "feature_status"))
                || !Set.of("accepted", "in_progress", "rework").contains(text(task, "status"))) {
            throw conflict("invalid_task_state", "任务当前状态不允许节点执行");
        }
        return task;
    }

    private void verifyBaseline(Map<String, Object> task, String revision) {
        if (Set.of("implementation", "bug_fix", "review").contains(text(task, "task_type"))
                && (revision == null || !revision.equals(task.get("current_spec_revision_id"))
                    || !revision.equals(task.get("spec_revision_id")) || !"approved".equals(task.get("revision_status")))) {
            throw conflict("approved_baseline_required", "任务需要当前批准的规范修订");
        }
    }

    @Transactional
    public Map<String, Object> leaseState(String auth, String nodeId, String taskId, String leaseId) {
        device(auth, nodeId);
        var lease = store.one("""
                SELECT l.*, l.expires_at > now() AS fresh, s.external_session_id, e.status AS execution_status
                FROM task_execution_lease l JOIN agent_execution e ON e.execution_id = l.execution_id
                JOIN agent_session s ON s.session_id = e.session_id
                WHERE l.node_id = ? AND l.task_id = ? AND l.lease_id = ?
                """, nodeId, taskId, leaseId);
        if (lease == null) {
            throw new RuleViolation(404, "lease_not_found", "未找到节点任务租约");
        }
        return lease;
    }

    @Transactional
    public Map<String, Object> deviceState(String auth, String nodeId) {
        var node = device(auth, nodeId);
        return Map.of("version", node.get("version"), "status", node.get("status"));
    }

    @Transactional
    public Map<String, Object> nextRetry(String auth, String nodeId, String taskId, String executionId) {
        var node = device(auth, nodeId);
        var task = task(node, taskId);
        var retry = store.one("""
                SELECT j.*, j.next_run_at <= now() AS ready
                FROM retry_job j JOIN agent_execution e ON e.execution_id = j.execution_id
                WHERE j.task_id = ? AND j.previous_execution_id = ? AND e.node_id = ?
                ORDER BY j.created_at DESC LIMIT 1
                """, taskId, executionId, nodeId);
        if (retry == null) {
            return Map.of("status", "none");
        }
        retry.put("task_version", task.get("version"));
        retry.put("spec_revision_id", task.get("spec_revision_id"));
        return retry;
    }

    private Map<String, Object> device(String auth, String nodeId) {
        return collaboration.requireDevice(auth, nodeId);
    }

    private Map<String, Object> run(String auth, String key, String nodeId, String operation, Object input,
            Function<Map<String, Object>, Map<String, Object>> action) {
        return writes.applyNode(nodeId, key, operation, input, () -> device(auth, nodeId), action);
    }

    private void audit(Map<String, Object> lease, String type, Map<String, Object> payload) {
        store.execute("""
                INSERT INTO execution_event(event_key,node_id,execution_id,session_id,agent_id,task_id,event_type,payload)
                SELECT ?, e.node_id, e.execution_id, e.session_id, e.agent_id, e.task_id, ?, CAST(? AS jsonb)
                FROM agent_execution e WHERE execution_id = ?
                """, UUID.randomUUID().toString(), type, writes.json(payload), lease.get("execution_id"));
    }

    private RuleViolation conflict(String code, String message) {
        return new RuleViolation(409, code, message);
    }
}
