package com.sunbox.governance.service;

import com.sunbox.governance.api.Requests;
import com.sunbox.governance.repository.Store;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import static com.sunbox.governance.repository.Store.number;
import static com.sunbox.governance.repository.Store.text;
import static com.sunbox.governance.service.FeatureService.checkVersion;
import static com.sunbox.governance.service.FeatureService.randomId;

@Service
public class CollaborationService {
    private final Store store;
    private final Writes writes;

    public CollaborationService(Store store, Writes writes) {
        this.store = store;
        this.writes = writes;
    }

    public void requireProjectWrite(String actor, String projectId) {
        String role = store.role(projectId, actor);
        if (role == null || "viewer".equals(role)) {
            throw new RuleViolation(403, "project_write_required", "当前成员没有项目写入权限");
        }
    }

    public void requireAgentOwner(String actor, String agentId) {
        ownedAgent(actor, agentId);
    }

    Map<String, Object> ownedAgent(String actor, String agentId) {
        var agent = agent(agentId);
        requireProjectWrite(actor, text(agent, "project_id"));
        if (!actor.equals(agent.get("member_id")) || "disabled".equals(agent.get("status"))) {
            throw new RuleViolation(403, "agent_access_denied", "需要有效的 Agent 所属成员身份");
        }
        return agent;
    }

    private Map<String, Object> agent(String agentId) {
        return found(store.one("SELECT * FROM agent WHERE agent_id = ? FOR UPDATE", agentId),
                "agent_not_found", "未找到 Agent");
    }

    public Map<String, Object> registerNode(String actor, Requests.RegisterNode body) {
        requireProjectWrite(actor, body.projectId());
        String digest = Writes.digest(body.deviceToken());
        requireUnusedCredential(digest);
        int inserted = store.update("""
                INSERT INTO execution_node (node_id, project_id, member_id, name, device_key_digest, capabilities,
                    status, last_heartbeat_at)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), 'online', now())
                ON CONFLICT DO NOTHING
                """, body.nodeId(), body.projectId(), actor, body.name().strip(),
                digest, writes.json(body.capabilities()));
        if (inserted == 0) {
            throw new RuleViolation(409, "node_identity_in_use", "节点身份或设备凭证已登记");
        }
        audit(body.projectId(), actor, body.nodeId(), null, null, null, null, "node.registered");
        return publicNode(node(body.nodeId()));
    }

    public Map<String, Object> credential(String actor, String nodeId) {
        return credentialMetadata(requireCredentialManager(actor, nodeId));
    }

    public Map<String, Object> requireCredentialManager(String actor, String nodeId) {
        var node = found(store.one("SELECT * FROM execution_node WHERE node_id = ? FOR UPDATE", nodeId),
                "node_not_found", "未找到执行节点");
        String role = store.role(text(node, "project_id"), actor);
        if (role == null) {
            throw new RuleViolation(404, "node_not_found", "未找到执行节点");
        }
        if (!Set.of("project_owner", "admin").contains(role)
                && (!actor.equals(node.get("member_id")) || "viewer".equals(role))) {
            throw new RuleViolation(403, "credential_manager_required", "仅节点所属成员和项目管理员可管理设备凭证");
        }
        return node;
    }

    public Map<String, Object> changeCredential(String actor, String nodeId, int version, String digest) {
        var node = requireCredentialManager(actor, nodeId);
        if (number(node, "credential_version") != version) {
            throw new RuleViolation(409, "credential_version_conflict", "设备凭证版本已变化", "version");
        }
        String previous = text(node, "device_key_digest");
        if (digest != null) {
            requireUnusedCredential(digest);
        } else if (previous == null) {
            return credentialMetadata(node);
        }
        if (previous != null) {
            store.execute("INSERT INTO node_retired_credential(token_digest, node_id) VALUES (?, ?)", previous, nodeId);
        }
        Map<String, Object> updated;
        try {
            updated = store.one("""
                    UPDATE execution_node SET device_key_digest = ?, credential_version = credential_version + 1,
                        status = CASE WHEN status = 'disabled' THEN status ELSE 'offline' END,
                        last_heartbeat_at = NULL, version = version + 1, updated_at = now()
                    WHERE node_id = ? RETURNING *
                    """, digest, nodeId);
        } catch (DuplicateKeyException error) {
            throw new RuleViolation(409, "node_credential_in_use", "该设备凭证已使用");
        }
        audit(text(node, "project_id"), actor, nodeId, null, null, null, null,
                digest == null ? "node.credential_revoked" : "node.credential_rotated");
        return credentialMetadata(updated);
    }

