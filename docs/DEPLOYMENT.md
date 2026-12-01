# 阶段 2 部署说明

从仓库根目录运行以下命令。数据库密码由运行环境注入。默认 API 和管理台分别绑定宿主机回环地址的 `18080`、`18081`，数据库供 Compose 内部网络访问。

```sh
docker compose -p agent-governance \
  -f dashboard/deployment/docker-compose.yml \
  -f dashboard/deployment/docker-compose.frontend.yml up --build -d
```

| 配置 | 默认值 | 用途 |
| --- | --- | --- |
| `POSTGRES_PASSWORD` | 必填 | 数据库密码 |
| `POSTGRES_DB` | `agent_governance` | 应用数据库名称 |
| `POSTGRES_USER` | `governance` | 应用数据库用户 |
| `API_PORT` | `18080` | 中心 API 宿主机端口 |
| `FRONTEND_PORT` | `18081` | 管理台宿主机端口 |

迁移容器顺序执行 `database/schema.sql`、`database/runtime-node.sql`、`database/runtime-dispatch.sql` 和 `database/init-data.sql`，成功后启动中心 API。API 就绪后，前端容器在同源下将 `/api/` 转发到 `api:8000`。用 `GET /health/live` 检查中心进程，用 `GET /health/ready` 检查数据库连接。初始化脚本登记 OpenCode 运行时。项目、成员、角色和令牌由受权环境配置。

中心服务将 `dashboard/deployment/repository-mirrors` 以只读方式挂载为 `/repositories`。每个裸镜像命名为仓库 ID 的 SHA-256 小写十六进制值加 `.git`。规范分析使用修订登记的 Git 提交，各 Markdown 文件上限为 256 KiB。

## 执行节点

在成员机器的授权工作区运行节点和 OpenCode。中心负责派发，节点凭据用于领取和回传。完整启动参数及本地审批文件格式见 [节点任务派发](../collaboration/runtime/NODE-DISPATCH.md)。

## 本地前端开发

使用 Node.js 24，在 `dashboard/frontend` 执行 `npm ci`、`npm run dev`。开发代理默认指向 `http://127.0.0.1:18080`。更换后端地址时设置 `GOVERNANCE_API_URL`。生产构建执行 `npm run build`。

## 一致性回归

使用默认隔离测试部署及 `dashboard/deployment/.env.local` 时，在仓库根目录执行 `python3 tests/spec_consistency_integration.py`。使用其他临时环境时可设置 `STAGE2_TEST_DB_CONTAINER`、`STAGE2_TEST_API_URL`、`STAGE2_TEST_MIRRORS`。后者必须指向测试中心服务实际读取的仓库镜像目录。

## 两轮 Bug 回归

在开发或隔离测试数据库旁运行回归。第一条使用设备 HTTP 接口。第二条还启动 OpenCode 1.19.6，连接本机 OpenAI 兼容的模型服务。实测模型为 Qwen2.5 0.5B。

```sh
STAGE2_RUNTIME_HTTP=1 python3 tests/stage2_collaboration_integration.py

STAGE2_RUNTIME_HTTP=1 \
STAGE2_OPENCODE_BIN=/path/to/opencode \
STAGE2_MODEL_PORT=11443 \
STAGE2_MODEL_ID=titan-qwen \
python3 tests/stage2_collaboration_integration.py
```

在第二条命令中加上 `STAGE2_EDIT_MODEL_PORT=11444` 可启用实际写入工具的回归。编辑端口使用支持工具调用的本地 OpenAI 兼容服务，本次使用 llama.cpp 的 `--jinja` 模式。回归仅授权修复会话修改测试 Worktree 中的 `discount.txt`，复测会话只读取计算输入，验收脚本核对工具调用及 Git 差异后提交证据。

### Agent 发起的两轮 Bug 闭环

中心使用当前代码部署到隔离 Compose 项目。节点使用 JDK 21 和 Maven 构建的同版后端 JAR。以下命令由测试程序准备人工交接、节点批准和隔离仓库，并核对 OpenCode 会话、Git 证据引用和中心业务状态。

