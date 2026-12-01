package com.sunbox.governance.service;

import com.sunbox.governance.api.Requests;
import com.sunbox.governance.api.NodeExecutionController.BugResult;
import com.sunbox.governance.repository.Store;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

import static com.sunbox.governance.repository.Store.number;
import static com.sunbox.governance.repository.Store.text;
import static com.sunbox.governance.service.CollaborationService.found;
import static com.sunbox.governance.service.FeatureService.checkVersion;
import static com.sunbox.governance.service.FeatureService.randomId;

@Service
public class BugService {
    private final Store store;
    private final FeatureService features;
    private final CollaborationService collaboration;
    private final TaskService tasks;
    private final Mirror mirror;

    public BugService(Store store, FeatureService features, CollaborationService collaboration,
            TaskService tasks, Mirror mirror) {
        this.store = store;
        this.features = features;
        this.collaboration = collaboration;
        this.tasks = tasks;
        this.mirror = mirror;
    }

    public void authorizeCreate(String actor, String featureId, String testerId) {
        var feature = features.lockedFeature(actor, featureId);
        requireRole(actor, testerId, text(feature, "project_id"), "tester");
    }

    public Map<String, Object> create(String actor, String featureId, Requests.CreateBug body) {
        return create(actor, featureId, body, null, null);
    }

    private Map<String, Object> create(String actor, String featureId, Requests.CreateBug body,
            String taskId, String executionId) {
        var feature = features.lockedFeature(actor, featureId);
        String project = text(feature, "project_id");
        requireRole(actor, body.testerAgentId(), project, "tester");
        mirror.commit(features.requireRepository(feature), body.testedCommitSha());

        String bugId = "BUG-" + randomId();
        var developer = store.one("""
                SELECT a.agent_id, a.member_id FROM agent a
                JOIN project_member pm ON pm.project_id = a.project_id AND pm.member_id = a.member_id
                JOIN member m ON m.member_id = a.member_id
                JOIN execution_node n ON n.node_id = a.node_id AND n.project_id = a.project_id
                    AND n.member_id = a.member_id
                JOIN agent_node_authorization an ON an.agent_id = a.agent_id AND an.node_id = n.node_id
                WHERE a.project_id = ? AND a.role = 'developer' AND a.status = 'available' AND a.member_id <> ?
                    AND pm.active AND pm.role <> 'viewer' AND m.active AND n.status = 'online'
                    AND n.last_heartbeat_at > now() - interval '2 minutes'
                ORDER BY a.agent_id LIMIT 1
                """, project, actor);
        String developerId = developer == null ? null : text(developer, "agent_id");
        var bug = store.one("""
                INSERT INTO bug(bug_id, feature_id, title, description, reproduction_steps, expected_result, actual_result,
                    environment, tested_commit_sha, reporter_member_id, tester_agent_id, developer_agent_id, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *
                """, bugId, featureId, body.title().strip(), body.description(), body.reproductionSteps(),
                body.expectedResult(), body.actualResult(), body.environment(), body.testedCommitSha(),
                actor, body.testerAgentId(), developerId, developerId == null ? "OPEN" : "ASSIGNED");
        var iteration = dispatchFix(actor, feature, bug, developer, 1);
        for (String content : body.evidence()) {
            evidence(bugId, text(iteration, "iteration_id"), "reproduction", actor, body.testerAgentId(),
                    executionId, body.testedCommitSha(), content, null);
        }
        audit(project, actor, bugId, taskId, executionId, "bug.created");
        return bug;
    }

    public void authorizeFix(String actor, String bugId, String iterationId) {
        var bug = readableBug(actor, bugId, false);
        var iteration = iteration(bugId, iterationId);
        String developer = text(iteration, "developer_agent_id");
        if (developer == null) {
            throw new RuleViolation(409, "developer_unassigned", "当前修复轮次等待开发 Agent");
        }
        requireRole(actor, developer, text(bug, "project_id"), "developer");
    }

