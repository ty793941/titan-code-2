# Feature 创建与接收任务

本任务清单覆盖全局需求 GFR-002、GFR-003、GFR-025、GFR-026。

- [x] T001 建立可重复执行的基础表和初始化脚本 `database/schema.sql`、`database/init-data.sql`。
- [x] T002 [US1] 编写不同身份、缺少负责人以及同键请求的接口测试 `tests/feature_ownership_integration.py`。
- [x] T003 [US1] 实现项目负责人创建接口及审计 `dashboard/backend/src/main/java/com/sunbox/governance/api/FeatureController.java`、`dashboard/backend/src/main/java/com/sunbox/governance/service/FeatureService.java`。
- [x] T004 [US2] 实现接收接口与版本校验 `dashboard/backend/src/main/java/com/sunbox/governance/service/FeatureService.java`，验证权限与冲突行为 `tests/feature_ownership_integration.py`。
- [x] T005 使 Compose 在数据库就绪后执行初始化，并运行真实数据库验收 `dashboard/deployment/docker-compose.yml`。
