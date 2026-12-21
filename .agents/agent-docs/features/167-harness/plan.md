# 167 Harness 执行计划

## 运行模式与门禁状态

- 运行模式: attended
- 组件根: `service/agent-service-adapters/agent-service-adapters-agentcore` 的 `agentcore.harness` 包
- 工件根: `.agents/agent-docs/features/167-harness`（与协议层 `167-e2a-protocol` 并列，同属 issue 167）
- 长期文档根: `.agents/agent-docs`（spec → `specs/`，design 决策 → `designs/`，feature → `features/`，history → `DOCUMENT_HISTORY_INDEX.md`）；用户文档 → `documents/zh`
- 来源工件: spec.md、design.md（本目录）

| 门禁 | 状态 | 轮次 | 评审记录 | 返工目标 | 人工确认 |
|---|---|---:|---|---|---|
| R1 spec 评审 | pending | 0 | 待吉烈评审 | devflow-specify | no |
| R2 design 评审 | pending | 0 | 待吉烈评审 | devflow-design | no |
| R3 test+code 评审 | pending | 0 | 待吉烈检视 | devflow-tdd | no |
| ship DoD | pending | 0 | 待提交后 | N/A | no |

## 恢复指引

上下文丢失后从本文件恢复：

1. 组件根、工件根见上；所有相对路径以仓库根 `C:/Workspaces/openjiuwen/java/fujiliefork/agent-runtime-java` 解析。
2. 读 spec.md 取契约与待定夺事项，读 design.md 取决策、有意偏离清单与测试设计。
3. 门禁全部 pending，五个子包代码与测试已完成、未提交：下一步是吉烈检视，不是继续写代码。
4. 提交纪律：**不得自行 commit**。吉烈明确通知「提交」后才 commit，且不 push。
5. 提交后执行 T7 的晋升步骤。
6. 验证通道：Maven 已可用（e2a 与 adapters-common 已 install，D-1 已关闭）。全量测试：`mvn -B test -pl service/agent-service-adapters/agent-service-adapters-agentcore -Dtest='com.openjiuwen.service.adapters.agentcore.harness.**.*Test'`。独立验证脚本在 `%TEMP%/compile-harness.sh` 与 `%TEMP%/run-harness-tests.sh`（临时目录，仅作备用通道，重开后需按 design.md §5.3 重建）。

## 计划边界

- 范围内：五个子包 39 个主源文件、内置权限策略资源、23 个测试类 168 用例、spec/design/plan 三份记录。
- 范围外：server 模块的 Spring 装配与 `ManagedCommandRuntime` 创建时机（归 AgentServer 开发）；协议层实现；会话存储；team、hooks、插件宿主。

## 任务拆解

### T1: event 子包  [done]

- `HarnessChunkEventMapper`（实现协议层 `ChunkEventMapper` 10 方法）、`HarnessTokenEstimator`、`SensitiveDataFilter`、`ToolDisplay`、`TodoSnapshot`。
- 有意偏离：`TodoSnapshot` 删除依赖私仓 `Paths` 单例的方法；`SensitiveDataFilter` 不迁 logback 内嵌类。
- 实现期修复（吉烈 2026-12-18 决定，spec H-1）：`Authorization: Bearer <token>` 掩码失效 → 新增专用 `authorization` 规则。
- 测试 5 类 22 用例：`HarnessChunkEventMapperTest`（21）、`HarnessTokenEstimatorTest`（3）、`SensitiveDataFilterTest`（16）、`ToolDisplayTest`（5）、`TodoSnapshotTest`（3）。

### T2: prompts 子包  [done]

- `HarnessPromptTemplates`（私仓 `SwarmPromptTemplates`）、`RuntimePromptRail`、`ResponsePromptRail`、`RuntimePromptContext`、`RuntimePromptContextRegistry`、`PromptMessageSupport`。
- 提示词正文与 `jiuwenswarm.runtime` 分节名保留原名。
- 测试 1 类：`RuntimePromptRailTest`。

### T3: tools 子包  [done]

- 17 个主文件：`WorkspaceFiles`、`CommandRiskClassifier`、`ManagedCommandRuntime`（579 行）、`HarnessToolRegistry`、`HarnessToolContext`、`HarnessToolProvider`、`HarnessJson`、`ToolSupport`、`ToolResourcePolicy`、`FreeSearchFallback`、`SendFileToolkit`，及 `Workspace`/`SendFile`/`Command`/`Web`/`Todo`/`Memory` 6 个 provider。
- 有意精简：`SendFileToolkit` 摘除 team/code 专用入口；`sandboxCommand` 放宽为包内可见。
- 测试 8 类：`CommandRiskClassifierTest`、`WorkspaceFilesTest`、`HarnessToolRegistryTest`、`CommandToolProviderTest`、`MemoryToolProviderTest`、`TodoToolProviderTest`、`SendFileToolkitTest`、`WebToolProviderTest`。