    public Map<String, Object> submitFix(String actor, String bugId, String iterationId, Requests.SubmitFix body) {
        var bug = readableBug(actor, bugId, true);
        var iteration = currentIteration(bug, iterationId, "ASSIGNED");
        authorizeFix(actor, bugId, iterationId);
        checkVersion(bug, body);
        String fixTaskId = text(iteration, "fix_task_id");
        String developerId = text(iteration, "developer_agent_id");
        requireExecution(body.executionId(), fixTaskId, developerId, body.commitSha(), false);
        var feature = features.lockedFeature(actor, text(bug, "feature_id"));
        String repository = features.requireRepository(feature);
        mirror.commit(repository, body.commitSha());

        String testerId = text(bug, "tester_agent_id");
        var tester = store.one("SELECT agent_id, member_id FROM agent WHERE agent_id = ?", testerId);
        var retestTask = tasks.createAgentTask(actor, feature, "复测 · " + bugId, "testing",
                "复测已核验的提交 " + body.commitSha(), testerId, text(tester, "member_id"));
        String retestTaskId = text(retestTask, "task_id");
        store.execute("""
                UPDATE issue_iteration SET status = 'READY_FOR_RETEST', root_cause = ?, fix_summary = ?,
                    commit_sha = ?, developer_test_result = ?, retest_task_id = ?, fix_execution_id = ?,
                    updated_at = now() WHERE iteration_id = ?
                """, body.rootCause(), body.fixSummary(), body.commitSha(), body.developerTestResult(),
                retestTaskId, body.executionId(), iterationId);
        tasks.completeAgentTask(actor, fixTaskId);
        bugState(bugId, "READY_FOR_RETEST", number(bug, "current_iteration"));
        evidence(bugId, iterationId, "commit", actor, developerId, body.executionId(), body.commitSha(),
                body.fixSummary(), true);
        evidence(bugId, iterationId, "developer_test", actor, developerId, body.executionId(), body.commitSha(),
                body.developerTestResult(), null);
        audit(text(bug, "project_id"), actor, bugId, fixTaskId, body.executionId(), "bug.fix_submitted");
        audit(text(bug, "project_id"), actor, bugId, retestTaskId, null, "bug.retest_assigned");
        return iteration(bugId, iterationId);
    }

    public void authorizeRetest(String actor, String bugId, String iterationId) {
        var bug = readableBug(actor, bugId, false);
        iteration(bugId, iterationId);
        requireRole(actor, text(bug, "tester_agent_id"), text(bug, "project_id"), "tester");
    }

    public Map<String, Object> submitRetest(String actor, String bugId, String iterationId,
            Requests.SubmitRetest body) {
        var bug = readableBug(actor, bugId, true);
        authorizeRetest(actor, bugId, iterationId);
        checkVersion(bug, body);
        var iteration = currentIteration(bug, iterationId, "READY_FOR_RETEST");
        if (!body.commitSha().equals(iteration.get("commit_sha"))) {
            throw new RuleViolation(422, "retest_commit_mismatch", "复测须绑定当前轮修复提交", "commit_sha");
        }
        if (!body.passed() && (body.rejectionReason() == null || body.rejectionReason().isBlank())) {
            throw new RuleViolation(422, "rejection_reason_required", "复测失败须填写打回原因", "rejection_reason");
        }
        String testerId = text(bug, "tester_agent_id");
        String taskId = text(iteration, "retest_task_id");
        requireExecution(body.executionId(), taskId, testerId, body.commitSha(), true);
        store.execute("""
                UPDATE issue_iteration SET status = ?, retest_result = ?, rejection_reason = ?,
                    retest_execution_id = ?, updated_at = now() WHERE iteration_id = ?
                """, body.passed() ? "PASSED" : "FAILED", body.retestResult(), body.rejectionReason(),
                body.executionId(), iterationId);
        tasks.completeAgentTask(actor, taskId);
        evidence(bugId, iterationId, "retest", actor, testerId, body.executionId(), body.commitSha(),
                body.retestResult(), body.passed());
        audit(text(bug, "project_id"), actor, bugId, taskId, body.executionId(),
                body.passed() ? "bug.retest_passed" : "bug.retest_failed");
        int currentRound = number(bug, "current_iteration");
        if (body.passed()) {
            return bugState(bugId, "VERIFYING", currentRound);
        }

        var feature = features.lockedFeature(actor, text(bug, "feature_id"));
        var developer = store.one("""
                SELECT a.agent_id, a.member_id FROM agent a JOIN project_member pm
                    ON pm.project_id = a.project_id AND pm.member_id = a.member_id
                JOIN member m ON m.member_id = a.member_id
                WHERE a.agent_id = ? AND a.status <> 'disabled' AND pm.active AND pm.role <> 'viewer' AND m.active
                """, iteration.get("developer_agent_id"));
        dispatchFix(actor, feature, bug, developer, currentRound + 1);
        return bugState(bugId, "REOPENED", currentRound + 1);
    }