    private void requireUnusedCredential(String digest) {
        if (store.one("""
                SELECT 1 FROM execution_node WHERE device_key_digest = ?
                UNION ALL SELECT 1 FROM node_retired_credential WHERE token_digest = ?
                LIMIT 1
                """, digest, digest) != null) {
            throw new RuleViolation(409, "node_identity_in_use", "该设备凭证已使用");
        }
    }

    private Map<String, Object> credentialMetadata(Map<String, Object> node) {
        return Map.of("node_id", node.get("node_id"), "version", node.get("credential_version"),
                "active", node.get("device_key_digest") != null, "status", node.get("status"));
    }

    public Map<String, Object> requireDevice(String auth, String nodeId) {
        if (auth == null || !auth.regionMatches(true, 0, "Bearer ", 0, 7) || auth.length() <= 7) {
            throw new RuleViolation(401, "invalid_device_token", "设备凭证无效");
        }
        var row = store.one("""
                SELECT n.* FROM execution_node n
                JOIN project_member pm ON pm.project_id = n.project_id AND pm.member_id = n.member_id
                JOIN member m ON m.member_id = n.member_id
                WHERE n.node_id = ? AND n.device_key_digest = ? AND n.status <> 'disabled'
                    AND pm.active AND pm.role <> 'viewer' AND m.active FOR UPDATE OF n
                """, nodeId, Writes.digest(auth.substring(7)));
        if (row == null) {
            throw new RuleViolation(401, "invalid_device_token", "设备凭证无效");
        }
        return publicNode(row);
    }

    public Map<String, Object> heartbeat(Map<String, Object> node, Requests.Heartbeat body) {
        checkVersion(node, body);
        String nodeId = text(node, "node_id");
        var updated = store.one("""
                UPDATE execution_node SET status = CASE WHEN status = 'draining' THEN status ELSE 'online' END,
                    capabilities = COALESCE(CAST(? AS jsonb), capabilities), last_heartbeat_at = now(),
                    updated_at = now(), version = version + 1 WHERE node_id = ? RETURNING *
                """, body.capabilities() == null ? null : writes.json(body.capabilities()), nodeId);
        audit(text(node, "project_id"), null, nodeId, null, null, null, null, "node.heartbeat");
        return publicNode(updated);
    }

    public void requireNodeLifecycleManager(String actor, String projectId, String nodeId) {
        var node = found(store.one("SELECT * FROM execution_node WHERE node_id = ? AND project_id = ? FOR UPDATE",
                nodeId, projectId), "node_not_found", "未找到项目执行节点");
        String role = store.role(projectId, actor);
        if (!(Set.of("project_owner", "admin").contains(role) || actor.equals(node.get("member_id")))) {
            throw new RuleViolation(403, "node_lifecycle_manager_required", "需要节点所属成员或项目管理员权限");
        }
    }

    public Map<String, Object> changeNodeLifecycle(String actor, String projectId, String nodeId,
            Requests.NodeLifecycle body) {
        requireNodeLifecycleManager(actor, projectId, nodeId);
        var node = store.one("SELECT * FROM execution_node WHERE node_id = ? AND project_id = ? FOR UPDATE",
                nodeId, projectId);
        checkVersion(node, body);
        String action = body.action();
        if ("disable".equals(action) && store.one("""
                SELECT 1 FROM agent_execution WHERE node_id = ? AND status IN ('queued','running')
                """, nodeId) != null) {
            throw new RuleViolation(409, "node_has_active_execution", "节点存在活动执行，不能停用");
        }
        String status = switch (action) {
            case "drain" -> "draining";
            case "enable" -> "offline";
            default -> "disabled";
        };
        var updated = store.one("""
                UPDATE execution_node SET status = ?, version = version + 1, updated_at = now()
                WHERE node_id = ? RETURNING *
                """, status, nodeId);
        audit(projectId, actor, nodeId, null, null, null, null, "node.lifecycle." + action);
        return publicNode(updated);
    }

