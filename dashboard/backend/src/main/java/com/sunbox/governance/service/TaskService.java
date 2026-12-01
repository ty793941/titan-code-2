package com.sunbox.governance.service;

import com.sunbox.governance.api.Requests;
import com.sunbox.governance.repository.Store;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

import static com.sunbox.governance.repository.Store.number;
import static com.sunbox.governance.repository.Store.text;
import static com.sunbox.governance.service.FeatureService.checkVersion;
import static com.sunbox.governance.service.FeatureService.randomId;

@Service
public class TaskService {
    public enum Role { OWNER, ASSIGNEE, VERIFIER }

    private record Context(Map<String, Object> feature, Map<String, Object> task) {}

    private final Store store;
    private final FeatureService features;
    private final Mirror mirror;
    private final Writes writes;

    public TaskService(Store store, FeatureService features, Mirror mirror, Writes writes) {
        this.store = store;
        this.features = features;
        this.mirror = mirror;
        this.writes = writes;
    }

    public void authorize(String actor, String taskId, Role role) {
        context(actor, taskId, role);
    }

    private Context context(String actor, String taskId, Role role) {
        var reference = store.one("SELECT feature_id FROM task WHERE task_id = ?", taskId);
        if (reference == null) {
            throw new RuleViolation(404, "task_not_found", "未找到可访问的任务");
        }
        var feature = features.lockedFeature(actor, text(reference, "feature_id"));
        var task = store.one("SELECT * FROM task WHERE task_id = ? FOR UPDATE", taskId);
        Object member = switch (role) {
            case OWNER -> feature.get("owner_member_id");
            case ASSIGNEE -> task.get("assignee_member_id");
            case VERIFIER -> task.get("verifier_member_id");
        };
        if (!actor.equals(member)) {
            throw new RuleViolation(403, "task_role_required", "当前成员无权操作该任务");
        }
        return new Context(feature, task);
    }

    private void requireState(Context current, Requests.Versioned request, String... allowed) {
        checkVersion(current.task(), request);
        if (!Set.of(allowed).contains(current.task().get("status"))) {
            throw new RuleViolation(409, "invalid_task_state", "当前任务状态不允许此操作");
        }
    }

    private Map<String, Object> update(String taskId, String assignments, Object... values) {
        var parameters = new ArrayList<Object>();
        Collections.addAll(parameters, values);
        parameters.add(taskId);
        return store.one("UPDATE task SET " + assignments + ", version = version + 1, updated_at = now() "
                + "WHERE task_id = ? RETURNING *", parameters.toArray());
    }

    private Map<String, Object> event(Map<String, Object> task, Map<String, Object> feature, String actor,
            String event, Map<String, Object> extra) {
        var details = new LinkedHashMap<>(extra);
        details.put("status", task.get("status"));
        details.put("owner_member_id", feature.get("owner_member_id"));
        details.put("assignee_member_id", task.get("assignee_member_id"));
        store.execute("""
                INSERT INTO task_audit_event (task_id, task_version, actor_member_id, event_type, data)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                """, task.get("task_id"), task.get("version"), actor, event, writes.json(details));
        var result = new LinkedHashMap<>(task);
        result.remove("updated_at");
        result.put("owner_member_id", feature.get("owner_member_id"));
        result.put("handoff_id", extra.get("handoff_id"));
        result.put("evidence_id", extra.get("evidence_id"));
        return result;
    }

    public Map<String, Object> create(String actor, String featureId, Requests.CreateTask body) {
        var feature = features.owned(actor, featureId);
        if (Set.of("pending_acceptance", "cancelled", "delivered").contains(feature.get("status"))) {
            throw new RuleViolation(409, "invalid_feature_state", "当前 Feature 状态无法登记任务");
        }
        if (body.specRevisionId() != null && store.one("""
                SELECT 1 FROM feature_spec_revision WHERE feature_id = ? AND revision_id = ?
                """, featureId, body.specRevisionId()) == null) {
            throw new RuleViolation(422, "invalid_revision", "修订须属于当前 Feature", "spec_revision_id");
        }
        var task = store.one("""
                INSERT INTO task (task_id, feature_id, title, task_type, acceptance_criteria, spec_revision_id)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING *
                """, "TASK-" + randomId(), featureId, body.title().strip(), body.taskType(),
                body.acceptanceCriteria().strip(), body.specRevisionId());
        return event(task, feature, actor, "task.created", Map.of());
    }

