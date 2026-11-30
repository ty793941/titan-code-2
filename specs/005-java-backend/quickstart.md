# 本地 Java 后端运行与验证

中心 API 使用 Java 21、Spring Boot 3.5 和 Maven。Docker Compose 先启动 PostgreSQL、执行数据库初始化脚本，再启动 API。本地和服务器沿用同一个 Dockerfile。后端进程运行于容器中的 Java 21，宿主机安装 Docker 即可。

从项目根目录执行 [首次启动步骤](../001-opencode-poc/quickstart.md#本机-docker-中心服务)。API 运行后打开 [接口文档](http://127.0.0.1:18080/docs)，或访问 [就绪检查](http://127.0.0.1:18080/health/ready)。

## Git 镜像

管理员将授权仓库的裸 Git 镜像放在 `dashboard/deployment/repository-mirrors/<仓库 ID 的 SHA-256>.git`。Compose 将其以只读方式挂载给应用。API 按项目与 Feature 的仓库配置核对文件和完整对象 ID。镜像缺失时提交审批返回 503。生产环境应使用管理员预配的镜像目录和访问凭据。

## 验证

黑盒测试客户端可从项目根目录执行。测试在本机开发数据库内创建独立命名的项目和账号。

```sh
PYTHONDONTWRITEBYTECODE=1 python3 tests/feature_ownership_integration.py
PYTHONDONTWRITEBYTECODE=1 python3 tests/task_delegation_integration.py
```

第二个测试包含真实 Git 基线、审批退回与再次批准、过期基线拒绝、成员接收、提交证据、验收和确认纳入。
