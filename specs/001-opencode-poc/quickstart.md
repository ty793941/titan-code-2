# 第一阶段技术验证复跑

以下命令从项目根目录运行。

## 本机 Docker 中心服务

准备 Docker Desktop 或兼容的 Docker Engine 和 Compose。首次启动时保存在本机生成的数据库密码。该文件由部署目录的 Git 忽略规则覆盖，权限为仅当前用户读写。

```sh
(
  umask 077
  if ! test -s dashboard/deployment/.env.local; then
    printf 'POSTGRES_PASSWORD=%s\n' "$(openssl rand -hex 24)" > dashboard/deployment/.env.local
  fi
)
docker compose --env-file dashboard/deployment/.env.local \
  -p agent-governance -f dashboard/deployment/docker-compose.yml \
  up --build -d --wait --wait-timeout 60
curl -fsS http://127.0.0.1:18080/health/live
curl -fsS http://127.0.0.1:18080/health/ready
```

访问 [API 文档](http://127.0.0.1:18080/docs)。两项健康检查均返回 HTTP 200。就绪检查实际连接 PostgreSQL 并执行 `SELECT 1`。当数据库连接失败时，就绪接口返回 HTTP 503 和 `{"status":"unavailable","database":"unavailable"}`，可用性探测保持 HTTP 200。

使用相同的 Compose 参数及 `stop` 可暂停本地服务，再用 `up -d --wait` 恢复。数据库卷沿用首次初始化凭据。可在本地环境文件设置 `API_PORT` 调整宿主机端口。后续部署复用 API 镜像构建文件及 Compose 定义，在目标环境注入凭据，通过受控网关访问 API。

## OpenCode 本地服务验证

本次使用 OpenCode 1.19.6 官方发布包，macOS arm64 可在临时路径安装对应 npm 平台包。

```sh
npm --registry https://registry.npmjs.org --prefix /tmp/opencode-poc-cli \
  install --no-audit --no-fund --ignore-scripts opencode-darwin-arm64@1.19.6
python3 collaboration/runtime/opencode-adapter/poc.py \
  --opencode /tmp/opencode-poc-cli/node_modules/opencode-darwin-arm64/bin/opencode
```

程序为每次运行生成独立 Git 仓库、认证信息和运行数据目录，仅在本机提供服务。运行结束后停止测试服务，临时目录保留用于核对。

需要验证模型执行时，可先在本机启动 Ollama 并拉取模型，随后将参数传给验证程序。加入相同的 `--opencode` 参数。

```sh
ollama pull qwen2.5:0.5b
python3 collaboration/runtime/opencode-adapter/poc.py \
  --opencode /tmp/opencode-poc-cli/node_modules/opencode-darwin-arm64/bin/opencode \
  --ollama-port 11434 --model ollama/qwen2.5:0.5b --timeout 60
```

验证模型消息、执行事件及中断时，程序打印会话、请求和响应标识、事件类型及结果。模型未完成或中断检查失败时返回非零。

## 自动回归及 Spec Kit

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tests -v
specify integration status
.specify/scripts/bash/check-prerequisites.sh --json --require-tasks --include-tasks
```
