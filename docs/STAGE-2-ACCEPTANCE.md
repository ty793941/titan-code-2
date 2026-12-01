# 阶段 2 验收记录

记录日期 2026-12-01。当前记录覆盖中心、节点、OpenCode 协议、两轮 Bug 闭环、一致性分析和管理台构建，最终验收依据 [阶段 2 规格](../specs/006-stage2-collaboration/spec.md)。

| 验收项 | 状态 | 环境与证据 |
| --- | --- | --- |
| 一致性分析与审批门禁 | 通过 | 使用实际 Git 裸镜像、Spring Boot HTTP 服务和 PostgreSQL 17。验证重复任务 ID、缺少任务验收、编号漂移、无效依赖、报告数组读取、越权拒绝、重复提交、候选报告、审批拒绝与通过、修订切换和 256 KiB 限制。运行 `tests/spec_consistency_integration.py` |
| SQL 脚本重复执行 | 通过 | 空 PostgreSQL 17 数据库中依次执行 `schema.sql` 和 `init-data.sql`，随后按相同顺序重跑成功 |
| 中心服务构建 | 通过 | Homebrew OpenJDK 25 以 release 21 编译并完成 Maven 打包，应用就绪接口返回 HTTP 200 |
| 管理台构建 | 通过 | Node.js 24 执行 TypeScript 检查与 Vite 生产构建。Vite 代理返回管理台入口，并转发完整规范一致性 HTTP 回归 |
| Compose 前端配置 | 通过 | 叠加中心服务和前端 Compose 文件执行 `config --quiet` |
| 合并后的管理台联调 | 通过 | 工作台、Feature、Task、Bug、交接、Session、Execution、节点和重试使用真实 API。生产构建和前端容器健康检查通过 |
| 双成员、双节点并行 | 通过 | 两个设备通过 HTTP 领取和结束四次执行。同一仓库的真实 Git Worktree、分支、执行和提交 ID 分开保存 |
| 两轮 Bug 修复与复测 | 通过 | 普通业务折扣 Bug 完成首次复测失败、原开发 Agent 重派、第二次修复、原测试 Agent 复测通过和关闭。脚本为 `tests/stage2_collaboration_integration.py` |
| 恢复、超时和重试 | 通过 | 节点事件 1–15 连续回传，首轮失败执行生成新 attempt，租约、Session、事件和重试历史可查询。交接超时和未接收阻断通过 |
| 合并后的干净环境 Compose 验收 | 通过 | 新项目 `titan-stage2-verify` 使用新 PostgreSQL 卷完成构建、迁移、重复迁移、API 和前端健康检查 |
| 真实 OpenCode 模型完整回复 | 待补证据 | OpenCode 1.19.6、真实会话、恢复、SSE、节点能力和派发闭环通过。macOS Metal 与本地替代模型输出没有达到精确 `POC_SMOKE_OK`，未用模拟消息替代验收 |

复跑一致性测试使用启动方法中的隔离 Compose 环境及真实 Git 镜像。用例会生成独立测试身份、Feature 与修订。 [部署和复验](DEPLOYMENT.md) · [测试计划](TEST-PLAN.md)