    public Map<String, Object> assign(String actor, String taskId, Requests.AssignTask body) {
        var current = context(actor, taskId, Role.OWNER);
        requireState(current, body, "pending", "assigned", "accepted", "blocked");
        ensureExecutionStopped(taskId);
        String executor = body.assigneeMemberId();
        String project = text(current.feature(), "project_id");
        if (body.assignedAgentId() != null) {
            var agent = store.one("""
                    SELECT member_id, role FROM agent WHERE agent_id = ? AND project_id = ? AND status <> 'disabled'
                    """, body.assignedAgentId(), project);
            if (agent == null || (executor != null && !executor.equals(agent.get("member_id")))) {
                throw new RuleViolation(422, "invalid_assigned_agent", "请选择当前项目内属于接收成员的 Agent", "assigned_agent_id");
            }
            if (testerWriteTask(agent.get("role"), current.task().get("task_type"))) {
                throw new RuleViolation(422, "tester_write_task_forbidden", "测试 Agent 不能执行实施或修复任务", "assigned_agent_id");
            }
            executor = text(agent, "member_id");
        }
        String verifier = body.verifierMemberId() == null ? actor : body.verifierMemberId();
        requireMember(project, executor, "assignee_member_id");
        requireMember(project, verifier, "verifier_member_id");
        return assignTask(actor, current, executor, verifier, body.assignedAgentId(), body.acceptanceCriteria(),
                body.reason(), body.dueAt());
    }

    static boolean testerWriteTask(Object role, Object type) {
        return "tester".equals(role) && Set.of("implementation", "bug_fix").contains(type);
    }

    Map<String, Object> createAgentTask(String actor, Map<String, Object> feature, String title, String type,
            String criteria, String agentId, String executor) {
        var task = store.one("""
                INSERT INTO task (task_id, feature_id, title, task_type, acceptance_criteria, spec_revision_id)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING *
                """, "TASK-" + randomId(), feature.get("feature_id"), title, type, criteria,
                feature.get("current_spec_revision_id"));
        event(task, feature, actor, "task.created", Map.of());
        return assignTask(actor, new Context(feature, task), executor, text(feature, "owner_member_id"),
                agentId, criteria, null, null);
    }

    private Map<String, Object> assignTask(String actor, Context current, String executor, String verifier,
            String agentId, String criteria, String reason, java.time.OffsetDateTime dueAt) {
        String taskId = text(current.task(), "task_id");
        store.execute("""
                UPDATE handoff SET status = 'superseded'
                WHERE task_id = ? AND status IN ('pending', 'accepted', 'blocked', 'in_progress')
                """, taskId);
        String handoffId = "HANDOFF-" + randomId();
        store.execute("""
                INSERT INTO handoff (handoff_id, task_id, sender_member_id, recipient_member_id,
                    recipient_agent_id, acceptance_criteria, status, reason, due_at)
                VALUES (?, ?, ?, ?, ?, ?, 'pending', ?, COALESCE(?, now() + interval '24 hours'))
                """, handoffId, taskId, actor, executor, agentId, criteria, reason, dueAt);
        var task = update(taskId, """
                status = 'assigned', assignee_member_id = ?, verifier_member_id = ?,
                assigned_agent_id = ?, delegated_by_member_id = ?, acceptance_criteria = ?
                """, executor, verifier, agentId, actor, criteria);
        return event(task, current.feature(), actor, "task.assigned", Map.of("handoff_id", handoffId));
    }

    private void ensureExecutionStopped(String taskId) {
        if (store.one("SELECT 1 FROM agent_execution WHERE task_id = ? AND status IN ('queued', 'running')", taskId) != null) {
            throw new RuleViolation(409, "active_execution_exists", "需要先终止当前执行");
        }
    }

    void completeAgentTask(String actor, String taskId) {
        var current = context(actor, taskId, Role.ASSIGNEE);
        store.execute("""
                UPDATE handoff SET status = 'completed' WHERE task_id = ? AND status IN ('accepted','in_progress')
                """, taskId);
        var completed = update(taskId, "status = 'completed'");
        event(completed, current.feature(), actor, "task.agent_completed", Map.of());
    }

