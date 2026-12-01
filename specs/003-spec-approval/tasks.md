# Spec Kit 基线审批任务

本任务清单覆盖全局需求 GFR-005、GFR-006。

- [x] T001 定义修订、具名审批人、审批结论和 Feature 当前指针，维护 `database/schema.sql` 与 `database/init-data.sql`。
- [x] T002 [US1] 编写真实 Git 提交证据与多成员接口测试 `tests/spec_approval_integration.py`。
- [x] T003 [US1] 实现本地 Git 核验和提交接口 `dashboard/backend/src/main/java/com/sunbox/governance/service/FeatureService.java`。
- [x] T004 [US2] 实现决策、旧审批失效和审计 `dashboard/backend/src/main/java/com/sunbox/governance/api/FeatureController.java` 与 `dashboard/backend/src/main/java/com/sunbox/governance/service/FeatureService.java`。
- [x] T005 验证 Docker 数据初始化和审批链路，记录 `specs/003-spec-approval/quickstart.md`。
