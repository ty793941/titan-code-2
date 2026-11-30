package com.sunbox.governance.service;

import com.sunbox.governance.api.Requests;
import com.sunbox.governance.repository.Store;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import static com.sunbox.governance.repository.Store.number;
import static com.sunbox.governance.repository.Store.text;

@Service
public class FeatureService {
    private final Store store;
    private final Writes writes;
    private final Mirror mirror;

    public FeatureService(Store store, Writes writes, Mirror mirror) {
        this.store = store;
        this.writes = writes;
        this.mirror = mirror;
    }

    public void requireProjectOwner(String actor, String projectId) {
        if (!"project_owner".equals(store.role(projectId, actor))) {
            throw new RuleViolation(403, "project_owner_required", "仅项目负责人可以创建 Feature");
        }
    }

    public Map<String, Object> lockedFeature(String actor, String featureId) {
        var feature = store.one("SELECT * FROM feature WHERE feature_id = ? FOR UPDATE", featureId);
        if (feature == null || store.role(text(feature, "project_id"), actor) == null) {
            throw new RuleViolation(404, "feature_not_found", "未找到可访问的 Feature");
        }
        return feature;
    }

    public Map<String, Object> owned(String actor, String featureId) {
        var feature = lockedFeature(actor, featureId);
        if (!actor.equals(feature.get("owner_member_id"))) {
            throw new RuleViolation(403, "feature_owner_required", "仅当前指定负责人可以操作");
        }
        return feature;
    }

    public Map<String, Object> create(String actor, Requests.CreateFeature body) {
        requireProjectOwner(actor, body.projectId());
        if (store.role(body.projectId(), body.ownerMemberId()) == null) {
            throw new RuleViolation(422, "invalid_owner", "请选择本项目的有效成员", "owner_member_id");
        }
        var repository = body.repositoryId() == null
                ? store.one("""
                        SELECT repository_id FROM repository
                        WHERE project_id = ? AND active AND is_default FOR SHARE
                        """, body.projectId())
                : store.one("""
                        SELECT repository_id FROM repository
                        WHERE project_id = ? AND active AND repository_id = ? FOR SHARE
                        """, body.projectId(), body.repositoryId());
        if (repository == null) {
            throw new RuleViolation(422, "invalid_repository", "请选择本项目的有效仓库", "repository_id");
        }
        String featureId = "FEAT-" + randomId();
        String directory = body.specDirectory() == null ? "specs/" + featureId.toLowerCase() : body.specDirectory().strip();
        if (List.of(directory.split("/", -1)).stream().anyMatch(Set.of("", ".", "..")::contains)
                || directory.chars().anyMatch(ch -> ch == '\\' || ch == ':' || Character.isISOControl(ch))) {
            throw new RuleViolation(422, "invalid_spec_path", "规范目录须为仓库内的相对路径", "spec_directory");
        }
        try {
            var feature = store.one("""
                    INSERT INTO feature (feature_id, project_id, owner_member_id, created_by, repository_id,
                                         spec_directory, title, description, priority)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *
                    """, featureId, body.projectId(), body.ownerMemberId(), actor, repository.get("repository_id"),
                    directory, body.title(), body.description(), body.priority());
            audit(feature, actor, "feature.created", Map.of());
            return feature;
        } catch (DuplicateKeyException error) {
            throw new RuleViolation(409, "spec_directory_in_use", "规范目录已被占用", "spec_directory");
        }
    }

    public Map<String, Object> accept(String actor, String featureId, Requests.Version body) {
        var feature = owned(actor, featureId);
        checkVersion(feature, body);
        if (!"pending_acceptance".equals(feature.get("status"))) {
            throw new RuleViolation(409, "invalid_feature_state", "当前 Feature 已无法接收");
        }
        var updated = update(featureId, null, "specifying");
        audit(updated, actor, "feature.accepted", Map.of());
        return updated;
    }

    public Map<String, Object> submit(String actor, String featureId, Requests.SubmitRevision body) {
        var feature = owned(actor, featureId);
        checkVersion(feature, body);
        if (!Set.of("specifying", "implementing", "validating", "ready_for_delivery").contains(feature.get("status"))) {
            throw new RuleViolation(409, "invalid_feature_state", "当前 Feature 状态无法提交规范");
        }
        String project = text(feature, "project_id");
        String approver = configuredApprover(project);
        if (approver == null || actor.equals(approver) || !approverRole(store.role(project, approver))) {
            throw new RuleViolation(409, "approver_required", "项目需要配置独立且有效的具名审批人");
        }
        String repository = requireRepository(feature);
        if (!repository.equals(body.repositoryId())) {
            throw new RuleViolation(422, "invalid_repository", "须使用 Feature 关联仓库", "repository_id");
        }
        List<String> names = List.of("spec", "plan", "tasks");
        List<String> paths = List.of(body.specPath(), body.planPath(), body.tasksPath());
        for (int index = 0; index < names.size(); index++) {
            if (!paths.get(index).equals(feature.get("spec_directory") + "/" + names.get(index) + ".md")) {
                throw new RuleViolation(422, "invalid_spec_path", "规范文件必须在已登记的规范目录",
                        names.get(index) + "_path");
            }
        }

        var git = mirror.commit(repository, body.commitSha());
        for (int index = 0; index < names.size(); index++) {
            mirror.requireFile(git, body.commitSha(), paths.get(index), names.get(index) + "_path");
        }

        String previous = text(feature, "current_spec_revision_id");
        if (previous != null) {
            store.execute("UPDATE feature_spec_revision SET status = 'superseded' WHERE revision_id = ?", previous);
        }
        String revisionId = "SPEC-" + randomId();
        var revision = store.one("""
                INSERT INTO feature_spec_revision (revision_id, feature_id, project_id, repository_id,
                    submitter_member_id, approver_member_id, commit_sha, spec_path, plan_path, tasks_path, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending_approval') RETURNING *
                """, revisionId, featureId, project, repository, actor, approver, body.commitSha(),
                body.specPath(), body.planPath(), body.tasksPath());
        var updated = update(featureId, revisionId, "specifying");
        var extra = new LinkedHashMap<String, Object>();
        extra.put("revision_id", revisionId);
        extra.put("commit_sha", body.commitSha());
        extra.put("superseded_revision_id", previous);
        audit(updated, actor, "spec_revision.submitted", extra);
        return revisionView(revision, updated);
    }

