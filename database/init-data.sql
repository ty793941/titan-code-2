-- 真实成员、任务和证据由授权业务操作录入。基础环境无默认账户。
SET client_encoding TO 'UTF8';

INSERT INTO runtime_provider (provider_id, name, version)
VALUES ('opencode', 'OpenCode', '1.19.6')
ON CONFLICT (provider_id) DO NOTHING;

-- 规范分析审批策略按项目配置。未配置的项目可以查询报告，审批使用既有流程。
-- 阶段 3 的交付候选、质量结论、具名风险审批和通知已读记录由业务流程产生。
