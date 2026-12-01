-- 真实成员、任务和证据由授权业务操作录入。基础环境无默认账户。
SET client_encoding TO 'UTF8';

INSERT INTO runtime_provider (provider_id, name, version)
VALUES ('opencode', 'OpenCode', '1.19.6')
ON CONFLICT (provider_id) DO NOTHING;

-- 规范分析审批策略按项目配置。未配置的项目可以查询报告，审批使用既有流程。
-- 阶段 3 的交付候选、质量结论、具名风险审批和通知已读记录由业务流程产生。
-- CI 验签公钥按仓库配置。运行器私钥不进入数据库或初始化文件。
-- 项目团队及成员关系通过项目管理接口登记，无默认团队。
-- 节点凭证版本由注册与轮换生成。模型用量由实际 OpenCode 执行产生。
