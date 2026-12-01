# 第一阶段技术验证任务

本任务清单覆盖全局需求 GFR-005、GFR-008、GFR-011、GFR-012、GFR-013。

## 准备

- [x] T001 整理项目章程、首批规格和阶段依赖到 `.specify/memory/constitution.md` 与 `specs/001-opencode-poc/plan.md`。
- [x] T002 核对 OpenCode Server API、SDK 和对应版本，记录来源到 `specs/001-opencode-poc/research.md`。

## US1 · 服务、身份与会话

- [x] T003 [US1] 编写验证程序回归测试 `tests/test_opencode_poc.py`。
- [x] T004 [US1] 实现本地服务、认证、隔离工作区和重启会话验证 `collaboration/runtime/opencode-adapter/poc.py`。
- [x] T005 [US1] 实际运行指定版本并记录服务、会话、认证及工作区检查 `specs/001-opencode-poc/research.md`。

## US2 · 消息、事件和中断

- [x] T006 [US2] 在 `collaboration/runtime/opencode-adapter/poc.py` 增补真实事件订阅、消息交互、状态及中断检查。
- [x] T007 [US2] 记录实际模型、执行事件、断线补偿及中断的观察和限制 `specs/001-opencode-poc/research.md`。

## US3 · Spec Kit 产物

- [x] T008 [US3] 在真实临时 Git 仓库实测三份规范文件绑定同一提交，记录实际命令与校验结果 `specs/001-opencode-poc/research.md`。

## 复验

- [x] T009 保存完整配置和复验方式至 `specs/001-opencode-poc/quickstart.md`，执行回归及 Spec Kit 前置检查。

## 依赖

T001 → T002 → T003 → T004 → T005 → T006 → T007。T008 可与 OpenCode 验证独立复跑。T009 汇总全部证据。未通过的真实运行项应保留为待办。

## US4 · 本地 Docker 服务

- [x] T010 [US4] 在 `dashboard/backend/src/main/java/com/sunbox/governance/api/HealthController.java` 与 `dashboard/deployment/docker-compose.yml` 实现中心 API、PostgreSQL 及两类健康检查。
- [x] T011 [US4] 实测容器状态、数据库停机和恢复，把结果及重新启动说明写入 `specs/001-opencode-poc/research.md` 与 `specs/001-opencode-poc/quickstart.md`。

## 后续验收

- [ ] T012 [US2] 使用可用模型在 `collaboration/runtime/opencode-adapter/poc.py` 验证完整回复和真实完成事件。
- [ ] T013 [US2] 在 `specs/001-opencode-poc/research.md` 单独验收重连补偿、工具限制、真实并发、既有桌面会话边界。
