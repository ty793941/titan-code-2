"""验证阶段 2 由节点执行发起的 Bug 状态变化。"""
import hashlib
import importlib.util
import json
import os
import secrets
import socket
import subprocess
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from time import monotonic, sleep

import feature_ownership_integration as fixture
from spec_approval_integration import git
from stage2_collaboration_integration import get, git_commit


class Scenario:
    def __init__(self, root):
        self.root = root
        suffix = secrets.token_hex(6)
        self.project = "agent-bug-" + suffix
        self.repo = "repo-" + suffix
        self.members = {role: f"{role}-{suffix}" for role in ("owner", "approver", "developer", "tester")}
        self.tokens = {role: secrets.token_urlsafe(32) for role in self.members}
        self.nodes, self.agents, self.devices = {}, {}, {}
        fixture.sql(f"INSERT INTO project (project_id, name) VALUES ('{self.project}', 'Agent Bug 验收');")
        for role, member in self.members.items():
            project_role = {"owner": "project_owner", "approver": "approver"}.get(role, "member")
            digest = hashlib.sha256(self.tokens[role].encode()).hexdigest()
            fixture.sql(f"""
                INSERT INTO member (member_id, display_name) VALUES ('{member}', '{role}');
                INSERT INTO project_member (project_id, member_id, role)
                    VALUES ('{self.project}', '{member}', '{project_role}');
                INSERT INTO member_access_token (member_id, token_digest) VALUES ('{member}', '{digest}');
            """)
        fixture.sql(f"""
            INSERT INTO project_spec_approver (project_id, member_id)
                VALUES ('{self.project}', '{self.members['approver']}');
            INSERT INTO repository (repository_id, project_id, remote_url, is_default)
                VALUES ('{self.repo}', '{self.project}', 'https://example.invalid/discount.git', true);
        """)
        feature = self.write("/features", {"project_id": self.project, "owner_member_id": self.members["owner"],
                                          "title": "验证订单折扣", "spec_directory": "specs/discount"}, status=201)
        self.feature = "/features/" + feature["feature_id"]
        self.write(self.feature + "/accept", {"version": 1})
        self.work = root / "repo"
        self.work.mkdir()
        git(self.work, "init", "-q")
        specs = self.work / "specs/discount"
        specs.mkdir(parents=True)
        for name in ("spec", "plan", "tasks"):
            (specs / f"{name}.md").write_text(f"# {name}\n", encoding="utf-8")
        (self.work / "discount.txt").write_text("100\n", encoding="utf-8")
        self.base = git_commit(self.work, "初始化折扣数据")
        mirror_root = Path(os.getenv("STAGE2_TEST_MIRRORS", fixture.ROOT / "dashboard/deployment/repository-mirrors"))
        self.mirror = mirror_root / (hashlib.sha256(self.repo.encode()).hexdigest() + ".git")
        git(self.work, "clone", "--bare", "--no-local", "-q", ".", str(self.mirror))
        self.revision = self.write(self.feature + "/spec-revisions", {
            "version": 2, "repository_id": self.repo, "commit_sha": self.base,
            **{f"{name}_path": f"specs/discount/{name}.md" for name in ("spec", "plan", "tasks")},
        }, status=201)["revision_id"]
        self.write(self.feature + f"/spec-revisions/{self.revision}/decision",
                   {"version": 3, "decision": "approve"}, "approver")
        for role in ("developer", "tester"):
            node, agent, device = f"node-{role}-{suffix}", f"agent-{role}-{suffix}", secrets.token_urlsafe(32)
            self.write("/nodes/register", {"node_id": node, "project_id": self.project, "name": role,
                                           "device_token": device, "capabilities": {"opencode": True}}, role)
            self.nodes[role], self.agents[role], self.devices[role] = node, agent, device
            self.device(role, "/heartbeat", {"version": 1})
            self.write(f"/projects/{self.project}/agents", {"agent_id": agent, "role": role, "node_id": node},
                       role, 201)

    def write(self, path, body, role="owner", status=200):
        return fixture.expect(fixture.post("/api" + path, body, self.tokens[role], secrets.token_hex(12)), status)

    def read(self, path, role="owner"):
        return fixture.expect(get("/api" + path, self.tokens[role]), 200)

    def device(self, role, path, body, status=200, key=None):
        return fixture.expect(fixture.post(f"/api/nodes/{self.nodes[role]}{path}",
                                          body, self.devices[role], key or secrets.token_hex(12)), status)

    def initial_task(self):
        task = self.write(self.feature + "/tasks", {"title": "复现折扣金额", "task_type": "testing",
                                                   "acceptance_criteria": "核对折扣金额"}, status=201)
        task_id = task["task_id"]
        assigned = self.write(f"/tasks/{task_id}/reassign", {"version": task["version"],
                              "assigned_agent_id": self.agents["tester"], "acceptance_criteria": "复现错误"})
        return task_id, assigned["handoff_id"]

    def dispatch(self, role, task_id, handoff, base):
        current = self.read("/handoffs?project_id=" + self.project, role)["items"]
        handoff_version = next(item["version"] for item in current if item["handoff_id"] == handoff)
        self.write(f"/handoffs/{handoff}/respond", {"version": handoff_version, "response": "ACCEPT"}, role)
        agent_path = f"/agents/{self.agents[role]}/sessions"
        session = self.write(agent_path, {"task_id": task_id}, role, 201)
        start = self.write(f"{agent_path}/{session['session_id']}/executions",
                           {"version": session["version"]}, role, 201)
        task = self.read(f"/tasks/{task_id}")
        dispatch = self.write(f"/tasks/{task_id}/node-dispatches", {
            "execution_id": start["execution_id"], "task_version": task["version"], "base_commit": base,
        }, status=201)
        return dispatch

    def bugs(self):
        return self.read("/issues?project_id=" + self.project)["items"]


