# 第一阶段 · Java 后端基线

**全局需求** GFR-001、GFR-024、GFR-032

后端技术栈经项目负责人确认采用 Java 21、Spring Boot 和 Maven。使用本机 Docker Compose 运行中心 API 和 PostgreSQL，为后续真实服务器上的容器部署保留一致的构建入口。

- US1 · 使用 Java 21 构建和启动中心 API，存活与就绪检查覆盖数据库连接。
- US2 · 保留 Feature 创建与接收、真实 Git 基线提交、人工审批及失效的公开接口和 PostgreSQL 数据。
- US3 · 保留成员委派、批准基线校验、真实 Git 证据、验收和确认纳入的公开接口。
- 验收使用现有 HTTP 场景直接验证 Java 容器，并核对数据库和 Git 证据。
