# 阶段 2 验收记录

记录日期 2026-11-30。当前记录覆盖一致性分析和管理台构建，最终验收依据 [阶段 2 规格](../specs/006-stage2-collaboration/spec.md)。

| 验收项 | 状态 | 环境与证据 |
| --- | --- | --- |
| 一致性分析与审批门禁 | 通过 | 使用实际 Git 裸镜像、Spring Boot HTTP 服务和 PostgreSQL 17。验证重复任务 ID、缺少任务验收、编号漂移、无效依赖、报告数组读取、越权拒绝、重复提交、候选报告、审批拒绝与通过、修订切换和 256 KiB 限制。运行 `tests/spec_consistency_integration.py` |
| SQL 脚本重复执行 | 通过 | 空 PostgreSQL 17 数据库中依次执行 `schema.sql` 和 `init-data.sql`，随后按相同顺序重跑成功 |
| 中心服务构建 | 通过 | Homebrew OpenJDK 25 以 release 21 编译并完成 Maven 打包，应用就绪接口返回 HTTP 200 |
| 管理台构建 | 通过 | Node.js 24 执行 TypeScript 检查与 Vite 生产构建。Vite 代理返回管理台入口，并转发完整规范一致性 HTTP 回归 |
| Compose 前端配置 | 通过 | 叠加中心服务和前端 Compose 文件执行 `config --quiet` |
| 合并后的管理台联调 | 待验收 | 使用有权限和无权限成员分别核对项目列表、Bug 详情与修复时间线、节点过期状态、交接和重试记录 |
| 双成员、双节点并行 | 待验收 | 同一仓库两条隔离 Worktree 各自保留节点、任务、执行及提交 ID |
| 两轮 Bug 修复与复测 | 待验收 | 记录两轮 IssueIteration、首次复测失败、重新派发、真实哈希、原测试 Agent 复测通过和授权关闭 |
| 恢复、超时和重试 | 待验收 | 记录原 Session、各执行尝试、交接接收阻断、超时历史和事件补传 |
| 合并后的干净环境 Compose 验收 | 待验收 | 使用新 Compose 项目与数据库卷保留构建、迁移、健康检查和接口回归结果 |

复跑一致性测试使用启动方法中的隔离 Compose 环境及真实 Git 镜像。用例会生成独立测试身份、Feature 与修订。 [部署和复验](DEPLOYMENT.md) · [测试计划](TEST-PLAN.md)
