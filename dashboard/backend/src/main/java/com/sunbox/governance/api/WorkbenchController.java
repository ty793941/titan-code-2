package com.sunbox.governance.api;

import com.sunbox.governance.repository.Store;
import com.sunbox.governance.service.RuleViolation;
import com.sunbox.governance.service.Writes;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WorkbenchController {
    private final Store store;
    private final Writes writes;

    public WorkbenchController(Store store, Writes writes) {
        this.store = store;
        this.writes = writes;
    }

    @GetMapping("/api/dashboard/me")
    Map<String, Object> dashboard(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam("project_id") String project) {
        String actor = writes.requireActor(auth);
        String role = requireProject(project, actor);
        var counts = store.one("""
                SELECT
                  (SELECT count(*) FROM feature WHERE project_id = ? AND owner_member_id = ?) AS owned_features,
                  (SELECT count(*) FROM feature WHERE project_id = ? AND owner_member_id = ?
                    AND status = 'pending_acceptance') AS pending_features,
                  (SELECT count(*) FROM task t JOIN feature f USING (feature_id)
                    WHERE f.project_id = ? AND t.assignee_member_id = ? AND t.status <> 'completed') AS assigned_tasks,
                  (SELECT count(*) FROM task t JOIN feature f USING (feature_id)
                    WHERE f.project_id = ? AND t.delegated_by_member_id = ? AND t.status <> 'completed') AS delegated_tasks,
                  (SELECT count(*) FROM task t JOIN feature f USING (feature_id)
                    WHERE f.project_id = ? AND t.verifier_member_id = ? AND t.status = 'submitted') AS awaiting_verification,
                  (SELECT count(*) FROM feature_spec_revision r JOIN feature f ON f.current_spec_revision_id = r.revision_id
                    WHERE f.project_id = ? AND r.approver_member_id = ? AND r.status = 'pending_approval') AS pending_approvals
                """, project, actor, project, actor, project, actor, project, actor, project, actor, project, actor);
        return Map.of("member_id", actor, "project_id", project, "project_role", role, "counts", counts,
                "updated_at", OffsetDateTime.now(), "source_status", "live");
    }

    @GetMapping("/api/features")
    Map<String, Object> features(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam("project_id") String project,
            @RequestParam(name = "owner_member_id", required = false) String owner,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit) {
        String actor = writes.requireActor(auth);
        requireProject(project, actor);
        if (owner != null && !"me".equals(owner)) {
            throw new RuleViolation(422, "invalid_owner_filter", "owner_member_id 支持 me", "owner_member_id");
        }
        var rows = store.list("""
                SELECT * FROM feature WHERE project_id = ? AND (NOT ? OR owner_member_id = ?)
                  AND feature_id > ? ORDER BY feature_id LIMIT ?
                """, project, owner != null, actor, cursor == null ? "" : cursor, checkedLimit(limit) + 1);
        return page(rows, limit, "feature_id");
    }

    @GetMapping("/api/tasks")
    Map<String, Object> tasks(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam("project_id") String project, @RequestParam(required = false) String view,
            @RequestParam(name = "feature_id", defaultValue = "") String feature,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit) {
        String actor = writes.requireActor(auth);
        requireProject(project, actor);
        String filter = switch (view == null ? "" : view) {
            case "" -> "TRUE";
            case "assigned_to_me" -> "t.assignee_member_id = ?";
            case "delegated_by_me" -> "t.delegated_by_member_id = ?";
            case "verify_by_me" -> "t.verifier_member_id = ?";
            default -> throw new RuleViolation(422, "invalid_task_view", "任务视图无效", "view");
        };
        var args = new java.util.ArrayList<Object>(List.of(project, feature, feature, cursor == null ? "" : cursor));
        if (!"TRUE".equals(filter)) {
            args.add(actor);
        }
        args.add(checkedLimit(limit) + 1);
        var rows = store.list("""
                SELECT t.*, f.owner_member_id FROM task t JOIN feature f USING (feature_id)
                WHERE f.project_id = ? AND (? = '' OR t.feature_id = ?) AND t.task_id > ?
                  AND %s ORDER BY t.task_id LIMIT ?
                """.formatted(filter), args.toArray());
        return page(rows, limit, "task_id");
    }

    @GetMapping("/api/features/{featureId}")
    Map<String, Object> feature(@RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable String featureId) {
        String actor = writes.requireActor(auth);
        var row = access(store.one("SELECT * FROM feature WHERE feature_id = ?", featureId), actor, "feature_not_found");
        var revision = store.one("SELECT * FROM feature_spec_revision WHERE revision_id = ?", row.get("current_spec_revision_id"));
        var actions = new java.util.ArrayList<String>();
        String state = Store.text(row, "status");
        if (actor.equals(row.get("owner_member_id"))) {
            switch (state) {
                case "pending_acceptance" -> actions.add("accept");
                case "specifying", "implementing", "validating", "ready_for_delivery" ->
                    actions.addAll(List.of("submit_revision", "create_task"));
                default -> { }
            }
        }
        if (revision != null && actor.equals(revision.get("approver_member_id"))
                && "pending_approval".equals(revision.get("status"))) {
            var assignment = store.one("SELECT member_id FROM project_spec_approver WHERE project_id = ?",
                    row.get("project_id"));
            String role = store.role(Store.text(row, "project_id"), actor);
            if (assignment != null && actor.equals(assignment.get("member_id"))
                    && ("project_owner".equals(role) || "approver".equals(role))) {
                actions.addAll(List.of("approve_revision", "reject_revision"));
            }
        }
        var result = new LinkedHashMap<>(row);
        result.put("current_revision", revision);
        result.put("allowed_actions", actions);
        return result;
    }

    @GetMapping("/api/tasks/{taskId}")
    Map<String, Object> task(@RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable String taskId) {
        String actor = writes.requireActor(auth);
        var row = access(store.one("""
                SELECT t.*, f.project_id, f.owner_member_id, f.current_spec_revision_id
                FROM task t JOIN feature f USING (feature_id) WHERE t.task_id = ?
                """, taskId), actor, "task_not_found");
        var handoff = store.one("""
                SELECT * FROM handoff WHERE task_id = ? ORDER BY created_at DESC, handoff_id DESC LIMIT 1
                """, taskId);
        var result = new LinkedHashMap<>(row);
        result.put("handoff", handoff);
        result.put("evidence", store.list("SELECT * FROM task_evidence WHERE task_id = ? ORDER BY created_at DESC", taskId));
        result.put("results", store.list("""
                SELECT task_id, result_version, submitter_member_id, summary, decision, verifier_member_id, reason,
                    created_at, verified_at FROM task_result WHERE task_id = ? ORDER BY result_version DESC
                """, taskId));
        result.put("allowed_actions", actions(row, handoff, actor));
        return result;
    }

    private List<String> actions(Map<String, Object> row, Map<String, Object> handoff, String actor) {
        var permitted = new java.util.ArrayList<String>();
        String status = Store.text(row, "status");
        boolean owner = actor.equals(row.get("owner_member_id"));
        boolean assignee = actor.equals(row.get("assignee_member_id"));
        if (owner && List.of("pending", "assigned", "accepted").contains(status)) {
            permitted.add("reassign");
        }
        if (assignee && "assigned".equals(status) && handoff != null && "pending".equals(handoff.get("status"))
                && actor.equals(handoff.get("recipient_member_id"))) {
            permitted.addAll(List.of("accept", "reject"));
        }
        if (List.of("implementation", "bug_fix").contains(row.get("task_type"))) {
            Object current = row.get("current_spec_revision_id");
            if (current == null || (row.get("spec_revision_id") != null && !current.equals(row.get("spec_revision_id")))
                    || store.one("SELECT 1 FROM feature_spec_revision WHERE revision_id = ? AND status = 'approved'",
                            current) == null) {
                return permitted;
            }
        }
        if (assignee && "accepted".equals(status)) {
            permitted.add("start");
        }
        if (assignee && List.of("in_progress", "rework").contains(status)) {
            permitted.addAll(List.of("add_evidence", "submit"));
        }
        if (actor.equals(row.get("verifier_member_id")) && "submitted".equals(status)) {
            permitted.add("verify");
        }
        if (owner && "completed".equals(status) && row.get("owner_confirmed_result_version") == null) {
            permitted.add("confirm");
        }
        return permitted;
    }

    private Map<String, Object> access(Map<String, Object> row, String actor, String code) {
        if (row == null || store.role(Store.text(row, "project_id"), actor) == null) {
            throw new RuleViolation(404, code, "未找到可访问的记录");
        }
        return row;
    }

    private String requireProject(String project, String actor) {
        String role = store.role(project, actor);
        if (role == null) {
            throw new RuleViolation(404, "project_not_found", "未找到可访问的项目");
        }
        return role;
    }

    private int checkedLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new RuleViolation(422, "invalid_limit", "查询条数须在 1 至 100 之间", "limit");
        }
        return limit;
    }

    private Map<String, Object> page(List<Map<String, Object>> rows, int limit, String key) {
        var result = new LinkedHashMap<String, Object>();
        result.put("items", rows.subList(0, Math.min(rows.size(), limit)));
        result.put("next_cursor", rows.size() > limit ? rows.get(limit - 1).get(key) : null);
        result.put("updated_at", OffsetDateTime.now());
        result.put("source_status", "live");
        return result;
    }
}
