# 阶段 2 API 设计

管理端通过 `Authorization: Bearer <token>` 访问中心服务。写操作附带 1–128 个可见 ASCII 字符的 `Idempotency-Key`。错误响应包含 `detail.code`、`detail.message` 和可选的 `detail.field`。

## 规范一致性

| 方法与路径 | 参数 | 权限及结果 |
| --- | --- | --- |
| `POST /api/features/{featureId}/spec-analysis` | 路径 `featureId`。JSON 中 `revision_id` 为必填非空字符串，最多 64 字符 | 有写权限的项目成员分析该 Feature 当前待审批或已批准的修订。成功返回 HTTP 201。相同成员、修订和幂等键重放同一报告 |
| `GET /api/features/{featureId}/spec-analysis` | 可选查询参数 `revision_id` | 活跃项目成员读取报告。省略该参数时读取当前批准修订。提供该参数时可以读取指定的当前候选修订。成功返回 HTTP 200 |

请求示例

```json
{"revision_id":"SPEC-9d948a51696d4ee9932c42c79cac082e"}
```

响应示例

```json
{
  "report_id": "REPORT-16af2766a5e44b9ba229090afb78c85c",
  "feature_id": "FEAT-9ca4c5ecebee450db66d595483e90111",
  "revision_id": "SPEC-9d948a51696d4ee9932c42c79cac082e",
  "revision_status": "pending_approval",
  "commit_sha": "67848d3c424888d0c16a0282954a1fcccf84e234",
  "analyzed_by": "member-zhang",
  "status": "blocked",
  "finding_count": 1,
  "analyzed_at": "2026-11-30T14:35:10.010242Z",
  "findings": [{
    "rule_id": "TASK_DUPLICATE",
    "severity": "error",
    "file_path": "specs/example/tasks.md",
    "line_number": 9,
    "task_id": "T001",
    "message": "任务 ID 重复",
    "blocking": true
  }]
}
```

`analyzed_at` 为 UTC 时间，`findings` 始终为数组。文件级发现的 `task_id` 为空字符串，行号从 1 开始。`revision_status` 为所查修订的状态。报告存在任一阻断项时为 `blocked`，否则为 `passed`。

| 规则 ID | 严重性 | 校验对象 |
| --- | --- | --- |
| `TASKS_MISSING` | error | 任务文件中未匹配任何 Spec Kit Markdown 任务行 |
| `TASK_DUPLICATE` | error | 重复的任务 ID |
| `TASK_ACCEPTANCE_MISSING` | error | 任务行及其缩进说明中缺少验收标记 |
| `TASK_NUMBER_DRIFT` | warning | 唯一任务 ID 与从 T001 开始的顺序不符 |
| `DEPENDENCY_UNRESOLVED` | error | 依赖区段或任务依赖说明引用不存在的任务，或任务依赖自身 |
| `SPEC_ACCEPTANCE_MISSING` | error | 规范缺少验收标记 |
| `REQUIREMENT_UNMAPPED` | warning | 规范条目未被任何任务文本引用 |

| HTTP 状态 | 错误码 | 场景 |
| --- | --- | --- |
| 401 | `invalid_token` | 成员令牌无效、撤销或过期 |
| 403 | `spec_analysis_forbidden` | 只读成员尝试生成分析 |
| 404 | `feature_not_found` | Feature 不存在或当前成员无项目权限 |
| 404 | `revision_not_found` | 生成时提交其他 Feature 的修订或不存在的修订 |
| 404 | `report_not_found` | 当前修订尚无报告 |
| 409 | `revision_not_approved` | 默认查询时当前 Feature 尚无批准修订 |
| 409 | `invalid_revision_state` | 指定的修订已被替换、已退回或不属于 Feature |
| 409 | `spec_analysis_required` | 项目启用门禁，批准操作尚无当前候选报告 |
| 409 | `spec_analysis_blocked` | 项目启用门禁，当前候选报告有阻断项 |
| 422 | `spec_file_too_large` 或 `invalid_spec_encoding` | 任一规范文件超过 256 KiB 或使用非 UTF-8 编码 |
| 503 | `mirror_unavailable` 或 `git_unavailable` | 已登记的 Git 镜像或读取操作不可用 |

