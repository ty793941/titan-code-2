# 阶段 2 架构说明

中心服务使用 Java 21、Spring Boot 和 PostgreSQL。中心职责包括成员授权、任务派发、状态机更新、事件与证据存储。节点通过中心 API 注册和报告执行状态，在隔离 Git Worktree 上通过运行时适配器连接 OpenCode。React 管理台通过同源代理读取中心接口，项目列表聚合与授权由服务端完成。

```mermaid
flowchart LR
    UI[React 管理台] --> Proxy[同源 HTTP 代理]
    Proxy --> API[Spring Boot 中心服务]
    Node[成员执行节点] --> API
    Node --> OC[OpenCode]
    Node --> Worktree[Git Worktree]
    API --> PG[(PostgreSQL)]
    API --> Mirror[只读 Git 镜像]
```

## 规范分析与审批

1. 通过项目成员权限查找 Feature 和其当前修订。生成分析允许当前待审批候选和当前已批准修订。默认查询读取当前批准修订。
2. 从同一已登记的 Git 提交读取三份常规 Git blob。每份文件必须为有效 UTF-8，最多 256 KiB。
3. 分析器解析任务 ID、验收标记、依赖和需求显式引用。保存报告和发现，并在同一事务内登记幂等响应。
4. 启用项目门禁时，批准动作在 Feature 行锁内查找当前候选修订的最近报告。无报告或报告存在阻断项时，数据库事务终止并返回业务错误。历史项目可保持原人工审批流程。

数据库使用项目、Feature、修订、任务、执行和证据 ID 保存关系。管理台按 API 字段呈现时间和来源状态。节点快照与记录级过期状态来自服务端。
