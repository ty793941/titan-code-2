# 阶段 2 验收记录

记录日期 2026-12-01。当前记录覆盖中心、节点、OpenCode 协议、两轮 Bug 闭环、一致性分析和管理台构建，最终验收依据 [阶段 2 规格](../specs/006-stage2-collaboration/spec.md)。

| 验收项 | 状态 | 环境与证据 |
| --- | --- | --- |
| 一致性分析与审批门禁 | 通过 | 使用实际 Git 裸镜像、Spring Boot HTTP 服务和 PostgreSQL 17。验证重复任务 ID、缺少任务验收、编号漂移、无效依赖、报告数组读取、越权拒绝、重复提交、候选报告、审批拒绝与通过、修订切换和 256 KiB 限制。运行 `tests/spec_consistency_integration.py` |
| SQL 脚本重复执行 | 通过 | 在 PostgreSQL 17 中验证初始迁移和运行时表迁移。最终执行顺序见 [部署说明](DEPLOYMENT.md) |
| 中心服务构建 | 通过 | Homebrew OpenJDK 25 以 release 21 编译并完成 Maven 打包，应用就绪接口返回 HTTP 200 |
| 管理台构建 | 通过 | Node.js 24 执行 TypeScript 检查与 Vite 生产构建。Vite 代理返回管理台入口，并转发完整规范一致性 HTTP 回归 |
| Compose 前端配置 | 通过 | 叠加中心服务和前端 Compose 文件执行 `config --quiet` |
| 管理台浏览器验证 | 通过 | 实测工作台、创建与接收 Feature、登记任务、跨项目拒绝、两轮 Bug 详情与时间线，以及交接、会话、执行、节点、重试视图。 |
| 双成员、双节点并行 | 通过 | 在同一台测试主机启动两个 Java 节点，分属两名成员，执行不同 Feature。另用一个节点运行两个 Agent。两组均核对到同时有效的两个租约、不同 Worktree 路径、分支与 OpenCode 会话，并收齐成功事件。真实推理由 llama.cpp CPU 提供。 |
| 两轮 Bug 修复与复测 | 通过 | OpenCode 1.19.6 与 Qwen2.5 3B Instruct 通过两个 Java 节点完成建单、两次修复、两次只读复测及关闭。两次修复均由 OpenCode 写入文件并由节点发布独立 Git 证据引用。平台根据原测试 Agent 的观察值先重派、再关闭。 |
| 恢复、超时和重试 | 通过 | 真实模型执行期间重启 Java 节点，原任务和原 OpenCode 会话继续完成，模型请求各仅一次。另在中心 HTTP 停止期间观察到两条结束事件进入节点队列，中心恢复后补传。交接阻断、超时及失败退避重试通过接口回归。 |
| 派发测试会话权限 | 通过 | 测试任务获得工作区读取和检索权限。HTTP 回归验证带编辑权限的会话无法作为测试会话恢复。新分配拒绝测试 Agent 执行实施或修复任务，历史分配在创建执行、发布派发和设备领取时被拒绝。真实 OpenCode 与本地模型下，两条只读派发均完成并回传结束事件。 |
| 合并后的干净环境 Compose 验收 | 通过 | 新项目 `titan-stage2-verify` 使用新 PostgreSQL 卷完成构建、迁移、重复迁移、API 和前端健康检查 |
| 真实 OpenCode 模型完整回复 | 通过 | OpenCode 1.19.6 连接 llama.cpp 上的 Qwen2.5 0.5B，精确返回固定标记并送达会话空闲事件。独立会话通过中断并保留历史。详见 [技术验证记录](../specs/001-opencode-poc/research.md)。 |

复跑一致性测试使用启动方法中的隔离 Compose 环境及真实 Git 镜像。用例会生成独立测试身份、Feature 与修订。 [部署和复验](DEPLOYMENT.md) · [测试计划](TEST-PLAN.md)

真实模型参与模式的原始会话依次为 `ses_dd08f08b5ffez3OUJKLRhHecve`、`ses_dd08ef392ffevax1i8ZjnZ34wB`、`ses_dd08ee744ffefzzu0Cjuwz7U02`、`ses_dd08ed7d8ffeMPU55kj1twjF4W`。直接请 Qwen2.5 0.5B 判断通过或失败时，模型曾误报通过。可复跑用例校验计算差值后再交由平台处理复测结果。

实际写入工具补测的会话依次为 `ses_dd07a43efffeOw28IYvIQo05ec`、`ses_dd07a1874ffeWW7ofajsKmiAOb`、`ses_dd07a0c19ffemsg7xjW19nBocX`、`ses_dd079d993ffePheyni6LJAm263`。脚本核验 OpenCode 的工具调用记录、文件内容和工作区差异，然后提交 Git 证据。

## T018 与 T021 验收

2026-12-01 使用独立 Compose 项目 `titan-stage2-agent-bug`、Java 21 容器、PostgreSQL 17、OpenCode 1.19.6 和本地 CPU 推理验证。测试脚本负责准备数据、接收交接、发布派发和写入本地批准文件。测试 Agent 建单并提交复测观察值，开发 Agent 修改文件并提交修复说明，节点从 Worktree 生成和发布实际 Git 提交，平台校验并更新 Bug。验收 Bug 为 `BUG-650fbe3ce0b346f9805b3d12e337c4d0`。

| 步骤 | OpenCode 会话 | Git 提交 | 结果 |
| --- | --- | --- | --- |
| 复现并建单 | `ses_dd040287fffeVSqco1F3Y08fLC` | `cd3dc2ed1ee55eb6d9376ed199b105d17a168393` | 实际 100 元，预期 90 元，平台分派开发 Agent |
| 第一轮修复 | `ses_dd03f502effeN6nzlXwVNVbxyO` | `13984b35de16c2ad3871b35b1afa0fdc549c35d1` | Git 仅修改折扣文件，实际 95 元 |
| 第一轮复测 | `ses_dd03e50e6ffeIB9gSzVys3KiOW` | `13984b35de16c2ad3871b35b1afa0fdc549c35d1` | 原测试 Agent 读取 95 元，平台记录失败并生成下一轮 |
| 第二轮修复 | `ses_dd03da093ffe5ELRH1JbJqHTXl` | `3a2e2058147f016d4cdea2764ac744da15ef708e` | Git 仅修改折扣文件，实际 90 元 |
| 第二轮复测 | `ses_dd03cb184ffeOp9I2JphhbSX3m` | `3a2e2058147f016d4cdea2764ac744da15ef708e` | 原测试 Agent 读取 90 元并请求关闭，平台记录通过及关闭审计 |

另验证未绑定会话、测试 Agent 提交修复、错误 Git 基准、提前关闭和其他成员尝试复测均被拒。重复业务结束请求复用原响应，变更请求重用原幂等键被拒。Java 构建的 8 项测试通过，现有两轮设备 HTTP 与真实模型回归通过，Spec Kit 三份清单的 21 项检查通过，Java 21 校验确认全局需求 32 项均有规范映射。Qwen2.5 0.5B 的首次尝试因输出不符合契约而被拒。 [复跑命令](DEPLOYMENT.md#agent-发起的两轮-bug-闭环)