## 管理台查询

| 方法与路径 | 请求 | 响应 |
| --- | --- | --- |
| `GET /api/{issues,handoffs,executions,sessions,nodes,retries}` | `project_id` 必填。管理台使用 `limit=20` | `items`、`updated_at`、`source_status` |
| `GET /api/issues/{bugId}` | 路径参数 `bugId` | Bug 字段、`iterations`、`evidence`、`allowed_actions` |
| `GET /api/{issues,handoffs,sessions,executions}/{id}/timeline` | 路径参数为该记录 ID。默认 `limit=50` | `items`、`updated_at`、`source_status`。事件字段含 `source`、`id`、`status`、`occurred_at` |

管理台在范围表单中接收项目 ID 和成员令牌，规范一致性视图另需 Feature ID。应用范围后按授权项目查询。点击记录编号查看详情，点击刷新重新请求该项目列表。节点和交接记录的逐条 `source_status` 可提示过期。初次进入显示输入提示，无数据时显示空状态，失败时显示 API 返回的业务错误。

## 工作台与任务

| 方法与路径 | 参数 | 结果 |
| --- | --- | --- |
| `GET /api/dashboard/me` | `project_id` 必填 | 当前成员、项目角色、来源时间和六项数量。数量包括负责及待接收的 Feature、指派及委派任务、待验收任务和待审批规范 |
| `GET /api/features` | `project_id` 必填，`owner_member_id=me` 可选 | 分页列表，含 `items`、`next_cursor`、`updated_at` 和 `source_status` |
| `GET /api/tasks` | `project_id` 必填，可按 `feature_id` 或 `view` 筛选 | 任务分页列表。`view` 可取 `assigned_to_me`、`delegated_by_me` 或 `verify_by_me` |
| `GET /api/features/{id}` | Feature ID | Feature 字段、`current_revision` 和 `allowed_actions` |
| `GET /api/tasks/{id}` | Task ID | 任务字段、最近交接、证据、结果历史和 `allowed_actions` |

列表的 `limit` 默认为 20，最大 100。下一页使用上一页返回的 `next_cursor`。项目外成员读取列表和详情收到 404。写操作沿用 [Feature 契约](../specs/002-feature-ownership/contracts/features.md) 和 [规范审批契约](../specs/003-spec-approval/contracts/spec-revisions.md)。

## 节点派发、租约和事件

| 方法与路径 | 载荷与身份 | 结果 |
| --- | --- | --- |
| `POST /api/tasks/{taskId}/node-dispatches` | Feature 负责人提交 `execution_id`、`task_version` 和完整 `base_commit` | 201，返回派发记录，包含目标节点 ID、仓库 ID 和规范修订 ID |
| `GET /api/nodes/{nodeId}/dispatches` | 所属设备令牌 | 返回设备可见派发，最多 100 条，按创建时间及 ID 排序 |
| `POST /api/nodes/{nodeId}/dispatches/{dispatchId}/acknowledge` | 目标设备提交派发 `version` | 200，第一次确认产生 `acknowledged_at` 并递增版本 |
| `POST /api/nodes/{nodeId}/tasks/{taskId}/lease` | 目标设备提交 `execution_id`、`task_version`、`worktree_path`、`branch_name`、`base_commit`。正式实施提交 `spec_revision_id` | 200，返回租约 ID、版本、截止时间和工作区引用 |
| `POST /api/nodes/{nodeId}/tasks/{taskId}/lease/{leaseId}/session` | 目标设备提交租约版本及 `external_session_id` | 返回当前租约，持久化原会话映射 |
| `POST /api/nodes/{nodeId}/tasks/{taskId}/lease/{leaseId}/renew` | 目标设备提交租约版本 | 返回延长后的租约和新版本 |
| `POST /api/nodes/{nodeId}/tasks/{taskId}/lease/{leaseId}/finish` | 目标设备提交租约版本、`status` 和可选 `commit_sha`、`reason` | 执行状态为 `succeeded`、`failed` 或 `interrupted`，返回已结束租约 |
| `POST /api/nodes/{nodeId}/events/batch` | 目标设备提交 1–100 条记录，可用查询参数 `executionId` 绑定该设备的执行 | `received` 为本批数量，`accepted` 为新增数量。相同事件重放不增加数量 |
| `POST /api/nodes/{nodeId}/event-gaps` | 目标设备提交正整数 `first_sequence`、`last_sequence` | 返回 `status=manual` 和缺口结束序号 `through` |

