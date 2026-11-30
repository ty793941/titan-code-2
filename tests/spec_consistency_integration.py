"""使用真实 Git 对象、HTTP 请求与 PostgreSQL 验证规范一致性和审批门禁。"""
import hashlib
import json
import os
import secrets
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.error import HTTPError
from urllib.request import Request

import feature_ownership_integration as common
from spec_approval_integration import commit, git


def get(path, token):
    request = Request(common.API_URL + path, headers={"Authorization": f"Bearer {token}"})
    try:
        response = common.HTTP.open(request, timeout=15)
    except HTTPError as error:
        response = error
    with response:
        return response.status, json.load(response)


def sql(statement):
    if os.environ.get("STAGE2_TEST_DB_CONTAINER"):
        return subprocess.run([
            "docker", "exec", "-i", os.environ["STAGE2_TEST_DB_CONTAINER"], "psql",
            "-X", "-w", "-At", "-v", "ON_ERROR_STOP=1", "-U", "governance", "-d", "agent_governance",
        ], input=statement, text=True, check=True, capture_output=True).stdout.strip()
    return common.sql(statement)


def main():
    common.API_URL = os.getenv("STAGE2_TEST_API_URL", common.API_URL)
    mirror_root = Path(os.getenv("STAGE2_TEST_MIRRORS", common.ROOT / "dashboard/deployment/repository-mirrors"))
    expect, post = common.expect, common.post
    run_id = secrets.token_hex(8)
    project, repo, owner, approver, outsider = (f"consistency-{part}-{run_id}" for part in
                                               ("project", "repo", "owner", "approver", "outsider"))
    tokens = {identity: secrets.token_urlsafe(32) for identity in (owner, approver, outsider)}
    values = ", ".join(f"('{actor}', '{hashlib.sha256(token.encode()).hexdigest()}')"
                       for actor, token in tokens.items())
    sql(f"""
        INSERT INTO project (project_id, name) VALUES ('{project}', '一致性审批测试');
        INSERT INTO member (member_id, display_name) VALUES
        ('{owner}', '项目负责人'), ('{approver}', '规范审批人'), ('{outsider}', '外部成员');
        INSERT INTO project_member (project_id, member_id, role) VALUES
        ('{project}', '{owner}', 'project_owner'), ('{project}', '{approver}', 'approver');
        INSERT INTO project_spec_approver VALUES ('{project}', '{approver}');
        INSERT INTO project_spec_analysis_policy VALUES ('{project}', true);
        INSERT INTO repository (repository_id, project_id, remote_url, is_default) VALUES
        ('{repo}', '{project}', 'https://example.invalid/spec-consistency.git', true);
        INSERT INTO member_access_token (member_id, token_digest) VALUES {values};
    """)
    feature = expect(post("/api/features", {"project_id": project, "owner_member_id": owner,
        "title": "一致性验收", "spec_directory": "specs/consistency"}, tokens[owner], "feature"), 201)
    prefix = f"/api/features/{feature['feature_id']}"
    expect(post(prefix + "/accept", {"version": 1}, tokens[owner], "accept"), 200)
    with TemporaryDirectory(prefix="spec-consistency-") as work:
        work = Path(work)
        git(work, "init", "-q")
        folder = work / "specs/consistency"
        folder.mkdir(parents=True)
        (folder / "spec.md").write_text("# 规范\n## 验收\n- FR-001 检查结果\n", encoding="utf-8")
        (folder / "plan.md").write_text("# 计划\n## 依赖\n- T999\n", encoding="utf-8")
        (folder / "tasks.md").write_text("- [ ] T001 建立任务\n- [ ] T001 再建一项\n- [ ] T003 验收 FR-001\n", encoding="utf-8")
        blocked_sha = commit(work, "准备存在阻断项的修订")
        (folder / "plan.md").write_text("# 计划\n", encoding="utf-8")
        (folder / "tasks.md").write_text("- [ ] T001 验收 FR-001\n", encoding="utf-8")
        passed_sha = commit(work, "修正规范问题")
        (folder / "plan.md").write_text("a" * (256 * 1024 + 1), encoding="utf-8")
        large_sha = commit(work, "加入超长规范文件")
        mirror_root.mkdir(parents=True, exist_ok=True)
        mirror = mirror_root / (hashlib.sha256(repo.encode()).hexdigest() + ".git")
        git(work, "clone", "--bare", "--no-local", "-q", ".", str(mirror))

    def submit(sha, version):
        body = dict(version=version, repository_id=repo, commit_sha=sha, **{
            name + "_path": f"specs/consistency/{name}.md" for name in ("spec", "plan", "tasks")
        })
        return expect(post(prefix + "/spec-revisions", body, tokens[owner], f"submit-{version}"), 201)["revision_id"]

    def approve(revision, version, status):
        return expect(post(f"{prefix}/spec-revisions/{revision}/decision", {
            "version": version, "decision": "approve"
        }, tokens[approver], "approve"), status)

    def analyze(revision, status=201):
        return expect(post(prefix + "/spec-analysis", {"revision_id": revision}, tokens[owner], "analyze"), status)

    blocked = submit(blocked_sha, 2)
    assert approve(blocked, 3, 409)["detail"]["code"] == "spec_analysis_required"
    blocked_report = analyze(blocked)
    assert analyze(blocked) == blocked_report
    assert blocked_report["status"] == "blocked" and blocked_report["revision_status"] == "pending_approval"
    assert {item["rule_id"] for item in blocked_report["findings"]} == {
        "TASK_DUPLICATE", "TASK_ACCEPTANCE_MISSING", "TASK_NUMBER_DRIFT", "DEPENDENCY_UNRESOLVED"
    }
    assert expect(get(prefix + f"/spec-analysis?revision_id={blocked}", tokens[owner]), 200) == blocked_report
    assert approve(blocked, 3, 409)["detail"]["code"] == "spec_analysis_blocked"
    expect(get(prefix + "/spec-analysis", tokens[owner]), 409)
    expect(get(prefix + "/spec-analysis", tokens[outsider]), 404)

    passed = submit(passed_sha, 3)
    result = analyze(passed)
    assert result["status"] == "passed" and result["findings"] == []
    approve(passed, 4, 200)
    approved = expect(get(prefix + "/spec-analysis", tokens[owner]), 200)
    assert approved["report_id"] == result["report_id"] and approved["revision_status"] == "approved"
    assert approved["commit_sha"] == passed_sha
    large = submit(large_sha, 5)
    assert analyze(large, 422)["detail"]["code"] == "spec_file_too_large"
    expect(get(prefix + "/spec-analysis", tokens[owner]), 409)
    assert expect(get(prefix + f"/spec-analysis?revision_id={passed}", tokens[owner]), 409)["detail"]["code"] == "invalid_revision_state"
    print("规范一致性 HTTP 回归通过")


if __name__ == "__main__":
    main()
