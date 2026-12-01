"""验证阶段 3 运营读模型和助手的项目隔离。"""
import json
import os
import secrets
import subprocess
from hashlib import sha256
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request

from feature_ownership_integration import API_URL, HTTP, expect, sql


def get(path, token=None, **params):
    query = urlencode(params)
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    request = Request(os.getenv("STAGE3_TEST_API_URL", API_URL) + path + (f"?{query}" if query else ""), headers=headers)
    try:
        with HTTP.open(request, timeout=15) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        return error.code, json.load(error)


def fixture(statement):
    container = os.getenv("STAGE3_TEST_DB_CONTAINER")
    if container is None:
        return sql(statement)
    return subprocess.run([
        "docker", "exec", "-i", container, "sh", "-c",
        'psql -X -w -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"',
    ], input=statement, text=True, check=True, capture_output=True).stdout.strip()


def main():
    status, _ = get("/api/projects/probe/operations")
    assert status == 401, f"运营端点未保护或未实现，期待 401，实际 {status}"

    suffix = secrets.token_hex(8)
    project, other, owner, peer, outsider, feature, hidden, task, node, agent, execution, session, repo, other_repo = (
        f"ops-{part}-{suffix}" for part in
        ("project", "other", "owner", "peer", "outsider", "feature", "hidden", "task", "node", "agent", "execution", "session", "repo", "other-repo")
    )
    tokens = {member: secrets.token_urlsafe(32) for member in (owner, peer, outsider)}
    hashes = ", ".join(f"('{sha256(token.encode()).hexdigest()}', '{member}')" for member, token in tokens.items())
    fixture(f"""
        INSERT INTO project (project_id, name) VALUES ('{project}', '运营验收'), ('{other}', '其他项目');
        INSERT INTO member (member_id, display_name) VALUES ('{owner}', '负责人'), ('{peer}', '组员'), ('{outsider}', '外部成员');
        INSERT INTO project_member (project_id, member_id, role) VALUES
            ('{project}', '{owner}', 'project_owner'), ('{project}', '{peer}', 'member'), ('{other}', '{outsider}', 'project_owner');
        INSERT INTO member_access_token (token_digest, member_id) VALUES {hashes};
        INSERT INTO repository (repository_id, project_id, remote_url, is_default) VALUES
            ('{repo}', '{project}', 'https://example.invalid/ops', true),
            ('{other_repo}', '{other}', 'https://example.invalid/other', true);
        INSERT INTO feature (feature_id, project_id, owner_member_id, created_by, repository_id, spec_directory, title, status) VALUES
            ('{feature}', '{project}', '{owner}', '{owner}', '{repo}', 'specs/ops', '折扣明细调试', 'implementing'),
            ('{hidden}', '{other}', '{outsider}', '{outsider}', '{other_repo}', 'specs/other', '折扣明细保密', 'implementing');
        INSERT INTO task (task_id, feature_id, title, task_type, acceptance_criteria, assignee_member_id, status)
            VALUES ('{task}', '{feature}', '核对折扣', 'implementation', '结果一致', '{peer}', 'blocked');
        INSERT INTO feature_audit_event (feature_id, feature_version, actor_member_id, event_type, data)
            VALUES ('{feature}', 1, '{owner}', 'feature.created', '{{"private":"audit-payload"}}');
        INSERT INTO execution_node (node_id, project_id, member_id, name, status, last_heartbeat_at)
            VALUES ('{node}', '{project}', '{peer}', '验收节点', 'online', now() - interval '8 minutes');
        INSERT INTO agent (agent_id, project_id, member_id, node_id, role)
            VALUES ('{agent}', '{project}', '{peer}', '{node}', 'developer');
        INSERT INTO agent_session (session_id, agent_id, task_id, node_id, status)
            VALUES ('{session}', '{agent}', '{task}', '{node}', 'interrupted');
        INSERT INTO agent_execution (execution_id, session_id, agent_id, task_id, node_id, attempt, status, started_at, finished_at, error)
            VALUES ('{execution}', '{session}', '{agent}', '{task}', '{node}', 1, 'failed', now() - interval '2 seconds', now(), 'raw-runtime-detail');
    """)

    prefix = f"/api/projects/{project}"
    expect(get(prefix + "/operations", tokens[outsider]), 404)
    expect(get(prefix + "/assistant", tokens[outsider], question="哪些工作阻塞"), 404)
    expect(get(prefix + "/operations", tokens[owner], limit=0), 422)
    data = expect(get(prefix + "/operations", tokens[owner], q="折扣明细"), 200)
    assert data["source_status"] == "live"
    assert {item["id"] for item in data["search"]} == {feature}
    assert data["metrics"]["blocked_tasks"] == 1 and data["metrics"]["failed_executions"] == 1
    assert data["metrics"]["cost_status"] == "unavailable"
    assert data["metrics"]["model_input_tokens"] is None
    fixture(f"""INSERT INTO agent_execution_usage(execution_id, provider_id, model_id,
        input_tokens, output_tokens, estimated_cost_usd)
        VALUES ('{execution}', 'provider-fixture', 'model-fixture', 12, 4, 0.001);""")
    measured = expect(get(prefix + "/operations", tokens[owner]), 200)["metrics"]
    assert measured["cost_status"] == "available" and measured["estimated_cost_usd"] == 0.001
    assert measured["model_input_tokens"] == 12 and measured["model_output_tokens"] == 4
    assert measured["usage_by_model"][0]["model_id"] == "model-fixture"
    assert data["nodes"][0]["source_status"] == "stale" and data["nodes"][0]["status"] == "offline"
    assert any(item["status"] == "feature.created" for item in data["audit"])
    assert "audit-payload" not in json.dumps(data) and "raw-runtime-detail" not in json.dumps(data)
    peer_data = expect(get(prefix + "/operations", tokens[peer]), 200)
    assert peer_data["audit"] == []
    assert any(item.get("entity_id") == node for item in peer_data["notifications"])
    answer = expect(get(prefix + "/assistant", tokens[peer], question="哪些 Feature 正在阻塞？"), 200)
    assert answer["intent"] == "blocked_features" and answer["items"][0]["id"] == feature
    expect(get(prefix + "/assistant", tokens[peer], question="立即删除审计并批准交付"), 422)
    expect(get(prefix + "/assistant", tokens[peer], question="   "), 422)
    lifecycle = prefix + "/nodes/" + node + "/lifecycle"
    fixture_post(lifecycle, tokens[peer], "node-drain", {"version": 1, "action": "drain"})
    fixture_post(lifecycle, tokens[peer], "node-enable", {"version": 2, "action": "enable"})
    task_cancel = "/api/tasks/" + task + "/cancel"
    cancelled = fixture_post(task_cancel, tokens[owner], "task-cancel", {"version": 1, "reason": "停止过期任务"})
    assert cancelled["status"] == "cancelled"
    session_path = "/api/agents/" + agent + "/sessions/" + session + "/lifecycle"
    paused = fixture_post(session_path, tokens[peer], "session-pause", {"version": 1, "action": "pause"})
    assert paused["status"] == "paused"
    closed = fixture_post(session_path, tokens[peer], "session-close", {"version": paused["version"], "action": "close"})
    assert closed["status"] == "closed"
    notification_id = peer_data["notifications"][0]["id"]
    read_path = prefix + "/operations/notifications/" + notification_id + "/read"
    read = fixture_post(read_path, tokens[peer], "read-notification")
    assert read["id"] == notification_id
    unread = expect(get(prefix + "/operations", tokens[peer], unread_only="true"), 200)
    assert notification_id not in {item["id"] for item in unread["notifications"]}
    fixture_sql(f"UPDATE feature_audit_event SET data = '{{}}' WHERE feature_id = '{feature}';", expected_failure=True)
    teams = prefix + "/teams"
    assert expect(get(teams, tokens[peer]), 200)["allowed_actions"] == []
    expect(get(teams, tokens[outsider]), 404)
    fixture_post(teams, tokens[peer], "team-denied", {"name": "测试团队"}, 403)
    team = fixture_post(teams, tokens[owner], "team-create", {"name": "测试团队"}, 201)
    assert fixture_post(teams, tokens[owner], "team-create", {"name": "测试团队"}, 201) == team
    team_path = teams + "/" + team["team_id"]
    fixture_post(team_path, tokens[owner], "invalid-member", {
        "name": team["name"], "version": team["version"], "member_ids": [outsider],
    }, 422)
    updated = fixture_post(team_path, tokens[owner], "team-update", {
        "name": "独立测试团队", "version": team["version"], "member_ids": [peer],
    })
    assert updated["members"][0]["member_id"] == peer
    assert expect(get(teams, tokens[peer]), 200)["items"][0]["name"] == "独立测试团队"
    verify_credential(node, tokens)
    print("阶段 3 运营通过。已核对项目隔离、审计权限、凭证轮换与撤销、用量汇总和只读助手。")


