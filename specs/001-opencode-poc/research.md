# 第一阶段技术验证记录

**测试日期** 2026-11-30  
**环境** macOS arm64、Docker Engine 28.4.0、Docker Compose 2.39.2、OpenCode 1.19.6、Specify CLI 0.16.2

## OpenCode 接口与本地观察

选用 1.19.6 实际发布包及其 `GET /doc` 返回的接口契约。官网 API 文档当前列出 `/api/session/{sessionID}/prompt` 和 `/api/event`，SDK 概览列出 `@opencode/sdk` 与 `@opencode/client`。当前验证程序用标准 HTTP 客户端调用 1.19.6 下经验证的兼容接口。接入时应固定版本和接口前缀。 [API 文档](https://opencode.ai/docs/server/) · [SDK 文档](https://opencode.ai/docs/sdk/)

| 能力 | 实测接口 | 结果 |
| --- | --- | --- |
| 本地服务与认证 | `GET /global/health`、`GET /session` | 版本为 1.19.6，健康状态为 true。未授权查询返回 401。 |
| 会话创建和查询 | `POST /session`、`GET /session/{id}` | 两个临时 Git 仓库均创建成功。服务退出后使用原数据目录重新启动，可按原 ID 查询。 |
| 工作区边界 | 带不同 `directory` 的列表与按 ID 查询 | 列表按工作区区分，另一工作区按原 ID 查询返回 200。生产节点须显式验证会话归属，并按授权边界隔离进程和数据目录。 |
| 异步提交、事件与状态 | `POST /session/{id}/prompt_async`、`GET /event`、`GET /session/status` | 记录到 `message.updated`、`message.part.updated`、`session.diff` 和 `session.status`。两次官方免费模型测试均遇到 `free_tier_limit`。SmolLM 135M 返回文本但未命中固定标记。Qwen2.5 0.5B 通过 llama.cpp CPU 复跑，精确返回 `POC_SMOKE_OK`，收到文本增量及 `session.idle`。 |
| 中断 | `POST /session/{id}/abort` | 收到 busy 后中断返回 true。历史消息记录 `MessageAbortedError`。 |
| 重连 | `GET /event`、`GET /session/{id}/message` | 重连首帧为 `server.connected`，可以回查持久化消息。观测帧没有 SSE event ID。遗漏事件完整补偿仍需验证。 |
| 工具权限、并发、桌面接管 | 待测 | 验证程序写入默认拒绝工具的临时配置。拒绝行为、并发和桌面会话边界待单独复验。 |

一次可复跑的中断记录来自 `opencode/nemotron-3.5-lightning-free`，请求 ID 为 `msg_01a22ca24712172b691810a041`，服务回写助手消息 ID `msg_22ca247690014baKFGOinZIoDG`。这些是 OpenCode 会话及消息证据。中心调度系统后续需保留自己的执行编号。

2026-12-01 正式脚本复跑结果为退出码 0。成功会话 `ses_dd0ab78d7ffemTpmsgj7WZVY95`，请求 `msg_01a22f5487b0f5f939c2a0c447`，回复 `msg_22f5489a1001XcklMUtQSto6VW`。独立中断返回 true，历史记录 `MessageAbortedError`。节点落盘补传和两类并行执行的实测见 [阶段 2 验收记录](../../docs/STAGE-2-ACCEPTANCE.md)。

## Spec Kit 基线

执行 `setup-plan.sh --json` 得到当前规格及计划的路径，`check-prerequisites.sh --json --require-tasks --include-tasks` 识别了当前规格目录与任务文件。临时 Git 仓库 `/private/tmp/ai-engineering-spec-kit.bOHAyZ` 的提交 `a5d09a0205f61e1109c634f3565dd7c61f15e3c6` 中，`spec.md`、`plan.md` 和 `tasks.md` 的对象类型均为 blob。此提交用来验证共同修订读取，项目正式审批仍须由授权成员记录。

## 本地 Docker 中心服务

| 检查 | 结果 |
| --- | --- |
| Compose 配置及构建 | 配置通过，迁移后的 Java 21 镜像构建成功，API 和 PostgreSQL 通过健康检查。 |
| 正常状态 | `GET /health/live` 返回 200 和 `{"status":"ok"}`。`GET /health/ready` 返回 200 和 `{"status":"ready","database":"ok"}`。 |
| 停止 PostgreSQL | 两接口分别返回 HTTP 200 与 HTTP 503。 |
| 恢复 PostgreSQL | 同一 API 进程恢复就绪并返回 200。 |
| 对外端口 | API 绑定 `127.0.0.1:18080`；数据库经 Compose 内部网络连接，使用命名卷。 |

## 增量验收边界

本次验收覆盖技术验证和 Docker 启动底座。第一阶段整体还需交付正式任务、成员责任、规范基线人工审批、委派、运行时适配、节点事件补传和页面联调。阶段间依赖见 [实施计划](plan.md)。
