package com.sunbox.governance.service;

import com.sunbox.governance.repository.Store;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

import static com.sunbox.governance.repository.Store.text;
import static com.sunbox.governance.repository.Store.number;

@Service
class DeliveryGate {
    private final Store store;
    private final Mirror mirror;
    private final Writes writes;

    DeliveryGate(Store store, Mirror mirror, Writes writes) {
        this.store = store;
        this.mirror = mirror;
        this.writes = writes;
    }

    record Check(String code, boolean passed, String detail) {}

    record Result(List<Check> checks, String digest) {
        boolean passed() {
            return checks.stream().allMatch(Check::passed);
        }
    }

    Result check(Map<String, Object> feature, Map<String, Object> delivery, Path git) {
        String featureId = text(feature, "feature_id");
        String project = text(feature, "project_id");
        String revisionId = text(delivery, "revision_id");
        String id = text(delivery, "delivery_id");
        String candidate = text(delivery, "candidate_sha");
        var checks = new ArrayList<Check>();
        var proof = new ArrayList<Object>();
        proof.add(List.of(id, text(feature, "owner_member_id"), revisionId, candidate,
                text(delivery, "base_sha"), text(delivery, "target_branch")));

        var revision = store.one("""
                SELECT r.commit_sha, r.spec_path, r.plan_path, r.tasks_path
                FROM feature_spec_revision r JOIN approval a USING (revision_id)
                WHERE r.feature_id = ? AND r.revision_id = ? AND r.status = 'approved'
                    AND a.decision = 'approve' AND r.repository_id = ?
                """, featureId, revisionId, delivery.get("repository_id"));
        boolean current = revision != null && revisionId.equals(feature.get("current_spec_revision_id"))
                && delivery.get("repository_id").equals(feature.get("repository_id"));
        checks.add(new Check("baseline", current && sameSpec(git, candidate, revision),
                "候选须包含当前批准且内容一致的 Spec、Plan 和 Tasks"));
        var report = store.one("""
                SELECT report_id, status FROM spec_consistency_report WHERE feature_id = ? AND revision_id = ?
                ORDER BY analyzed_at DESC, report_id DESC LIMIT 1
                """, featureId, revisionId);
        checks.add(new Check("spec_analysis", report != null && "passed".equals(report.get("status")),
                "当前批准修订的最新一致性报告须通过"));
        proof.add(report);
        checks.add(new Check("git_candidate", mirror.contains(git, text(delivery, "base_sha"), candidate),
                "候选必须包含登记时的目标分支基点"));

        var tasks = store.list("""
                SELECT t.task_id, t.status, t.result_version, t.owner_confirmed_result_version, r.decision,
                    r.submitter_member_id, r.evidence_ids::text
                FROM task t LEFT JOIN task_result r USING (task_id, result_version)
                WHERE t.feature_id = ? AND (t.spec_revision_id = ? OR t.spec_revision_id IS NULL)
                    AND t.task_type = 'implementation'
                    AND t.status <> 'cancelled' ORDER BY t.task_id
                """, featureId, revisionId);
        boolean accepted = !tasks.isEmpty();
        for (var task : tasks) {
            accepted &= "completed".equals(task.get("status")) && "accept".equals(task.get("decision"))
                    && Objects.equals(task.get("result_version"), task.get("owner_confirmed_result_version"));
        }
        var commits = store.list("""
                SELECT t.task_id, e.evidence_id, e.commit_sha
                FROM task t JOIN task_result r USING(task_id, result_version)
                JOIN task_evidence e ON e.task_id = t.task_id AND jsonb_exists(r.evidence_ids, e.evidence_id)
                WHERE t.feature_id = ? AND t.spec_revision_id = ? AND t.task_type = 'implementation'
                    AND t.status <> 'cancelled' ORDER BY t.task_id, e.evidence_id
                """, featureId, revisionId);
        accepted &= tasks.size() == commits.stream().map(row -> row.get("task_id")).distinct().count()
                && commits.stream().allMatch(row -> mirror.contains(git, text(row, "commit_sha"), candidate));
        checks.add(new Check("task_results", accepted, "必交实施任务须验收、确认纳入且 Git 证据可从候选追溯"));
        proof.add(tasks);
        proof.add(commits);

        var handoffs = store.list("""
                SELECT h.handoff_id FROM handoff h JOIN task t USING(task_id)
                WHERE t.feature_id = ? AND t.status <> 'cancelled'
                    AND (t.spec_revision_id = ? OR t.spec_revision_id IS NULL)
                    AND h.status IN ('pending','accepted','in_progress','blocked') ORDER BY h.handoff_id
                """, featureId, revisionId);
        checks.add(new Check("handoffs", handoffs.isEmpty(), "当前规范无待处理交接"));

        var risks = store.list("""
                SELECT r.risk_id, r.bug_id, r.status, r.decided_by, r.decided_at
                FROM delivery_risk r WHERE r.delivery_id = ? ORDER BY r.risk_id
                """, id);
        var approvedRisks = risks.stream().filter(risk -> "approved".equals(risk.get("status"))
                && isApprover(project, text(risk, "decided_by"))).toList();
        checks.add(new Check("risks", approvedRisks.size() == risks.size(), "所有已登记交付风险须独立审批通过"));
        proof.add(risks);

        var bugs = store.list("""
                SELECT b.bug_id, b.status, b.version, i.commit_sha, i.retest_execution_id,
                    EXISTS (SELECT 1 FROM bug_evidence e JOIN agent_execution x ON x.execution_id = e.execution_id
                        WHERE e.iteration_id = i.iteration_id AND e.evidence_type = 'retest' AND e.passed
                            AND e.submitted_by_agent_id = b.tester_agent_id AND x.agent_id = b.tester_agent_id
                            AND x.status = 'succeeded' AND x.commit_sha = i.commit_sha
                            AND e.execution_id = i.retest_execution_id AND e.commit_sha = i.commit_sha) AS retested
                FROM bug b LEFT JOIN issue_iteration i ON i.bug_id = b.bug_id AND i.iteration_no = b.current_iteration
                WHERE b.feature_id = ? ORDER BY b.bug_id
                """, featureId);
        boolean bugsResolved = bugs.stream().allMatch(bug -> {
            if ("CLOSED".equals(bug.get("status"))) {
                return Boolean.TRUE.equals(bug.get("retested")) && mirror.contains(git, text(bug, "commit_sha"), candidate);
            }
            return approvedRisks.stream().anyMatch(risk -> bug.get("bug_id").equals(risk.get("bug_id")));
        });
        checks.add(new Check("bugs", bugsResolved, "Bug 须关闭且修复已纳入，或已取得此候选专用风险批准"));
        proof.add(bugs);

        var issues = store.list("""
                SELECT issue_id,status,resolution_execution_id FROM delivery_review_issue
                WHERE feature_id = ? ORDER BY issue_id
                """, featureId);
        checks.add(new Check("review_issues", issues.stream().noneMatch(issue -> "open".equals(issue.get("status"))),
                "Feature 的审查问题须经独立复审关闭"));
        proof.add(issues);

        String algorithmKey = ciKey(text(delivery, "repository_id"));
        var ciReport = store.one("""
                SELECT run_id,total,failures,signature FROM delivery_ci_report
                WHERE delivery_id = ? ORDER BY recorded_at DESC,run_id DESC LIMIT 1
                """, id);
        boolean ciPassed = ciReport != null && number(ciReport, "failures") == 0
                && CiReportSignature.valid(algorithmKey, text(delivery, "repository_id"), candidate,
                        text(ciReport, "run_id"), number(ciReport, "total"), 0, text(ciReport, "signature"));
        checks.add(new Check("ci_report", ciPassed, "候选须有可信 CI 运行签名及通过的测试报告"));
        proof.add(ciReport);

        var quality = store.list("""
                SELECT DISTINCT ON (q.kind) q.kind, q.quality_id, q.result, q.member_id, q.execution_id,
                    e.status AS execution_status, e.commit_sha, e.agent_id, e.session_id, q.worktree_id,
                    a.role AS agent_role, a.status AS agent_status, t.spec_revision_id, t.feature_id,
                    t.assigned_agent_id, w.head_commit, w.base_commit
                FROM delivery_quality q JOIN agent_execution e USING(execution_id)
                JOIN agent a ON a.agent_id = e.agent_id JOIN task t ON t.task_id = e.task_id
                JOIN worktree w ON w.worktree_id = q.worktree_id
                WHERE q.delivery_id = ? ORDER BY q.kind, q.created_at DESC, q.quality_id DESC
                """, id);
        var test = quality.stream().filter(row -> "test".equals(row.get("kind"))).findFirst().orElse(Map.of());
        var review = quality.stream().filter(row -> "review".equals(row.get("kind"))).findFirst().orElse(Map.of());
        boolean separate = !test.isEmpty() && !review.isEmpty()
                && List.of("member_id", "agent_id", "session_id", "worktree_id").stream()
                        .noneMatch(key -> Objects.equals(test.get(key), review.get(key)));
        for (String kind : List.of("test", "automation", "review")) {
            boolean passed = quality.stream().filter(row -> kind.equals(row.get("kind")))
                    .anyMatch(row -> qualifies(row, delivery, project));
            checks.add(new Check(kind, passed && (!"review".equals(kind) || separate),
                    switch (kind) {
                        case "test" -> "同一候选须有独立测试通过记录";
                        case "automation" -> "同一候选须有自动化测试通过记录";
                        default -> "同一候选须有与开发和测试独立的审查通过记录";
                    }));
        }
        proof.add(quality);
        return new Result(List.copyOf(checks), Writes.digest(writes.json(proof)));
    }

