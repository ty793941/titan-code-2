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