    public Map<String, Object> cancel(String actor, String taskId, Requests.CancelTask body) {
        var current = context(actor, taskId, Role.OWNER);
        requireState(current, body, "pending", "assigned", "accepted", "in_progress", "blocked", "rework", "submitted");
        int changed = store.update("""
                UPDATE agent_execution SET status = 'cancelled', error = ?, finished_at = now()
                WHERE task_id = ? AND status IN ('queued','running')
                """, body.reason(), taskId);
        store.execute("""
                UPDATE agent_session SET status = 'failed', version = version + 1, updated_at = now()
                WHERE session_id IN (SELECT session_id FROM agent_execution WHERE task_id = ?)
                    AND status IN ('available','running')
                """, taskId);
        store.execute("""
                UPDATE task_execution_lease SET status = 'expired', ended_at = now(), version = version + 1
                WHERE task_id = ? AND status = 'active'
                """, taskId);
        store.execute("""
                UPDATE handoff SET status = 'superseded', reason = ? WHERE task_id = ?
                    AND status IN ('pending','accepted','in_progress','blocked')
                """, body.reason(), taskId);
        var cancelled = update(taskId, "status = 'cancelled'");
        return event(cancelled, current.feature(), actor, "task.cancelled", Map.of("reason", body.reason(), "executions_cancelled", changed));
    }

    private void requireMember(String project, String member, String field) {
        if (member == null || !Set.of("project_owner", "approver", "admin", "member").contains(
                java.util.Objects.toString(store.role(project, member), ""))) {
            throw new RuleViolation(422, "invalid_member", "请选择项目内有效成员", field);
        }
    }

    private Map<String, Object> handoff(String actor, String handoffId) {
        var row = store.one("SELECT * FROM handoff WHERE handoff_id = ?", handoffId);
        if (row == null) {
            throw new RuleViolation(404, "handoff_not_found", "未找到委派交接");
        }
        if (!actor.equals(row.get("recipient_member_id"))) {
            throw new RuleViolation(403, "handoff_recipient_required", "仅交接接收人可以响应");
        }
        return row;
    }

    public void authorizeHandoff(String actor, String handoffId) {
        var handoff = handoff(actor, handoffId);
        var reference = store.one("SELECT feature_id FROM task WHERE task_id = ?", handoff.get("task_id"));
        features.lockedFeature(actor, text(reference, "feature_id"));
    }

    public Map<String, Object> respond(String actor, String handoffId, Requests.RespondHandoff body) {
        String taskId = text(handoff(actor, handoffId), "task_id");
        var current = context(actor, taskId, Role.ASSIGNEE);
        var handoff = store.one("SELECT * FROM handoff WHERE handoff_id = ? FOR UPDATE", handoffId);
        requireState(current, body, "assigned", "accepted");
        boolean pending = "pending".equals(handoff.get("status"));
        boolean blockAccepted = "BLOCKED".equals(body.response()) && "accepted".equals(handoff.get("status"));
        if ((!pending && !blockAccepted) || store.one("""
                SELECT 1 FROM handoff WHERE handoff_id = ? AND (due_at IS NULL OR due_at > now() OR NOT ?)
                """, handoffId, pending) == null) {
            throw new RuleViolation(409, "invalid_handoff_state", "交接已超时或不允许当前反馈");
        }
        boolean accepted = "ACCEPT".equals(body.response());
        requireReason(!accepted, body.reason(), "拒接、补充信息或阻塞须填写原因");
        if ("REQUEST_INFO".equals(body.response())) {
            store.execute("UPDATE handoff SET reason = COALESCE(?, reason) WHERE handoff_id = ?", body.reason(), handoffId);
            var updated = update(taskId, "status = status");
            return event(updated, current.feature(), actor, "handoff.info_requested",
                    Map.of("handoff_id", handoffId, "reason", body.reason()));
        }
        if ("BLOCKED".equals(body.response())) {
            store.execute("""
                    UPDATE handoff SET blocked_from = status, status = CASE WHEN ? THEN status ELSE 'blocked' END,
                        reason = ? WHERE handoff_id = ?
                    """, pending, body.reason(), handoffId);
            var blocked = update(taskId, pending ? "status = 'assigned'" : "status = 'blocked'");
            return event(blocked, current.feature(), actor, "handoff.blocked",
                    Map.of("handoff_id", handoffId, "reason", body.reason()));
        }
        store.execute("""
                UPDATE handoff SET status = ?, reason = COALESCE(?, reason), responded_at = now()
                WHERE handoff_id = ?
                """, accepted ? "accepted" : "rejected", body.reason(), handoffId);
        var task = accepted ? update(taskId, "status = 'accepted'") : update(taskId, """
                status = 'pending', assignee_member_id = NULL, assigned_agent_id = NULL,
                verifier_member_id = NULL, delegated_by_member_id = NULL
                """);
        return event(task, current.feature(), actor, accepted ? "handoff.accepted" : "handoff.rejected",
                Map.of("handoff_id", handoffId));
    }

