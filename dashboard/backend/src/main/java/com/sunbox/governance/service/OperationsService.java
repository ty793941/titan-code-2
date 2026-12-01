package com.sunbox.governance.service;

import com.sunbox.governance.repository.Store;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OperationsService {
    private static final Set<String> AUDIT_ROLES = Set.of("project_owner", "admin", "approver");
    private static final int ASSISTANT_LIMIT = 20;
    private final Store store;
    private final Writes writes;

    public OperationsService(Store store, Writes writes) {
        this.store = store;
        this.writes = writes;
    }

    @Transactional
    public Map<String, Object> snapshot(String authorization, String projectId, String query, int limit,
            boolean unreadOnly) {
        var actor = authorize(authorization, projectId);
        if (limit < 1 || limit > 100) {
            throw new RuleViolation(422, "invalid_limit", "查询条数须在 1 至 100 之间", "limit");
        }
        String term = query.strip();
        if (term.length() > 160) {
            throw new RuleViolation(422, "invalid_query", "搜索内容最长 160 字符", "q");
        }
        return Map.of("metrics", metrics(projectId, limit), "nodes", nodes(projectId, limit),
                "agents", agents(projectId, limit),
                "notifications", notifications(projectId, actor, limit, unreadOnly, ""),
                "audit", actor.canAudit() ? audit(projectId, limit) : List.of(),
                "search", term.isEmpty() ? List.of() : search(projectId, term, limit),
                "updated_at", OffsetDateTime.now(), "source_status", "live");
    }

    public Map<String, Object> readNotification(String authorization, String key, String projectId,
            String notificationId) {
        return writes.apply(authorization, key, "notification.read:" + projectId,
                Map.of("notification_id", notificationId), id -> {
                    var actor = requireProject(projectId, id);
                    if (notificationId.length() > 180 || notifications(projectId, actor, 1, false, notificationId).isEmpty()) {
                        throw new RuleViolation(404, "notification_not_found", "未找到可访问的通知");
                    }
                    var row = store.one("""
                            INSERT INTO project_notification_read(project_id, member_id, notification_id)
                            VALUES (?, ?, ?) ON CONFLICT (project_id, member_id, notification_id)
                            DO UPDATE SET read_at = project_notification_read.read_at
                            RETURNING notification_id AS id, read_at
                            """, projectId, id, notificationId);
                    return row;
                }, id -> requireProject(projectId, id));
    }

    @Transactional
    public Map<String, Object> assistant(String authorization, String projectId, String question) {
        authorize(authorization, projectId);
        String input = question.strip();
        if (input.isEmpty() || input.length() > 240) {
            throw new RuleViolation(422, "invalid_question", "请输入 1 至 240 字符的项目查询", "question");
        }
        var intent = AssistantIntent.resolve(input);
        List<Map<String, Object>> items = switch (intent) {
            case BLOCKED_FEATURES -> blockedFeatures(projectId);
            case INACTIVE_AGENTS -> inactiveAgents(projectId);
            case BUGS_TO_FIX -> bugs(projectId, false);
            case BUGS_TO_RETEST -> bugs(projectId, true);
            case DELIVERY_BLOCKED -> deliveryBlocked(projectId);
            case PENDING_RISKS -> pendingRisks(projectId);
            case MEMBER_LOAD -> memberLoad(projectId, ASSISTANT_LIMIT);
        };
        String answer = items.isEmpty() ? intent.empty : intent.answer.formatted(items.size());
        return Map.of("intent", intent.name().toLowerCase(Locale.ROOT), "answer", answer,
                "items", items, "updated_at", OffsetDateTime.now(), "source_status", "live");
    }

    private Actor authorize(String authorization, String projectId) {
        return requireProject(projectId, writes.requireActor(authorization));
    }

    private Actor requireProject(String projectId, String id) {
        String role = store.role(projectId, id);
        if (role == null) {
            throw new RuleViolation(404, "project_not_found", "未找到可访问的项目");
        }
        return new Actor(id, AUDIT_ROLES.contains(role));
    }

    private Map<String, Object> metrics(String projectId, int limit) {
        var counts = store.one("""
                WITH target AS (SELECT CAST(? AS varchar) AS project_id),
                executions AS (
                    SELECT e.* FROM agent_execution e JOIN agent a USING (agent_id) JOIN target t USING (project_id)
                    WHERE e.finished_at IS NOT NULL AND e.status IN ('succeeded','failed','interrupted','cancelled')
                )
                SELECT
                    (SELECT count(*) FROM feature JOIN target USING (project_id)) AS features,
                    (SELECT count(*) FROM task JOIN feature USING (feature_id) JOIN target USING (project_id)
                        WHERE task.status NOT IN ('completed','cancelled')
                          AND feature.status NOT IN ('delivered','cancelled')) AS pending_tasks,
                    (SELECT count(*) FROM task JOIN feature USING (feature_id) JOIN target USING (project_id)
                        WHERE task.status = 'blocked' AND feature.status NOT IN ('delivered','cancelled')) AS blocked_tasks,
                    (SELECT count(*) FROM execution_node JOIN target USING (project_id)
                        WHERE status = 'online' AND last_heartbeat_at >= now() - interval '2 minutes') AS active_nodes,
                    (SELECT count(*) FROM agent JOIN target USING (project_id)
                        WHERE status IN ('available','busy')) AS active_agents,
                    count(*) AS finished_executions,
                    count(*) FILTER (WHERE status = 'failed') AS failed_executions,
                    round((count(*) FILTER (WHERE status = 'failed'))::numeric / nullif(count(*), 0), 4)
                        AS execution_failure_rate,
                    round(avg(extract(epoch FROM (finished_at - started_at)))
                        FILTER (WHERE finished_at >= started_at), 2) AS average_execution_seconds,
                    count(u.execution_id) AS executions_with_model_usage,
                    sum(u.input_tokens) AS model_input_tokens,
                    sum(u.output_tokens) AS model_output_tokens,
                    count(u.estimated_cost_usd) AS executions_with_cost_estimate,
                    sum(u.estimated_cost_usd) AS estimated_cost_usd,
                    CASE WHEN count(u.estimated_cost_usd) = 0 THEN 'unavailable'
                        WHEN count(u.estimated_cost_usd) < count(*) THEN 'partial'
                        ELSE 'available' END AS cost_status
                FROM executions LEFT JOIN agent_execution_usage u USING (execution_id)
                """, projectId);
        counts.put("usage_by_model", store.list("""
                SELECT u.provider_id, u.model_id, count(*) AS executions, sum(u.input_tokens) AS input_tokens,
                    sum(u.output_tokens) AS output_tokens, count(u.estimated_cost_usd) AS executions_with_cost_estimate,
                    sum(u.estimated_cost_usd) AS estimated_cost_usd
                FROM agent_execution_usage u JOIN agent_execution e USING (execution_id)
                JOIN agent a USING (agent_id) WHERE a.project_id = ?
                GROUP BY u.provider_id, u.model_id ORDER BY executions DESC, u.provider_id, u.model_id LIMIT ?
                """, projectId, limit));
        counts.put("members", memberLoad(projectId, limit));
        counts.put("executions_by_agent", store.list("""
                SELECT a.agent_id AS id, a.role AS title, a.status, a.updated_at AS occurred_at, 'agent' AS type,
                    count(e.execution_id) AS finished_executions,
                    count(e.execution_id) FILTER (WHERE e.status = 'failed') AS failed_executions,
                    round((count(e.execution_id) FILTER (WHERE e.status = 'failed'))::numeric
                        / nullif(count(e.execution_id), 0), 4) AS execution_failure_rate,
                    round(avg(extract(epoch FROM (e.finished_at - e.started_at)))
                        FILTER (WHERE e.finished_at >= e.started_at), 2) AS average_execution_seconds
                FROM agent a LEFT JOIN agent_execution e ON e.agent_id = a.agent_id
                    AND e.finished_at IS NOT NULL AND e.status IN ('succeeded','failed','interrupted','cancelled')
                WHERE a.project_id = ?
                GROUP BY a.agent_id ORDER BY failed_executions DESC, a.agent_id LIMIT ?
                """, projectId, limit));
        return counts;
    }

    private List<Map<String, Object>> memberLoad(String projectId, int limit) {
        return store.list("""
                SELECT m.member_id AS id, m.display_name AS title, pm.role AS status,
                    max(pending.updated_at) AS occurred_at, 'member' AS type,
                    count(pending.task_id) AS pending_tasks
                FROM project_member pm JOIN member m USING (member_id)
                LEFT JOIN (
                    SELECT t.task_id, t.assignee_member_id, t.updated_at, f.project_id
                    FROM task t JOIN feature f USING (feature_id)
                    WHERE t.status NOT IN ('completed','cancelled') AND f.status NOT IN ('delivered','cancelled')
                ) pending ON pending.assignee_member_id = m.member_id AND pending.project_id = pm.project_id
                WHERE pm.project_id = ? AND pm.active AND m.active
                GROUP BY m.member_id, pm.role ORDER BY pending_tasks DESC, m.member_id LIMIT ?
                """, projectId, limit);
    }

    private List<Map<String, Object>> nodes(String projectId, int limit) {
        return store.list("""
                SELECT node_id AS id, name AS title, member_id, last_heartbeat_at AS occurred_at, 'node' AS type,
                    CASE WHEN status = 'online' AND
                        (last_heartbeat_at IS NULL OR last_heartbeat_at < now() - interval '2 minutes')
                        THEN 'offline' ELSE status END AS status,
                    CASE WHEN last_heartbeat_at IS NULL OR last_heartbeat_at < now() - interval '2 minutes'
                        THEN 'stale' ELSE 'live' END AS source_status
                FROM execution_node WHERE project_id = ?
                ORDER BY last_heartbeat_at DESC NULLS LAST, node_id LIMIT ?
                """, projectId, limit);
    }

    private List<Map<String, Object>> agents(String projectId, int limit) {
        return store.list("""
                SELECT a.agent_id AS id, a.role AS title, a.status, a.member_id, a.node_id, a.current_task_id,
                    greatest(a.updated_at, activity.last_at) AS occurred_at, 'agent' AS type,
                    CASE WHEN greatest(a.updated_at, activity.last_at) < now() - interval '1 day'
                        THEN 'stale' ELSE 'live' END AS source_status
                FROM agent a
                LEFT JOIN LATERAL (
                    SELECT max(coalesce(e.finished_at, e.started_at)) AS last_at FROM agent_execution e
                    WHERE e.agent_id = a.agent_id
                ) activity ON true
                WHERE a.project_id = ?
                ORDER BY occurred_at DESC, a.agent_id LIMIT ?
                """, projectId, limit);
    }

    private List<Map<String, Object>> audit(String projectId, int limit) {
        return store.list("""
                WITH target AS (SELECT CAST(? AS varchar) AS project_id)
                SELECT * FROM (
                    SELECT 'feature:' || e.event_id AS id, e.event_type AS title, e.event_type AS status,
                        e.occurred_at, 'feature' AS type, e.actor_member_id, e.feature_id,
                        NULL::varchar AS task_id, NULL::varchar AS execution_id, NULL::varchar AS node_id,
                        NULL::varchar AS session_id, NULL::varchar AS agent_id, NULL::varchar AS bug_id,
                        NULL::varchar AS handoff_id, NULL::varchar AS delivery_id
                    FROM feature_audit_event e JOIN feature f USING (feature_id) JOIN target t USING (project_id)
                    UNION ALL
                    SELECT 'task:' || e.event_id, e.event_type, e.event_type, e.occurred_at, 'task',
                        e.actor_member_id, f.feature_id, e.task_id, NULL, NULL, NULL, NULL, NULL, NULL, NULL
                    FROM task_audit_event e JOIN task USING (task_id) JOIN feature f USING (feature_id)
                    JOIN target t USING (project_id)
                    UNION ALL
                    SELECT 'collaboration:' || e.event_id, e.event_type, e.event_type, e.occurred_at, 'collaboration',
                        e.actor_member_id, coalesce(task.feature_id, bug.feature_id), e.task_id, e.execution_id,
                        e.node_id, e.session_id, e.agent_id, e.bug_id, e.handoff_id, NULL
                    FROM collaboration_audit_event e JOIN target t USING (project_id)
                    LEFT JOIN task USING (task_id) LEFT JOIN bug USING (bug_id)
                    UNION ALL
                    SELECT 'execution:' || e.event_id, e.event_type, e.event_type, e.occurred_at, 'execution',
                        NULL, task.feature_id, e.task_id, e.execution_id, e.node_id, e.session_id, e.agent_id, NULL, NULL, NULL
                    FROM execution_event e JOIN execution_node n USING (node_id)
                    JOIN target t USING (project_id) LEFT JOIN task USING (task_id)
                    UNION ALL
                    SELECT 'delivery:' || a.event_id, a.event_type, a.event_type, a.occurred_at, 'delivery',
                        a.actor_member_id, f.feature_id, NULL, NULL, NULL, NULL, NULL, NULL, NULL, d.delivery_id
                    FROM delivery_audit_event a JOIN delivery_candidate d USING (delivery_id)
                    JOIN feature f USING (feature_id) JOIN target USING (project_id)
                ) events ORDER BY occurred_at DESC, id DESC LIMIT ?
                """, projectId, limit);
    }

    private List<Map<String, Object>> search(String projectId, String term, int limit) {
        return store.list("""
                WITH target AS (SELECT CAST(? AS varchar) AS project_id)
                SELECT id, title, status, occurred_at, type, feature_id FROM (
                    SELECT feature_id AS id, title, status, updated_at AS occurred_at,
                        'feature' AS type, feature_id, ''::varchar AS lookup FROM feature JOIN target USING (project_id)
                    UNION ALL
                    SELECT t.task_id, t.title, t.status, t.updated_at, 'task', f.feature_id, ''
                    FROM task t JOIN feature f USING (feature_id) JOIN target USING (project_id)
                    UNION ALL
                    SELECT b.bug_id, b.title, b.status, b.updated_at, 'bug', f.feature_id, b.tested_commit_sha
                    FROM bug b JOIN feature f USING (feature_id) JOIN target USING (project_id)
                    UNION ALL
                    SELECT a.agent_id, m.display_name, a.status, a.updated_at, 'agent', NULL, a.role
                    FROM agent a JOIN member m USING (member_id) JOIN target USING (project_id)
                    UNION ALL
                    SELECT e.execution_id, e.execution_id, e.status, coalesce(e.finished_at, e.started_at),
                        'execution', t.feature_id, e.commit_sha
                    FROM agent_execution e JOIN agent a USING (agent_id) JOIN target USING (project_id)
                    LEFT JOIN task t USING (task_id)
                    UNION ALL
                    SELECT h.handoff_id, t.title, h.status, coalesce(h.responded_at, h.created_at),
                        'handoff', t.feature_id, ''
                    FROM handoff h JOIN task t USING (task_id) JOIN feature f USING (feature_id)
                    JOIN target USING (project_id)
                    UNION ALL
                    SELECT r.commit_sha, r.commit_sha, r.status, r.created_at, 'commit', r.feature_id, r.revision_id
                    FROM feature_spec_revision r JOIN target USING (project_id)
                    UNION ALL
                    SELECT e.commit_sha, e.commit_sha, t.status, e.created_at, 'commit', t.feature_id, t.task_id
                    FROM task_evidence e JOIN task t USING (task_id) JOIN feature f USING (feature_id)
                    JOIN target USING (project_id)
                    UNION ALL
                    SELECT d.delivery_id, f.title, d.status, d.updated_at, 'delivery', f.feature_id, d.candidate_sha
                    FROM delivery_candidate d JOIN feature f USING (feature_id) JOIN target USING (project_id)
                    UNION ALL
                    SELECT q.quality_id, q.kind, q.result, q.created_at, 'quality', f.feature_id, q.execution_id
                    FROM delivery_quality q JOIN delivery_candidate d USING (delivery_id)
                    JOIN feature f USING (feature_id) JOIN target USING (project_id)
                ) searchable
                WHERE strpos(lower(concat_ws(' ', id, title, lookup)), lower(?)) > 0
                ORDER BY occurred_at DESC, id, type LIMIT ?
                """, projectId, term, limit);
    }

    private List<Map<String, Object>> notifications(String projectId, Actor actor, int limit, boolean unreadOnly,
            String notificationId) {
        return store.list("""
                WITH scope AS (SELECT CAST(? AS varchar) AS project_id, CAST(? AS varchar) AS actor,
                    CAST(? AS boolean) AS audit)
                SELECT alerts.*, receipt.read_at FROM (
                    SELECT 'feature:' || f.feature_id || ':' || f.version AS id, f.title,
                        f.status, f.updated_at AS occurred_at, 'feature' AS type, f.feature_id AS entity_id, f.feature_id
                    FROM feature f JOIN scope s USING (project_id)
                    WHERE f.owner_member_id = s.actor AND f.status IN ('pending_acceptance','ready_for_delivery')
                    UNION ALL
                    SELECT 'handoff:' || h.handoff_id, t.title,
                        CASE WHEN h.due_at <= now() THEN 'overdue' ELSE h.status END, h.created_at,
                        'handoff', h.handoff_id, f.feature_id
                    FROM handoff h JOIN task t USING (task_id) JOIN feature f USING (feature_id)
                    JOIN scope s USING (project_id)
                    WHERE h.recipient_member_id = s.actor AND h.status = 'pending'
                    UNION ALL
                    SELECT 'task:' || t.task_id || ':' || t.version, t.title, t.status, t.updated_at, 'task', t.task_id, f.feature_id
                    FROM task t JOIN feature f USING (feature_id) JOIN scope s USING (project_id)
                    WHERE (t.verifier_member_id = s.actor AND t.status IN ('submitted','in_review'))
                       OR (t.assignee_member_id = s.actor AND t.status IN ('rework','blocked'))
                    UNION ALL
                    SELECT 'spec:' || r.revision_id, f.title, r.status, r.created_at, 'spec', r.revision_id, f.feature_id
                    FROM feature_spec_revision r JOIN feature f ON f.current_spec_revision_id = r.revision_id
                    JOIN scope s ON s.project_id = f.project_id
                    WHERE (r.approver_member_id = s.actor AND r.status = 'pending_approval')
                       OR (r.submitter_member_id = s.actor AND r.status = 'rejected')
                    UNION ALL
                    SELECT 'bug:' || e.event_id, b.title, e.event_type, e.occurred_at, 'bug', b.bug_id, f.feature_id
                    FROM collaboration_audit_event e JOIN bug b USING (bug_id) JOIN feature f USING (feature_id)
                    JOIN scope s ON s.project_id = e.project_id
                    LEFT JOIN agent developer ON developer.agent_id = b.developer_agent_id
                    WHERE e.event_type IN ('bug.created','bug.retest_failed','bug.retest_passed')
                      AND (s.actor IN (f.owner_member_id, b.reporter_member_id, developer.member_id))
                    UNION ALL
                    SELECT 'execution:' || e.execution_id, a.role, e.status, coalesce(e.finished_at, e.started_at),
                        'execution', e.execution_id, t.feature_id
                    FROM agent_execution e JOIN agent a USING (agent_id) JOIN scope s USING (project_id)
                    LEFT JOIN task t USING (task_id)
                    WHERE e.status IN ('failed','interrupted') AND (s.audit OR a.member_id = s.actor)
                    UNION ALL
                    SELECT 'node:' || n.node_id || ':' || n.version, n.name, 'offline',
                        coalesce(n.last_heartbeat_at, n.updated_at), 'node', n.node_id, NULL
                    FROM execution_node n JOIN scope s USING (project_id)
                    WHERE (n.status = 'offline' OR (n.status = 'online'
                            AND (n.last_heartbeat_at IS NULL OR n.last_heartbeat_at < now() - interval '2 minutes')))
                      AND (s.audit OR n.member_id = s.actor)
                    UNION ALL
                    SELECT 'gap:' || n.node_id || ':' || g.first_sequence, n.name, g.status,
                        g.created_at, 'event_gap', n.node_id, NULL
                    FROM node_event_gap g JOIN execution_node n USING (node_id) JOIN scope s USING (project_id)
                    WHERE g.status = 'manual' AND (s.audit OR n.member_id = s.actor)
                    UNION ALL
                    SELECT 'delivery:' || d.delivery_id || ':' || d.version, f.title, d.status, d.updated_at,
                        'delivery', d.delivery_id, f.feature_id
                    FROM delivery_candidate d JOIN feature f USING (feature_id) JOIN scope s USING (project_id)
                    LEFT JOIN project_spec_approver a ON a.project_id = f.project_id
                    WHERE (d.status = 'submitted' AND a.member_id = s.actor)
                        OR (d.status IN ('rejected','approved') AND f.owner_member_id = s.actor)
                ) alerts CROSS JOIN scope s
                LEFT JOIN project_notification_read receipt ON receipt.project_id = s.project_id
                    AND receipt.member_id = s.actor AND receipt.notification_id = alerts.id
                WHERE (NOT ? OR receipt.read_at IS NULL) AND (? = '' OR alerts.id = ?)
                ORDER BY occurred_at DESC, alerts.id DESC LIMIT ?
                """, projectId, actor.id(), actor.canAudit(), unreadOnly, notificationId, notificationId, limit);
    }

    private List<Map<String, Object>> blockedFeatures(String projectId) {
        return store.list("""
                SELECT f.feature_id AS id, f.title, f.status, max(t.updated_at) AS occurred_at, 'feature' AS type,
                    count(*) AS blocked_tasks
                FROM feature f JOIN task t USING (feature_id)
                WHERE f.project_id = ? AND t.status = 'blocked' AND f.status NOT IN ('delivered','cancelled')
                GROUP BY f.feature_id ORDER BY occurred_at DESC, f.feature_id LIMIT ?
                """, projectId, ASSISTANT_LIMIT);
    }

    private List<Map<String, Object>> inactiveAgents(String projectId) {
        return store.list("""
                SELECT a.agent_id AS id, a.role AS title, a.status,
                    greatest(a.updated_at, activity.last_at) AS occurred_at, 'agent' AS type
                FROM agent a
                LEFT JOIN LATERAL (
                    SELECT max(coalesce(finished_at, started_at)) AS last_at
                    FROM agent_execution e WHERE e.agent_id = a.agent_id
                ) activity ON true
                WHERE a.project_id = ? AND a.status <> 'disabled'
                  AND greatest(a.updated_at, activity.last_at) < now() - interval '1 day'
                ORDER BY occurred_at, a.agent_id LIMIT ?
                """, projectId, ASSISTANT_LIMIT);
    }

    private List<Map<String, Object>> bugs(String projectId, boolean retest) {
        return store.list("""
                SELECT b.bug_id AS id, b.title, b.status, b.updated_at AS occurred_at, 'bug' AS type
                FROM bug b JOIN feature f USING (feature_id)
                WHERE f.project_id = ? AND
                  CASE WHEN ? THEN b.status IN ('READY_FOR_RETEST','VERIFYING')
                       ELSE b.status IN ('OPEN','ASSIGNED','REOPENED') END
                ORDER BY b.updated_at DESC, b.bug_id LIMIT ?
                """, projectId, retest, ASSISTANT_LIMIT);
    }

    private List<Map<String, Object>> deliveryBlocked(String projectId) {
        return store.list("""
                SELECT f.feature_id AS id, f.title, f.status, f.updated_at AS occurred_at, 'feature' AS type
                FROM feature f WHERE f.project_id = ? AND f.status NOT IN ('delivered','cancelled')
                  AND NOT EXISTS (
                      SELECT 1 FROM delivery_candidate d WHERE d.feature_id = f.feature_id
                        AND d.status IN ('approved','integrated')
                  )
                ORDER BY f.updated_at DESC, f.feature_id LIMIT ?
                """, projectId, ASSISTANT_LIMIT);
    }

    private List<Map<String, Object>> pendingRisks(String projectId) {
        return store.list("""
                SELECT r.risk_id AS id, r.title, r.status, r.created_at AS occurred_at,
                    'risk' AS type, d.delivery_id, f.feature_id
                FROM delivery_risk r JOIN delivery_candidate d USING (delivery_id) JOIN feature f USING (feature_id)
                WHERE f.project_id = ? AND r.status = 'pending' AND d.status IN ('draft','submitted')
                ORDER BY r.created_at DESC, r.risk_id LIMIT ?
                """, projectId, ASSISTANT_LIMIT);
    }

    private record Actor(String id, boolean canAudit) {}

    private enum AssistantIntent {
        BLOCKED_FEATURES("当前项目未发现阻塞中的 Feature。", "最多展示 %d 个含阻塞任务的 Feature，可按任务核对解除条件。"),
        INACTIVE_AGENTS("当前项目未发现超过 24 小时未活动的 Agent。", "最多展示 %d 个超过 24 小时未活动的 Agent，可核对节点及会话状态。"),
        BUGS_TO_FIX("当前项目没有等待开发的 Bug。", "最多展示 %d 个待分派、已分派或重新打开的 Bug。"),
        BUGS_TO_RETEST("当前项目没有等待复测处理的 Bug。", "最多展示 %d 个待复测或待确认复测结论的 Bug。"),
        DELIVERY_BLOCKED("当前项目没有缺少有效交付审批的活动 Feature。", "展示 %d 个尚未获得交付批准的 Feature，可打开交付门禁查看条件。"),
        PENDING_RISKS("当前项目没有等待审批的交付风险。", "展示 %d 项待审批风险，可打开对应交付候选核对处置材料。"),
        MEMBER_LOAD("当前项目没有活跃成员。", "最多展示 %d 名活跃成员，按尚未完成的任务数排序。");

        private final String empty;
        private final String answer;

        AssistantIntent(String empty, String answer) {
            this.empty = empty;
            this.answer = answer;
        }

        static AssistantIntent resolve(String input) {
            String text = input.toLowerCase(Locale.ROOT);
            if (has(text, "删除", "执行审批", "立即批准", "直接批准", "绕过", "更新记录",
                    "delete", "approve delivery", "bypass")) {
                throw unsupported();
            }
            if (has(text, "阻塞", "blocked")) return BLOCKED_FEATURES;
            if (has(text, "未活动", "不活跃", "没有活动", "inactive", "idle agents")) return INACTIVE_AGENTS;
            if (has(text, "复测", "retest")) return BUGS_TO_RETEST;
            if (has(text, "待开发", "等待开发", "待修复", "bugs to fix")) return BUGS_TO_FIX;
            if (has(text, "交付", "delivery") && has(text, "未满足", "未就绪", "不满足", "not ready")) return DELIVERY_BLOCKED;
            if (has(text, "风险", "risk")) return PENDING_RISKS;
            if (has(text, "负载", "积压", "workload", "backlog")) return MEMBER_LOAD;
            throw unsupported();
        }

        private static boolean has(String input, String... phrases) {
            return java.util.Arrays.stream(phrases).anyMatch(input::contains);
        }

        private static RuleViolation unsupported() {
            return new RuleViolation(422, "unsupported_question", "可查询阻塞、Agent 活动、Bug、交付准备、待批风险和任务负载", "question");
        }
    }
}