    public void authorizeClose(String actor, String bugId) {
        var bug = readableBug(actor, bugId, false);
        requireRole(actor, text(bug, "tester_agent_id"), text(bug, "project_id"), "tester");
    }

    public Map<String, Object> close(String actor, String bugId, Requests.Version body) {
        return close(actor, bugId, body, null, null);
    }

    private Map<String, Object> close(String actor, String bugId, Requests.Version body, String taskId,
            String executionId) {
        var bug = readableBug(actor, bugId, true);
        authorizeClose(actor, bugId);
        checkVersion(bug, body);
        if (!"VERIFYING".equals(bug.get("status"))) {
            throw new RuleViolation(409, "bug_not_ready_to_close", "Bug 当前轮尚未通过原测试 Agent 复测");
        }
        var proof = store.one("""
                SELECT i.iteration_id, i.commit_sha
                FROM issue_iteration i
                JOIN bug_evidence e ON e.iteration_id = i.iteration_id AND e.evidence_type = 'retest'
                    AND e.passed AND e.submitted_by_agent_id = i.tester_agent_id
                    AND e.execution_id = i.retest_execution_id AND e.commit_sha = i.commit_sha
                JOIN bug_evidence c ON c.iteration_id = i.iteration_id AND c.evidence_type = 'commit'
                    AND c.passed AND c.execution_id = i.fix_execution_id AND c.commit_sha = i.commit_sha
                WHERE i.bug_id = ? AND i.iteration_no = ? AND i.status = 'PASSED' AND i.tester_agent_id = ?
                """, bugId, bug.get("current_iteration"), bug.get("tester_agent_id"));
        if (proof == null) {
            throw new RuleViolation(409, "retest_evidence_required", "需要当前轮的真实提交和通过复测证据");
        }
        var feature = features.lockedFeature(actor, text(bug, "feature_id"));
        mirror.commit(features.requireRepository(feature), text(proof, "commit_sha"));
        store.execute("UPDATE issue_iteration SET status = 'CLOSED', updated_at = now() WHERE iteration_id = ?",
                proof.get("iteration_id"));
        audit(text(bug, "project_id"), actor, bugId, taskId, executionId, "bug.closed");
        return bugState(bugId, "CLOSED", number(bug, "current_iteration"));
    }

    Map<String, Object> lockAgentIteration(String taskId) {
        return store.one("""
                SELECT b.bug_id, b.version, b.feature_id, b.expected_result, i.iteration_id,
                    i.fix_task_id, i.retest_task_id, i.developer_agent_id, i.tester_agent_id,
                    COALESCE(previous.commit_sha, b.tested_commit_sha) AS fix_base_commit
                FROM issue_iteration i JOIN bug b ON b.bug_id = i.bug_id
                LEFT JOIN issue_iteration previous ON previous.bug_id = b.bug_id
                    AND previous.iteration_no = i.iteration_no - 1
                WHERE i.fix_task_id = ? OR i.retest_task_id = ?
                FOR UPDATE OF b
                """, taskId, taskId);
    }

