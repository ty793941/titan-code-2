# Feature 创建与接收实施计划

规格见 [spec.md](spec.md)。接口见 [API 契约](contracts/features.md)。

## 技术方案

- `database/schema.sql` 建立成员、项目与角色、授权仓库、Feature、登录令牌、幂等记录和审计事件。由容器在 API 启动前执行数据库脚本。
- `dashboard/backend/src/main/java/com/sunbox/governance/api/FeatureController.java` 按设计文档提供创建和接收，接收要求正整数版本。
- `dashboard/backend/src/main/java/com/sunbox/governance/service/FeatureService.java` 处理授权、仓库解析、状态变更、幂等及审计，使用 PostgreSQL 事务和行锁。
- `tests/feature_ownership_integration.py` 使用本机开发 Compose 的 PostgreSQL 与独立的测试项目和成员验证接口。

## 章程核对

以 `feature.owner_member_id` 表示唯一负责人。数据库限制负责人与仓库必须属于同一项目。业务更新和审计同时提交。测试用户用不同身份执行操作。
