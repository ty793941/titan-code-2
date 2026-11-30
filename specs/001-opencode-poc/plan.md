# 第一阶段技术验证实施计划

**规格** [spec.md](spec.md)  
**日期** 2026-11-30

## 概要

先验证指定版本 OpenCode 和 Spec Kit。采用临时 Git 工作区与独立 OpenCode 数据目录，运行复现程序并收集证据。此增量确定统一运行时接口可依赖的 OpenCode 能力。

## 技术与目录

- `collaboration/runtime/opencode-adapter/poc.py` 使用 Python 3 标准库，启动仅监听本机的 OpenCode，调用 HTTP API，进行真实验证。
- `tests/test_opencode_poc.py` 使用标准库回归验证连接设置和证据解析。
- `specs/001-opencode-poc/research.md` 保存版本、实测证据和能力结论。
- `specs/001-opencode-poc/quickstart.md` 保存配置和复验方式。

## 章程核对

测试使用临时工作区及独立进程。凭据仅在测试进程间传递，运行报告避免记录消息正文及凭据。规范和计划在同一目录。Spec Kit 测试使用独立真实 Git 仓库，阶段验收状态以证据为准。

## 阶段路线

| 增量 | 交付 | 进入条件 |
| --- | --- | --- |
| 第一阶段 1.1 | OpenCode 和 Spec Kit 技术验证 | 记录真实接口、运行限制和证据 |
| 第一阶段 1.2 | Runtime 契约、中心数据模型、PostgreSQL 初始结构、成员与 Feature 责任、人工规范审批 | 以实测接口冻结适配边界，接口与权限回归通过 |
| 第一阶段 1.3 | 本地节点身份与心跳、任务认领、OpenCode 调用、事件和 Git 证据补传 | 双节点互斥、断线恢复、当前批准基线校验通过 |
| 第一阶段 1.4 | 协作管理 MVP 页面、成员委派验收、真实端到端联调 | 第一阶段第 6 节及补充验收全部通过 |
| 第二阶段 | 持久化协作、自动一致性、实施追踪与 Bug 闭环 | 第一阶段验收通过 |
| 第三阶段 | 质量门禁、审计、交付及运营 | 第二阶段验收通过 |

## 本地中心服务

`dashboard/deployment/docker-compose.yml` 启动 Java 21 Spring Boot API 与 PostgreSQL 17，API 使用显式数据库配置探测连接。默认绑定 `127.0.0.1:18080`，数据库使用 Docker 持久卷。生产服务器可构建同一镜像并复用服务定义，其入口改由目标环境的网关、凭据与备份配置提供。

本地运行模型沿用设计文档的成员节点边界。由于 OpenCode 能跨工作区按 ID 查询，同一进程的 `directory` 参数只用于工作区路由。后续节点须在所有 OpenCode 操作前校验任务、工作区和会话的绑定关系。不同授权边界使用独立运行进程和数据目录。