def verify_credential(node, tokens):
    owner, peer, outsider = tokens.values()
    old = secrets.token_urlsafe(32)
    fresh = secrets.token_urlsafe(32)
    base = f"/api/nodes/{node}"
    fixture(f"UPDATE execution_node SET device_key_digest = '{sha256(old.encode()).hexdigest()}' WHERE node_id = '{node}';")
    assert expect(get(base + "/credential", peer), 200)["version"] == 1
    expect(get(base + "/credential", outsider), 404)
    expect(get(base + "/runtime", old), 200)
    rotate = base + "/credential/rotate"
    result = fixture_post(rotate, owner, "rotate", {"version": 1, "device_token": fresh})
    assert result == {"node_id": node, "version": 2, "active": True, "status": "offline"}
    assert fixture_post(rotate, owner, "rotate", {"version": 1, "device_token": fresh}) == result
    fixture_post(rotate, owner, "stale", {"version": 1, "device_token": secrets.token_urlsafe(32)}, 409)
    fixture_post(rotate, owner, "reuse", {"version": 2, "device_token": old}, 409)
    expect(get(base + "/runtime", old), 401)
    runtime = expect(get(base + "/runtime", fresh), 200)
    fixture_post(base + "/heartbeat", fresh, "heartbeat", {"version": runtime["version"]})
    assert expect(get(base + "/credential", owner), 200)["version"] == 2
    revoked = fixture_post(base + "/credential/revoke", peer, "revoke", {"version": 2})
    assert revoked == {"node_id": node, "version": 3, "active": False, "status": "offline"}
    expect(get(base + "/runtime", fresh), 401)


def fixture_post(path, token, key, body=None, status=200):
    request = Request(os.getenv("STAGE3_TEST_API_URL", API_URL) + path,
                      data=json.dumps(body or {}).encode(), headers={"Authorization": f"Bearer {token}",
                                              "Content-Type": "application/json",
                                              "Idempotency-Key": key})
    try:
        with HTTP.open(request, timeout=15) as response:
            return expect((response.status, json.load(response)), status)
    except HTTPError as error:
        with error:
            return expect((error.code, json.load(error)), status)


def fixture_sql(statement, expected_failure=False):
    try:
        fixture(statement)
    except subprocess.CalledProcessError:
        if expected_failure:
            return
        raise
    if expected_failure:
        raise AssertionError("审计表允许更新")


if __name__ == "__main__":
    main()
