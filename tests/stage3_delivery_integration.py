"""通过 HTTP、Git 和已授权节点验证阶段 3 交付。"""
import hashlib
import base64
import json
import os
import secrets
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory

import feature_ownership_integration as fixture
from spec_consistency_integration import sql
from stage2_agent_bug_integration import Scenario, run_live, wait_for
from stage2_collaboration_integration import get, git, git_commit


class DeliveryScenario(Scenario):
    def setup_delivery(self):
        self.ci_key = self.root / "ci-key.pem"
        subprocess.run(["openssl", "genpkey", "-algorithm", "ED25519", "-out", str(self.ci_key)], check=True)
        public_key = base64.b64encode(subprocess.check_output(
            ["openssl", "pkey", "-in", str(self.ci_key), "-pubout", "-outform", "DER"])).decode()
        sql(f"UPDATE repository SET ci_public_key='{public_key}' WHERE repository_id='{self.repo}'")
        git(self.work, "branch", "-M", "main")
        folder = self.work / "specs/discount"
        (folder / "spec.md").write_text("# 折扣规则\n## 验收\n- FR-001 正确计算金额\n", encoding="utf-8")
        (folder / "tasks.md").write_text("- [ ] T001 验收 FR-001\n", encoding="utf-8")
        self.base = git_commit(self.work, "登记可验收规范")
        git(self.work, "push", "-q", str(self.mirror), "HEAD:refs/heads/main")
        version = self.read(self.feature)["version"]
        self.revision = self.write(self.feature + "/spec-revisions", {
            "version": version, "repository_id": self.repo, "commit_sha": self.base,
            **{name + "_path": f"specs/discount/{name}.md" for name in ("spec", "plan", "tasks")},
        }, status=201)["revision_id"]
        version = self.read(self.feature)["version"]
        self.write(f"{self.feature}/spec-revisions/{self.revision}/decision",
                   {"version": version, "decision": "approve"}, "approver")

        def analyze():
            report = self.write(self.feature + "/spec-analysis", {"revision_id": self.revision}, status=201)
            assert report["status"] == "passed"

        self.analyze = analyze
        analyze()
        self.add_member("reviewer", "reviewer")
        self.add_member("conflict", "tester", self.members["developer"])
        self.add_member("outsider")
        git(self.work, "switch", "-qc", "candidate")
        (self.work / "discount.txt").write_text("90\n", encoding="utf-8")
        self.candidate = git_commit(self.work, "修改折扣金额")
        git(self.work, "push", "-q", str(self.mirror), "HEAD:refs/heads/candidate")
        task_id, handoff = self.prepare_task("developer", "implementation", "实现折扣")
        self.write(f"/handoffs/{handoff}/respond", {"version": 2, "response": "ACCEPT"}, "developer")
        path = f"/tasks/{task_id}"
        started = self.write(path + "/start", {"version": 3}, "developer")
        evidence = self.write(path + "/evidence", {"version": started["version"], "commit_sha": self.candidate},
                              "developer", 201)
        submitted = self.write(path + "/submit", {
            "version": evidence["version"], "summary": "已修复", "evidence_ids": [evidence["evidence_id"]],
        }, "developer")
        completed = self.write(path + "/verify", {
            "version": submitted["version"], "decision": "accept", "result_version": submitted["result_version"],
        })
        self.write(path + "/confirm-integration", {
            "version": completed["version"], "result_version": completed["result_version"],
        })

    def add_member(self, role, agent_role=None, member=None):
        suffix = secrets.token_hex(5)
        if member is None:
            member = role + "-" + suffix
            token = secrets.token_urlsafe(32)
            digest = hashlib.sha256(token.encode()).hexdigest()
            self.tokens[role] = token
            sql(f"""
                INSERT INTO member(member_id,display_name) VALUES ('{member}','{role}');
                INSERT INTO member_access_token (member_id,token_digest) VALUES ('{member}','{digest}');
            """)
            if role != "outsider":
                sql(f"INSERT INTO project_member(project_id,member_id,role) VALUES ('{self.project}','{member}','member')")
        else:
            self.tokens[role] = self.tokens["developer"]
        self.members[role] = member
        if agent_role:
            node, agent, device = f"node-{role}-{suffix}", f"agent-{role}-{suffix}", secrets.token_urlsafe(32)
            self.nodes[role], self.agents[role], self.devices[role] = node, agent, device
            self.write("/nodes/register", {
                "node_id": node, "project_id": self.project, "name": role, "device_token": device,
                "capabilities": {"opencode": True},
            }, role)
            self.device(role, "/heartbeat", {"version": 1})
            self.write(f"/projects/{self.project}/agents",
                       {"agent_id": agent, "role": agent_role, "node_id": node}, role, 201)

    def prepare_task(self, role, task_type, title):
        task = self.write(self.feature + "/tasks", {
            "title": title, "task_type": task_type, "spec_revision_id": self.revision,
            "acceptance_criteria": "核对折扣金额和已批准规范",
        }, status=201)
        task_id = task["task_id"]
        assigned = self.write(f"/tasks/{task_id}/reassign", {
            "version": task["version"], "assigned_agent_id": self.agents[role],
            "acceptance_criteria": "核对折扣金额和已批准规范",
        })
        return task_id, assigned["handoff_id"]

    def candidate_record(self):
        version = self.read(self.feature)["version"]
        return self.write(self.feature + "/deliveries", {
            "version": version, "candidate_sha": self.candidate, "summary": "折扣修复",
            "release_notes": "修复折扣金额", "test_plan": "验证金额为 90", "rollback_plan": "恢复前一版发布",
        }, status=201)

    def ci_report(self, run_id, failures=0, commit=None):
        report = self.root / "ci-payload"
        report.write_text(f"titan-ci-v1\n{self.repo}\n{commit or self.candidate}\n{run_id}\n1\n{failures}\n", encoding="utf-8")
        signature = subprocess.check_output(
            ["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(self.ci_key), "-in", str(report)])
        return {"run_id": run_id, "total": 1, "failures": failures, "signature": base64.b64encode(signature).decode()}

    def quality_execution(self, role, kind, base, label, approvals):
        task_id, handoff = self.prepare_task(role, "review" if kind == "review" else "testing", label)
        checkout = self.root / label
        git(self.work, "worktree", "add", "-q", "--detach", str(checkout), base)
        published = self.dispatch(role, task_id, handoff, base)
        execution = published["execution_id"]
        if approvals is None:
            self.device(role, f"/dispatches/{published['dispatch_id']}/acknowledge", {"version": published["version"]})
            path = f"/tasks/{task_id}/lease"
            claim = self.device(role, path, {
                "execution_id": execution, "task_version": published["task_version"],
                "spec_revision_id": self.revision, "worktree_path": str(checkout),
                "branch_name": "HEAD", "base_commit": base,
            })
            path += "/" + claim["lease_id"]
            self.device(role, path + "/session", {"version": 1, "external_session_id": "ses_" + label})
            self.device(role, path + "/finish", {"version": 1, "status": "succeeded", "commit_sha": base})
        else:
            directory = approvals[role]
            (directory / (task_id + ".txt")).write_text(
                "Read discount.txt with the read tool. Then output its numeric content and stop.", encoding="utf-8")
            pending = directory / (task_id + ".pending")
            pending.write_text(json.dumps({
                "worktree_path": str(checkout), "branch_name": "HEAD", "base_commit": base,
                "spec_revision_id": self.revision,
            }), encoding="utf-8")
            pending.rename(directory / (task_id + ".json"))

            def finished():
                records = self.read("/executions?project_id=" + self.project, role)["items"]
                return next((item for item in records if item["execution_id"] == execution
                             and item["status"] == "succeeded"), None)

            run = wait_for(finished, label, seconds=290)
            sessions = self.read("/sessions?project_id=" + self.project, role)["items"]
            session = next(item for item in sessions if item["session_id"] == run["session_id"])
            external = session["external_session_id"]
            assert external.startswith("ses_")
            replies = self.client(role, checkout).get_json(f"/session/{external}/message")
            parts = [part for message in replies if message["info"]["role"] == "assistant"
                     for part in message["parts"]]
            observed = (checkout / "discount.txt").read_text(encoding="utf-8").strip()
            assert any(part.get("tool") == "read" and part["state"]["status"] == "completed"
                       and Path(part["state"]["input"]["filePath"]).resolve() == checkout / "discount.txt"
                       and part["state"]["metadata"]["display"]["text"].strip() == observed
                       for part in parts), f"{label} 缺少 OpenCode 对当前候选的读取证据"
            assert git(checkout, "status", "--porcelain") == ""
            print(label, execution, external, observed, flush=True)
        observed = (checkout / "discount.txt").read_text(encoding="utf-8").strip()
        assert len(observed) > 0
        return execution, observed, task_id


def verify(scenario, approvals=None):
    candidate = scenario.candidate_record()
    path = "/deliveries/" + candidate["delivery_id"]
    read = lambda: scenario.read(path)

    def action(action_name, data=None, role="owner", status=200):
        return scenario.write(path + "/" + action_name, {"version": read()["version"], **(data or {})}, role, status)

    assert candidate["commit"]["files"] == ["discount.txt"]
    fixture.expect(get("/api" + path, scenario.tokens["outsider"]), 404)
    assert action("submit", status=409)["detail"]["code"] == "delivery_gate_blocked"
    action("integrate", status=409)
    risk = action("risk", {"title": "上线风险", "description": "抽样不足", "mitigation": "观察首批订单"})["risks"][0]
    action(f"risk/{risk['risk_id']}/decision", {"decision": "approve", "reason": "自批"}, status=403)

    def evidence(role, kind, label, result="passed", base=None, status=200):
        node_approvals = approvals if status == 200 and result == "passed" else None
        execution, observed, task_id = scenario.quality_execution(role, kind, base or scenario.candidate, label, node_approvals)
        if result == "passed" and base is None:
            assert observed == "90"
        data = {"kind": kind, "execution_id": execution, "result": result,
                "report_path": "discount.txt", "summary": "独立工作区实测金额 " + observed}
        response = action("quality", data, role, status)
        if status != 200:
            task = f"/tasks/{task_id}"
            started = scenario.write(task + "/start", {"version": scenario.read(task)["version"]}, role)
            saved = scenario.write(task + "/evidence", {"version": started["version"],
                                   "commit_sha": base or scenario.candidate}, role, 201)
            submitted = scenario.write(task + "/submit", {"version": saved["version"],
                                       "summary": "仅用于拒绝场景", "evidence_ids": [saved["evidence_id"]]}, role)
            scenario.write(task + "/verify", {"version": submitted["version"], "decision": "accept",
                           "result_version": submitted["result_version"]})
        return response

    assert evidence("conflict", "test", "self-test", status=403)["detail"]["code"] == "delivery_role_required"
    assert evidence("tester", "test", "old-test", base=scenario.base, status=422)["detail"]["code"] == "quality_evidence_mismatch"
    # 使用另一个任务保存通过记录，先证明失败证据会阻断自动化门禁。
    current = evidence("tester", "automation", "automation-failed", "failed")
    assert not next(check["passed"] for check in current["checks"] if check["code"] == "automation")
    evidence("tester", "automation", "automation-passed")
    evidence("tester", "test", "independent-test")
    ready = evidence("reviewer", "review", "independent-review")
    original_review = next(row for row in ready["quality"] if row["kind"] == "review")
    issue = action("review-issues", {"execution_id": original_review["execution_id"], "title": "边界说明",
                   "detail": "复核当前候选金额", "severity": "minor"}, "reviewer")["review_issues"][0]
    issue_path = f"review-issues/{issue['issue_id']}/resolve"
    action(issue_path, {"execution_id": original_review["execution_id"], "resolution": "旧执行"}, "reviewer", 409)
    assert action("ci-report", scenario.ci_report("old", commit=scenario.base), status=422)["detail"]["code"] == "invalid_ci_signature"
    action("ci-report", scenario.ci_report("failed", failures=1))
    assert {item["code"] for item in read()["checks"] if not item["passed"]} == {"risks", "ci_report", "review_issues"}
    evidence("reviewer", "review", "review-issue-recheck")
    latest_review = next(row for row in read()["quality"] if row["kind"] == "review")
    action(issue_path, {"execution_id": latest_review["execution_id"], "resolution": "重新读取并核对候选金额"}, "reviewer")
    ci_checkout = scenario.root / "ci-verification"
    git(scenario.work, "worktree", "add", "-q", "--detach", str(ci_checkout), scenario.candidate)
    ci_status = subprocess.run([os.sys.executable, "-c",
                               "from pathlib import Path; assert Path('discount.txt').read_text().strip() == '90'"],
                              cwd=ci_checkout, check=False).returncode
    signed_report = scenario.ci_report("passed", failures=int(ci_status != 0))
    ready = action("ci-report", signed_report)
    assert {item["code"] for item in ready["checks"] if not item["passed"]} == {"risks"}
    assert action("submit", status=409)["detail"]["code"] == "delivery_gate_blocked"
    ready = action(f"risk/{risk['risk_id']}/decision", {"decision": "approve", "reason": "执行缓解措施"}, "approver")
    assert all(item["passed"] for item in ready["checks"]), ready["checks"]
    submitted = action("submit")
    assert submitted["status"] == "submitted"
    action("approve", status=403)
    with ThreadPoolExecutor(max_workers=2) as pool:
        def try_approve():
            return fixture.post("/api" + path + "/approve", {"version": submitted["version"]},
                                scenario.tokens["approver"], secrets.token_hex(12))
        results = list(pool.map(lambda _: try_approve(), range(2)))
    assert sorted(result[0] for result in results) == [200, 409]
    assert action("integrate", status=409)["detail"]["code"] == "delivery_branch_changed"
    scenario.analyze()
    assert action("integrate", status=409)["detail"]["code"] == "delivery_evidence_changed"
    # 恢复同一候选的质量证据需新的送审记录及审批。
    new_candidate = scenario.candidate_record()
    new_path = "/deliveries/" + new_candidate["delivery_id"]
    scenario.write(new_path + "/ci-report", {"version": new_candidate["version"], **signed_report})
    for row in reversed(ready["quality"]):
        scenario.write(new_path + "/quality", {
            "version": scenario.read(new_path)["version"], "kind": row["kind"], "execution_id": row["execution_id"],
            "result": row["result"], "report_path": row["report_path"], "summary": row["summary"],
        }, next(role for role in ("tester", "reviewer") if scenario.members[role] == row["member_id"]))
    # 新候选中的历史证据按录入时间排序，重放顺序保持失败记录先于通过记录。
    return finish_replacement(scenario, new_path, path)


def finish_replacement(scenario, path, old_path):
    def transition(name, role="owner", status=200):
        return scenario.write(path + "/" + name, {"version": scenario.read(path)["version"]}, role, status)

    transition("submit")
    transition("approve", "approver")
    rejected = scenario.write(old_path + "/integrate", {
        "version": scenario.read(old_path)["version"],
    }, status=409)
    assert rejected["detail"]["code"] == "delivery_state_conflict"
    git(scenario.work, "push", "-q", str(scenario.mirror), "HEAD:refs/heads/main")
    integrated = transition("integrate")
    assert integrated["status"] == "integrated"
    assert scenario.read(scenario.feature)["status"] == "delivered"
    assert integrated["history"][0]["event_type"] == "delivery.integrated"
    assert git(scenario.mirror, "rev-parse", "refs/heads/main") == scenario.candidate
    print(f"交付验收通过 {integrated['delivery_id']} {scenario.candidate}", flush=True)


def main():
    fixture.API_URL = os.getenv("STAGE2_TEST_API_URL", fixture.API_URL)
    if os.environ.get("STAGE2_TEST_DB_CONTAINER"):
        # 复用场景创建真实项目和 Git 镜像，数据库写入限于测试身份准备。
        original = fixture.sql
        fixture.sql = lambda script: sql(script) if os.environ.get("STAGE2_TEST_DB_CONTAINER") else original(script)
    fixture.expect(get("/api/features/feature-missing/delivery", ""), 401)
    with TemporaryDirectory(prefix="stage3-delivery-") as directory:
        scenario = DeliveryScenario(Path(directory).resolve())
        scenario.setup_delivery()
        if os.environ.get("STAGE2_NODE_JAR"):
            def verify_node(current, poc, ports, password, approvals):
                current.client = lambda role, checkout: poc.Client(ports[role], checkout, password)
                verify(current, approvals)
            run_live(scenario, os.environ["STAGE2_NODE_JAR"], roles=("tester", "reviewer"),
                     verify=verify_node, separate_engines=True)
        else:
            verify(scenario)


if __name__ == "__main__":
    main()
