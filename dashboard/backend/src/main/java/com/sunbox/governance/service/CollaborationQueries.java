package com.sunbox.governance.service;

import com.sunbox.governance.repository.Store;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

import static com.sunbox.governance.repository.Store.text;
import static com.sunbox.governance.service.CollaborationService.found;

@Service
public class CollaborationQueries {
    private final Store store;

    public CollaborationQueries(Store store) {
        this.store = store;
    }

    public Map<String, Object> list(String actor, String kind, String projectId, int limit) {
        requireProject(actor, projectId);
        String sql = switch (kind) {
            case "issues", "bugs" -> """
                    SELECT b.* FROM bug b JOIN feature f USING (feature_id)
                    WHERE f.project_id = ? ORDER BY b.updated_at DESC, b.bug_id DESC LIMIT ?
                    """;
            case "agents" -> """
                    SELECT a.* FROM agent a WHERE project_id = ?
                    ORDER BY updated_at DESC, agent_id DESC LIMIT ?
                    """;
            case "nodes" -> """
                    SELECT node_id, project_id, member_id, name, capabilities,
                        CASE WHEN status = 'online' AND last_heartbeat_at < now() - interval '2 minutes'
                            THEN 'offline' ELSE status END AS status,
                        CASE WHEN last_heartbeat_at IS NULL OR last_heartbeat_at < now() - interval '2 minutes'
                            THEN 'stale' ELSE 'live' END AS source_status, last_heartbeat_at, version, updated_at
                    FROM execution_node WHERE project_id = ? ORDER BY updated_at DESC, node_id DESC LIMIT ?
                    """;
            case "sessions" -> """
                    SELECT s.* FROM agent_session s JOIN agent a USING (agent_id)
                    WHERE a.project_id = ? ORDER BY s.updated_at DESC, s.session_id DESC LIMIT ?
                    """;
            case "executions" -> """
                    SELECT e.* FROM agent_execution e JOIN agent a USING (agent_id)
                    WHERE a.project_id = ? ORDER BY e.started_at DESC, e.execution_id DESC LIMIT ?
                    """;
            case "handoffs" -> """
                    SELECT h.*, t.feature_id, t.version, t.status AS task_status,
                        CASE WHEN h.status = 'pending' AND h.due_at <= now() THEN 'stale' ELSE 'live' END AS source_status
                    FROM handoff h JOIN task t USING (task_id) JOIN feature f USING (feature_id)
                    WHERE f.project_id = ? ORDER BY h.created_at DESC, h.handoff_id DESC LIMIT ?
                    """;
            case "retries" -> """
                    SELECT r.* FROM retry_job r JOIN task t ON t.task_id = r.task_id JOIN feature f USING (feature_id)
                    WHERE f.project_id = ? ORDER BY r.next_run_at DESC, r.retry_id DESC LIMIT ?
                    """;
            default -> throw new IllegalArgumentException("未知协作列表");
        };
        return response(store.list(sql, projectId, checkedLimit(limit)));
    }

    public Map<String, Object> agentSessions(String actor, String agentId, int limit) {
        var row = found(store.one("SELECT project_id FROM agent WHERE agent_id = ?", agentId),
                "agent_not_found", "未找到 Agent");
        requireProject(actor, text(row, "project_id"));
        return response(store.list("""
                SELECT * FROM agent_session WHERE agent_id = ? ORDER BY updated_at DESC, session_id DESC LIMIT ?
                """, agentId, checkedLimit(limit)));
    }

