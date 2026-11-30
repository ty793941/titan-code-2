package com.sunbox.governance.service;

import com.sunbox.governance.repository.Store;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.sunbox.governance.repository.Store.text;

@Service
public class SpecAnalysisService {
    private final Store store;
    private final JdbcTemplate jdbc;
    private final Mirror mirror;

    public SpecAnalysisService(Store store, JdbcTemplate jdbc, Mirror mirror) {
        this.store = store;
        this.jdbc = jdbc;
        this.mirror = mirror;
    }

    public void requireAccess(String actor, String featureId, String revisionId) {
        String project = requireProject(actor, featureId);
        if (store.one("SELECT 1 FROM feature_spec_revision WHERE feature_id = ? AND revision_id = ?",
                featureId, revisionId) == null) {
            throw new RuleViolation(404, "revision_not_found", "未找到该 Feature 的规范修订");
        }
        if ("viewer".equals(store.role(project, actor))) {
            throw new RuleViolation(403, "spec_analysis_forbidden", "只读成员可查询报告");
        }
    }

    @Transactional
    public Map<String, Object> analyze(String actor, String featureId, String revisionId) {
        requireAccess(actor, featureId, revisionId);
        var revision = currentRevision(featureId, revisionId);
        String commit = text(revision, "commit_sha");
        var git = mirror.commit(text(revision, "repository_id"), commit);
        String specPath = text(revision, "spec_path");
        String planPath = text(revision, "plan_path");
        String tasksPath = text(revision, "tasks_path");
        var findings = SpecConsistency.inspect(
                specPath, mirror.readFile(git, commit, specPath, "spec_path"),
                planPath, mirror.readFile(git, commit, planPath, "plan_path"),
                tasksPath, mirror.readFile(git, commit, tasksPath, "tasks_path"));
        String reportId = "REPORT-" + FeatureService.randomId();
        String status = findings.stream().anyMatch(SpecConsistency.Finding::blocking) ? "blocked" : "passed";
        var report = store.one("""
                INSERT INTO spec_consistency_report (report_id, feature_id, revision_id, analyzed_by, status, finding_count)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING report_id, feature_id, revision_id, analyzed_by, status,
                    finding_count, to_char(analyzed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS analyzed_at
                """, reportId, featureId, revisionId, actor, status, findings.size());
        jdbc.batchUpdate("""
                INSERT INTO spec_consistency_finding (report_id, rule_id, severity,
                    file_path, line_number, task_id, message, blocking)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, findings.stream().map(finding -> new Object[]{reportId, finding.ruleId(), finding.severity(),
                    finding.filePath(), finding.lineNumber(), finding.taskId(), finding.message(), finding.blocking()}).toList());
        return reportView(report, revision);
    }

    @Transactional
    public Map<String, Object> latest(String actor, String featureId, String revisionId) {
        requireProject(actor, featureId);
        var revision = currentRevision(featureId, revisionId);
        var report = store.one("""
                SELECT report_id, feature_id, revision_id, analyzed_by, status, finding_count,
                    to_char(analyzed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS analyzed_at
                FROM spec_consistency_report WHERE feature_id = ? AND revision_id = ?
                ORDER BY analyzed_at DESC, report_id DESC LIMIT 1
                """, featureId, revision.get("revision_id"));
        if (report == null) {
            throw new RuleViolation(404, "report_not_found", "当前修订尚未生成一致性报告");
        }
        return reportView(report, revision);
    }

    private String requireProject(String actor, String featureId) {
        var feature = store.one("SELECT project_id FROM feature WHERE feature_id = ? FOR SHARE", featureId);
        if (feature == null || store.role(text(feature, "project_id"), actor) == null) {
            throw new RuleViolation(404, "feature_not_found", "未找到可访问的 Feature");
        }
        return text(feature, "project_id");
    }

    private Map<String, Object> currentRevision(String featureId, String revisionId) {
        var revision = store.one("""
                SELECT r.* FROM feature f JOIN feature_spec_revision r ON r.feature_id = f.feature_id
                    AND r.revision_id = f.current_spec_revision_id
                WHERE f.feature_id = ? FOR SHARE OF r
                """, featureId);
        if (revision == null || (revisionId == null && !"approved".equals(revision.get("status")))) {
            throw new RuleViolation(409, "revision_not_approved", "当前 Feature 尚无批准修订");
        }
        if (revisionId != null && (!revisionId.equals(revision.get("revision_id"))
                || !java.util.Set.of("pending_approval", "approved").contains(revision.get("status")))) {
            throw new RuleViolation(409, "invalid_revision_state", "请选择当前待审批或已批准的修订");
        }
        return revision;
    }

    private Map<String, Object> reportView(Map<String, Object> report, Map<String, Object> revision) {
        var result = new LinkedHashMap<>(report);
        result.put("commit_sha", revision.get("commit_sha"));
        result.put("revision_status", revision.get("status"));
        result.put("findings", jdbc.queryForList("""
                SELECT rule_id, severity, file_path, line_number, task_id, message, blocking
                FROM spec_consistency_finding WHERE report_id = ? ORDER BY finding_id
                """, report.get("report_id")));
        return result;
    }
}