def verify_http(scenario):
    task_id, handoff = scenario.initial_task()
    base = scenario.base
    dispatch = scenario.dispatch("tester", task_id, handoff, base)
    checkout = scenario.root / "report-http"
    git(scenario.work, "worktree", "add", "-q", "--detach", str(checkout), base)
    scenario.device("tester", f"/dispatches/{dispatch['dispatch_id']}/acknowledge", {"version": dispatch["version"]})
    path = f"/tasks/{task_id}/lease"
    claim = scenario.device("tester", path, {
        "execution_id": dispatch["execution_id"], "task_version": dispatch["task_version"],
        "spec_revision_id": dispatch["spec_revision_id"], "worktree_path": str(checkout),
        "branch_name": "HEAD", "base_commit": base,
    })
    path += "/" + claim["lease_id"]
    result = {"version": claim["version"], "status": "succeeded", "commit_sha": base, "bug_result": {
        "report": {"title": "折扣错误", "reproduction_steps": "读取折扣金额", "expected_result": "90",
                   "actual_result": "100", "evidence": "折扣文件金额为 100"},
    }}
    missing_session = scenario.device("tester", path + "/finish", result, 403)
    assert missing_session["detail"]["code"] == "bug_action_not_allowed"
    scenario.device("tester", path + "/session", {"version": claim["version"], "external_session_id": "ses_http_report"})
    wrong_role = scenario.device("tester", path + "/finish", {**result, "bug_result": {"fix": {
        "root_cause": "费率错误", "fix_summary": "修复费率", "developer_test_result": "已验证",
    }}}, 403)
    assert wrong_role["detail"]["code"] == "bug_action_not_allowed"
    wrong_commit = scenario.device("tester", path + "/finish", {**result, "commit_sha": "a" * 40}, 422)
    assert wrong_commit["detail"]["code"] == "invalid_bug_worktree"
    assert not scenario.bugs()
    first = scenario.device("tester", path + "/finish", result, key="finish-test")
    assert scenario.device("tester", path + "/finish", result, key="finish-test") == first
    scenario.device("tester", path + "/finish", {**result, "reason": "runtime_error"}, 409, "finish-test")
    assert len(scenario.bugs()) == 1
    bug = scenario.read("/issues/" + first["bug_id"])
    assert bug["evidence"][0]["execution_id"] == dispatch["execution_id"]
    assert bug["developer_agent_id"] == scenario.agents["developer"]
    scenario.write("/issues/" + first["bug_id"] + "/close", {"version": bug["version"]}, "tester", 409)
    print("HTTP 验证通过：Agent 建单、证据关联、幂等及禁止提前关闭", flush=True)


def wait_for(probe, description, seconds=120):
    deadline = monotonic() + seconds
    while monotonic() < deadline:
        value = probe()
        if value:
            return value
        sleep(1)
    raise AssertionError("等待超时：" + description)


def engine_module():
    source = fixture.ROOT / "collaboration/runtime/opencode-adapter/poc.py"
    spec = importlib.util.spec_from_file_location("opencode_poc", source)
    poc = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(poc)
    return poc