事件字段为 `event_key`、正整数 `sequence_no`、`event_type`、可选 `payload` 和 RFC 3339 格式的 `occurred_at`。序号按设备分配。键、序号重复但执行或内容不同会返回 409 `event_sequence_conflict`。时间线用 `GET /api/{tasks,issues,handoffs,sessions,executions}/{id}/timeline` 查询，默认 50 条，项目外成员收到 404。

派发或领取时，旧版本返回 `version_conflict`，节点离线返回 `node_offline`，未确认派发返回 `dispatch_not_acknowledged`，已持有租约返回 `lease_conflict`，批准失效返回 `approved_baseline_required`，均使用 HTTP 409。仓库提交不存在返回 422 `invalid_commit`。OpenCode 失败作为持久化执行结果上报。查询重试记录时，`scheduled` 表示等待再次领取，第三次失败记录 `manual`，等待负责人处理。

测试 Agent 分配到实施或修复任务时，分配接口返回 422 `tester_write_task_forbidden`。已接受的历史分配在创建执行或设备领取时返回 403，中心发布派发时返回 409 `execution_not_dispatchable`。

## Bug 与复测

| 方法与路径 | 必填字段 | 权限和结果 |
| --- | --- | --- |
| `POST /api/features/{featureId}/issues` | `title`、`reproduction_steps`、`tested_commit_sha`、`tester_agent_id`、`evidence` | 测试 Agent 所属成员提交，返回 201 和 Bug。可选 `description`、`expected_result`、`actual_result`、`environment`。证据为 1–20 条文本 |
| `POST /api/issues/{id}/iterations/{iterationId}/submit-fix` | `version`、`execution_id`、`commit_sha`、`root_cause`、`fix_summary`、`developer_test_result` | 指定开发 Agent 所属成员提交，返回当前修复轮次及复测任务 |
| `POST /api/issues/{id}/iterations/{iterationId}/submit-retest` | `version`、`execution_id`、`commit_sha`、`passed`、`retest_result`。失败时还需 `rejection_reason` | 原测试 Agent 所属成员提交。通过进入 `VERIFYING`，失败时保留历史并建立下一轮 |
| `POST /api/issues/{id}/close` | `version` | 原测试 Agent 所属成员提交。通过轮次、提交和执行证据齐全时返回 `CLOSED` |
| `GET /api/issues/{id}/iterations` | Bug ID | 读取该 Bug 的轮次数组 |

创建示例为 `{"title":"折扣金额错误","reproduction_steps":"创建 100 元订单","tested_commit_sha":"67848d3c424888d0c16a0282954a1fcccf84e234","tester_agent_id":"agent-tester","evidence":["折扣用例执行记录"]}`。响应包含 `bug_id`、`feature_id`、`current_iteration`、`version`、`status` 和角色 ID。未找到可用开发 Agent 时状态为 `OPEN`，分配成功时为 `ASSIGNED`。

当前轮次不接受该操作时返回 409 `invalid_iteration_state`。缺少与已接收任务和 Worktree 关联的成功执行时返回 409 `execution_evidence_required`。复测提交与修复版本不同返回 422 `retest_commit_mismatch`。未经原测试身份验证的关闭请求返回 403 或 409。

### 节点提交 Bug 动作

目标设备在结束租约时，可随 `status=succeeded` 和完整的 `commit_sha` 提交 `bug_result`。三种动作只填其中一个。每种动作中的字段均必填，文本去除首尾空白后必须非空。标题最长 240 字符，其他文本字段最长 4,000 字符。

