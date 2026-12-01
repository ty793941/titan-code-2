# 阶段 2 数据库设计

`database/schema.sql` 在事务和 PostgreSQL advisory lock 中维护表结构。初始化脚本无默认账户或演示记录。

| 表 | 字段 | 类型 | 必填 | 默认值与约束 |
| --- | --- | --- | --- | --- |
| `project_spec_analysis_policy` | `project_id` | varchar(64) | 是 | 主键，外键关联 `project` |
| 同上 | `block_approval` | boolean | 是 | false。缺少策略行时沿用人工审批 |
| `spec_consistency_report` | `report_id` | varchar(64) | 是 | 主键 |
| 同上 | `feature_id`、`revision_id` | varchar(64) | 是 | 组合外键确保修订归属于 Feature |
| 同上 | `analyzed_by` | varchar(64) | 是 | 外键关联成员 |
| 同上 | `status` | varchar(16) | 是 | `passed` 或 `blocked` |
| 同上 | `finding_count` | integer | 是 | 0，非负 |
| 同上 | `analyzed_at` | timestamptz | 是 | now()，服务端时间 |
| `spec_consistency_finding` | `finding_id` | bigint | 是 | 自增主键 |
| 同上 | `report_id` | varchar(64) | 是 | 报告外键，随父报告删除 |
| 同上 | `rule_id` | varchar(64) | 是 | 规则标识 |
| 同上 | `severity` | varchar(16) | 是 | `error`、`warning` 或 `info` |
| 同上 | `file_path` | varchar(512) | 是 | Git 提交内的相对路径 |
| 同上 | `line_number` | integer | 是 | 大于 0 |
| 同上 | `task_id` | varchar(64) | 是 | 空字符串表示文件级发现 |
| 同上 | `message` | varchar(1000) | 是 | 规则说明 |
| 同上 | `blocking` | boolean | 是 | false，错误级发现写入 true |

`spec_report_feature_revision_time` 供当前修订报告检索，键为 `(feature_id, revision_id, analyzed_at DESC)`。`spec_finding_report` 通过 `report_id` 检索发现。报告插入、发现批量写入和幂等响应共享事务。

## 任务执行、派发和回传

| 实体 | 关键列和约束 |
| --- | --- |
| `execution_node` | `node_id` 主键，记录项目、成员、状态、心跳时间、能力和版本。设备认证使用摘要 |
| `agent`、`agent_node_authorization` | Agent 绑定项目、成员和七类角色之一。节点授权键为 `(agent_id, node_id)` |
| `agent_session` | 与 Agent、Task 和节点绑定。保存外部会话 ID、独立状态、恢复摘要和版本 |
| `agent_execution` | 执行 ID 主键，`(session_id, attempt)` 唯一。保存执行状态、开始结束时间、提交和失败原因 |
| `node_task_dispatch` | `dispatch_id` 主键，`execution_id` 唯一。绑定 Task、目标节点、仓库、发布成员、任务版本、规范修订和完整 Git 基准。收到确认时记录确认时间与新版本 |
| `task_execution_lease` | `lease_id` 主键，每次执行仅一条租约。部分唯一索引约束同一 Task 的有效租约。保存设备 ID、Worktree 引用、有效期和更新版本 |
| `worktree` | 绑定任务、Agent 和节点，记录目录、分支、Git 基准和结果提交。运行时索引限制同节点的有效路径和写入分支 |
| `execution_event` | 自增记录 ID、节点事件键和节点序号。事件键以及 `(node_id, sequence_no)` 分别唯一 |
| `node_event_gap` | `(node_id, first_sequence, last_sequence)` 为联合主键。记录断线期间不可补传的范围 |
| `retry_job` | 保存前次执行 ID、下一次执行 ID、尝试序号、状态、原因和最早运行时间 |

## Bug、结果和审计

Bug 绑定 Feature 和原测试 Agent。IssueIteration 按 Bug 及轮次编号保留修复与复测任务、执行、提交、结论和打回原因。BugEvidence 保存每项复现、Git 提交、开发测试及复测记录。交接确认、任务版本、Bug 状态和审计事件由对应业务事务更新。测试数据和模型验收证据从独立环境生成。

节点发起业务动作复用现有列。建单证据填入 `bug_evidence.execution_id`。`collaboration_audit_event` 保存动作关联的 `node_id`、`agent_id`、`session_id` 和 `execution_id`。租约结束、证据和状态更新与 `node_request_idempotency` 的响应记录同事务提交。

迁移顺序为 `schema.sql`、`runtime-node.sql`、`runtime-dispatch.sql`、`init-data.sql`。服务依赖迁移容器成功退出后再启动。

## 阶段 3 交付与运营

| 实体 | 关键关系与约束 |
| --- | --- |
| `repository.default_branch` | 目标分支，历史数据默认为 `main` |
| `delivery_candidate` | 关联 Feature、仓库与批准修订。保存基点、候选提交、目标分支、发布材料、状态、版本和具名审批人 |
| `delivery_quality` | 关联候选、节点执行、Worktree 和具名成员。每个候选内同一执行只能登记一次 |
| `delivery_risk` | 关联候选和可选 Bug。保存申请人、独立审批人、原因与状态。同一候选同一 Bug 只登记一条风险 |
| `delivery_audit_event` | 追加记录交付动作、操作者、时间及证据引用 |
| `project_notification_read` | 项目、成员和通知三列组成主键，记录读取时间 |

审计触发器拒绝对 Feature、Task、协作、交付和执行事件执行更新、删除和清空。恢复到新数据库时从备份中恢复这些触发器。
