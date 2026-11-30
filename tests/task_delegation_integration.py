"""以真实审批和 Git 证据验证成员委派。"""
from feature_ownership_integration import expect, post
from spec_approval_integration import main


def delegation(prefix, tokens, owner, commit):
    executor = next(actor for actor in tokens if "-pm-" in actor)

    def create(label):
        task = expect(post(f"{prefix}/tasks", {
            "title": f"实施任务 {label}", "task_type": "implementation",
            "acceptance_criteria": "提供真实 Git 提交",
        }, tokens[owner], f"create-task-{label}"), 201)
        assert task["owner_member_id"] == owner
        path = f"/api/tasks/{task['task_id']}"
        assigned = expect(post(f"{path}/reassign", {
            "version": 1, "acceptance_criteria": task["acceptance_criteria"], "assignee_member_id": executor,
        }, tokens[owner], f"assign-{label}"), 200)
        handoff = f"/api/handoffs/{assigned['handoff_id']}/respond"
        expect(post(handoff, {"version": 2, "response": "ACCEPT"}, tokens[owner], f"wrong-{label}"), 403)
        accepted = expect(post(handoff, {"version": 2, "response": "ACCEPT"},
                               tokens[executor], f"accept-{label}"), 200)
        assert accepted["status"] == "accepted" and accepted["assignee_member_id"] == executor
        return path

    path = create("approval")
    expect(post(f"{path}/start", {"version": 3}, tokens[executor], "unapproved"), 409)
    later_path = create("stale")

    def check(approved):
        if not approved:
            blocked = expect(post(f"{later_path}/start", {"version": 3}, tokens[executor], "stale"), 409)
            assert blocked["detail"]["code"] == "approved_baseline_required"
            return
        started = expect(post(f"{path}/start", {"version": 3}, tokens[executor], "start"), 200)
        assert started["status"] == "in_progress" and started["spec_revision_id"]
        evidence = expect(post(f"{path}/evidence", {"version": 4, "commit_sha": commit},
                               tokens[executor], "evidence"), 201)
        submitted = expect(post(f"{path}/submit", {
            "version": 5, "summary": "实现已提交", "evidence_ids": [evidence["evidence_id"]],
        }, tokens[executor], "submit"), 200)
        assert submitted["status"] == "submitted" and submitted["result_version"] == 1
        verified = expect(post(f"{path}/verify", {
            "version": 6, "decision": "accept", "result_version": 1,
        }, tokens[owner], "verify"), 200)
        assert verified["status"] == "completed"
        confirmed = expect(post(f"{path}/confirm-integration", {
            "version": 7, "result_version": 1,
        }, tokens[owner], "confirm"), 200)
        assert confirmed["owner_confirmed_result_version"] == 1
        print("成员委派、基线门禁、真实提交证据、验收与纳入通过。")
    return check


if __name__ == "__main__":
    main(delegation)