    String ciKey(String repositoryId) {
        return text(store.one("SELECT ci_public_key FROM repository WHERE repository_id = ? FOR SHARE", repositoryId),
                "ci_public_key");
    }

    boolean independent(Map<String, Object> execution, Map<String, Object> delivery) {
        return store.one("""
                SELECT 1 FROM task t
                LEFT JOIN agent_execution e ON e.task_id = t.task_id
                LEFT JOIN task_result r ON r.task_id = t.task_id AND r.result_version = t.result_version
                LEFT JOIN task_execution_lease l ON l.execution_id = e.execution_id
                LEFT JOIN agent a ON a.agent_id = e.agent_id
                WHERE t.feature_id = ? AND t.spec_revision_id = ? AND t.task_type IN ('implementation','bug_fix')
                    AND t.status <> 'cancelled'
                    AND (? IN (t.assignee_member_id, r.submitter_member_id, a.member_id)
                         OR ? IN (t.assigned_agent_id, e.agent_id)
                         OR e.session_id = ? OR l.worktree_id = ?) LIMIT 1
                """, delivery.get("feature_id"), delivery.get("revision_id"), execution.get("member_id"),
                execution.get("agent_id"), execution.get("session_id"), execution.get("worktree_id")) == null;
    }

    boolean isApprover(String project, String actor) {
        if (actor == null) {
            return false;
        }
        String role = store.role(project, actor);
        if ("project_owner".equals(role)) {
            return true;
        }
        return "approver".equals(role);
    }

