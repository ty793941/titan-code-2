package com.sunbox.governance.service;

import com.sunbox.governance.api.DeliveryController.Candidate;
import com.sunbox.governance.api.DeliveryController.CiReport;
import com.sunbox.governance.api.DeliveryController.ReviewIssue;
import com.sunbox.governance.api.DeliveryController.ResolveIssue;
import com.sunbox.governance.api.DeliveryController.Decision;
import com.sunbox.governance.api.DeliveryController.Quality;
import com.sunbox.governance.api.DeliveryController.Risk;
import com.sunbox.governance.api.DeliveryController.Transition;
import com.sunbox.governance.repository.Store;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.sunbox.governance.repository.Store.text;
import static com.sunbox.governance.service.FeatureService.checkVersion;
import static com.sunbox.governance.service.FeatureService.randomId;

@Service
public class DeliveryService {
    private final Store store;
    private final FeatureService features;
    private final Mirror mirror;
    private final DeliveryGate gate;
    private final TaskService tasks;
    private final Writes writes;

    private record Context(String actor, String project, String role, Map<String, Object> feature,
            Map<String, Object> candidate) {
        String id() { return text(candidate, "delivery_id"); }
        String featureId() { return text(feature, "feature_id"); }
        String status() { return text(candidate, "status"); }
        boolean owner() { return actor.equals(feature.get("owner_member_id")); }
    }

    public DeliveryService(Store store, FeatureService features, Mirror mirror, DeliveryGate gate,
            TaskService tasks, Writes writes) {
        this.store = store;
        this.features = features;
        this.mirror = mirror;
        this.gate = gate;
        this.tasks = tasks;
        this.writes = writes;
    }

    @Transactional
    public Map<String, Object> list(String actor, String featureId) {
        var feature = features.lockedFeature(actor, featureId);
        var repository = store.one("SELECT default_branch FROM repository WHERE repository_id = ?", feature.get("repository_id"));
        var result = new LinkedHashMap<String, Object>();
        result.put("repository_id", feature.get("repository_id"));
        result.put("revision_id", feature.get("current_spec_revision_id"));
        result.put("default_branch", repository.get("default_branch"));
        result.put("deliveries", store.list("""
                SELECT delivery_id, feature_id, revision_id, candidate_sha, base_sha, target_branch, status, version,
                    created_at, updated_at FROM delivery_candidate WHERE feature_id = ?
                ORDER BY created_at DESC, delivery_id DESC LIMIT 100
                """, featureId));
        result.put("allowed_actions", actor.equals(feature.get("owner_member_id")) && eligibleFeature(feature)
                && !"viewer".equals(store.role(text(feature, "project_id"), actor)) ? List.of("create") : List.of());
        return result;
    }

    @Transactional
    public Map<String, Object> detail(String actor, String id) {
        return view(context(actor, id));
    }

    public void requireOwner(String actor, String featureId) {
        var feature = features.owned(actor, featureId);
        if ("viewer".equals(store.role(text(feature, "project_id"), actor))) {
            throw denied();
        }
    }

    public void requireWriter(String actor, String id) {
        require(context(actor, id), "quality");
    }

    public void requireAction(String actor, String id, String action) {
        require(context(actor, id), action);
    }

