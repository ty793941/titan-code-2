# 阶段 2 · 实施任务

本任务清单覆盖全局需求 GFR-009 至 GFR-023、GFR-029、GFR-031。每项任务完成后必须同步更新 `docs/FUNCTIONAL-REQUIREMENTS.md` 的状态或验收证据引用。

## 阶段 1 收口

- [x] T001 [P] 完成真实 OpenCode 模型执行、事件结束和中断验收，更新 specs/001-opencode-poc/research.md。
- [x] T002 [P] 建立本地 Git 基线、远程 origin 和可复验的 Java Docker 启动入口，更新 docs/DEPLOYMENT.md。

## Runtime 与节点

- [x] T003 [P] 建立 AgentRuntime、OpenCodeAdapter、Session、Execution 和事件数据契约，写入 collaboration/runtime 与 database/schema.sql。
- [x] T004 [P] 实现 Java 本地节点注册、心跳、能力上报、任务租约和 Worktree 校验。
- [x] T005 实现 OpenCode 会话创建、恢复、消息、事件订阅、中断和执行 attempt，补充真实 HTTP 集成测试。
- [x] T006 实现节点断线队列、事件序号、补传幂等和执行失败重试。

## 中心协作与 Bug 闭环

- [x] T007 [P] 增加 Agent、ExecutionNode、RuntimeProvider、AgentSession、AgentExecution、ExecutionEvent、Worktree、RetryJob 数据库表和迁移。
- [x] T008 实现七类 Agent 角色、项目权限、节点授权和会话映射 API。
- [x] T009 实现交接接收、拒绝、请求信息、阻塞、超时、重派和人工接管状态机。
- [x] T010 实现 Bug、IssueIteration、BugEvidence、复测和关闭 API。
- [x] T011 实现自动派发、真实 Git 哈希核验、失败重派和测试 Agent 原身份复测。
- [x] T012 实现任务、会话、执行、Bug、交接和事件的统一时间线查询。

## Spec Kit 一致性与前端

- [x] T013 [P] 实现 Spec、Plan、Tasks 一致性分析和报告持久化。
- [x] T014 [P] 实现 Bug 中心、Bug 详情、多轮修复时间线和执行记录页面。
- [x] T015 [P] 实现交接、会话恢复、节点异常、调度队列和重试监控页面。
- [x] T016 补齐架构、接口、数据库、部署、测试、阶段验收和已知问题文档。

## 阶段 2 验收

- [x] T017 使用两个真实节点、两个隔离 Worktree 和同一测试仓库验证并行 Feature。
- [x] T018 使用真实测试 Agent 完成 Bug 创建、两轮修复、首次复测失败、再次派发、复测通过和关闭。依赖 T021。
- [x] T019 验证 Agent 中断恢复、交接未接收阻断、交接超时、事件补传和执行重试。
- [x] T020 运行一致性分析、Java 构建、接口回归、数据库迁移和 Docker Compose 干净环境验收，生成 docs/STAGE-2-ACCEPTANCE.md。

## 验收差异补齐

- [x] T021 将节点批准的 OpenCode 建单、修复提交和只读复测结果接入租约结束接口及 Bug 状态机，覆盖身份、Git 证据、重复提交和关闭限制。依赖 T005、T010、T011。

## 依赖

T002 建立 Git 基线后，T001、T003、T007、T013 可并行准备。T004、T008、T009、T014、T015 依赖各自基础契约。T005、T006、T010、T011 依赖 T003、T004、T007、T008。阶段 1 真实执行、成员责任、委派与审批验收通过后，运行 T017 至 T020 的阶段 2 联调。需求映射见 [规格一致性分析](analysis.md)。