    private boolean qualifies(Map<String, Object> row, Map<String, Object> delivery, String project) {
        String candidate = text(delivery, "candidate_sha");
        String memberId = text(row, "member_id");
        String role = store.role(project, memberId);
        String requiredRole = "review".equals(row.get("kind")) ? "reviewer" : "tester";
        return "passed".equals(row.get("result")) && "succeeded".equals(row.get("execution_status"))
                && requiredRole.equals(row.get("agent_role")) && !"disabled".equals(row.get("agent_status"))
                && role != null && !"viewer".equals(role) && candidate.equals(row.get("commit_sha"))
                && candidate.equals(row.get("base_commit")) && candidate.equals(row.get("head_commit"))
                && delivery.get("feature_id").equals(row.get("feature_id"))
                && delivery.get("revision_id").equals(row.get("spec_revision_id"))
                && row.get("agent_id").equals(row.get("assigned_agent_id")) && independent(row, delivery);
    }

    private boolean sameSpec(Path git, String candidate, Map<String, Object> revision) {
        String baseline = text(revision, "commit_sha");
        if (!mirror.contains(git, baseline, candidate)) {
            return false;
        }
        for (String field : List.of("spec_path", "plan_path", "tasks_path")) {
            String path = text(revision, field);
            try {
                if (!mirror.readFile(git, baseline, path, field).equals(mirror.readFile(git, candidate, path, field))) {
                    return false;
                }
            } catch (RuleViolation error) {
                if (error.status() >= 500) {
                    throw error;
                }
                return false;
            }
        }
        return true;
    }
}