| 对象 | 字段 | 执行条件 |
| --- | --- | --- |
| `report` | `title`、`reproduction_steps`、`expected_result`、`actual_result`、`evidence` 均为字符串 | 已派发的测试 Agent 在分离头 Worktree 执行。预期值与实际值须不同 |
| `fix` | `root_cause`、`fix_summary`、`developer_test_result` 均为字符串 | 当前轮开发 Agent 在任务分支执行。本次执行的证据引用须指向派发基准上的一个真实变更提交 |
| `retest` | `actual_result` 为字符串，`close_requested` 为布尔值 | 原测试 Agent 在当前修复提交的分离头 Worktree 执行。平台比较观察值和原 Bug 预期。两者一致且请求关闭时记录复测证据后关闭，否则按复测结论进入等待关闭或重派 |

以下是复测结束的请求示例。

```json
{"version":1,"status":"succeeded","commit_sha":"67848d3c424888d0c16a0282954a1fcccf84e234","bug_result":{"retest":{"actual_result":"90","close_requested":true}}}
```

HTTP 200 返回结束后的原租约字段以及 `bug_id`。执行状态、业务变更和幂等响应在同一个事务内提交。同一节点、租约和幂等键可重试相同请求。身份、修订、提交和轮次由中心根据租约和派发匹配。证据和审计分别保存发起执行 ID 与节点、会话和 Agent 关联。

| HTTP 状态 | 错误码 | 处理方式 |
| --- | --- | --- |
| 403 | `bug_action_not_allowed` | 核对已确认派发、当前分配的 Agent 和原 OpenCode 会话 |
| 409 | `stale_spec_revision`、`approved_baseline_required` 或 `invalid_iteration_state` | 根据当前批准修订和 Bug 轮次重新准备执行 |
| 409 | `idempotency_conflict` | 使用原负载重试或核对当前操作状态 |
| 422 | `invalid_bug_result`、`invalid_bug_worktree`、`invalid_fix_commit` 或 `wrong_fix_base` | 核对结果字段、Git Worktree、修复基准和已发布的提交引用 |

模型输出无法解析时，节点提交 `status=failed`、`reason=invalid_bug_result`。中心拒绝业务结果时，节点使用 `bug_result_rejected` 结束该执行。两种情况均按既有执行重试流程处理。

## 阶段 3 质量与交付

| 方法与路径 | 请求 | 结果 |
| --- | --- | --- |
| `GET /api/features/{featureId}/delivery` | Feature ID | 项目成员读取候选、仓库、批准修订、目标分支和可执行动作 |
| `POST /api/features/{featureId}/deliveries` | Feature 的 `version`、完整 `candidate_sha`、`summary`、`test_plan`、`release_notes`、`rollback_plan` | 当前负责人登记，HTTP 201 返回草稿及门禁 |
| `GET /api/deliveries/{id}` | 交付 ID | 候选、Git 元数据、`checks`、`quality`、`risks`、`history`、`allowed_actions` |
| `POST /api/deliveries/{id}/quality` | 候选 `version`、`kind`、`execution_id`、`result`、`report_path`、`summary` | 具名成员登记本人测试、自动化或审查结果，HTTP 200 返回更新候选 |
| `POST /api/deliveries/{id}/risk` | 候选 `version`、`title`、`description`、`mitigation`，可加 `bug_id` | 负责人登记候选范围的待批风险，HTTP 200 返回更新候选 |
| `POST /api/deliveries/{id}/risk/{riskId}/decision` | 候选 `version`、`decision`、`reason` | 独立审批人批准或拒绝风险 |
| `POST /api/deliveries/{id}/{submit,approve,reject,integrate}` | 候选 `version`。退回还需 `reason` | 分别由负责人、独立审批人、独立审批人、项目负责人或管理员执行，HTTP 200 返回更新候选 |

提交哈希使用小写 40 或 64 位十六进制。质量类型为 `test`、`automation` 或 `review`，结果为 `passed` 或 `failed`，报告位置使用工作区相对路径。文本上限为 4,000 字符，风险标题上限 200，审批理由上限 1,000，报告路径上限 512。风险决策使用 `approve` 或 `reject`。

