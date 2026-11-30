# Java 后端迁移计划

后端使用 Java 21 和 Spring Boot 3.5，Maven 管理构建。Controller 暴露现有 HTTP 契约，Service 负责身份、幂等和事务，Repository 访问 PostgreSQL。数据库脚本及 Compose 数据卷承接已有开发数据。Git 验证使用只读授权镜像和本地 Git 命令。

先改正总体设计与章程，再按健康检查、成员及 Feature、规范审批、委派验收迁移。用公开 HTTP 契约自动化检查新容器，构建通过后切换本机服务。
