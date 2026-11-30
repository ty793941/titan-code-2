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
        requireState(current, body, "pending", "assigned", "accepted");
        String executor = body.assigneeMemberId();
        String verifier = body.verifierMemberId() == null ? actor : body.verifierMemberId();
        String project = text(current.feature(), "project_id");
        requireMember(project, executor, "assignee_member_id");
        requireMember(project, verifier, "verifier_member_id");
        store.execute("""
                UPDATE handoff SET status = 'superseded' WHERE task_id = ? AND status IN ('pending', 'accepted')
                """, taskId);
        String handoffId = "HANDOFF-" + randomId();
        store.execute("""
                INSERT INTO handoff (handoff_id, task_id, sender_member_id, recipient_member_id,
                    acceptance_criteria, status, reason)
                VALUES (?, ?, ?, ?, ?, 'pending', ?)
                """, handoffId, taskId, actor, executor, body.acceptanceCriteria(), body.reason());
        var task = update(taskId, """
                status = 'assigned', assignee_member_id = ?, verifier_member_id = ?,
                delegated_by_member_id = ?, acceptance_criteria = ?
                """, executor, verifier, actor, body.acceptanceCriteria());
        return event(task, current.feature(), actor, "task.assigned", Map.of("handoff_id", handoffId));
    }

    private void requireMember(String project, String member, String field) {
        if (store.role(project, member) == null) {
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
        requireState(current, body, "assigned");
        if (!"pending".equals(handoff.get("status"))) {
            throw new RuleViolation(409, "invalid_handoff_state", "仅当前待确认委派可以响应");
        }
        boolean accepted = "ACCEPT".equals(body.response());
        requireReason(!accepted, body.reason(), "拒接须填写原因");
        store.execute("""
                UPDATE handoff SET status = ?, reason = COALESCE(?, reason), responded_at = now()
                WHERE handoff_id = ?
                """, accepted ? "accepted" : "rejected", body.reason(), handoffId);
        var task = accepted ? update(taskId, "status = 'accepted'") : update(taskId, """
                status = 'pending', assignee_member_id = NULL, verifier_member_id = NULL, delegated_by_member_id = NULL
                """);
        return event(task, current.feature(), actor, accepted ? "handoff.accepted" : "handoff.rejected",
                Map.of("handoff_id", handoffId));
    }

    public Map<String, Object> start(String actor, String taskId, Requests.Version body) {
        var current = context(actor, taskId, Role.ASSIGNEE);
        requireState(current, body, "accepted");
        String revision = baseline(current);
        var task = update(taskId, "status = 'in_progress', spec_revision_id = ?", revision);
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