    public void authorizeHandoffManagement(String actor, String handoffId) {
        var row = CollaborationService.found(store.one("SELECT task_id FROM handoff WHERE handoff_id = ?", handoffId),
                "handoff_not_found", "未找到交接");
        context(actor, text(row, "task_id"), Role.OWNER);
    }

    public Map<String, Object> manageHandoff(String actor, String handoffId, String action, Requests.HandoffAction body) {
        authorizeHandoffManagement(actor, handoffId);
        var handoff = store.one("SELECT * FROM handoff WHERE handoff_id = ? FOR UPDATE", handoffId);
        String taskId = text(handoff, "task_id");
        var current = context(actor, taskId, Role.OWNER);
        if ("timeout".equals(action)) {
            requireState(current, body, "assigned");
            if (!"pending".equals(handoff.get("status")) || store.one("""
                    SELECT 1 FROM handoff WHERE handoff_id = ? AND due_at <= now()
                    """, handoffId) == null) {
                throw new RuleViolation(409, "handoff_timeout_unavailable", "交接尚未超过接收期限");
            }
            store.execute("UPDATE handoff SET status = 'timed_out', reason = ? WHERE handoff_id = ?",
                    body.reason(), handoffId);
            var pending = update(taskId, """
                    status = 'pending', assignee_member_id = NULL, assigned_agent_id = NULL,
                    verifier_member_id = NULL, delegated_by_member_id = NULL
                    """);
            return event(pending, current.feature(), actor, "handoff.timed_out",
                    Map.of("handoff_id", handoffId, "reason", body.reason()));
        }
        if ("unblock".equals(action)) {
            requireState(current, body, "blocked");
            if (!"blocked".equals(handoff.get("status")) || !"accepted".equals(handoff.get("blocked_from"))) {
                throw new RuleViolation(409, "handoff_unblock_unavailable", "只有已接收后阻塞的交接可以解除");
            }
            store.execute("UPDATE handoff SET status = 'accepted', blocked_from = NULL WHERE handoff_id = ?", handoffId);
            return event(update(taskId, "status = 'accepted'"), current.feature(), actor, "handoff.unblocked",
                    Map.of("handoff_id", handoffId, "reason", body.reason()));
        }
        requireState(current, body, "assigned", "accepted", "blocked", "in_progress", "pending");
        if (!Set.of("pending", "accepted", "blocked", "in_progress", "rejected", "timed_out").contains(handoff.get("status"))
                || store.one("""
                    SELECT 1 FROM handoff WHERE task_id = ? AND created_at >
                        (SELECT created_at FROM handoff WHERE handoff_id = ?)
                    """, taskId, handoffId) != null) {
            throw new RuleViolation(409, "handoff_takeover_unavailable", "请处理当前任务的最新交接");
        }
        ensureExecutionStopped(taskId);
        if (Set.of("pending", "accepted", "blocked", "in_progress").contains(handoff.get("status"))) {
            store.execute("UPDATE handoff SET status = 'taken_over', reason = ? WHERE handoff_id = ?",
                    body.reason(), handoffId);
        }
        String assignee = body.assigneeMemberId() == null ? actor : body.assigneeMemberId();
        requireMember(text(current.feature(), "project_id"), assignee, "assignee_member_id");
        var pending = update(taskId, "status = 'pending'");
        event(pending, current.feature(), actor, "handoff.taken_over",
                Map.of("handoff_id", handoffId, "reason", body.reason()));
        return assignTask(actor, new Context(current.feature(), pending), assignee, actor, null,
                text(pending, "acceptance_criteria"), body.reason(), null);
    }

    public Map<String, Object> start(String actor, String taskId, Requests.Version body) {
        var current = context(actor, taskId, Role.ASSIGNEE);
        requireState(current, body, "accepted");
        String revision = baseline(current);
        var task = update(taskId, "status = 'in_progress', spec_revision_id = ?", revision);
        store.execute("UPDATE handoff SET status = 'in_progress' WHERE task_id = ? AND status = 'accepted'", taskId);
        return event(task, current.feature(), actor, "task.started",
                revision == null ? Map.of() : Map.of("baseline_revision_id", revision));
    }

