# 阶段 3 · 实施计划

沿用 Java 21、Spring Boot、Maven、PostgreSQL、React、OpenCode 和 Docker Compose。中心复用 Feature、SpecConsistency、Task、Worktree、租约、Git 镜像、项目角色和成员幂等写入。

## 模块和边界

- `database/schema.sql` 保存候选、质量结论、风险、审批和追加审计。候选冻结证据快照，服务端在审批与集成时重新计算。
- `DeliveryService` 负责生命周期、独立性和角色。门禁通过 `Mirror` 读取实际 Git 树与引用，以候选证据和当前批准修订为依据。独立测试和审查沿用节点只读 Worktree。授权维护人快进仓库目标分支，集成接口确认实际 Git 结果。
- React 管理台复用项目、Feature 和成员身份，显示门禁明细、测试审查和风险记录。
- 运营 API 汇总当前项目指标、审计与通知。助手根据允许的只读查询生成有证据的回答。运维脚本在独立数据库中验证备份恢复。
- 集成测试使用本地裸 Git 仓库、真实 PostgreSQL 以及明确区分的项目成员。阶段验收核对真实 OpenCode、Git 与审计的证据。
- CI 结果使用仓库登记公钥和 Ed25519 签名，计数及候选绑定进入门禁快照。审查问题按 Feature 保留，并绑定发现和复审的实际执行。