    public Map<String, Object> timeline(String actor, String kind, String id, int limit) {
        String reference = switch (kind) {
            case "tasks" -> "SELECT f.project_id FROM task t JOIN feature f USING (feature_id) WHERE t.task_id = ?";
            case "issues", "bugs" -> "SELECT f.project_id FROM bug b JOIN feature f USING (feature_id) WHERE b.bug_id = ?";
            case "handoffs" -> """
                    SELECT f.project_id FROM handoff h JOIN task t USING (task_id)
                    JOIN feature f USING (feature_id) WHERE h.handoff_id = ?
                    """;
            case "sessions" -> """
                    SELECT a.project_id FROM agent_session s JOIN agent a USING (agent_id) WHERE s.session_id = ?
                    """;
            case "executions" -> """
                    SELECT a.project_id FROM agent_execution e JOIN agent a USING (agent_id) WHERE e.execution_id = ?
                    """;
            default -> throw new IllegalArgumentException("未知时间线类型");
        };
        var row = found(store.one(reference, id), "timeline_not_found", "未找到可访问的时间线");
        requireProject(actor, text(row, "project_id"));
        String sql = "WITH target(id) AS (VALUES (CAST(? AS varchar))) " + switch (kind) {
            case "tasks" -> """
                    SELECT 'task_audit' AS source, event_id::text AS id, event_type AS status, occurred_at
                    FROM task_audit_event WHERE task_id IN (SELECT id FROM target)
                    UNION ALL SELECT 'collaboration', event_id::text, event_type, occurred_at
                    FROM collaboration_audit_event WHERE task_id IN (SELECT id FROM target)
                    UNION ALL SELECT 'execution_event', event_id::text, event_type, occurred_at
                    FROM execution_event WHERE task_id IN (SELECT id FROM target)
                    """;
            case "issues", "bugs" -> """
                    SELECT 'bug_audit' AS source, event_id::text AS id, event_type AS status, occurred_at
                    FROM collaboration_audit_event WHERE bug_id IN (SELECT id FROM target)
                    UNION ALL SELECT 'evidence', evidence_id, evidence_type, created_at
                    FROM bug_evidence WHERE bug_id IN (SELECT id FROM target)
                    UNION ALL SELECT 'task_audit', event_id::text, event_type, occurred_at
                    FROM task_audit_event WHERE task_id IN (
                        SELECT fix_task_id FROM issue_iteration WHERE bug_id IN (SELECT id FROM target)
                        UNION SELECT retest_task_id FROM issue_iteration WHERE bug_id IN (SELECT id FROM target))
                    UNION ALL SELECT 'execution_event', event_id::text, event_type, occurred_at
                    FROM execution_event WHERE task_id IN (
                        SELECT fix_task_id FROM issue_iteration WHERE bug_id IN (SELECT id FROM target)
                        UNION SELECT retest_task_id FROM issue_iteration WHERE bug_id IN (SELECT id FROM target))
                    """;
            case "handoffs" -> """
                    SELECT 'task_audit' AS source, event_id::text AS id, event_type AS status, occurred_at
                    FROM task_audit_event WHERE data ->> 'handoff_id' IN (SELECT id FROM target)
                    """;
            case "sessions" -> runtimeTimeline("session_id");
            case "executions" -> runtimeTimeline("execution_id");
            default -> throw new IllegalArgumentException("未知时间线类型");
        };
        return response(store.list(sql + " ORDER BY occurred_at DESC, source, id DESC LIMIT ?", id, checkedLimit(limit)));
    }

    private String runtimeTimeline(String column) {
        return """
                SELECT 'collaboration' AS source, event_id::text AS id, event_type AS status, occurred_at
                FROM collaboration_audit_event WHERE %s IN (SELECT id FROM target)
                UNION ALL SELECT 'execution_event', event_id::text, event_type, occurred_at
                FROM execution_event WHERE %s IN (SELECT id FROM target)
                """.formatted(column, column);
    }

    private void requireProject(String actor, String project) {
        if (store.role(project, actor) == null) {
            throw new RuleViolation(404, "project_not_found", "未找到可访问的项目");
        }
    }

    private int checkedLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new RuleViolation(422, "invalid_limit", "查询条数须在 1 至 100 之间", "limit");
        }
        return limit;
    }

    private Map<String, Object> response(List<Map<String, Object>> rows) {
        return Map.of("items", rows, "updated_at", OffsetDateTime.now(), "source_status", "live");
    }
}