```sh
mvn -f dashboard/backend/pom.xml package

STAGE2_TEST_API_URL=http://127.0.0.1:18480 \
STAGE2_TEST_DB_CONTAINER=titan-stage2-agent-bug-db-1 \
STAGE2_NODE_JAR=dashboard/backend/target/agent-governance-0.1.0-SNAPSHOT.jar \
STAGE2_OPENCODE_BIN=/path/to/opencode \
STAGE2_EDIT_MODEL_PORT=11445 \
STAGE2_MODEL_ID=titan-qwen-3b \
python3 tests/stage2_agent_bug_integration.py
```

模型端口指向支持工具调用的本地兼容服务。只验证设备接口时，使用相同中心和数据库配置运行该脚本，省略 `STAGE2_NODE_JAR` 及模型参数。

## 阶段 3 部署与复验

沿用现有 Compose 文件。下列命令使用独立项目及回环端口。

```sh
export API_PORT=18580 FRONTEND_PORT=18581
docker compose --env-file dashboard/deployment/.env.local -p titan-stage3-delivery \
  -f dashboard/deployment/docker-compose.yml \
  -f dashboard/deployment/docker-compose.frontend.yml up -d --build --wait

STAGE2_TEST_API_URL=http://127.0.0.1:18580 \
STAGE2_TEST_DB_CONTAINER=titan-stage3-delivery-db-1 \
python3 tests/stage3_delivery_integration.py

STAGE3_TEST_API_URL=http://127.0.0.1:18580 \
STAGE3_TEST_DB_CONTAINER=titan-stage3-delivery-db-1 \
python3 tests/stage3_operations_integration.py
```

在交付测试命令中追加前一节的节点 JAR、OpenCode 和模型配置即可验证真实节点。与阶段 2 一样，准备本地模型服务和真实 Git 工作区。独立审查任务在批准文件的 `branch_name` 使用 `HEAD`。

授权维护人根据交付审批记录，确认目标分支仍在候选所保存的基点，对目标分支执行快进并刷新中心读取的镜像。之后在管理台执行 Git 核验。候选需处于已批准状态，分支、候选与批准的证据快照均须匹配。

```sh
bash scripts/stage3-db.sh backup titan-stage3-delivery dashboard/deployment/.env.local /private/tmp/titan-stage3.dump
bash scripts/stage3-db.sh restore titan-stage3-delivery titan-stage3-restored dashboard/deployment/.env.local /private/tmp/titan-stage3.dump
bash scripts/stage3-db.sh upgrade titan-stage3-delivery dashboard/deployment/.env.local /private/tmp/titan-stage3-before-upgrade.dump
```

备份目标须为新文件，恢复目标须为独立项目及空数据库。升级先备份，然后重复运行迁移并检查 Compose 服务。

CI 运行器在独立检出的候选上运行测试，将仓库 ID、候选完整哈希、运行 ID、总数及失败数逐行编码。消息首行为 `titan-ci-v1`，各行以 LF 结尾，编码为 UTF-8。仓库配置 `repository.ci_public_key` 使用 Base64 的 Ed25519 X.509 公钥 DER。信任的运行器保存私钥，对结果签名，业务调用使用 `/ci-report` 接口。测试运行器需要支持 Ed25519 的 OpenSSL。

轮换节点设备凭证后，将新凭证注入该节点的 `NODE_DEVICE_TOKEN` 并重启节点。运营页从实际 OpenCode 返回的结构化 Token 用量生成统计，费用只汇总具有定价估算的运行。

生命周期回归包含在 `tests/stage3_operations_integration.py`。脚本会创建隔离项目，验证节点排空与启用、任务取消、会话暂停与关闭、跨项目拒绝、审计只读和通知已读。

```sh
STAGE3_TEST_API_URL=http://127.0.0.1:18580 \
STAGE3_TEST_DB_CONTAINER=titan-stage3-delivery-db-1 \
python3 tests/stage3_operations_integration.py
```
