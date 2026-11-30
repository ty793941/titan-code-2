# 阶段 2 · 持久化协作与 Bug 闭环实施计划

## 技术上下文

- 中心后端：Java 21、Spring Boot 3.5、Maven、PostgreSQL。
- 本地节点：Java 21 Spring Boot 服务，主动连接中心 API，不向公网暴露 OpenCode。
- 执行引擎：OpenCode 1.19.6，统一由 AgentRuntime 契约调用。
- 前端：React + TypeScript，使用真实中心 API。
- 部署：Docker Compose，中心 API、PostgreSQL、测试节点和前端均可本地启动。
- 事件协议：服务端分配单调事件序号，节点保存有限离线队列，补传使用事件 ID 幂等键。

## 模块设计

### Runtime 与节点

定义 AgentRuntime、OpenCodeAdapter、ExecutionNodeService、SessionService、ExecutionService 和事件接收端点。每次执行保存独立 attempt 编号。节点注册、心跳、能力和状态更新使用设备身份。节点开始任务前重新核对 Feature、批准修订、Worktree 和任务租约。

### 中心协作与数据库

新增 Agent、节点、运行时、Session、Execution、事件、Worktree、交接超时、调度重试、Bug、IssueIteration 和 Bug 证据表。状态变更使用版本字段和事务。Bug 关闭由测试复测结论和负责人权限共同决定。

### 一致性分析

服务端读取同一批准修订绑定的三份文件，通过 Spec Kit 命令产物和解析器生成一致性报告。报告包含规则 ID、严重性、文件路径、行号、任务 ID、当前版本、状态和阻断原因。

### 前端与文档

先实现 Bug、交接、会话、节点和调度查询，再实现状态操作和时间线。页面只允许服务端返回的授权动作。补齐架构、接口、数据库、部署、测试和阶段验收文档。

## 并行执行

最多三个独立 Worktree。

1. Runtime 与本地节点，负责会话、执行、事件、恢复、Worktree 和节点联调。
2. 中心协作与 Bug，负责数据库、交接、调度、Bug 闭环和 API。
3. 一致性、前端与交付，负责 Spec Kit 分析、管理页面、文档和端到端测试。

三个 Worktree 完成后按数据库契约、API 契约和事件契约顺序合并。共享数据库脚本和契约文件由主工作区统一解决冲突。

## 失败与恢复

- OpenCode 请求失败：保存失败事件，生成新的执行 attempt，按有限次数退避重试，超过次数转人工接管。
- 节点断线：暂停派发，保留最后心跳和租约，恢复后先核对原执行是否停止，再恢复或重派。
- 事件重复：按节点 ID、事件序号和执行 ID 幂等。
- Worktree 冲突：拒绝启动，生成节点待办，不覆盖现有目录。
- Git 提交不可达：执行结果进入证据异常，禁止进入复测。
- 规范基线变化：当前未开始任务阻断，已开始任务由负责人处理并重新确认。