    public Map<String, Object> registerAgent(String actor, Requests.RegisterAgent body) {
        requireProjectWrite(actor, body.projectId());
        if (body.nodeId() != null) {
            requireNodeOwner(body.nodeId(), body.projectId(), actor);
        }
        String agentId = body.agentId() == null ? "AGENT-" + randomId() : body.agentId().strip();
        if (!agentId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new RuleViolation(422, "invalid_agent_id", "Agent 标识格式无效", "agent_id");
        }
        String permissions = writes.json(body.permissions() == null ? List.of() : body.permissions());
        var agent = store.one("""
                INSERT INTO agent (agent_id, project_id, member_id, node_id, role, permissions)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb)) ON CONFLICT DO NOTHING RETURNING *
                """, agentId, body.projectId(), actor, body.nodeId(), body.role(), permissions);
        if (agent == null) {
            throw new RuleViolation(409, "agent_identity_in_use", "Agent 身份已登记");
        }
        store.execute("""
                INSERT INTO agent_project_permission(agent_id, project_id, permissions) VALUES (?, ?, CAST(? AS jsonb))
                """, agentId, body.projectId(), permissions);
        if (body.nodeId() != null) {
            grantNode(agentId, body.nodeId(), permissions);
        }
        audit(body.projectId(), actor, body.nodeId(), agentId, null, null, null, "agent.registered");
        return agent;
    }

    public Map<String, Object> authorizeNode(String actor, String agentId, Requests.AuthorizeNode body) {
        var agent = ownedAgent(actor, agentId);
        checkVersion(agent, body);
        String projectId = text(agent, "project_id");
        requireNodeOwner(body.nodeId(), projectId, actor);
        grantNode(agentId, body.nodeId(), writes.json(body.permissions() == null ? List.of() : body.permissions()));
        audit(projectId, actor, body.nodeId(), agentId, null, null, null, "agent.node_authorized");
        return store.one("""
                UPDATE agent SET node_id = ?, version = version + 1, updated_at = now()
                WHERE agent_id = ? RETURNING *
                """, body.nodeId(), agentId);
    }

    private void grantNode(String agentId, String nodeId, String permissions) {
        store.execute("""
                INSERT INTO agent_node_authorization(agent_id, node_id, permissions) VALUES (?, ?, CAST(? AS jsonb))
                ON CONFLICT(agent_id, node_id) DO UPDATE SET permissions = EXCLUDED.permissions
                """, agentId, nodeId, permissions);
    }

    public Map<String, Object> createSession(String actor, String agentId, Requests.CreateSession body) {
        var agent = ownedAgent(actor, agentId);
        var task = found(store.one("""
                SELECT t.*, f.project_id FROM task t JOIN feature f USING (feature_id)
                WHERE t.task_id = ? AND f.project_id = ? FOR UPDATE OF t
                """, body.taskId(), agent.get("project_id")), "task_not_found", "未找到 Agent 可访问的任务");
        if (!agentId.equals(task.get("assigned_agent_id")) || !actor.equals(task.get("assignee_member_id"))) {
            throw new RuleViolation(403, "task_agent_required", "只能为已分派给当前 Agent 的任务建立会话");
        }
        String nodeId = body.nodeId() == null ? text(agent, "node_id") : body.nodeId();
        requireAgentNode(agent, nodeId, actor);
        String sessionId = "SESSION-" + randomId();
        var session = store.one("""
                INSERT INTO agent_session(session_id, agent_id, task_id, node_id, external_session_id, recovery_summary)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING *
                """, sessionId, agentId, body.taskId(), nodeId, body.externalSessionId(), body.recoverySummary());
        audit(text(agent, "project_id"), actor, nodeId, agentId, body.taskId(), sessionId, null, "session.created");
        return session;
    }

    public void requireSessionOwner(String actor, String agentId, String sessionId) {
        ownedAgent(actor, agentId);
        session(agentId, sessionId);
    }

