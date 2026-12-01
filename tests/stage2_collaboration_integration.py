"""用真实 PostgreSQL、HTTP 与 Git Worktree 验证阶段 2 中心协作。"""
import hashlib
import importlib.util
import json
import os
import secrets
import socket
import sys
from time import monotonic
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.error import HTTPError
from urllib.request import Request

import feature_ownership_integration as fixture
from feature_ownership_integration import expect, post, sql
from spec_approval_integration import git


def get(path, token):
    request = Request(f"{fixture.API_URL}{path}", headers={"Authorization": f"Bearer {token}"})
    try:
        response = fixture.HTTP.open(request, timeout=15)
    except HTTPError as error:
        response = error
    with response:
        return response.status, json.load(response)


def configure(port, project, password):
    fixture.API_URL = f"http://127.0.0.1:{port}"
    os.environ["POSTGRES_PASSWORD"] = password
    fixture.COMPOSE = ["docker", "compose", "-p", project, "-f", "dashboard/deployment/docker-compose.yml"]


def git_commit(directory, message):
    git(directory, "add", ".")
    git(directory, "-c", "user.name=Integration Test", "-c", "user.email=integration@example.invalid",
        "commit", "-qm", message)
    return git(directory, "rev-parse", "HEAD")


def local_model():
    binary = os.getenv("STAGE2_OPENCODE_BIN")
    if not binary:
        return None
    if os.getenv("STAGE2_RUNTIME_HTTP") != "1":
        raise ValueError("真实模型回归需要 STAGE2_RUNTIME_HTTP=1")
    port = int(os.environ["STAGE2_MODEL_PORT"])
    name = os.environ["STAGE2_MODEL_ID"]
    if not 1 <= port <= 65535 or not name or "/" in name:
        raise ValueError("模型端口或模型 ID 格式无效")
    source = fixture.ROOT / "collaboration/runtime/opencode-adapter/poc.py"
    spec = importlib.util.spec_from_file_location("opencode_poc", source)
    poc = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(poc)
    model = f"ollama/{name}"
    edit_port = int(os.getenv("STAGE2_EDIT_MODEL_PORT", "0"))
    if not 0 <= edit_port <= 65535:
        raise ValueError("编辑模型端口格式无效")

    def infer(checkout, prompt, edit_file=None):
        with TemporaryDirectory(prefix="stage2-model-") as directory, socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            engine_port = listener.getsockname()[1]
            listener.close()
            root = Path(directory).resolve()
            config_dir = root / "config/opencode"
            config_dir.mkdir(parents=True)
            config = poc.workspace_config(edit_port if edit_file else port, model)
            model_config = config["provider"]["ollama"]["models"][name]
            model_config["limit"]["output"] = 40
            if edit_file:
                relative_path = edit_file.resolve().relative_to(checkout.resolve()).as_posix()
                config["permission"]["edit"] = {"*": "deny", relative_path: "allow"}
                config["permission"]["read"] = {"*": "deny", relative_path: "allow"}
                config["permission"]["external_directory"] = "deny"
                config["agent"]["build"]["prompt"] = "You are a coding assistant. Use the write tool when asked to modify a file."
                model_config.update({"tool_call": True, "limit": {"context": 8192, "output": 512}})
            (config_dir / "opencode.json").write_text(json.dumps(config), encoding="utf-8")
            password = secrets.token_urlsafe(32)
            client = poc.Client(engine_port, checkout, password)
            with poc.server(Path(binary).resolve(), root, checkout, engine_port, password) as process:
                poc.wait_for_health(client, process)
                session = client.get_json("/session", {"title": "两轮业务折扣验收"})
                assert Path(session["directory"]).resolve() == checkout.resolve()
                session_id = session["id"]
                message_id = "msg_" + secrets.token_hex(16)
                route = f"/session/{session_id}"
                payload = {"messageID": message_id, "model": {"providerID": "ollama", "modelID": name},
                           "parts": [{"type": "text", "text": prompt}]}
                deadline = monotonic() + 40
                with client.open("/event", timeout=20 if edit_file else 10) as stream:
                    client.get_json(route + "/prompt_async", payload)
                    for _, event in poc.event_frames(stream):
                        if event["type"] == "session.idle" and event["properties"].get("sessionID") == session_id:
                            break
                        assert monotonic() < deadline, "等待 OpenCode 会话完成超时"
                    else:
                        raise AssertionError("OpenCode 中断事件订阅")
                messages = client.get_json(route + "/message")
                replies = [m for m in messages if m["info"].get("parentID") == message_id
                           and m["info"]["role"] == "assistant"]
                assert replies and replies[-1]["info"].get("finish") == "stop", "模型未正常结束"
                if edit_file:
                    writes = [part for reply in replies for part in reply["parts"]
                              if part["type"] == "tool" and part.get("tool") == "write"
                              and part.get("state", {}).get("status") == "completed"]
                    assert any(part["state"]["input"].get("filePath") == str(edit_file.resolve())
                               for part in writes), "模型未通过工具实际更新目标文件"
                    print(f"OpenCode {session_id} 使用工具更新 {edit_file.name}", flush=True)
                    return session_id, int(edit_file.read_text(encoding="utf-8").strip())
                answer = "".join(part.get("text", "") for part in replies[-1]["parts"]
                                 if part["type"] == "text").strip()
                assert answer.isascii() and answer.isdecimal() and len(answer) <= 3, repr(answer)
                print(f"OpenCode {session_id} 返回 {answer}", flush=True)
                return session_id, int(answer)

    return infer, bool(edit_port)