def verify_live(scenario, poc, port, password, approvals):
    def run_action(role, action, task_id, handoff, base, label, instructions):
        checkout = scenario.root / label
        branch = "task/" + label if action == "fix" else "HEAD"
        checkout_arg = ["-b", branch] if action == "fix" else ["--detach"]
        git(scenario.work, "worktree", "add", "-q", *checkout_arg, str(checkout), base)
        dispatch = scenario.dispatch(role, task_id, handoff, base)
        prompt = approvals[role] / f"{task_id}.txt"
        prompt.write_text(instructions.format(file=checkout / "discount.txt"), encoding="utf-8")
        approval = approvals[role] / f"{task_id}.json"
        pending = approval.with_suffix(".pending")
        pending.write_text(json.dumps({
            "worktree_path": str(checkout), "branch_name": branch, "base_commit": base,
            "spec_revision_id": dispatch["spec_revision_id"], "bug_action": action,
        }), encoding="utf-8")
        pending.rename(approval)

        def succeeded():
            attempts = scenario.read("/executions?project_id=" + scenario.project, role)["items"]
            for item in attempts:
                if item["task_id"] != task_id:
                    continue
                if item["status"] == "failed" and item["attempt"] >= 3:
                    raise AssertionError(f"{label} 重试耗尽，最近错误为 {item['error']}")
                if item["status"] == "succeeded" and scenario.read(f"/tasks/{task_id}")["status"] == "completed":
                    return item
            return None

        execution = wait_for(succeeded, label)
        sessions = scenario.read("/sessions?project_id=" + scenario.project, role)["items"]
        session = next(item for item in sessions if item["session_id"] == execution["session_id"])
        external = session["external_session_id"]
        messages = poc.Client(port, checkout, password).get_json(f"/session/{external}/message")
        tool = "write" if action == "fix" else "read"
        assert any(part.get("tool") == tool and part.get("state", {}).get("status") == "completed"
                   and Path(part["state"]["input"]["filePath"]).resolve() == checkout / "discount.txt"
                   for message in messages for part in message["parts"]), f"{label} 缺少 {tool} 工具记录"
        assert git(checkout, "status", "--porcelain") == ""
        print(f"{label} {external} {execution['execution_id']} {execution['commit_sha']}", flush=True)
        return execution, checkout

    base = scenario.base
    report_task, report_handoff = scenario.initial_task()
    report, _ = run_action("tester", "report", report_task, report_handoff, base, "report",
                           'Use the read tool on {file}. Expected amount is "90". '
                           'Report the bug, actual_result is the observed amount as digits only. '
                           'Use "Wrong discount" as title and "Read discount.txt" as reproduction_steps.')
    bugs = scenario.bugs()
    assert len(bugs) == 1 and bugs[0]["actual_result"] == "100" and bugs[0]["expected_result"] == "90"
    issue = "/issues/" + bugs[0]["bug_id"]
    print(f"Bug {bugs[0]['bug_id']}", flush=True)
    assert scenario.read(issue)["evidence"][0]["execution_id"] == report["execution_id"]
    scenario.write(issue + "/close", {"version": bugs[0]["version"]}, "tester", 409)
    previous = base
    result = None
    for round_no, amount in enumerate((95, 90), 1):
        iteration = scenario.read(issue)["iterations"][-1]
        assert iteration["iteration_no"] == round_no and iteration["developer_agent_id"] == scenario.agents["developer"]
        fix, checkout = run_action("developer", "fix", iteration["fix_task_id"], iteration["fix_handoff_id"],
                                   previous, f"fix-{round_no}",
                                   f"Use the write tool for the file {{file}} with content {amount} followed by a newline. "
                                   "After writing, report the fix in the requested JSON.")
        sha = fix["commit_sha"]
        assert (checkout / "discount.txt").read_text(encoding="utf-8").strip() == str(amount)
        assert git(scenario.mirror, "rev-parse", "refs/titan/bug-fixes/" + fix["execution_id"]) == sha
        assert git(scenario.mirror, "rev-parse", sha + "^") == previous
        assert git(scenario.mirror, "diff", "--name-only", previous, sha) == "discount.txt"
        bug = scenario.read(issue)
        assert bug["status"] == "READY_FOR_RETEST"
        iteration = bug["iterations"][-1]
        assert iteration["commit_sha"] == sha and iteration["fix_execution_id"] == fix["execution_id"]
        scenario.write(f"{issue}/iterations/{iteration['iteration_id']}/submit-retest", {
            "version": bug["version"], "execution_id": fix["execution_id"], "commit_sha": sha,
            "retest_result": "另一 Agent 尝试复测", "passed": True,
        }, "developer", 403)
        retest, _ = run_action("tester", "retest", iteration["retest_task_id"], iteration["retest_handoff_id"],
                               sha, f"retest-{round_no}",
                               'Use the read tool on {file}. Copy its observed amount into actual_result as digits only. '
                               'The expected amount is "90". Request closure only if actual_result is "90".')
        assert retest["agent_id"] == report["agent_id"]
        result = scenario.read(issue)
        assert result["status"] == ("REOPENED" if round_no == 1 else "CLOSED")
        assert result["iterations"][round_no - 1]["retest_execution_id"] == retest["execution_id"]
        proof = next(row for row in result["evidence"] if row["evidence_type"] == "retest"
                     and row["execution_id"] == retest["execution_id"])
        assert proof["passed"] == (amount == 90) and proof["content"].endswith(f"实际：{amount}")
        previous = sha
    assert [row["status"] for row in result["iterations"]] == ["FAILED", "CLOSED"]
    close_events = scenario.read(f"/executions/{retest['execution_id']}/timeline")["items"]
    assert any(item["status"] == "bug.closed" for item in close_events)
    print("真实模型闭环通过：100 元建单，95 元复测打回，90 元复测通过并关闭", flush=True)