    public Map<String, Object> resumeSession(String actor, String agentId, String sessionId, Requests.Version body) {
        var agent = ownedAgent(actor, agentId);
        var session = session(agentId, sessionId);
        checkVersion(session, body);
        if (!Set.of("available", "interrupted", "failed").contains(session.get("status"))) {
            throw new RuleViolation(409, "session_not_resumable", "当前会话状态不允许恢复");
        }
        String nodeId = text(session, "node_id");
        requireAgentNode(agent, nodeId, actor);
        var resumed = store.one("""
                UPDATE agent_session SET status = 'available', last_resumed_at = now(), updated_at = now(),
                    version = version + 1 WHERE session_id = ? RETURNING *
                """, sessionId);
        audit(text(agent, "project_id"), actor, nodeId, agentId, text(session, "task_id"),
                sessionId, null, "session.resumed");
        return resumed;
    }

    public Map<String, Object> changeSessionLifecycle(String actor, String agentId, String sessionId,
            Requests.SessionLifecycle body) {
        var agent = ownedAgent(actor, agentId);
        var session = session(agentId, sessionId);
        checkVersion(session, body);
        if (store.one("SELECT 1 FROM agent_execution WHERE session_id = ? AND status IN ('queued','running')",
                sessionId) != null) {
            throw new RuleViolation(409, "session_has_active_execution", "会话存在活动执行，不能改变生命周期");
        }
        String action = body.action();
        String status = "pause".equals(action) ? "paused" : "closed";
        if ("close".equals(action) && Set.of("closed", "completed").contains(session.get("status"))) {
            throw new RuleViolation(409, "session_already_closed", "会话已经结束");
        }
        var updated = store.one("""
                UPDATE agent_session SET status = ?, version = version + 1, updated_at = now()
                WHERE session_id = ? RETURNING *
                """, status, sessionId);
        audit(text(agent, "project_id"), actor, text(session, "node_id"), agentId, text(session, "task_id"),
                sessionId, null, "session." + action);
        return updated;
    }

    public Map<String, Object> createExecution(String actor, String agentId, String sessionId, Requests.CreateExecution body) {
        var agent = ownedAgent(actor, agentId);
        var session = session(agentId, sessionId);
        checkVersion(session, body);
        String taskId = text(session, "task_id");
        String nodeId = text(session, "node_id");
        requireAgentNode(agent, nodeId, actor);
        var task = found(store.one("""
                SELECT t.*, f.current_spec_revision_id, r.status AS revision_status
                FROM task t JOIN feature f USING (feature_id)
                LEFT JOIN feature_spec_revision r ON r.revision_id = f.current_spec_revision_id
                WHERE t.task_id = ? FOR UPDATE OF t
                """, taskId), "task_not_found", "未找到任务");
        if (!agentId.equals(task.get("assigned_agent_id"))
                || !Set.of("accepted", "in_progress", "rework").contains(task.get("status"))) {
            throw new RuleViolation(409, "task_acceptance_required", "需要当前 Agent 接收交接后才能创建执行");
        }
        if (TaskService.testerWriteTask(agent.get("role"), task.get("task_type"))) {
            throw new RuleViolation(403, "tester_write_task_forbidden", "测试 Agent 不能执行实施或修复任务");
        }
        if (Set.of("implementation", "bug_fix").contains(task.get("task_type"))
                && (!"approved".equals(task.get("revision_status"))
                    || (task.get("spec_revision_id") != null
                        && !task.get("spec_revision_id").equals(task.get("current_spec_revision_id"))))) {
            throw new RuleViolation(409, "approved_baseline_required", "执行需关联当前批准的规范修订");
        }
        if (!Set.of("available", "interrupted", "failed").contains(session.get("status"))) {
            throw new RuleViolation(409, "session_unavailable", "会话当前无法安排执行");
        }
        String provider = body.runtimeProviderId() == null ? "opencode" : body.runtimeProviderId();
        if (store.one("SELECT 1 FROM runtime_provider WHERE provider_id = ? AND active", provider) == null) {
            throw new RuleViolation(422, "runtime_unavailable", "请选择有效运行时");
        }
        String executionId = "EXEC-" + randomId();
        var execution = store.one("""
                INSERT INTO agent_execution(execution_id, session_id, agent_id, task_id, node_id, runtime_provider_id,
                    attempt, status)
                SELECT ?, ?, ?, ?, ?, ?, COALESCE(MAX(attempt), 0) + 1, 'queued'
                FROM agent_execution WHERE session_id = ? RETURNING *
                """, executionId, sessionId, agentId, taskId, nodeId, provider, sessionId);
        store.execute("UPDATE agent_session SET status = 'running', version = version + 1, updated_at = now() WHERE session_id = ?",
                sessionId);
        audit(text(agent, "project_id"), actor, nodeId, agentId, taskId, sessionId, executionId, "execution.queued");
        return execution;
    }