def run():
    infer, tool_edit = local_model() or (None, False)
    run_id = secrets.token_hex(8)
    project_id = "collaboration-" + run_id
    repository_id = "collaboration-repo-" + run_id
    actors = {name: f"{name}-{run_id}" for name in ("owner", "approver", "developer", "tester", "viewer", "outsider")}
    tokens = {name: secrets.token_urlsafe(32) for name in actors}
    members = ", ".join(f"('{identity}', '{name}')" for name, identity in actors.items())
    roles = {"owner": "project_owner", "approver": "approver", "viewer": "viewer"}
    memberships = ", ".join(f"('{project_id}', '{identity}', '{roles.get(name, 'member')}')"
                            for name, identity in actors.items() if name != "outsider")
    token_hashes = ", ".join(f"('{actors[name]}', '{hashlib.sha256(token.encode()).hexdigest()}')"
                             for name, token in tokens.items())
    sql(f"""
        INSERT INTO project (project_id, name) VALUES ('{project_id}', '阶段 2 测试');
        INSERT INTO member (member_id, display_name) VALUES {members};
        INSERT INTO project_member (project_id, member_id, role) VALUES {memberships};
        INSERT INTO member_access_token (member_id, token_digest) VALUES {token_hashes};
        INSERT INTO project_spec_approver (project_id, member_id) VALUES ('{project_id}', '{actors['approver']}');
        INSERT INTO repository (repository_id, project_id, remote_url, is_default)
        VALUES ('{repository_id}', '{project_id}', 'https://example.invalid/collaboration.git', true);
    """)

    def write(path, payload, actor, key, status=200):
        return expect(post(f"/api{path}", payload, tokens[actor], key), status)

    feature = write("/features", {"project_id": project_id, "owner_member_id": actors["owner"],
                                  "title": "普通业务修复", "spec_directory": "specs/collaboration"}, "owner", "feature", 201)
    feature_id = feature["feature_id"]
    prefix = f"/features/{feature_id}"
    write(f"{prefix}/accept", {"version": 1}, "owner", "accept-feature")

    with TemporaryDirectory(prefix="stage2-collaboration-git-") as directory:
        work = Path(directory)
        git(work, "init", "-q")
        spec_dir = work / "specs/collaboration"
        spec_dir.mkdir(parents=True)
        for name in ("spec", "plan", "tasks"):
            (spec_dir / f"{name}.md").write_text(f"# {name}\n", encoding="utf-8")
        (work / "discount.txt").write_text("100\n", encoding="utf-8")
        base = git_commit(work, "初始化折扣规则")
        mirror = (fixture.ROOT / "dashboard/deployment/repository-mirrors"
                  / (hashlib.sha256(repository_id.encode()).hexdigest() + ".git"))
        mirror.parent.mkdir(parents=True, exist_ok=True)
        git(work, "clone", "--bare", "--no-local", "-q", ".", str(mirror))

        revision = write(f"{prefix}/spec-revisions", {
            "version": 2, "repository_id": repository_id, "commit_sha": base,
            "spec_path": "specs/collaboration/spec.md", "plan_path": "specs/collaboration/plan.md",
            "tasks_path": "specs/collaboration/tasks.md",
        }, "owner", "revision", 201)["revision_id"]
        write(f"{prefix}/spec-revisions/{revision}/decision", {"version": 3, "decision": "approve"},
              "approver", "approve")

        nodes, agents, devices = {}, {}, {}
        for role in ("developer", "tester"):
            node = f"node-{role}-{run_id}"
            device = secrets.token_urlsafe(32)
            payload = {"node_id": node, "project_id": project_id, "name": role, "device_token": device,
                       "capabilities": {"opencode": True}}
            registered = write("/nodes/register", payload, role, f"node-{role}")
            assert "device_key_digest" not in registered and "device_token" not in registered
            assert write("/nodes/register", payload, role, f"node-{role}") == registered
            other = "tester" if role == "developer" else "developer"
            write("/nodes/register", payload, other, f"duplicate-{role}", 409)
            heartbeat = f"/api/nodes/{node}/heartbeat"
            expect(post(heartbeat, {"version": 1}, tokens[role], "invalid-device"), 401)
            assert expect(post(heartbeat, {"version": 1}, device, "heartbeat"), 200)["version"] == 2
            post_agent = f"/projects/{project_id}/agents"
            data = {"agent_id": f"agent-{role}-{run_id}", "role": role, "node_id": node}
            write(post_agent, data, "viewer", f"viewer-{role}", 403)
            agent = write(post_agent, data, role, f"agent-{role}", 201)["agent_id"]
            nodes[role], agents[role], devices[role] = node, agent, device
        write(f"/agents/{agents['tester']}/nodes", {"version": 1, "node_id": nodes["developer"]},
              "tester", "unauthorized-node", 403)
        write(f"/agents/{agents['tester']}/nodes", {"version": 1, "node_id": nodes["tester"]},
              "tester", "authorized-node")

        for task_type in ("implementation", "bug_fix"):
            task = write(f"{prefix}/tasks", {
                "title": "验证测试角色的分派限制", "task_type": task_type,
                "acceptance_criteria": "测试角色只执行复测",
            }, "owner", f"tester-restriction-{task_type}", 201)
            rejected = write(f"/tasks/{task['task_id']}/reassign", {
                "version": task["version"], "assigned_agent_id": agents["tester"],
                "acceptance_criteria": "测试角色只执行复测",
            }, "owner", f"assign-tester-{task_type}", 422)
            assert rejected["detail"]["code"] == "tester_write_task_forbidden"
            task_id = task["task_id"]
            assert expect(get(f"/api/tasks/{task_id}", tokens["owner"]), 200)["status"] == "pending"

            # 模拟升级前已经存在的测试角色分派，验证运行入口也会拦截。
            sql(f"""
                UPDATE task SET status = 'accepted', assignee_member_id = '{actors["tester"]}',
                    assigned_agent_id = '{agents["tester"]}', spec_revision_id = '{revision}'
                WHERE task_id = '{task_id}';
            """)
            session_path = f"/agents/{agents['tester']}/sessions"
            session = write(session_path, {"task_id": task_id}, "tester", f"legacy-session-{task_type}", 201)
            session_id = session["session_id"]
            rejected = write(f"{session_path}/{session_id}/executions", {"version": session["version"]},
                             "tester", f"legacy-execution-{task_type}", 403)
            assert rejected["detail"]["code"] == "tester_write_task_forbidden"
            if os.environ.get("STAGE2_RUNTIME_HTTP") == "1":
                execution_id = f"legacy-{task_type}-{run_id}"
                sql(f"""
                    INSERT INTO agent_execution(execution_id, session_id, agent_id, task_id, node_id, attempt, status,
                        runtime_provider_id) VALUES ('{execution_id}', '{session_id}', '{agents["tester"]}',
                        '{task_id}', '{nodes["tester"]}', 1, 'queued', 'opencode');
                """)
                publish = write(f"/tasks/{task_id}/node-dispatches", {
                    "execution_id": execution_id, "task_version": task["version"], "base_commit": base,
                }, "owner", f"legacy-publish-{task_type}", 409)
                assert publish["detail"]["code"] == "execution_not_dispatchable"
                lease = expect(post(f"/api/nodes/{nodes['tester']}/tasks/{task_id}/lease", {
                    "execution_id": execution_id, "task_version": task["version"], "spec_revision_id": revision,
                    "worktree_path": str(work), "branch_name": "task/legacy", "base_commit": base,
                }, devices["tester"], f"legacy-claim-{task_type}"), 403)
                assert lease["detail"]["code"] == "tester_write_task_forbidden"

        bug_body = {
            "title": "折扣金额计算错误", "reproduction_steps": "满 100 元订单查看折扣",
            "expected_result": "显示 90 元", "actual_result": "显示 100 元",
            "tested_commit_sha": base, "tester_agent_id": agents["tester"], "evidence": ["账单截图编号 TEST-1"],
        }
        write(f"{prefix}/issues", bug_body, "developer", "wrong-reporter", 403)
        write(f"{prefix}/issues", dict(bug_body, tested_commit_sha="b" * 40), "tester", "missing-git-commit", 422)
        bug = write(f"{prefix}/issues", bug_body, "tester", "report", 201)
        bug_id = bug["bug_id"]
        bug_path = f"/issues/{bug_id}"
        assert write(f"{prefix}/issues", bug_body, "tester", "report", 201) == bug
        assert bug["status"] == "ASSIGNED" and bug["developer_agent_id"] == agents["developer"]
        write(f"{bug_path}/close", {"version": 1}, "tester", "too-early", 409)

        def detail():
            return expect(get(f"/api{bug_path}", tokens["tester"]), 200)

        def execute_task(role, task_id, handoff_id, checkout, branch, base_commit, result, label, external_session_id=None):
            session = write(f"/agents/{agents[role]}/sessions", {
                "task_id": task_id, "external_session_id": external_session_id or f"session-{label}",
                "recovery_summary": "真实 Worktree",
            }, role, f"session-{label}", 201)
            session_id = session["session_id"]
            execution_path = f"/agents/{agents[role]}/sessions/{session_id}/executions"
            write(execution_path, {"version": 1}, role, f"before-accept-{label}", 409)
            handoff = f"/handoffs/{handoff_id}/respond"
            if label == "fix1":
                feedback = write(handoff, {"version": 2, "response": "REQUEST_INFO", "reason": "需要订单示例"},
                                 role, "request-info")
                assert feedback["version"] == 3 and feedback["status"] == "assigned"
                version = 3
            else:
                version = 2
            accepted = write(handoff, {"version": version, "response": "ACCEPT"}, role, f"accept-{label}")
            assert accepted["status"] == "accepted"
            execution = write(execution_path, {"version": 1}, role, f"execution-{label}", 201)
            execution_id = execution["execution_id"]
            events_path = f"/api/nodes/{nodes[role]}/events/batch?executionId={execution_id}"
            events = [{"event_key": f"{label}-finished", "sequence_no": 1 if label.endswith("1") else 2,
                       "event_type": "execution.finished", "payload": {"phase": label}}]
            expect(post(events_path, events, devices["tester" if role == "developer" else "developer"],
                        f"wrong-node-{label}"), 401)
            assert expect(post(events_path, events, devices[role], f"events-{label}"), 200)["accepted"] == 1
            assert expect(post(events_path, events, devices[role], f"replay-{label}"), 200)["accepted"] == 0
            assert git(checkout, "rev-parse", "HEAD") == result
            lease_path = f"/api/nodes/{nodes[role]}/tasks/{task_id}/lease"
            lease_data = {
                "execution_id": execution_id, "task_version": accepted["version"],
                "spec_revision_id": revision, "worktree_path": str(checkout),
                "branch_name": branch, "base_commit": base_commit,
            }
            if os.environ.get("STAGE2_RUNTIME_HTTP") == "1":
                dispatch = write(f"/tasks/{task_id}/node-dispatches", {
                    "execution_id": execution_id, "task_version": accepted["version"], "base_commit": base_commit,
                }, "owner", f"publish-{label}", 201)
                node_path = f"/api/nodes/{nodes[role]}/dispatches"
                assert any(row["dispatch_id"] == dispatch["dispatch_id"]
                           for row in expect(get(node_path, devices[role]), 200))
                blocked = expect(post(lease_path, lease_data, devices[role], f"before-ack-{label}"), 409)
                assert blocked["detail"]["code"] == "dispatch_not_acknowledged"
                expect(post(f"{node_path}/{dispatch['dispatch_id']}/acknowledge",
                            {"version": dispatch["version"]}, devices[role], f"ack-{label}"), 200)
                lease = expect(post(lease_path, lease_data, devices[role], f"lease-{label}"), 200)
                finish_path = f"{lease_path}/{lease['lease_id']}/finish"
                expect(post(finish_path, {"version": lease["version"], "status": "succeeded",
                                         "commit_sha": result}, devices[role],
                            f"finish-{label}"), 200)
            else:
                # 中心服务独立回归中，由节点执行器负责写入的字段通过真实 Git checkout 结果提供。
                sql(f"""
                    UPDATE agent_execution SET status = 'succeeded', commit_sha = '{result}', finished_at = now()
                    WHERE execution_id = '{execution_id}';
                    INSERT INTO worktree (worktree_id, task_id, agent_id, node_id, path, branch_name,
                                          base_commit, head_commit, status)
                    VALUES ('TREE-{execution_id}', '{task_id}', '{agents[role]}', '{nodes[role]}', '{checkout}',
                            '{branch}', '{base_commit}', '{result}', 'submitted');
                """)
            for resource, identity in (("tasks", task_id), ("handoffs", handoff_id),
                                       ("sessions", session_id), ("executions", execution_id)):
                timeline = expect(get(f"/api/{resource}/{identity}/timeline", tokens[role]), 200)
                assert timeline["items"] and timeline["source_status"] == "live"
            return execution_id

        previous = base
        for round_no in (1, 2):
            iteration = detail()["iterations"][-1]
            assert iteration["iteration_no"] == round_no and iteration["developer_agent_id"] == agents["developer"]
            iteration_id = iteration["iteration_id"]
            fix_branch = f"task/fix-{round_no}"
            fix_dir = work / f"fix-{round_no}"
            git(work, "worktree", "add", "-q", "-b", fix_branch, str(fix_dir), previous)
            fix_session = None
            discount = 5 if round_no == 1 else 10
            amount = 100 - discount
            discount_file = fix_dir / "discount.txt"
            if tool_edit:
                fix_session, written = infer(
                    fix_dir,
                    f"Call the write tool for the file {discount_file.resolve()} with content {amount} followed by a newline. After writing, say done.",
                    edit_file=discount_file)
                assert written == amount, f"修复金额错误，文件内容为 {written}"
                assert git(fix_dir, "status", "--short") == "M discount.txt"
            elif infer:
                fix_session, proposed = infer(
                    fix_dir, f"Solve the subtraction 100 - {discount}. Reply with the number only.")
                assert proposed == amount, f"修复金额错误，模型返回 {proposed}"
                amount = proposed
            if not tool_edit:
                discount_file.write_text(f"{amount}\n", encoding="utf-8")
            sha = git_commit(fix_dir, f"修复折扣 {round_no}")
            git(work, "push", "-q", str(mirror), f"HEAD:refs/heads/base-{round_no}",
                f"{fix_branch}:refs/heads/{fix_branch}")
            fix = execute_task("developer", iteration["fix_task_id"], iteration["fix_handoff_id"],
                               fix_dir, fix_branch, previous, sha, f"fix{round_no}", fix_session)
            fix_path = f"{bug_path}/iterations/{iteration_id}/submit-fix"
            fix_body = {"version": detail()["version"], "execution_id": fix, "commit_sha": sha,
                        "root_cause": "折扣金额未更新", "fix_summary": "调整折扣计算", "developer_test_result": "计算用例通过"}
            write(fix_path, dict(fix_body, execution_id="absent"), "developer", f"missing-run-{round_no}", 409)
            write(fix_path, fix_body, "developer", f"fix-result-{round_no}")

            iteration = detail()["iterations"][-1]
            test_dir = work / f"test-{round_no}"
            git(work, "worktree", "add", "-q", "--detach", str(test_dir), sha)
            actual = int((test_dir / "discount.txt").read_text(encoding="utf-8").strip())
            assert actual == amount
            retest_session = None
            distance = actual - 90
            if infer:
                retest_session, reported = infer(test_dir, f"Calculate {actual} minus 90. Output only the number.")
                assert reported == distance, f"复测差值错误，模型返回 {reported}"
                distance = reported
            retest = execute_task("tester", iteration["retest_task_id"], iteration["retest_handoff_id"],
                                  test_dir, "HEAD", sha, sha, f"retest{round_no}", retest_session)
            retest_path = f"{bug_path}/iterations/{iteration_id}/submit-retest"
            retest_body = {"version": detail()["version"], "execution_id": retest, "commit_sha": sha,
                           "passed": distance == 0, "retest_result": f"重新计算折扣，差值 {distance} 元",
                           "rejection_reason": f"金额仍为 {actual} 元" if distance else None}
            write(retest_path, retest_body, "developer", f"false-tester-{round_no}", 403)
            write(retest_path, dict(retest_body, commit_sha=base), "tester", f"wrong-commit-{round_no}", 422)
            result = write(retest_path, retest_body, "tester", f"retest-result-{round_no}")
            assert result["status"] == ("REOPENED" if round_no == 1 else "VERIFYING")
            previous = sha

        version = detail()["version"]
        write(f"{bug_path}/close", {"version": version}, "developer", "close-wrong", 403)
        write(f"{bug_path}/close", {"version": version - 1}, "tester", "close-stale", 409)
        assert write(f"{bug_path}/close", {"version": version}, "tester", "close")["status"] == "CLOSED"
        assert [row["status"] for row in detail()["iterations"]] == ["FAILED", "CLOSED"]
        expect(get(f"/api{bug_path}", tokens["outsider"]), 404)
        timeline = expect(get(f"/api{bug_path}/timeline", tokens["tester"]), 200)["items"]
        assert {"bug.retest_failed", "bug.retest_passed", "bug.closed"} <= {row["status"] for row in timeline}
        assert len({row["execution_id"] for row in detail()["evidence"] if row["execution_id"]}) == 4

        task = write(f"{prefix}/tasks", {"title": "交接超时验证", "task_type": "testing",
                                         "acceptance_criteria": "验证超时"}, "owner", "timeout-task", 201)
        task_id = task["task_id"]
        assignment = write(f"/tasks/{task_id}/reassign", {"version": 1, "assignee_member_id": actors["tester"],
                           "acceptance_criteria": "验证超时", "due_at": "2000-01-01T00:00:00Z"}, "owner", "assign-expired")
        handoff_path = "/handoffs/" + assignment["handoff_id"]
        write(f"{handoff_path}/respond", {"version": 2, "response": "ACCEPT"}, "tester", "accept-expired", 409)
        timeout = write(f"{handoff_path}/timeout", {"version": 2, "reason": "等待期结束"}, "owner", "timeout")
        takeover = write(f"{handoff_path}/takeover", {"version": timeout["version"], "reason": "负责人介入"},
                         "owner", "takeover")
        assert takeover["status"] == "assigned" and takeover["assignee_member_id"] == actors["owner"]
        expect(get(f"/api/issues?project_id={project_id}", tokens["viewer"]), 200)
        expect(get(f"/api/issues?project_id={project_id}", tokens["outsider"]), 404)
    print("中心协作、两轮真实 Git 修复与复测、设备鉴权、幂等和交接超时通过。")


if __name__ == "__main__":
    if len(sys.argv) == 3:
        configure(sys.argv[1], sys.argv[2], os.environ["POSTGRES_PASSWORD"])
    run()