def run_live(scenario, jar, roles=("tester", "developer"), verify=verify_live, separate_engines=False):
    poc = engine_module()
    model = os.environ["STAGE2_MODEL_ID"]
    model_port = int(os.environ["STAGE2_EDIT_MODEL_PORT"])
    binary = Path(os.environ["STAGE2_OPENCODE_BIN"]).resolve()
    password = secrets.token_urlsafe(32)
    config = poc.workspace_config(model_port, f"ollama/{model}")
    config["provider"]["ollama"]["models"][model].update({
        "tool_call": True, "limit": {"context": 8192, "output": 512},
    })
    config["permission"].update({"read": "allow", "edit": "allow"})
    config["agent"]["build"]["prompt"] = "Use the requested tools. Reply in JSON using the requested fields."
    def start_engine(stack, name):
        root = scenario.root / name
        config_dir = root / "config/opencode"
        config_dir.mkdir(parents=True)
        (config_dir / "opencode.json").write_text(json.dumps(config), encoding="utf-8")
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        process = stack.enter_context(poc.server(binary, root, scenario.work, port, password))
        poc.wait_for_health(poc.Client(port, scenario.work, password), process)
        return port

    processes = []
    with ExitStack() as stack:
        if separate_engines:
            ports = {role: start_engine(stack, "engine-" + role) for role in roles}
        else:
            port = start_engine(stack, "engine")
            ports = dict.fromkeys(roles, port)
        approvals = {}
        try:
            for role in roles:
                approvals[role] = scenario.root / (role + "-approvals")
                approvals[role].mkdir()
                env = dict(os.environ, GOVERNANCE_NODE_ENABLED="true",
                           NODE_ID=scenario.nodes[role], NODE_DEVICE_TOKEN=scenario.devices[role],
                           NODE_CENTER_URL=fixture.API_URL, NODE_OPENCODE_URL=f"http://127.0.0.1:{ports[role]}",
                           NODE_OPENCODE_PASSWORD=password, NODE_REPOSITORY=str(scenario.work),
                           NODE_REPOSITORY_ID=scenario.repo, NODE_WORKTREE_ROOT=str(scenario.root),
                           NODE_SPOOL_FILE=str(scenario.root / f"{role}.jsonl"),
                           NODE_DISPATCH_APPROVALS_DIR=str(approvals[role]), NODE_MODEL_PROVIDER="ollama",
                           NODE_MODEL_ID=model, NODE_BUG_EVIDENCE_REPOSITORY=str(scenario.mirror))
                log = stack.enter_context((scenario.root / f"{role}.log").open("w", encoding="utf-8"))
                node = subprocess.Popen([os.getenv("STAGE2_JAVA", "java"), "-jar", jar,
                                         "--spring.main.web-application-type=none"], env=env, stdout=log,
                                        stderr=subprocess.STDOUT)
                processes.append(node)
            verify(scenario, poc, ports if separate_engines else port, password, approvals)
        except Exception:
            for role in approvals:
                for line in (scenario.root / f"{role}.log").read_text(encoding="utf-8").splitlines():
                    if "LocalExecutionNode" in line:
                        print(f"{role}: {line}", flush=True)
            raise
        finally:
            for node in processes:
                node.terminate()
            for node in processes:
                node.wait(timeout=10)


def main():
    fixture.API_URL = os.getenv("STAGE2_TEST_API_URL", fixture.API_URL)
    container = os.getenv("STAGE2_TEST_DB_CONTAINER")
    if container:
        def execute_sql(script):
            return subprocess.run(["docker", "exec", "-i", container, "sh", "-c",
                                   'psql -X -w -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"'],
                                  input=script, text=True, check=True, capture_output=True).stdout.strip()
        fixture.sql = execute_sql
    with TemporaryDirectory(prefix="stage2-agent-bug-") as directory:
        scenario = Scenario(Path(directory).resolve())
        jar = os.getenv("STAGE2_NODE_JAR")
        if jar:
            run_live(scenario, jar)
        else:
            verify_http(scenario)


if __name__ == "__main__":
    main()