    private String baseline(Context current) {
        String selected = text(current.task(), "spec_revision_id");
        if (!Set.of("implementation", "bug_fix").contains(current.task().get("task_type"))) {
            return selected;
        }
        String approved = text(current.feature(), "current_spec_revision_id");
        if (approved == null || (selected != null && !selected.equals(approved))
                || store.one("SELECT 1 FROM feature_spec_revision WHERE revision_id = ? AND status = 'approved'",
                        approved) == null) {
            throw new RuleViolation(409, "approved_baseline_required", "正式实施需关联当前已批准的 Spec Kit 基线");
        }
        return approved;
    }

    public Map<String, Object> evidence(String actor, String taskId, Requests.Evidence body) {
        var current = context(actor, taskId, Role.ASSIGNEE);
        requireState(current, body, "in_progress", "rework");
        baseline(current);
        mirror.commit(features.requireRepository(current.feature()), body.commitSha());
        String evidenceId = "EVIDENCE-" + randomId();
        store.execute("""
                INSERT INTO task_evidence (evidence_id, task_id, member_id, commit_sha) VALUES (?, ?, ?, ?)
                """, evidenceId, taskId, actor, body.commitSha());
        var task = update(taskId, "status = status");
        return event(task, current.feature(), actor, "task.evidence_added",
                Map.of("evidence_id", evidenceId, "commit_sha", body.commitSha()));
    }

    public Map<String, Object> submit(String actor, String taskId, Requests.SubmitTask body) {
        var current = context(actor, taskId, Role.ASSIGNEE);
        requireState(current, body, "in_progress", "rework");
        baseline(current);
        var evidenceIds = new HashSet<String>();
        for (String id : body.evidenceIds()) {
            if (!evidenceIds.add(id) || store.one("""
                    SELECT 1 FROM task_evidence WHERE evidence_id = ? AND task_id = ? AND member_id = ?
                    """, id, taskId, actor) == null) {
                throw new RuleViolation(422, "invalid_evidence", "证据应唯一且由当前执行成员为本任务登记", "evidence_ids");
            }
        }
        int version = number(current.task(), "result_version") + 1;
        store.execute("""
                INSERT INTO task_result (task_id, result_version, submitter_member_id, summary, evidence_ids)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                """, taskId, version, actor, body.summary(), writes.json(body.evidenceIds()));
        var task = update(taskId, """
                status = 'submitted', result_version = ?, owner_confirmed_result_version = NULL
                """, version);
        return event(task, current.feature(), actor, "task.submitted", Map.of());
    }

    public Map<String, Object> verify(String actor, String taskId, Requests.VerifyTask body) {
        var current = context(actor, taskId, Role.VERIFIER);
        requireState(current, body, "submitted");
        baseline(current);
        requireResultVersion(current, body.resultVersion());
        boolean accepted = "accept".equals(body.decision());
        requireReason(!accepted, body.reason(), "退回须填写原因");
        store.execute("""
                UPDATE task_result SET decision = ?, verifier_member_id = ?, reason = ?, verified_at = now()
                WHERE task_id = ? AND result_version = ?
                """, body.decision(), actor, body.reason(), taskId, body.resultVersion());
        var task = update(taskId, "status = ?", accepted ? "completed" : "rework");
        if (accepted) {
            store.execute("UPDATE handoff SET status = 'completed' WHERE task_id = ? AND status = 'in_progress'", taskId);
        }
        return event(task, current.feature(), actor, "task.verified", Map.of("decision", body.decision()));
    }

    public Map<String, Object> confirm(String actor, String taskId, Requests.ConfirmTask body) {
        var current = context(actor, taskId, Role.OWNER);
        requireState(current, body, "completed");
        baseline(current);
        requireResultVersion(current, body.resultVersion());
        if (current.task().get("owner_confirmed_result_version") != null) {
            throw new RuleViolation(409, "result_version_conflict", "请确认当前尚未纳入的结果版本");
        }
        var task = update(taskId, "owner_confirmed_result_version = ?", body.resultVersion());
        return event(task, current.feature(), actor, "task.integration_confirmed", Map.of());
    }

    private void requireResultVersion(Context current, int version) {
        if (number(current.task(), "result_version") != version) {
            throw new RuleViolation(409, "result_version_conflict", "待操作结果已更新");
        }
    }

    private void requireReason(boolean required, String reason, String message) {
        if (required && (reason == null || reason.isBlank())) {
            throw new RuleViolation(422, "reason_required", message, "reason");
        }
    }
}
