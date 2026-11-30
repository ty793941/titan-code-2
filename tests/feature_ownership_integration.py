"""在本地 Compose 环境验证 Feature 写入、权限与审计。"""
import hashlib
import json
import secrets
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = [
    "docker", "compose", "--env-file", "dashboard/deployment/.env.local",
    "-p", "agent-governance", "-f", "dashboard/deployment/docker-compose.yml",
]
HTTP = build_opener(ProxyHandler({}))
API_URL = "http://127.0.0.1:18080"


def sql(script):
    return subprocess.run(
        COMPOSE + [
            "exec", "-T", "db", "sh", "-c",
            'psql -X -w -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"',
        ], input=script, text=True, cwd=ROOT, check=True, capture_output=True,
    ).stdout.strip()


def post(path, body, token=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if key:
        headers["Idempotency-Key"] = key
    request = Request(f"{API_URL}{path}", data=json.dumps(body).encode(), headers=headers)
    try:
        response = HTTP.open(request, timeout=15)
    except HTTPError as error:
        response = error
    with response:
        return response.status, json.load(response)


def expect(call, status):
    assert call[0] == status, f"期望 HTTP {status}，实际 HTTP {call[0]}，响应 {call[1]}"
    return call[1]


def main():
    global API_URL
    if len(sys.argv) > 1:
        API_URL = f"http://127.0.0.1:{int(sys.argv[1])}"
    expect(post("/api/features", {"project_id": "probe", "owner_member_id": "probe",
                                  "title": "认证探测"}, key="anonymous"), 401)
    run_id = secrets.token_hex(8)
    project = f"test-project-{run_id}"
    other_project = f"test-other-{run_id}"
    pm, owner, outsider, peer = (f"test-{role}-{run_id}" for role in ("pm", "owner", "outside", "peer"))
    identities = (pm, owner, outsider, peer)
    tokens = {member: secrets.token_urlsafe(32) for member in identities}
    digests = {member: hashlib.sha256(token.encode()).hexdigest() for member, token in tokens.items()}
    sql(f"""
        INSERT INTO project (project_id, name)
        VALUES ('{project}', '成员责任测试'), ('{other_project}', '外部项目');
        INSERT INTO member (member_id, display_name) VALUES
        ('{pm}', '项目负责人'), ('{owner}', '接收人'), ('{outsider}', '外部成员'), ('{peer}', '同项目成员');
        INSERT INTO project_member (project_id, member_id, role) VALUES
        ('{project}', '{pm}', 'project_owner'), ('{project}', '{owner}', 'member'),
        ('{project}', '{peer}', 'member'), ('{other_project}', '{outsider}', 'project_owner');
        INSERT INTO repository (repository_id, project_id, remote_url, is_default) VALUES
        ('test-repository-{run_id}', '{project}', 'https://example.invalid/test-project.git', true);
        INSERT INTO member_access_token (member_id, token_digest) VALUES
        {", ".join(f"('{member}', '{digest}')" for member, digest in digests.items())};
    """)
    path = "/api/features"
    data = {"project_id": project, "owner_member_id": owner, "title": "Feature 权限测试"}
    expect(post(path, {k: v for k, v in data.items() if k != "owner_member_id"}, tokens[pm], "missing"), 422)
    bad_owner = expect(post(path, dict(data, owner_member_id=outsider), tokens[pm], "outside"), 422)
    assert bad_owner["detail"]["field"] == "owner_member_id"
    expect(post(path, dict(data, spec_directory="../secret"), tokens[pm], "unsafe-path"), 422)
    expect(post(path, data, tokens[owner], "wrong-role"), 403)
    with ThreadPoolExecutor(max_workers=2) as pool:
        first, second = pool.map(lambda _unused: post(path, data, tokens[pm], "create"), range(2))
    created = expect(first, 201)
    assert expect(second, 201) == created
    assert created["status"] == "pending_acceptance"
    assert created["owner_member_id"] == owner
    assert created["version"] == 1
    assert expect(post(path, dict(data, priority="normal"), tokens[pm], "create"), 201) == created
    assert created["spec_directory"] == f"specs/{created['feature_id'].lower()}"
    expect(post(path, dict(data, title="变更参数"), tokens[pm], "create"), 409)

    accept = f"{path}/{created['feature_id']}/accept"
    expect(post(accept, {"version": 1}, tokens[peer], "peer"), 403)
    expect(post(accept, {"version": 1}, tokens[outsider], "outside"), 404)
    accepted = expect(post(accept, {"version": 1}, tokens[owner], "accept"), 200)
    assert accepted["status"] == "specifying" and accepted["version"] == 2
    assert accepted["owner_member_id"] == owner
    assert expect(post(accept, {"version": 1}, tokens[owner], "accept"), 200) == accepted
    expect(post(accept, {"version": 1}, tokens[owner], "stale"), 409)
    audit = sql(f"""
        SELECT event_type || ':' || actor_member_id FROM feature_audit_event
        WHERE feature_id = '{created["feature_id"]}' ORDER BY feature_version;
    """)
    assert audit.splitlines() == [f"feature.created:{pm}", f"feature.accepted:{owner}"], audit
    sql(f"""
        UPDATE project_member SET active = false
        WHERE project_id = '{project}' AND member_id IN ('{owner}', '{pm}');
    """)
    expect(post(path, data, tokens[pm], "create"), 403)
    expect(post(accept, {"version": 1}, tokens[owner], "accept"), 404)
    print("Feature 创建、并发重放、权限撤销、接收、版本冲突与审计均通过。")


if __name__ == "__main__":
    main()