    String applyAgentResult(String actor, Map<String, Object> task, Map<String, Object> execution,
            Map<String, Object> iteration, BugResult result, String baseCommit) {
        String taskId = text(task, "task_id");
        String executionId = text(execution, "execution_id");
        String agentId = text(execution, "agent_id");
        String commit = text(execution, "commit_sha");
        String featureId = text(task, "feature_id");
        if ("report".equals(result.action())) {
            if (!"testing".equals(task.get("task_type")) || iteration != null) {
                throw invalidAgentTask();
            }
            var report = result.report();
            if (report.actualResult().strip().equals(report.expectedResult().strip())) {
                throw new RuleViolation(422, "bug_result_matches_expectation", "建单需要预期与实际结果不同");
            }
            var bug = create(actor, featureId, new Requests.CreateBug(report.title(), report.reproductionSteps(),
                    null, report.expectedResult().strip(), report.actualResult().strip(), null, commit, agentId,
                    List.of(report.evidence())), taskId, executionId);
            tasks.completeAgentTask(actor, taskId);
            return text(bug, "bug_id");
        }
        if (iteration == null || !featureId.equals(iteration.get("feature_id"))) {
            throw invalidAgentTask();
        }
        String bugId = text(iteration, "bug_id");
        String iterationId = text(iteration, "iteration_id");
        int version = number(iteration, "version");
        if ("fix".equals(result.action())) {
            if (!"bug_fix".equals(task.get("task_type")) || !taskId.equals(iteration.get("fix_task_id"))
                    || !agentId.equals(iteration.get("developer_agent_id"))) {
                throw invalidAgentTask();
            }
            if (!baseCommit.equals(iteration.get("fix_base_commit"))) {
                throw new RuleViolation(422, "wrong_fix_base", "修复基准须绑定建单提交或上轮修复提交", "commit_sha");
            }
            var feature = features.lockedFeature(actor, featureId);
            mirror.requirePublishedChange(features.requireRepository(feature), baseCommit, commit, executionId);
            var fix = result.fix();
            submitFix(actor, bugId, iterationId, new Requests.SubmitFix(version, executionId, commit,
                    fix.rootCause(), fix.fixSummary(), fix.developerTestResult()));
        } else {
            if (!"testing".equals(task.get("task_type")) || !taskId.equals(iteration.get("retest_task_id"))
                    || !agentId.equals(iteration.get("tester_agent_id"))) {
                throw invalidAgentTask();
            }
            String expected = text(iteration, "expected_result");
            if (expected == null || expected.isBlank()) {
                throw new RuleViolation(409, "bug_expectation_required", "自动复测需要建单时登记预期结果");
            }
            String actual = result.retest().actualResult().strip();
            boolean passed = expected.strip().equals(actual);
            String comparison = "预期：" + expected.strip() + "\n实际：" + actual;
            var bug = submitRetest(actor, bugId, iterationId, new Requests.SubmitRetest(version, executionId,
                    passed, commit, comparison, passed ? null : "实际结果与建单预期不一致"));
            if (passed && result.retest().closeRequested()) {
                close(actor, bugId, new Requests.Version(number(bug, "version")), taskId, executionId);
            }
        }
        return bugId;
    }

    private RuleViolation invalidAgentTask() {
        return new RuleViolation(403, "bug_action_not_allowed", "当前任务和 Agent 无权提交该 Bug 动作");
    }

    public Map<String, Object> detail(String actor, String bugId) {
        var bug = new LinkedHashMap<>(readableBug(actor, bugId, false));
        bug.put("iterations", iterations(actor, bugId));
        bug.put("evidence", store.list("SELECT * FROM bug_evidence WHERE bug_id = ? ORDER BY created_at, evidence_id", bugId));
        bug.put("allowed_actions", actor.equals(bug.get("reporter_member_id")) && "VERIFYING".equals(bug.get("status"))
                && store.one("""
                        SELECT 1 FROM agent a JOIN project_member p ON p.project_id = a.project_id AND p.member_id = a.member_id
                        WHERE a.agent_id = ? AND a.member_id = ? AND a.role = 'tester'
                            AND a.status <> 'disabled' AND p.active AND p.role <> 'viewer'
                        """, bug.get("tester_agent_id"), actor) != null ? List.of("close") : List.of());
        return bug;
    }

    public List<Map<String, Object>> iterations(String actor, String bugId) {
        readableBug(actor, bugId, false);
        return store.list("""
                SELECT i.*, h.handoff_id AS fix_handoff_id, h.responded_at AS developer_accepted_at,
                    r.handoff_id AS retest_handoff_id
                FROM issue_iteration i
                LEFT JOIN LATERAL (SELECT handoff_id, responded_at FROM handoff
                    WHERE task_id = i.fix_task_id ORDER BY created_at DESC, handoff_id DESC LIMIT 1) h ON true
                LEFT JOIN LATERAL (SELECT handoff_id FROM handoff
                    WHERE task_id = i.retest_task_id ORDER BY created_at DESC, handoff_id DESC LIMIT 1) r ON true
                WHERE i.bug_id = ? ORDER BY i.iteration_no
                """, bugId);
    }

    private Map<String, Object> dispatchFix(String actor, Map<String, Object> feature, Map<String, Object> bug,
            Map<String, Object> developer, int round) {
        String taskId = null;
        String developerId = developer == null ? null : text(developer, "agent_id");
        String bugId = text(bug, "bug_id");
        if (developer != null) {
            var task = tasks.createAgentTask(actor, feature, "修复 · " + bugId, "bug_fix",
                    "解决复现问题并提供 Git 提交和开发测试结果", developerId, text(developer, "member_id"));
            taskId = text(task, "task_id");
            audit(text(feature, "project_id"), actor, bugId, taskId, null, "bug.fix_assigned");
        }
        return store.one("""
                INSERT INTO issue_iteration(iteration_id, bug_id, iteration_no, developer_agent_id, tester_agent_id,
                    fix_task_id, status) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING *
                """, "ITER-" + randomId(), bugId, round, developerId, bug.get("tester_agent_id"),
                taskId, taskId == null ? "OPEN" : "ASSIGNED");
    }