### T4: rails 子包  [done]

- `HarnessStreamEventRail`（私仓 `JiuSwarmStreamEventRail`，剥离 Symphony）、`HarnessPermissionRail`（读 classpath 策略）、`MultimodalImageRail`、`ResumedToolEvents`、`ToolProgressContext`。
- 资源 `harness/harness-permissions.yaml`：私仓 config.yaml permissions 段最小集。
- 实现期修复（吉烈 2026-12-18 决定，spec H-2）：`MultimodalImageRail` 的图片块剥离失效 → 直接调用 `BaseMessage.setContent`。
- 测试 3 类 20 用例：`HarnessPermissionRailTest`（8）、`MultimodalImageRailTest`（8）、`ResumedToolEventsTest`（4）。

### T5: agent 子包  [done]

- `HarnessAgentFactory`、`HarnessOptions`、`HarnessOpenAiCompatibleModelClient`、`ScopedAgentTool`、`HistoryAwareCoreAgentHandler`、`PooledCoreRunnerLifecycle`。
- 四项装配决策见 design.md HD-1 ~ HD-4。
- 测试 6 类：`HarnessOptionsTest`、`HarnessOpenAiCompatibleModelClientTest`、`HarnessAgentFactoryTest`、`ScopedAgentToolTest`、`HistoryAwareCoreAgentHandlerTest`、`PooledCoreRunnerLifecycleTest`。

### T6: 工作项记录  [done]

- 本目录 spec.md、design.md、plan.md。

### T7: 晋升到 .agents 长期文档与 documents/zh  [pending]

- 须待 commit hash 可用后执行（`.agents` 记录以 commit 为锚）。
- spec → `specs/INDEX.md`；design 决策 HD-1 ~ HD-8 → `designs/INDEX.md`；feature → `features/INDEX.md` 与 `DOCUMENT_HISTORY_INDEX.md`。
- `documents/zh`：新增 harness 组件的说明页与 `SUMMARY.md` 条目；新增接口（`HarnessAgentFactory`、`HarnessOptions`、`HarnessToolRegistry`、`HistoryAwareCoreAgentHandler`）的接口说明。

## 评审返工队列

| 编号 | 来源 | 内容 | 状态 |
|---|---|---|---|
| — | — | 尚无评审意见 | — |

## 风险与待确认

| 编号 | 事项 | 需要谁 | 状态 |
|---|---|---|---|
| Q-1 | spec H-1：`SensitiveDataFilter` 的 Bearer 掩码失效是否本期修复 | 吉烈 | **已关闭**（2026-12-18）：修复。16 用例通过；已知限制登记为 H-5 |
| Q-2 | spec H-2：`MultimodalImageRail` 图片剥离失效是否本期修复 | 吉烈 | **已关闭**（2026-12-18）：修复。8 用例通过 |
| Q-3 | spec H-3：server 侧何时创建 `ManagedCommandRuntime`（决定 `bash` 工具何时可用） | 吉烈 / server 开发会话 | **已转出**（2026-12-18）：吉烈决定随 AgentServer 开发一并处理，本组件不再跟踪 |
| Q-4 | 适配层设计 v1.2 与实现的偏差尚未回写 | 吉烈 | **已关闭**（2026-12-18）：已回写为 v1.3（§1.6 第 14~18 条、§5.5 更正 8 行新增 4 行、§7 关闭 O3/O4/O7）。资料库同步见 Q-5 |
| Q-5 | 设计文档 v1.3 同步到资料库：整篇覆盖已有的同名在线文档 | 吉烈 | **已关闭**（2026-12-18）：吉烈确认后覆盖，读回校验通过（节点不变，版本前进，v1.3 标记全部命中） |

## 债务登记

| 编号 | 债务 | 计划 |
|---|---|---|
| D-1 | e2a 与 adapters-common 未 install 前，`adapters-agentcore` 不能单独走 Maven | **已关闭**（2026-12-18）：两个模块已 install，Maven 全量 168/168 通过 |
| D-2 | Windows 上未验证 bwrap 真实进程生命周期 | Linux 环境补跑 `CommandToolProviderTest` 的真实路径 |
| D-3 | `MultimodalImageRail` 有 2 处 `unchecked` 警告（忠实迁移自私仓） | 保持现状。Q-2 的修复没有改动泛型代码，警告与修复无关 |
