"""以真实 Git 提交和不同测试身份验证基线审批。"""
import hashlib
import secrets
import subprocess
import tempfile
from pathlib import Path

from feature_ownership_integration import ROOT, expect, post, sql


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()


def commit(repo, message):
    git(repo, "add", "specs")
    git(repo, "-c", "user.name=Spec Kit Test", "-c", "user.email=spec-kit@example.invalid",
        "commit", "-qm", message)
    return git(repo, "rev-parse", "HEAD")


def main(delegation_test=None):
    expect(post("/api/features/absent/spec-revisions", {
        "version": 1, "repository_id": "probe", "commit_sha": "a" * 40,
        "spec_path": "specs/probe/spec.md", "plan_path": "specs/probe/plan.md",
        "tasks_path": "specs/probe/tasks.md",
    }, key="auth"), 401)

    key = secrets.token_hex(8)
    project, repo, pm, owner, approver = (f"spec-{part}-{key}" for part in ("project", "repo", "pm", "owner", "approver"))
    identities = {actor: secrets.token_urlsafe(32) for actor in (pm, owner, approver)}
    token_values = ", ".join(f"('{actor}', '{hashlib.sha256(token.encode()).hexdigest()}')"
                             for actor, token in identities.items())
    sql(f"""
        INSERT INTO project (project_id, name) VALUES ('{project}', '规范审批测试');
        INSERT INTO member (member_id, display_name) VALUES
        ('{pm}', '项目负责人'), ('{owner}', '规范负责人'), ('{approver}', '规范审批人');
        INSERT INTO project_member (project_id, member_id, role) VALUES
        ('{project}', '{pm}', 'project_owner'), ('{project}', '{owner}', 'member'),
        ('{project}', '{approver}', 'approver');
        INSERT INTO project_spec_approver (project_id, member_id) VALUES ('{project}', '{approver}');
        INSERT INTO repository (repository_id, project_id, remote_url, is_default) VALUES
        ('{repo}', '{project}', 'https://example.invalid/spec-approval.git', true);
        INSERT INTO member_access_token (member_id, token_digest) VALUES {token_values};
    """)

    base = expect(post("/api/features", {
        "project_id": project, "owner_member_id": owner, "title": "审批基线",
        "spec_directory": "specs/baseline",
    }, identities[pm], "create"), 201)
    feature = base["feature_id"]
    prefix = f"/api/features/{feature}"
    expect(post(f"{prefix}/accept", {"version": 1}, identities[owner], "accept"), 200)

    work = Path(tempfile.mkdtemp(prefix="spec-approval-git-")).resolve()
    git(work, "init", "-q")
    folder = work / "specs/baseline"
    folder.mkdir(parents=True)
    (folder / "spec.md").write_text("# Spec\n")
    partial = commit(work, "仅规格")
    for name in ("plan", "tasks"):
        (folder / f"{name}.md").write_text(f"# {name}\n")
    first = commit(work, "审批材料")
    (folder / "spec.md").write_text("# Spec 2\n")
    second = commit(work, "调整规格")
    (folder / "plan.md").write_text("# Plan 3\n")
    third = commit(work, "再次调整")
    mirror = ROOT / "dashboard/deployment/repository-mirrors" / (hashlib.sha256(repo.encode()).hexdigest() + ".git")
    git(work, "clone", "--bare", "--no-local", "-q", ".", str(mirror))

    def submit(commit_sha, version, request_key, status=201, **changes):
        payload = dict(
            version=version, repository_id=repo, commit_sha=commit_sha,
            spec_path="specs/baseline/spec.md", plan_path="specs/baseline/plan.md",
            tasks_path="specs/baseline/tasks.md",
        )
        return expect(post(f"{prefix}/spec-revisions", dict(payload, **changes),
                           identities[owner], request_key), status)

    submit(partial, 2, "missing-file", 422)
    submit(first, 2, "foreign-path", 422, spec_path="../spec.md")
    submitted = submit(first, 2, "revision1")
    rev1 = submitted["revision_id"]
    task_context = None
    if delegation_test:
        task_context = delegation_test(prefix, identities, owner, first)
    assert submitted["feature_version"] == 3 and submitted["status"] == "pending_approval"
    assert submitted["approver_member_id"] == approver

    url1 = f"{prefix}/spec-revisions/{rev1}/decision"
    expect(post(url1, {"version": 3, "decision": "approve"}, identities[pm], "wrong"), 403)
    expect(post(url1, {"version": 3, "decision": "reject"}, identities[approver], "reason"), 422)
    rejected = expect(post(url1, {"version": 3, "decision": "reject", "reason": "补充验收场景"},
                           identities[approver], "reject"), 200)
    assert rejected["status"] == "rejected" and rejected["feature_status"] == "specifying"

    rev2 = submit(second, 4, "revision2")["revision_id"]
    url2 = f"{prefix}/spec-revisions/{rev2}/decision"
    approve = {"version": 5, "decision": "approve"}
    approval = expect(post(url2, approve, identities[approver], "approve"), 200)
    assert approval["status"] == "approved" and approval["feature_status"] == "implementing"
    assert expect(post(url2, approve, identities[approver], "approve"), 200) == approval
    if task_context:
        task_context(True)
    rev3 = submit(third, 6, "revision3")
    if task_context:
        task_context(False)
    assert rev3["status"] == "pending_approval" and rev3["feature_status"] == "specifying"
    expect(post(url2, {"version": 7, "decision": "approve"}, identities[approver], "old"), 409)

    history = sql(f"""
        SELECT a.decision FROM approval a JOIN feature_spec_revision r USING (revision_id)
        WHERE r.feature_id = '{feature}' ORDER BY a.decided_at;
    """)
    assert history.splitlines() == ["reject", "approve"]
    print("真实 Git 基线、文件归属、具名审批、退回、批准及旧批准失效均通过。")


if __name__ == "__main__":
    main()