    private void requireRole(String actor, String agentId, String projectId, String role) {
        var agent = collaboration.ownedAgent(actor, agentId);
        if (!role.equals(agent.get("role")) || !projectId.equals(agent.get("project_id"))) {
            throw new RuleViolation(403, "agent_role_required", "需要当前项目中具备相应角色的 Agent");
        }
    }

    private void requireExecution(String executionId, String taskId, String agentId, String sha, boolean retest) {
        if (store.one("""
                SELECT 1 FROM agent_execution e
                JOIN task t ON t.task_id = e.task_id AND t.assigned_agent_id = e.agent_id
                JOIN handoff h ON h.task_id = t.task_id AND h.recipient_agent_id = e.agent_id
                JOIN worktree w ON w.task_id = t.task_id AND w.agent_id = e.agent_id AND w.node_id = e.node_id
                WHERE e.execution_id = ? AND t.task_id = ? AND e.agent_id = ? AND e.status = 'succeeded'
                    AND e.commit_sha = ? AND h.status IN ('accepted','in_progress') AND h.responded_at IS NOT NULL
                    AND (NOT ? OR w.base_commit = ?) AND (w.head_commit = ? OR w.head_commit IS NULL)
                """, executionId, taskId, agentId, sha, retest, sha, sha) == null) {
            throw new RuleViolation(409, "execution_evidence_required", "需要已接收任务的独立 Worktree 和成功执行记录");
        }
    }

    private Map<String, Object> currentIteration(Map<String, Object> bug, String iterationId, String status) {
        var iteration = iteration(text(bug, "bug_id"), iterationId);
        if (number(bug, "current_iteration") != number(iteration, "iteration_no")
                || !status.equals(iteration.get("status"))) {
            throw new RuleViolation(409, "invalid_iteration_state", "当前 Bug 阶段不允许提交此轮结果");
        }
        return iteration;
    }

    private Map<String, Object> iteration(String bugId, String iterationId) {
        return found(store.one("SELECT * FROM issue_iteration WHERE bug_id = ? AND iteration_id = ?", bugId, iterationId),
                "iteration_not_found", "未找到 Bug 修复轮次");
    }

    private Map<String, Object> readableBug(String actor, String bugId, boolean lock) {
        return found(store.one("""
                SELECT b.*, f.project_id FROM bug b JOIN feature f USING (feature_id)
                JOIN project_member p ON p.project_id = f.project_id
                WHERE b.bug_id = ? AND p.member_id = ? AND p.active
                """ + (lock ? " FOR UPDATE OF b" : ""), bugId, actor), "bug_not_found", "未找到可访问的 Bug");
    }

    private Map<String, Object> bugState(String bugId, String status, int iteration) {
        return store.one("""
                UPDATE bug SET status = ?, current_iteration = ?, version = version + 1, updated_at = now(),
                    closed_at = CASE WHEN ? = 'CLOSED' THEN now() ELSE NULL END
                WHERE bug_id = ? RETURNING *
                """, status, iteration, status, bugId);
    }

    private void audit(String projectId, String actor, String bugId, String taskId, String executionId, String type) {
        store.execute("""
                INSERT INTO collaboration_audit_event(project_id, actor_member_id, bug_id, task_id, execution_id,
                    node_id, agent_id, session_id, event_type)
                SELECT ?, ?, ?, ?, e.execution_id, e.node_id, e.agent_id, e.session_id, ?
                FROM (SELECT 1) AS audit LEFT JOIN agent_execution e ON e.execution_id = ?
                """, projectId, actor, bugId, taskId, type, executionId);
    }

    private void evidence(String bugId, String iterationId, String type, String actor, String agent, String execution,
            String sha, String content, Boolean passed) {
        store.execute("""
                INSERT INTO bug_evidence(evidence_id, bug_id, iteration_id, evidence_type, submitted_by_member_id,
                    submitted_by_agent_id, execution_id, commit_sha, content, passed) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, "EVIDENCE-" + randomId(), bugId, iterationId, type, actor, agent, execution, sha, content, passed);
    }
}