```json
{"version":3,"kind":"test","execution_id":"EXEC-123","result":"passed","report_path":"reports/discount.md","summary":"候选折扣结果为 90 元"}
```

门禁明细包含 `code`、`passed` 和 `detail`。HTTP 403 `delivery_role_required` 表示成员权限或职责独立性不符。HTTP 409 `delivery_gate_blocked`、`delivery_evidence_changed` 和 `delivery_branch_changed` 分别表示门禁未通过、送审快照失效和 Git 分支位置不符。HTTP 422 `quality_evidence_mismatch` 表示执行、候选、身份或工作区无法匹配。

## 阶段 3 项目运营

| 方法与路径 | 请求 | 响应 |
| --- | --- | --- |
| `GET /api/projects/{projectId}/operations` | 可选 `q`、`limit`、`unread_only` | 指标、节点、Agent、通知、审计、搜索、数据时间和来源。审计只对项目负责人、管理员或审批人可见 |
| `POST /api/projects/{projectId}/operations/notifications/{notificationId}/read` | 项目成员令牌、幂等键和通知 ID | 标为本人已读，返回 `id`、`read_at` |
| `GET /api/projects/{projectId}/assistant` | 必填 `question`，1 至 240 字符 | `intent`、`answer`、证据列表 `items`、数据时间和来源 |

运营列表默认 20 条、最多 100 条。搜索最长 160 字符。项目外访问收到 404，助手不支持的查询收到 422 `unsupported_question`。

| 方法与路径 | 参数及权限 | 结果 |
| --- | --- | --- |
| `POST /api/deliveries/{id}/ci-report` | 正整数 `version`、`total`，非负 `failures`，最长 80 字符 `run_id` 和 Base64 Ed25519 `signature`。负责人或项目管理员登记 | 候选不符或验签失败返回 422。最新有效报告全部通过才满足门禁 |
| `POST /api/deliveries/{id}/review-issues` | `version`、`execution_id`、`title`、`detail`、`severity`。独立审查成员登记，严重性为 `major` 或 `minor` | 追加候选中的发现，问题未关闭时阻断交付 |
| `POST /api/deliveries/{id}/review-issues/{issueId}/resolve` | `version`、`execution_id`、`resolution`。原审查成员以问题登记后的复审执行提交 | 更新问题和审计，旧执行返回 409 |
| `GET /api/projects/{projectId}/teams` | 项目成员 | 返回团队 `items`、具名 `members` 和 `allowed_actions` |
| `POST /api/projects/{projectId}/teams[/{teamId}]` | 项目负责人或管理员。创建必填 `name`，更新另传 `version` 和项目内的 `member_ids` | 创建 201，更新 200。名称最长 120 字符，最多登记 100 名成员 |
| `GET /api/nodes/{nodeId}/credential` | 所属成员或项目负责人、管理员 | 返回 `node_id`、独立凭证 `version`、`active`、`status` |
| `POST /api/nodes/{nodeId}/credential/{rotate,revoke}` | 同上。提交独立凭证 `version`，轮换另传 `device_token` | 原凭证立即失效，返回公开状态和新版本。旧版本或复用旧凭证返回 409 |

| `POST /api/projects/{projectId}/nodes/{nodeId}/lifecycle` | 项目负责人、管理员或节点所属成员提交 `version`、`action=drain|enable|disable` | 排空停止新的领取，启用恢复为离线等待心跳，停用拒绝活动执行并关闭设备访问。版本冲突返回 409 |
| `POST /api/agents/{agentId}/sessions/{sessionId}/lifecycle` | Agent 所属成员提交 `version`、`action=pause|close` | 无活动执行时更新会话状态并写审计。活动执行存在时返回 409 |
| `POST /api/tasks/{taskId}/cancel` | Feature 负责人提交 `version`、`reason` | 取消排队执行、活动租约和当前交接，任务进入 `cancelled` 并记录任务审计 |
