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