    public Map<String, Object> recordEvents(Map<String, Object> node, String executionId, List<Requests.EventInput> events) {
        if (events.isEmpty() || events.size() > 100) {
            throw new RuleViolation(422, "invalid_event_batch", "每批须包含 1 至 100 条事件");
        }
        String nodeId = text(node, "node_id");
        var execution = executionId == null ? null : found(store.one("""
                SELECT * FROM agent_execution WHERE execution_id = ? AND node_id = ?
                """, executionId, nodeId), "execution_not_found", "未找到节点可访问的执行");
        int accepted = 0;
        for (var event : events) {
            String payload = writes.json(event.payload() == null ? Map.of() : event.payload());
            String key = nodeId + ":" + event.eventKey();
            int inserted = store.update("""
                    INSERT INTO execution_event(event_key, node_id, execution_id, session_id, agent_id, task_id,
                        sequence_no, event_type, payload, occurred_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), COALESCE(?, now()))
                    ON CONFLICT DO NOTHING
                    """, key, nodeId, executionId, execution == null ? null : execution.get("session_id"),
                    execution == null ? null : execution.get("agent_id"), execution == null ? null : execution.get("task_id"),
                    event.sequenceNo(), event.eventType(), payload, event.occurredAt());
            if (inserted == 0 && store.one("""
                    SELECT 1 FROM execution_event WHERE event_key = ? AND node_id = ? AND sequence_no = ?
                        AND execution_id IS NOT DISTINCT FROM ? AND event_type = ? AND payload = CAST(? AS jsonb)
                        AND (CAST(? AS timestamptz) IS NULL OR occurred_at = ?)
                    """, key, nodeId, event.sequenceNo(), executionId, event.eventType(), payload,
                    event.occurredAt(), event.occurredAt()) == null) {
                throw new RuleViolation(409, "event_sequence_conflict", "节点事件序号或事件标识已用于其他事件");
            }
            accepted += inserted;
        }
        return Map.of("accepted", accepted, "received", events.size());
    }

    private Map<String, Object> session(String agentId, String sessionId) {
        return found(store.one("SELECT * FROM agent_session WHERE agent_id = ? AND session_id = ? FOR UPDATE",
                agentId, sessionId), "session_not_found", "未找到 Agent 会话");
    }

    private void requireAgentNode(Map<String, Object> agent, String nodeId, String actor) {
        if (nodeId == null || store.one("SELECT 1 FROM agent_node_authorization WHERE agent_id = ? AND node_id = ?",
                agent.get("agent_id"), nodeId) == null) {
            throw new RuleViolation(403, "agent_node_not_authorized", "Agent 尚未获得该节点授权");
        }
        requireNodeOwner(nodeId, text(agent, "project_id"), actor);
    }

    private void requireNodeOwner(String nodeId, String projectId, String actor) {
        var node = node(nodeId);
        if (!projectId.equals(node.get("project_id")) || !actor.equals(node.get("member_id"))
                || "disabled".equals(node.get("status"))) {
            throw new RuleViolation(403, "node_access_denied", "需要当前项目下的有效节点归属");
        }
    }

    private Map<String, Object> node(String nodeId) {
        return found(store.one("SELECT * FROM execution_node WHERE node_id = ?", nodeId),
                "node_not_found", "未找到执行节点");
    }

    private Map<String, Object> publicNode(Map<String, Object> node) {
        var result = new LinkedHashMap<>(node);
        result.remove("device_key_digest");
        return result;
    }

    private void audit(String projectId, String actor, String nodeId, String agentId, String taskId,
            String sessionId, String executionId, String type) {
        store.execute("""
                INSERT INTO collaboration_audit_event(project_id, actor_member_id, node_id, agent_id, task_id,
                    session_id, execution_id, event_type) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, projectId, actor, nodeId, agentId, taskId, sessionId, executionId, type);
    }

    static Map<String, Object> found(Map<String, Object> row, String code, String message) {
        if (row == null) {
            throw new RuleViolation(404, code, message);
        }
        return row;
    }
}
