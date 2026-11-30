# 阶段 1 验收记录

记录日期 2026-11-30。中心服务和 OpenCode 技术验证均有实测记录。真实模型完整回复、并发执行和事件完整补偿仍待验收。

| 验收项 | 实测结果 | 证据 |
| --- | --- | --- |
| Java 21 中心服务 | Docker 打包和启动成功。数据库暂停时存活接口返回 200、就绪接口返回 503，恢复后就绪接口返回 200 | [Java 后端迁移验证](../specs/005-java-backend/verification.md) |
| Feature 与成员权限 | 创建、接收、并发幂等、撤销权限、版本冲突和审计通过 HTTP 回归 | [验证记录](../specs/005-java-backend/verification.md) |
| 规范审批和任务交接 | 使用真实 Git 对象验证三份规范文件和审批基线。任务委派、批准修订门禁、Git 证据、独立验收及纳入操作通过回归 | [验证记录](../specs/005-java-backend/verification.md) |
| OpenCode 1.19.6 | 健康、HTTP 认证、会话创建及重启后读取、中断与消息状态已验证 | [第一阶段技术验证](../specs/001-opencode-poc/research.md) |
| 真实模型完整回复 | 两次 OpenCode 免费模型请求触发 `free_tier_limit`。观察到事件与中断分支，完整回复仍待获取证据 | [OpenCode 实测记录](../specs/001-opencode-poc/research.md) |

按 [Java 后端快速开始](../specs/005-java-backend/quickstart.md) 启动 Compose 后，在隔离测试库运行 `tests/feature_ownership_integration.py`、`tests/spec_approval_integration.py` 和 `tests/task_delegation_integration.py`。OpenCode 复跑使用固定版本 1.19.6，保留会话 ID、消息终态和事件记录。
