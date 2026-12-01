# 节点任务派发

中心使用 PostgreSQL。迁移顺序为 `schema.sql`、`runtime-node.sql`、`runtime-dispatch.sql` 和 `init-data.sql`，Compose 按此顺序执行。

1. 被分派的成员先接收任务，按既有会话接口创建执行尝试。实施或修复任务开始前须登记当前批准的规范修订。
2. Feature 负责人以成员凭证调用 `POST /api/tasks/{taskId}/node-dispatches`，请求包含 `Idempotency-Key`。请求体传入 `execution_id`、`task_version` 和 `base_commit`。中心在仓库镜像中核验提交，并把派发固定到该执行所绑定的节点。
3. 节点使用设备凭证轮询 `GET /api/nodes/{nodeId}/dispatches`。本地审批、Worktree 和模型校验通过后，节点调用 `POST /api/nodes/{nodeId}/dispatches/{dispatchId}/acknowledge`，携带派发 `version` 和幂等键，再从现有租约接口领取执行。
4. 中心执行时间线保留派发、设备确认、租约和执行结束事件。派发版本失效后，负责人检查任务状态并为更新后的任务登记执行尝试。

## 节点配置

以 `GOVERNANCE_NODE_ENABLED=true` 和 `--spring.main.web-application-type=none` 启动 Spring Boot 包。注册及认证继续使用 `NODE_CENTER_URL`、`NODE_ID`、`NODE_DEVICE_TOKEN` 和既有注册配置。启用轮询需要以下配置。

| 配置 | 用途 |
| --- | --- |
| `NODE_OPENCODE_URL` | 节点 OpenCode 环回地址 |
| `NODE_SPOOL_FILE` | 设备专用的持久事件队列，节点重启时继续使用同一文件 |
| `NODE_DISPATCH_APPROVALS_DIR` | 节点成员维护的本地授权文件目录 |
| `NODE_REPOSITORY_ID` | 节点授权的中心仓库 ID |
| `NODE_REPOSITORY` | 对应的本地 Git 仓库绝对路径 |
| `NODE_WORKTREE_ROOT` | 已授权 Worktree 的父目录 |
| `NODE_MODEL_PROVIDER`、`NODE_MODEL_ID` | 节点授权的模型服务和型号 |
| `NODE_MAX_CONCURRENT_TASKS` | 默认 `1`，设为 `2` 可在同一节点同时执行两个独立派发 |
| `NODE_BUG_EVIDENCE_REPOSITORY` | 启用自动修复提交时必填，填写节点可写、中心容器以只读方式挂载的同一裸仓库绝对路径 |

授权目录包含 `<task_id>.json` 和 `<task_id>.txt`。在 JSON 中登记 `base_commit`、`worktree_path`、`branch_name` 和派发指定的 `spec_revision_id`。TXT 保存成员审阅的普通开发或验证任务说明。执行使用已存在的独立 Git Worktree。绑定固定提交的只读验证工作区在 `branch_name` 中填写 `HEAD`。

需要 Agent 提交业务结果时，在批准文件中设置 `bug_action`。初次复现使用 `report`，修复使用 `fix`，复测使用 `retest`。建单与复测均使用干净的分离头 Worktree。修复使用干净的任务分支，节点按当前执行编号发布到 `refs/titan/bug-fixes/{executionId}`。后续修复从上轮提交开始。提示词需明确复现步骤和预期值，复测提示词需要求 Agent 返回实际观察值与是否申请关闭。模型需支持工具调用与严格 JSON 结果。交接接收、派发发布和本地授权沿用现有流程。 [业务结果接口](../../docs/API-DESIGN.md#节点提交-bug-动作)

轮询只处理实施、普通 Bug 修复和验证任务。派发仅传业务标识、版本和 Git 基准，工作区路径、内容和模型由节点配置提供。实施和修复会话可在工作区内读取、检索及编辑。测试会话只允许读取和检索。派发会话的 Shell、外部目录及其他工具默认禁用。节点恢复时还会核对会话权限。升级前创建的带编辑权限的测试会话需要重新派发到新的会话。同一节点的并行任务须使用不同的任务 ID、独立且互不包含的 Worktree，以及各自的分支和 OpenCode 会话。两个分离头 Worktree 可以分别验证各自指定的固定提交。轮询模式与手工 `NODE_TASK_FILE` 模式互斥。
