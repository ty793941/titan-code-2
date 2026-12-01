package com.sunbox.governance.service;

import static com.sunbox.governance.repository.Store.number;
import static com.sunbox.governance.repository.Store.text;

import com.sunbox.governance.api.NodeDispatchController.Publish;
import com.sunbox.governance.api.NodeExecutionController.Claim;
import com.sunbox.governance.api.Requests.Version;
import com.sunbox.governance.repository.Store;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NodeDispatchService {
    private static final String AUTHORIZED_DISPATCH = """
            FROM node_task_dispatch d
            JOIN agent_execution e ON e.execution_id = d.execution_id
            JOIN task t ON t.task_id = d.task_id
            JOIN feature f ON f.feature_id = t.feature_id
            JOIN execution_node n ON n.node_id = d.node_id
            JOIN agent a ON a.agent_id = e.agent_id
            LEFT JOIN feature_spec_revision r ON r.revision_id = f.current_spec_revision_id
            WHERE d.node_id = ? AND f.project_id = n.project_id AND a.project_id = f.project_id
                AND a.member_id = n.member_id AND t.assignee_member_id = n.member_id
                AND t.assigned_agent_id = e.agent_id AND e.node_id = n.node_id
                AND (a.node_id = n.node_id OR EXISTS (
                    SELECT 1 FROM agent_node_authorization x WHERE x.agent_id = a.agent_id AND x.node_id = n.node_id
                ))
                AND a.status <> 'disabled' AND d.task_version = t.version AND d.repository_id = f.repository_id
                AND f.status NOT IN ('cancelled', 'delivered')
                AND t.status IN ('accepted', 'in_progress', 'rework')
                AND (a.role <> 'tester' OR t.task_type = 'testing')
                AND (t.task_type = 'testing' OR (
                    d.spec_revision_id = t.spec_revision_id
                    AND d.spec_revision_id = f.current_spec_revision_id AND r.status = 'approved'
                ))
            """;
    private final Store store;
    private final Writes writes;
    private final TaskService tasks;
    private final CollaborationService collaboration;
    private final Mirror mirror;

    public NodeDispatchService(Store store, Writes writes, TaskService tasks, CollaborationService collaboration,
            Mirror mirror) {
        this.store = store;
        this.writes = writes;
        this.tasks = tasks;
        this.collaboration = collaboration;
        this.mirror = mirror;
    }

    public void requirePublisher(String actor, String taskId) {
        tasks.authorize(actor, taskId, TaskService.Role.OWNER);
    }

    public Map<String, Object> publish(String actor, String taskId, Publish body) {
        requirePublisher(actor, taskId);
        var execution = store.one("""
                SELECT t.version, t.spec_revision_id, f.repository_id, f.project_id, e.node_id
                FROM task t JOIN feature f ON f.feature_id = t.feature_id
                JOIN agent_execution e ON e.task_id = t.task_id
                JOIN agent_session s ON s.session_id = e.session_id
                JOIN execution_node n ON n.node_id = e.node_id
                JOIN agent a ON a.agent_id = e.agent_id
                LEFT JOIN feature_spec_revision r ON r.revision_id = f.current_spec_revision_id
                WHERE t.task_id = ? AND e.execution_id = ? AND e.status = 'queued'
                    AND e.runtime_provider_id = 'opencode' AND NOT EXISTS (
                        SELECT 1 FROM task_execution_lease l WHERE l.execution_id = e.execution_id
                    )
                    AND t.status IN ('accepted', 'in_progress', 'rework')
                    AND f.status NOT IN ('cancelled', 'delivered')
                    AND n.project_id = f.project_id AND n.member_id = t.assignee_member_id
                    AND n.status <> 'disabled' AND a.project_id = f.project_id AND a.status <> 'disabled'
                    AND a.member_id = n.member_id AND a.agent_id = t.assigned_agent_id
                    AND (a.role <> 'tester' OR t.task_type = 'testing')
                    AND s.node_id = e.node_id AND s.task_id = e.task_id AND s.agent_id = e.agent_id
                    AND (a.node_id = n.node_id OR EXISTS (
                        SELECT 1 FROM agent_node_authorization x WHERE x.agent_id = a.agent_id AND x.node_id = n.node_id
                    ))
                    AND (t.task_type = 'testing' OR (t.task_type IN ('implementation', 'bug_fix', 'review')
                        AND t.spec_revision_id = f.current_spec_revision_id AND r.status = 'approved'))
                FOR UPDATE OF e
                """, taskId, body.executionId());
        if (execution == null) {
            throw new RuleViolation(409, "execution_not_dispatchable", "任务或执行当前不满足节点派发条件");
        }
        if (number(execution, "version") != body.taskVersion()) {
            throw new RuleViolation(409, "version_conflict", "任务版本已变化");
        }
        String repository = text(execution, "repository_id");
        mirror.commit(repository, body.baseCommit());
        var dispatch = store.one("""
                INSERT INTO node_task_dispatch(dispatch_id, execution_id, task_id, node_id, repository_id,
                    dispatched_by, task_version, spec_revision_id, base_commit)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (execution_id) DO NOTHING RETURNING *
                """, "DISPATCH-" + UUID.randomUUID(), body.executionId(), taskId, execution.get("node_id"),
                repository, actor, body.taskVersion(), execution.get("spec_revision_id"), body.baseCommit());
        if (dispatch == null) {
            throw new RuleViolation(409, "execution_already_dispatched", "执行已经派发");
        }
        audit(dispatch, "dispatch.published");
        return dispatch;
    }

    @Transactional
    public List<Map<String, Object>> poll(String auth, String nodeId) {
        var node = collaboration.requireDevice(auth, nodeId);
        if (!"online".equals(node.get("status"))) {
            return List.of();
        }
        return store.list("""
                SELECT d.dispatch_id, d.execution_id, d.task_id, d.repository_id, d.task_version,
                    d.spec_revision_id, d.base_commit, d.version, d.acknowledged_at, t.task_type
                """ + AUTHORIZED_DISPATCH + """
                    AND (e.status = 'queued' OR (d.acknowledged_at IS NOT NULL AND (
                        (e.status = 'running' AND EXISTS (
                            SELECT 1 FROM task_execution_lease l WHERE l.execution_id = e.execution_id
                                AND l.status = 'active' AND l.expires_at > now()
                        )) OR (e.status = 'failed' AND EXISTS (
                            SELECT 1 FROM retry_job j JOIN agent_execution next ON next.execution_id = j.execution_id
                            WHERE next.session_id = e.session_id AND j.status IN ('scheduled', 'running')
                        ))
                    )))
                ORDER BY d.created_at, d.dispatch_id LIMIT 100
                """, nodeId);
    }

    @Transactional
    public Map<String, Object> acknowledge(String auth, String key, String nodeId, String dispatchId, Version body) {
        return writes.applyNode(nodeId, key, "dispatch.acknowledge:" + dispatchId, body,
                () -> collaboration.requireDevice(auth, nodeId), node -> {
                    var dispatch = store.one("SELECT d.*, e.status AS execution_status " + AUTHORIZED_DISPATCH
                            + " AND d.dispatch_id = ? FOR UPDATE OF d", nodeId, dispatchId);
                    if (dispatch == null || !"online".equals(node.get("status"))) {
                        throw new RuleViolation(404, "dispatch_unavailable", "未找到可接收的节点派发");
                    }
                    FeatureService.checkVersion(dispatch, body);
                    if (dispatch.get("acknowledged_at") != null) {
                        return dispatch;
                    }
                    if (!"queued".equals(dispatch.get("execution_status"))) {
                        throw new RuleViolation(409, "execution_not_dispatchable", "执行已经离开队列");
                    }
                    var accepted = store.one("""
                            UPDATE node_task_dispatch SET acknowledged_at = now(), version = version + 1
                            WHERE dispatch_id = ? RETURNING *
                            """, dispatchId);
                    audit(accepted, "dispatch.acknowledged");
                    return accepted;
                });
    }

    void requireAcknowledged(String nodeId, String taskId, Claim claim) {
        var dispatch = store.one("SELECT * FROM node_task_dispatch WHERE execution_id = ?", claim.executionId());
        if (dispatch != null && (dispatch.get("acknowledged_at") == null
                || !nodeId.equals(dispatch.get("node_id")) || !taskId.equals(dispatch.get("task_id"))
                || !claim.taskVersion().equals(dispatch.get("task_version"))
                || !Objects.equals(claim.specRevisionId(), dispatch.get("spec_revision_id"))
                || !claim.baseCommit().equals(dispatch.get("base_commit")))) {
            throw new RuleViolation(409, "dispatch_not_acknowledged", "需先确认当前派发及其版本和 Git 基准");
        }
    }

    private void audit(Map<String, Object> dispatch, String type) {
        store.execute("""
                INSERT INTO execution_event(event_key,node_id,execution_id,session_id,agent_id,task_id,event_type,payload)
                SELECT ?, e.node_id, e.execution_id, e.session_id, e.agent_id, e.task_id, ?, CAST(? AS jsonb)
                FROM agent_execution e WHERE execution_id = ?
                """, UUID.randomUUID().toString(), type,
                writes.json(Map.of("dispatch_id", dispatch.get("dispatch_id"))), dispatch.get("execution_id"));
    }
}