    public Map<String, Object> create(String actor, String featureId, Candidate body) {
        requireOwner(actor, featureId);
        var feature = features.lockedFeature(actor, featureId);
        checkVersion(feature, body);
        if (!eligibleFeature(feature)) {
            throw conflict("delivery_feature_state", "Feature 尚未获得批准规范或已结束");
        }
        String revision = text(feature, "current_spec_revision_id");
        var baseline = store.one("""
                SELECT commit_sha FROM feature_spec_revision WHERE revision_id = ? AND status = 'approved'
                """, revision);
        if (baseline == null) {
            throw conflict("revision_not_approved", "交付需要当前批准的规范");
        }
        String repository = features.requireRepository(feature);
        String branch = text(store.one("SELECT default_branch FROM repository WHERE repository_id = ?", repository), "default_branch");
        var git = mirror.commit(repository, body.candidateSha());
        String base = mirror.branchTip(git, branch);
        if (base.equals(body.candidateSha()) || !mirror.contains(git, base, body.candidateSha())
                || !mirror.contains(git, text(baseline, "commit_sha"), body.candidateSha())) {
            throw new RuleViolation(422, "invalid_delivery_candidate", "候选须在目标分支基点之后并包含批准的规范提交");
        }
        String deliveryId = "DELIVERY-" + randomId();
        store.execute("""
                INSERT INTO delivery_candidate(delivery_id,feature_id,revision_id,repository_id,candidate_sha,base_sha,
                    target_branch,created_by,summary,test_plan,release_notes,rollback_plan)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, deliveryId, featureId, revision, repository, body.candidateSha(), base, branch, actor,
                body.summary().strip(), body.testPlan().strip(), body.releaseNotes().strip(), body.rollbackPlan().strip());
        var ctx = context(actor, deliveryId);
        featureState(ctx, "validating");
        audit(ctx, "delivery.created", Map.of("candidate_sha", body.candidateSha(), "base_sha", base));
        return view(context(actor, deliveryId));
    }

    public Map<String, Object> quality(String actor, String id, Quality body) {
        var ctx = writable(actor, id, "quality", body, "draft");
        var evidence = qualityExecution(ctx, body.kind(), body.executionId(), body.result());
        String path = body.reportPath().strip();
        if (!validReportPath(path)) {
            throw new RuleViolation(422, "invalid_quality_report_path", "报告位置须为规范的工作区相对路径", "report_path");
        }
        String qualityId = "QUALITY-" + randomId();
        if (store.update("""
                INSERT INTO delivery_quality(quality_id,delivery_id,kind,execution_id,worktree_id,member_id,result,report_path,summary)
                VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (delivery_id,execution_id) DO NOTHING
                """, qualityId, id, body.kind(), body.executionId(), evidence.get("worktree_id"), actor,
                body.result(), path, body.summary().strip()) == 0) {
            throw conflict("quality_execution_recorded", "本次执行已登记质量证据");
        }
        var task = store.one("SELECT status FROM task WHERE task_id = ? FOR UPDATE", evidence.get("task_id"));
        if (Set.of("accepted", "in_progress", "rework").contains(task.get("status"))) {
            tasks.completeAgentTask(actor, text(evidence, "task_id"));
        }
        updateCandidate(ctx, "draft", null, null);
        audit(ctx, "delivery.quality_recorded", Map.of("quality_id", qualityId, "kind", body.kind(),
                "execution_id", body.executionId(), "result", body.result()));
        return view(context(actor, id));
    }

    private Map<String, Object> qualityExecution(Context ctx, String kind, String executionId, String result) {
        String requiredRole = "review".equals(kind) ? "reviewer" : "tester";
        String taskType = "review".equals(kind) ? "review" : "testing";
        var evidence = store.one("""
                SELECT e.agent_id, e.session_id, t.task_id, t.assignee_member_id AS member_id, w.worktree_id
                FROM agent_execution e JOIN agent_session s ON s.session_id = e.session_id
                JOIN task t ON t.task_id = e.task_id
                JOIN agent a ON a.agent_id = e.agent_id AND a.agent_id = t.assigned_agent_id
                JOIN task_execution_lease l ON l.execution_id = e.execution_id AND l.status = 'completed'
                JOIN worktree w ON w.worktree_id = l.worktree_id AND w.task_id = t.task_id
                    AND w.agent_id = e.agent_id AND w.node_id = e.node_id
                WHERE e.execution_id = ? AND t.feature_id = ? AND t.spec_revision_id = ? AND t.task_type = ?
                    AND t.assignee_member_id = ? AND a.member_id = ? AND a.project_id = ?
                    AND a.role = ? AND a.status <> 'disabled' AND w.branch_name = 'HEAD'
                    AND s.external_session_id IS NOT NULL AND s.agent_id = e.agent_id
                    AND s.task_id = t.task_id AND s.node_id = e.node_id
                    AND e.finished_at IS NOT NULL AND e.runtime_provider_id = 'opencode'
                    AND e.status IN ('succeeded', 'failed') AND (? = 'failed' OR e.status = 'succeeded')
                    AND e.commit_sha = ? AND w.base_commit = e.commit_sha AND w.head_commit = e.commit_sha
                    AND EXISTS (SELECT 1 FROM handoff h WHERE h.task_id = t.task_id
                        AND h.recipient_agent_id = e.agent_id AND h.responded_at IS NOT NULL
                        AND h.status IN ('accepted','in_progress','completed'))
                """, executionId, ctx.featureId(), ctx.candidate().get("revision_id"), taskType,
                ctx.actor(), ctx.actor(), ctx.project(), requiredRole, result, ctx.candidate().get("candidate_sha"));
        if (evidence == null) {
            throw new RuleViolation(422, "quality_evidence_mismatch", "质量报告需要本人对应角色的同版独立已结束执行");
        }
        if (!gate.independent(evidence, ctx.candidate())) {
            throw denied();
        }
        return evidence;
    }

    public Map<String, Object> ciReport(String actor, String id, CiReport body) {
        var ctx = writable(actor, id, "ci_report", body, "draft");
        String repository = text(ctx.candidate(), "repository_id");
        if (!CiReportSignature.valid(gate.ciKey(repository), repository, text(ctx.candidate(), "candidate_sha"),
                body.runId(), body.total(), body.failures(), body.signature())) {
            throw new RuleViolation(422, "invalid_ci_signature", "CI 报告签名、仓库或候选提交无法验证");
        }
        if (store.update("""
                INSERT INTO delivery_ci_report(delivery_id,run_id,total,failures,signature,submitted_by)
                VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, id, body.runId(), body.total(), body.failures(), body.signature(), actor) == 0) {
            throw conflict("ci_run_already_recorded", "该 CI 运行已登记");
        }
        updateCandidate(ctx, "draft", null, null);
        audit(ctx, "delivery.ci_report_recorded", Map.of("run_id", body.runId(), "failures", body.failures()));
        return view(context(actor, id));
    }

    public Map<String, Object> reviewIssue(String actor, String id, ReviewIssue body) {
        var ctx = writable(actor, id, "review_issue", body, "draft");
        qualityExecution(ctx, "review", body.executionId(), "passed");
        String issueId = "REVIEW-" + randomId();
        store.execute("""
                INSERT INTO delivery_review_issue(issue_id,feature_id,delivery_id,execution_id,reviewer_member_id,
                    title,detail,severity) VALUES (?,?,?,?,?,?,?,?)
                """, issueId, ctx.featureId(), id, body.executionId(), actor, body.title().strip(),
                body.detail().strip(), body.severity());
        updateCandidate(ctx, "draft", null, null);
        audit(ctx, "delivery.review_issue_opened", Map.of("issue_id", issueId, "execution_id", body.executionId()));
        return view(context(actor, id));
    }

    public Map<String, Object> resolveIssue(String actor, String id, String issueId, ResolveIssue body) {
        var ctx = writable(actor, id, "review_issue", body, "draft");
        qualityExecution(ctx, "review", body.executionId(), "passed");
        if (store.update("""
                UPDATE delivery_review_issue i SET status = 'resolved', resolution = ?, resolution_execution_id = ?,
                    resolved_at = now()
                WHERE i.feature_id = ? AND i.issue_id = ? AND i.status = 'open' AND i.reviewer_member_id = ?
                    AND EXISTS (SELECT 1 FROM agent_execution first, agent_execution latest
                        WHERE first.execution_id = i.execution_id AND latest.execution_id = ?
                            AND latest.started_at > i.created_at AND latest.execution_id <> first.execution_id)
                """, body.resolution().strip(), body.executionId(), ctx.featureId(), issueId, actor, body.executionId()) == 0) {
            throw conflict("review_resolution_requires_retest", "原审查成员须提供问题登记后的独立复审执行");
        }
        updateCandidate(ctx, "draft", null, null);
        audit(ctx, "delivery.review_issue_resolved", Map.of("issue_id", issueId, "execution_id", body.executionId()));
        return view(context(actor, id));
    }

    public Map<String, Object> risk(String actor, String id, Risk body) {
        var ctx = writable(actor, id, "risk", body, "draft");
        if (body.bugId() != null && store.one("""
                SELECT 1 FROM bug WHERE bug_id = ? AND feature_id = ? AND status NOT IN ('CLOSED','WONT_FIX')
                """, body.bugId(), ctx.featureId()) == null) {
            throw new RuleViolation(422, "invalid_risk_bug", "风险只能关联本 Feature 未决 Bug");
        }
        String riskId = "RISK-" + randomId();
        if (store.update("""
                INSERT INTO delivery_risk(risk_id,delivery_id,bug_id,title,description,mitigation,created_by)
                VALUES (?,?,?,?,?,?,?) ON CONFLICT (delivery_id,bug_id) WHERE bug_id IS NOT NULL DO NOTHING
                """, riskId, id, body.bugId(), body.title().strip(), body.description().strip(),
                body.mitigation().strip(), actor) == 0) {
            throw conflict("bug_risk_exists", "该候选已登记此 Bug 的风险");
        }
        updateCandidate(ctx, "draft", null, null);
        audit(ctx, "delivery.risk_registered", Map.of("risk_id", riskId));
        return view(context(actor, id));
    }

    public Map<String, Object> decideRisk(String actor, String id, String riskId, Decision body) {
        var ctx = writable(actor, id, "approve", body, "draft");
        String status = "approve".equals(body.decision()) ? "approved" : "rejected";
        if (store.update("""
                UPDATE delivery_risk SET status = ?, reason = ?, decided_by = ?, decided_at = now()
                WHERE delivery_id = ? AND risk_id = ? AND status = 'pending' AND created_by <> ?
                """, status, body.reason().strip(), actor, id, riskId, actor) == 0) {
            throw conflict("risk_not_pending", "风险不存在或已经决定");
        }
        updateCandidate(ctx, "draft", null, null);
        audit(ctx, "delivery.risk_" + status, Map.of("risk_id", riskId, "reason", body.reason().strip()));
        return view(context(actor, id));
    }

    public Map<String, Object> transition(String actor, String id, String action, Transition body) {
        String expected = switch (action) {
            case "submit" -> "draft";
            case "approve", "reject" -> "submitted";
            case "integrate" -> "approved";
            default -> throw denied();
        };
        var ctx = writable(actor, id, action, body, expected);
        String reason = body.reason() == null ? "" : body.reason().strip();
        if ("reject".equals(action)) {
            if (reason.isEmpty()) {
                throw new RuleViolation(422, "reason_required", "退回须填写理由", "reason");
            }
            updateCandidate(ctx, "rejected", text(ctx.candidate(), "qualification_digest"), null);
            featureState(ctx, "validating");
            audit(ctx, "delivery.rejected", Map.of("reason", reason));
            return view(context(actor, id));
        }
        String repository = features.requireRepository(ctx.feature());
        String candidate = text(ctx.candidate(), "candidate_sha");
        var git = mirror.commit(repository, candidate);
        var result = gate.check(ctx.feature(), ctx.candidate(), git);
        if (!result.passed()) {
            String failed = String.join("、", result.checks().stream().filter(check -> !check.passed())
                    .map(DeliveryGate.Check::detail).toList());
            throw conflict("delivery_gate_blocked", failed);
        }
        if (!"submit".equals(action) && !result.digest().equals(ctx.candidate().get("qualification_digest"))) {
            throw conflict("delivery_evidence_changed", "送审后的证据已变化，请重新登记候选并送审");
        }
        String branch = text(ctx.candidate(), "target_branch");
        String configured = text(store.one("SELECT default_branch FROM repository WHERE repository_id = ?", repository), "default_branch");
        String expectedTip = "integrate".equals(action) ? candidate : text(ctx.candidate(), "base_sha");
        if (!branch.equals(configured) || !expectedTip.equals(mirror.branchTip(git, branch))) {
            throw conflict("delivery_branch_changed", "交付目标分支尚未到达本步骤要求的提交");
        }
        String next = switch (action) {
            case "submit" -> "submitted";
            case "approve" -> "approved";
            default -> "integrated";
        };
        String approver = "approve".equals(action) ? actor : text(ctx.candidate(), "approved_by");
        if ("integrate".equals(action) && (!gate.isApprover(ctx.project(), approver)
                || approver.equals(ctx.feature().get("owner_member_id")))) {
            throw conflict("delivery_approval_expired", "交付审批资格已失效");
        }
        updateCandidate(ctx, next, result.digest(), approver);
        String featureStatus = "integrated".equals(next) ? "delivered" : "ready_for_delivery";
        if (!featureStatus.equals(ctx.feature().get("status"))) {
            featureState(ctx, featureStatus);
        }
        audit(ctx, "delivery." + next, Map.of("candidate_sha", candidate, "target_branch", branch,
                "qualification_digest", result.digest(), "reason", reason));
        return view(context(actor, id));
    }

    private Context context(String actor, String id) {
        var ref = store.one("SELECT feature_id FROM delivery_candidate WHERE delivery_id = ?", id);
        if (ref == null) {
            throw new RuleViolation(404, "delivery_not_found", "未找到可访问的交付候选");
        }
        var feature = features.lockedFeature(actor, text(ref, "feature_id"));
        String project = text(feature, "project_id");
        var candidate = store.one("SELECT * FROM delivery_candidate WHERE delivery_id = ? FOR UPDATE", id);
        return new Context(actor, project, store.role(project, actor), feature, candidate);
    }

    private Context writable(String actor, String id, String action,
            com.sunbox.governance.api.Requests.Versioned body, String state) {
        var ctx = context(actor, id);
        require(ctx, action);
        checkVersion(ctx.candidate(), body);
        if (!current(ctx) || !eligibleFeature(ctx.feature()) || !state.equals(ctx.status())) {
            throw conflict("delivery_state_conflict", "交付状态、当前候选或批准基线已变化");
        }
        return ctx;
    }

    private boolean current(Context ctx) {
        var latest = store.one("""
                SELECT delivery_id FROM delivery_candidate WHERE feature_id = ? ORDER BY created_at DESC, delivery_id DESC LIMIT 1
                """, ctx.featureId());
        return ctx.id().equals(latest.get("delivery_id"))
                && ctx.candidate().get("revision_id").equals(ctx.feature().get("current_spec_revision_id"));
    }

    private boolean eligibleFeature(Map<String, Object> feature) {
        return feature.get("current_spec_revision_id") != null
                && Set.of("implementing", "validating", "ready_for_delivery").contains(feature.get("status"));
    }

    private void require(Context ctx, String action) {
        boolean allowed = !"viewer".equals(ctx.role()) && switch (action) {
            case "risk", "submit" -> ctx.owner();
            case "approve", "reject" -> !ctx.owner() && !ctx.actor().equals(ctx.candidate().get("created_by"))
                    && gate.isApprover(ctx.project(), ctx.actor()) && gate.independent(
                            Map.of("member_id", ctx.actor()), ctx.candidate());
            case "integrate" -> Set.of("project_owner", "admin").contains(ctx.role());
            case "quality" -> true;
            case "ci_report" -> ctx.owner() || Set.of("project_owner", "admin").contains(ctx.role());
            case "review_issue" -> store.one("""
                    SELECT 1 FROM agent WHERE project_id = ? AND member_id = ?
                        AND role = 'reviewer' AND status <> 'disabled'
                    """, ctx.project(), ctx.actor()) != null;
            default -> false;
        };
        if (!allowed) {
            throw denied();
        }
    }

    private Map<String, Object> view(Context ctx) {
        var delivery = new LinkedHashMap<>(ctx.candidate());
        var git = mirror.commit(text(delivery, "repository_id"), text(delivery, "candidate_sha"));
        delivery.put("commit", mirror.describe(git, text(delivery, "candidate_sha")));
        delivery.put("checks", gate.check(ctx.feature(), delivery, git).checks());
        boolean active = current(ctx) && eligibleFeature(ctx.feature());
        var actions = new ArrayList<String>();
        if (active) {
            for (String action : switch (ctx.status()) {
                case "draft" -> List.of("quality", "risk", "submit", "ci_report", "review_issue");
                case "submitted" -> List.of("approve", "reject");
                case "approved" -> List.of("integrate");
                default -> List.<String>of();
            }) {
                if (allows(ctx, action)) {
                    actions.add(action);
                }
            }
        }
        delivery.put("allowed_actions", actions);
        delivery.put("quality", store.list("""
                SELECT q.*, e.agent_id, e.session_id, e.task_id, e.commit_sha AS candidate_sha
                FROM delivery_quality q JOIN agent_execution e USING(execution_id) WHERE q.delivery_id = ?
                ORDER BY q.created_at DESC, q.quality_id DESC
                """, ctx.id()));
        var risks = store.list("SELECT * FROM delivery_risk WHERE delivery_id = ? ORDER BY created_at, risk_id", ctx.id());
        for (var risk : risks) {
            boolean decision = active && "draft".equals(ctx.status()) && "pending".equals(risk.get("status"))
                    && allows(ctx, "approve");
            risk.put("allowed_actions", decision ? List.of("approve", "reject") : List.of());
        }
        delivery.put("risks", risks);
        delivery.put("ci_reports", store.list("""
                SELECT run_id,total,failures,submitted_by,recorded_at FROM delivery_ci_report WHERE delivery_id = ?
                ORDER BY recorded_at DESC,run_id DESC
                """, ctx.id()));
        var reviewIssues = store.list("""
                SELECT * FROM delivery_review_issue WHERE feature_id = ? ORDER BY created_at DESC,issue_id
                """, ctx.featureId());
        for (var issue : reviewIssues) {
            boolean canResolve = actions.contains("review_issue") && "open".equals(issue.get("status"))
                    && ctx.actor().equals(issue.get("reviewer_member_id"));
            issue.put("allowed_actions", canResolve ? List.of("resolve") : List.of());
        }
        delivery.put("review_issues", reviewIssues);
        delivery.put("history", store.list("""
                SELECT event_id, actor_member_id, event_type, occurred_at, data::text
                FROM delivery_audit_event WHERE delivery_id = ? ORDER BY event_id DESC LIMIT 100
                """, ctx.id()));
        delivery.remove("qualification_digest");
        return delivery;
    }

    private boolean allows(Context ctx, String action) {
        try {
            require(ctx, action);
            return true;
        } catch (RuleViolation denied) {
            return false;
        }
    }

    private boolean validReportPath(String path) {
        return !path.isEmpty() && !path.startsWith("/") && !path.contains("\\") && !path.contains(":")
                && !path.chars().anyMatch(Character::isISOControl)
                && java.util.Arrays.stream(path.split("/", -1)).noneMatch(Set.of("", ".", "..")::contains);
    }

    private void updateCandidate(Context ctx, String status, String digest, String approver) {
        store.execute("""
                UPDATE delivery_candidate SET status = ?, qualification_digest = ?, approved_by = ?,
                    updated_at = now(), version = version + 1 WHERE delivery_id = ?
                """, status, digest, approver, ctx.id());
    }

    private void featureState(Context ctx, String status) {
        var feature = store.one("""
                UPDATE feature SET status = ?, version = version + 1, updated_at = now()
                WHERE feature_id = ? RETURNING version
                """, status, ctx.featureId());
        store.execute("""
                INSERT INTO feature_audit_event(feature_id,feature_version,actor_member_id,event_type,data)
                VALUES (?,?,?,'feature.delivery_state',CAST(? AS jsonb))
                """, ctx.featureId(), feature.get("version"), ctx.actor(),
                writes.json(Map.of("delivery_id", ctx.id(), "status", status)));
    }

    private void audit(Context ctx, String event, Map<String, Object> data) {
        store.execute("""
                INSERT INTO delivery_audit_event(delivery_id,actor_member_id,event_type,data) VALUES (?,?,?,CAST(? AS jsonb))
                """, ctx.id(), ctx.actor(), event, writes.json(data));
    }

    private RuleViolation denied() {
        return new RuleViolation(403, "delivery_role_required", "当前成员无权执行该交付操作");
    }

    private RuleViolation conflict(String code, String message) {
        return new RuleViolation(409, code, message);
    }
}