    public void requireApprover(String actor, String featureId, String revisionId) {
        requireApprover(actor, lockedFeature(actor, featureId), revisionId);
    }

    private Map<String, Object> requireApprover(String actor, Map<String, Object> feature, String revisionId) {
        var revision = store.one("""
                SELECT * FROM feature_spec_revision WHERE feature_id = ? AND revision_id = ? FOR UPDATE
                """, feature.get("feature_id"), revisionId);
        if (revision == null) {
            throw new RuleViolation(404, "revision_not_found", "未找到该修订");
        }
        String project = text(feature, "project_id");
        if (!actor.equals(revision.get("approver_member_id")) || !actor.equals(configuredApprover(project))
                || !approverRole(store.role(project, actor))) {
            throw new RuleViolation(403, "approver_required", "仅当前具名审批人可以决策");
        }
        return revision;
    }

    public Map<String, Object> decide(String actor, String featureId, String revisionId, Requests.DecideRevision body) {
        var feature = lockedFeature(actor, featureId);
        var revision = requireApprover(actor, feature, revisionId);
        checkVersion(feature, body);
        if (!revisionId.equals(feature.get("current_spec_revision_id")) || !"pending_approval".equals(revision.get("status"))) {
            throw new RuleViolation(409, "invalid_revision_state", "仅当前待审批修订可以决策");
        }
        boolean approve = "approve".equals(body.decision());
        if (!approve && (body.reason() == null || body.reason().isBlank())) {
            throw new RuleViolation(422, "reason_required", "退回须填写原因", "reason");
        }
        if (approve) {
            requireConsistency(featureId, revisionId, text(feature, "project_id"));
        }
        store.execute("""
                INSERT INTO approval (revision_id, approver_member_id, decision, reason) VALUES (?, ?, ?, ?)
                """, revisionId, actor, body.decision(), body.reason());
        var decided = store.one("UPDATE feature_spec_revision SET status = ? WHERE revision_id = ? RETURNING *",
                approve ? "approved" : "rejected", revisionId);
        var updated = update(featureId, revisionId, approve ? "implementing" : "specifying");
        audit(updated, actor, "spec_revision.decided", Map.of("revision_id", revisionId,
                "commit_sha", revision.get("commit_sha"), "decision", body.decision()));
        return revisionView(decided, updated);
    }

    private void requireConsistency(String featureId, String revisionId, String projectId) {
        if (store.one("""
                SELECT 1 FROM project_spec_analysis_policy WHERE project_id = ? AND block_approval
                FOR SHARE
                """, projectId) == null) {
            return;
        }
        var report = store.one("""
                SELECT status FROM spec_consistency_report
                WHERE feature_id = ? AND revision_id = ?
                ORDER BY analyzed_at DESC, report_id DESC LIMIT 1
                """, featureId, revisionId);
        if (report == null) {
            throw new RuleViolation(409, "spec_analysis_required", "请先分析当前待审批修订");
        }
        if (!"passed".equals(report.get("status"))) {
            throw new RuleViolation(409, "spec_analysis_blocked", "当前修订存在阻断项");
        }
    }

    public String requireRepository(Map<String, Object> feature) {
        String repository = text(feature, "repository_id");
        if (store.one("SELECT 1 FROM repository WHERE repository_id = ? AND active FOR SHARE", repository) == null) {
            throw new RuleViolation(422, "invalid_repository", "关联仓库不可用", "repository_id");
        }
        return repository;
    }

    private String configuredApprover(String project) {
        var row = store.one("SELECT member_id FROM project_spec_approver WHERE project_id = ? FOR SHARE", project);
        return row == null ? null : text(row, "member_id");
    }

    private boolean approverRole(String role) {
        return "approver".equals(role) || "project_owner".equals(role);
    }

    private Map<String, Object> update(String feature, String revision, String status) {
        return store.one("""
                UPDATE feature SET current_spec_revision_id = ?, status = ?, version = version + 1, updated_at = now()
                WHERE feature_id = ? RETURNING *
                """, revision, status, feature);
    }

    private void audit(Map<String, Object> row, String actor, String event, Map<String, Object> details) {
        var info = new LinkedHashMap<>(details);
        info.put("owner_member_id", row.get("owner_member_id"));
        info.put("status", row.get("status"));
        store.execute("""
                INSERT INTO feature_audit_event (feature_id, feature_version, actor_member_id, event_type, data)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                """, row.get("feature_id"), row.get("version"), actor, event, writes.json(info));
    }

    private Map<String, Object> revisionView(Map<String, Object> revision, Map<String, Object> feature) {
        var result = new LinkedHashMap<>(revision);
        result.remove("project_id");
        result.remove("created_at");
        result.put("feature_status", feature.get("status"));
        result.put("feature_version", feature.get("version"));
        return result;
    }

    static void checkVersion(Map<String, Object> row, Requests.Versioned request) {
        if (number(row, "version") != request.version()) {
            throw new RuleViolation(409, "version_conflict", "版本已变化，请刷新后重试", "version");
        }
    }

    static String randomId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
