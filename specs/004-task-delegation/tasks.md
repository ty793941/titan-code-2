# 成员委派任务

本任务清单覆盖全局需求 GFR-004、GFR-007。

- [x] T001 定义 Task、委派、审计和结果版本数据库结构 `database/schema.sql`。
- [x] T002 [US1] 使用真实 Git 基线和独立成员编写委派验收测试 `tests/task_delegation_integration.py`。
- [x] T003 [US1] 实现创建、委派和接收 `dashboard/backend/src/main/java/com/sunbox/governance/service/TaskService.java` 及 `dashboard/backend/src/main/java/com/sunbox/governance/api/TaskController.java`。
- [x] T004 [US2] 实现开始以及当前批准基线校验 `dashboard/backend/src/main/java/com/sunbox/governance/service/TaskService.java`。
- [x] T005 [US3] 实现 Git 证据、提交、验收和确认纳入 `dashboard/backend/src/main/java/com/sunbox/governance/service/TaskService.java`。
- [x] T006 部署到本地 Docker 并验证 `specs/004-task-delegation/quickstart.md`。
