# Java 后端迁移任务

本任务清单覆盖全局需求 GFR-001、GFR-024、GFR-032。

- [x] T001 更新总体设计和项目章程 `.specify/memory/constitution.md`。
- [x] T002 [US1] 构建 Java 21 Spring Boot API 和 Docker 镜像 `dashboard/backend/pom.xml`、`dashboard/deployment/Dockerfile.backend`。
- [x] T003 [US2] 迁移 Feature 与规范审批 `dashboard/backend/src/main/java/com/sunbox/governance/service/FeatureService.java`。
- [x] T004 [US3] 迁移任务委派和验收 `dashboard/backend/src/main/java/com/sunbox/governance/service/TaskService.java`。
- [x] T005 用本机 Docker 和独立测试项目复验 HTTP、Git 与 PostgreSQL `tests/task_delegation_integration.py`。
