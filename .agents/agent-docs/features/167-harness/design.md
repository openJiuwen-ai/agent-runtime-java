# 167 Harness 组件设计（agentcore.harness）

## 身份信息

| 字段 | 内容 |
|---|---|
| 类型 | AR |
| ID | 167 |
| 所属组件 | `agent-service-adapters-agentcore` / `agentcore.harness` |
| 上游追溯 | [spec.md](spec.md)；《Java 内核接入 JiuwenSwarm：Agent 适配层设计》v1.9 |
| 状态 | 已实现，待吉烈检视。12-24 追加安全能力后 adapters-agentcore 686 用例通过 |

## 1. 结构

### 1.1 五个子包与依赖方向

```
event   ──► spec.dto (QueryChunk / ServeRequest)
   │        e2a.bridge (ChunkEventMapper / TokenEstimator 接口)
   │
prompts ──► (仅 JDK + core foundation)
   │
tools   ──► core.foundation.tool, CwdContext
   │
rails   ──► event, prompts, tools
   │        core.harness (DeepAgentRail, PermissionEngine, SensitiveDataFilter 来源)
   │
agent   ──► rails, tools, prompts
            core.harness (HarnessFactory, DeepAgent, DeepAgentConfig)
            adapters-common (LlmModelCatalog.ModelDefinition)
            agentfw (JiuwenCoreAgentHandler, CoreRunnerLifecycleCoordinator)
            external (ExternalSvcAdapterRegistrar)
            spec.hosting (HostedAgentDefinitions)
```

依赖只向下。`agent` 是唯一可以触及 `agentfw`/`external`/`adapters-common` 的子包；其余四个子包只依赖 core、spec 与 harness 内部。

### 1.2 与协议层的接缝

协议层会话冻结了两个接口，harness 提供实现：

| 接口 | 实现 | 说明 |
|---|---|---|
| `e2a.bridge.ChunkEventMapper`（10 方法） | `event.HarnessChunkEventMapper` | 把 core 的流式 chunk 映射为协议层 `QueryChunk` |
| `e2a.bridge.TokenEstimator` | `event.HarnessTokenEstimator` | 文本 token 估算 |

两个模块工作树不相交。e2a 的接口已随模块 install 到本地仓库，harness 直接依赖其产物；在 Maven 不可用时，备用验证通道把这两个接口的**源文件**并入编译。

### 1.3 装配入口

```
server 模块
   │  ModelDefinition (adapters-common)  +  workspaceRoot  +  HarnessOptions
   ▼
HarnessAgentFactory.build(...)
   │
   ├─ HarnessToolRegistry.defaults().build(HarnessToolContext)   → 17 个一方工具（传入命令运行时时另加 bash、process_status、process_stop，共 20 个）
   │     └─ ScopedAgentTool 包装，Core 资源 id 加 "harness.instance.<uuid>." 前缀
   │
   ├─ DeepAgentConfig
   │     systemPrompt = HarnessPromptTemplates.identityAndTaskExecution()
   │     rails        = [RuntimePrompt, ResponsePrompt, StreamEvent, SysOperation,
   │                    SkillUse("all"), Security, Permission] + 额外 rail（按类型去重）
   │     model        = HarnessOpenAiCompatibleModelClient (provider "HarnessOpenAI")
   │
   ├─ HarnessFactory.createDeepAgent(card, config, workspace)      (core)
   └─ DeepAgent.registerHarnessTool(tool) 逐个回填 AbilityManager
```

私仓 `SwarmAgentFactory` 有 8 个 `build` 重载，多数为 team、code profile 与兼容测试开口。一期收敛为 3 个：默认、带选项、带显式工具列表；可变部分集中到 `HarnessOptions`。

## 2. 决策

| 编号 | 决策 | 理由 | 由谁定 |
|---|---|---|---|
| HD-1 | 装配入参用 `LlmModelCatalog.ModelDefinition`，harness 不新建 LLM 配置类型 | 该 record 已在 `adapters-common`，harness 可直接依赖；`ResolvedLlmConfig` 在 `agent-service-app`，依赖它违反 v1.5 规则。配置解析链路（`LlmProperties` → `ApiConfigLoader` → `LlmConfigResolver`）留在 app 由 server 复用 | 吉烈 2026-12-18 |
| HD-2 | `UserHookRail`、`TeamModelPromptRail` 不迁 | 分别依赖 `HooksConfig` 与 team 包，均不在一期范围 | 吉烈 2026-12-18 |
| HD-3 | 模型客户端迁入，改名 `HarnessOpenAiCompatibleModelClient`，provider 名 `HarnessOpenAI`，去掉构造器里的"插件未服务"WARN | 一期无插件宿主，该 WARN 每次建模型必触发且必然误报 | 吉烈 2026-12-18 |
| HD-4 | `HistoryAwareCoreAgentHandler` 三个构造器原样迁入，连同 `PooledCoreRunnerLifecycle` | 保留池化生命周期入口 | 吉烈 2026-12-18 |
| HD-5 | 权限策略从 classpath 资源加载，一期只读 | 不迁 `PermissionsPersist`/`PermissionsConfigRpc` | 吉烈（前次会话） |
| HD-6 | `SkillUseRail(skillDirectories, "all")` 恒装配，`enableSkillDiscovery(true)` | core 0.1.19 的 `DeepAgent` 在开启发现时会自动补一个 `auto_list` 模式的 `SkillUseRail`；私仓显式装配是为了把模式固定为 `all`。改成"有目录才装"会让 core 接管模式，属行为变更 | 本会话核实 core 源码后决定 |
| HD-7 | `HarnessOptions` 默认 `maxIterations=25`、`timeout=600s` | 对齐私仓 `JiuWenSwarmDeepAdapter` 的回退值；runtime 仓 `LlmConfigResolver` 的 5 次 / 60s 是 ReAct 单智能体默认，不适用于 DeepAgent 产品路径 | 本会话核实私仓源码后决定 |
| HD-8 | 私仓既有缺陷：发现时先用特征化测试记录并交吉烈定夺；吉烈决定修复的，改为正向测试固化 | 忠实迁移纪律要求不悄悄改行为，但不排斥经确认的修复。2026-12-18 吉烈决定修复两项：`SensitiveDataFilter` 的 `Authorization` 掩码（spec H-1）、`MultimodalImageRail` 的图片块剥离（spec H-2） | 吉烈 2026-12-18 |

## 3. 有意偏离私仓清单

| 位置 | 私仓 | harness | 类型 |
|---|---|---|---|
| 类名 | `Swarm*`、`JiuSwarm*` | `Harness*` | 命名纪律 |
| provider id / tool id | `swarm.` 前缀 | `harness.` 前缀 | 命名纪律 |
| Core 资源作用域 | `swarm.instance.` | `harness.instance.` | 命名纪律 |
| 线程名 | `swarm-command-output-` | `harness-command-output-` | 命名纪律 |
| `ManagedCommandRuntime.sandboxCommand` | private | 包内可见 | 供测试验证沙箱参数拼装 |
| `SendFileToolkit` | 含 7 参兼容构造器与 `sendFile()` | 摘除 | team/code 专用 |
| `TodoSnapshot.loadTodoSnapshotForFrontend` | 依赖私仓 `Paths` 单例 | 删除 | 无调用方，去除私仓单例依赖 |
| `TeamFailureDiagnostic.message` | 独立类 | 内联为 `safeFailureMessage` | 避免整迁 |
| `UserPromptBuilder` 三函数 | 独立类 | 内联进 `MultimodalImageRail` | 避免整迁 |
| `HarnessJson` | 包内可见 | public | rails 跨包需要 |
| `SensitiveDataFilter.SanitizingMessageConverter` | 内嵌 logback 类 | 不迁 | runtime 仓日志走 SLF4J |
| 提示词正文、`jiuwenswarm.runtime` 分节名、`__jiuwenswarm_session_id__` 状态键 | — | **保留原名** | 模型请求内容 / 与 Python 互操作 |
| `SensitiveDataFilter` 的 `authorization` 键 | 并入通用键值规则，值在首个空白处截断，`Bearer <token>` 只掩掉 scheme | 专用规则，值含可选 scheme 前缀，整体掩码 | 缺陷修复（spec H-1） |
| `MultimodalImageRail.stripImageContentFromModelContext` | `getDeclaredMethod("setContent")` 反射改写，对子类必然失败 | 直接调用 `BaseMessage.setContent` | 缺陷修复（spec H-2） |

## 4. 私仓行为特征化（非缺陷，勿"修"）

以下行为在迁移中被测试固化，避免后续被当作 bug 误改：

- `CommandRiskClassifier` 边界正则含空白分隔：`echo sudo` 也判提权（刻意保守）；`npm install` 归依赖安装。
- `ToolSupport.sessionId` 无 session 时回退 `"default"`，不抛。
- todo 工具对模型不抛异常，非法 session id 返回 `TODO_INVALID` 结构化失败。
- `memory_search` 只拦严格空串。
- `SendFileToolkit` 裸字符串当单路径，相对路径报 `FORBIDDEN_PATH`。
- `SendFileToolProvider` 未覆写 `order()`，默认 100 排最后。
- `ToolDisplay` 保留 team 分支的死代码（纯函数）。

## 5. 测试设计

### 5.1 分层

| 层 | 对象 | 手段 | 用例数 |
|---|---|---|---|
| 纯函数 | `CommandRiskClassifier`、`SensitiveDataFilter`、`ToolDisplay`、`TodoSnapshot`、`HarnessTokenEstimator`、`ScopedAgentTool`、`HarnessOptions`、`HarnessOpenAiCompatibleModelClient`、`HarnessChunkEventMapper`、`RuntimePromptRail` | 直接调用 | 84 |
| 隔离协作 | 六个 tool provider 及其底层、`HarnessToolRegistry`、`HarnessPermissionRail`、`MultimodalImageRail`、`ResumedToolEvents` | 临时目录、假 bwrap、动态 Proxy | 69 |
| 真实装配 | `HarnessAgentFactory` | 真实 `HarnessFactory.createDeepAgent`，不初始化 | 7 |
| 协作隔离 | `HistoryAwareCoreAgentHandler`、`PooledCoreRunnerLifecycle` | Mockito mock + `mockStatic(Runner)` | 8 |

#### 5.1.1 用例追踪表

用例编号 `TC-<包>-<序号>`，对应测试方法名见右列。agent 包逐条列出（本组件装配入口，本会话新写）；其余四包按类汇总，计数与 `@Test` 方法数一致。

**agent 包（38 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-AGENT-01 | 默认选项 | 任务循环开、迭代上限 25、超时 600s、三个列表为空 | `HarnessOptionsTest.defaultsMatchTheProductRuntime` |
| TC-AGENT-02 | 构建器逐项设值 | 每个取值与设置一致 | `HarnessOptionsTest.builderAppliesEverySetting` |
| TC-AGENT-03 | 构建后修改源列表 | 选项内容不变；选项列表不可变 | `HarnessOptionsTest.listsAreCopiedSoLaterMutationCannotChangeBuiltOptions` |
| TC-AGENT-04 | 迭代上限为 0 或负 | 抛 `IllegalArgumentException` | `HarnessOptionsTest.rejectsNonPositiveIterationLimit` |
| TC-AGENT-05 | 超时为 null、0 或负 | 抛 `IllegalArgumentException` | `HarnessOptionsTest.rejectsMissingOrNonPositiveTimeout` |
| TC-AGENT-06 | 依次加入两个 MCP 服务器 | 保持插入顺序 | `HarnessOptionsTest.mcpServersKeepInsertionOrder` |
| TC-AGENT-07 | 构造任意模型的请求 | 不含 `temperature` 与 `top_p` | `HarnessOpenAiCompatibleModelClientTest.removesSamplingParametersSoTheProviderDecides` |
| TC-AGENT-08 | 构造请求（传 max_tokens=64） | `model` 与 `max_tokens` 原样保留，不含 `reasoning_split` | `HarnessOpenAiCompatibleModelClientTest.keepsEveryOtherParameter` |
| TC-AGENT-09 | 模型名以 `MiniMax-M` 开头 | `reasoning_split=true` | `HarnessOpenAiCompatibleModelClientTest.enablesReasoningSplitForTheMiniMaxFamily` |
| TC-AGENT-10 | 模型名为 `MiniMax-Text` | 不含 `reasoning_split` | `HarnessOpenAiCompatibleModelClientTest.keepsOtherModelFamiliesUnchanged` |
| TC-AGENT-11 | 读取 provider 名 | 不含 swarm、jiuwen | `HarnessOpenAiCompatibleModelClientTest.providerNameCarriesNoProductPrefix` |
| TC-AGENT-12 | 连续两次注册 provider | 不抛 | `HarnessOpenAiCompatibleModelClientTest.providerRegistrationIsRepeatableAndDoesNotThrow` |
| TC-AGENT-13 | 注册后构造 `Model` | Core 能解析该 provider，不抛 | `HarnessOpenAiCompatibleModelClientTest.coreResolvesTheRegisteredProviderWhenAModelIsBuilt` |
| TC-AGENT-14 | 默认选项构建 agent | rail 顺序：Runtime → Response → StreamEvent → SysOperation → SkillUse → Security → Permission | `HarnessAgentFactoryTest.wiresTheBuiltInRailsInProductOrder` |
| TC-AGENT-15 | 默认选项构建 agent | 工具表含 `read_file`、`todo_create`、`memory_search`、`web_free_search` | `HarnessAgentFactoryTest.registersEveryFirstPartyToolWithTheAbilityManager` |
| TC-AGENT-16 | 默认选项构建 agent | 工具表不含 `bash` | `HarnessAgentFactoryTest.theCommandToolIsAbsentWithoutACommandRuntime` |
| TC-AGENT-17 | 连续构建两个 agent | 工具 Core 资源 id 不同，均以 `harness.instance.` 开头 | `HarnessAgentFactoryTest.eachAgentOwnsAPrivateToolScope` |
| TC-AGENT-18 | 传入仅含 `probe` 的工具列表 | 工具表为 `[probe, skill_tool]` | `HarnessAgentFactoryTest.explicitToolsReplaceTheDefaultToolSet` |
| TC-AGENT-19 | 额外传入一个 `SecurityRail` | 只有一个 `SecurityRail` | `HarnessAgentFactoryTest.anAdditionalRailOfAnExistingTypeIsNotDuplicated` |
| TC-AGENT-20 | 额外传入新类型 rail | 排在 `HarnessPermissionRail` 之后 | `HarnessAgentFactoryTest.anAdditionalRailOfANewTypeIsAppendedAfterTheBuiltInOnes` |
| TC-AGENT-21 | 包装工具 | Core 资源 id 加前缀，模型可见名不变 | `ScopedAgentToolTest.prefixesTheResourceIdAndKeepsTheModelVisibleName` |
| TC-AGENT-22 | 包装带 flags 的工具 | `parallelSafe`、`stateless`、`idempotent` 被复制 | `ScopedAgentToolTest.copiesTheCardFlagsOfTheDelegate` |
| TC-AGENT-23 | 调用包装工具的 invoke 与 stream | 委托给被包装工具 | `ScopedAgentToolTest.delegatesInvocationAndStreaming` |
| TC-AGENT-24 | 续跑结果为 `interrupt` 且 state 非空 | 输出即 state 列表 | `HistoryAwareCoreAgentHandlerTest.resumedOutputKeepsInterruptStatesAsTheStreamPayload` |
| TC-AGENT-25 | 续跑结果为 `interrupt` 但 state 为空 | 抛 `IllegalStateException` | `HistoryAwareCoreAgentHandlerTest.resumedOutputRejectsAnInterruptionWithoutState` |
| TC-AGENT-26 | 续跑结果为 `error` | 输出一个 `type=error` 的 `OutputSchema` | `HistoryAwareCoreAgentHandlerTest.resumedOutputWrapsAnErrorResult` |
| TC-AGENT-27 | 续跑结果为普通对象 | 原样作为单元素输出 | `HistoryAwareCoreAgentHandlerTest.resumedOutputPassesThroughAnyOtherResult` |
| TC-AGENT-28 | 续跑结果为 null | 抛 `NullPointerException` | `HistoryAwareCoreAgentHandlerTest.resumedOutputRejectsAnEmptyResult` |
| TC-AGENT-29 | 请求含 3 条历史 + 1 条当前 | 写入 3 条，类型分别为 User/Assistant/Tool | `HistoryAwareCoreAgentHandlerTest.restoreHistorySeedsPriorTurnsButNotTheCurrentOne` |
| TC-AGENT-30 | Core 无该会话上下文 | 先 `initContext` 再写入 | `HistoryAwareCoreAgentHandlerTest.restoreHistoryCreatesTheContextWhenCoreHasNone` |
| TC-AGENT-31 | Core 已有该会话上下文 | 不写入、不重建 | `HistoryAwareCoreAgentHandlerTest.restoreHistorySkipsAConversationCoreAlreadyKnows` |
| TC-AGENT-32 | 请求 metadata 含 `runtime.remoteToolResults` | 不查上下文 | `HistoryAwareCoreAgentHandlerTest.restoreHistorySkipsRemoteToolResultCarryingRequests` |
| TC-AGENT-33 | 会话 id 为 null/空白、消息为 null、仅 1 条 | 均不查上下文 | `HistoryAwareCoreAgentHandlerTest.restoreHistorySkipsRequestsWithoutAConversation` |
| TC-AGENT-34 | `reactAgent()` 不是 `ReActAgent` | 抛 `IllegalStateException` | `HistoryAwareCoreAgentHandlerTest.restoreHistoryRequiresACoreRuntimeThatExposesItsConversation` |
| TC-AGENT-35 | 依次 attach 两个条目后 close 两次 | `Runner.start()` 恰好一次 | `PooledCoreRunnerLifecycleTest.startsTheSharedRunnerOnceAcrossSeveralEntriesAndStopsOnce` |
| TC-AGENT-36 | close 后再 attach | 抛 `IllegalStateException`，不启动 Runner | `PooledCoreRunnerLifecycleTest.rejectsAnAttachAfterClose` |
| TC-AGENT-37 | 未 attach 就 close | 不触碰 Runner | `PooledCoreRunnerLifecycleTest.closeWithoutAnyAttachNeverTouchesTheRunner` |
| TC-AGENT-38 | registrar 为 null | 抛 `NullPointerException` | `PooledCoreRunnerLifecycleTest.rejectsAMissingRegistrar` |

**其余四包（130 个，按类汇总）**

| 测试类 | 用例数 | 覆盖点 |
|---|---:|---|
| `event.HarnessChunkEventMapperTest` | 21 | `ChunkEventMapper` 10 个方法对各类 core chunk 的映射；身份字段提升；敏感信息过滤接入 |
| `event.HarnessTokenEstimatorTest` | 3 | 空串、ASCII、CJK 的 token 估算 |
| `event.SensitiveDataFilterTest` | 16 | 密钥/凭据/内网地址掩码；`Authorization` 值含 scheme 整体掩码（Bearer/Basic、`X-` 前缀、通用规则不受影响） |
| `event.ToolDisplayTest` | 5 | 工具显示名；`call_goal` schema 注入；返回等值副本 |
| `event.TodoSnapshotTest` | 3 | todo 列表格式化 |
| `prompts.RuntimePromptRailTest` | 9 | 运行时上下文注入；分节名保留 |
| `tools.CommandRiskClassifierTest` | 11 | 风险分级；`echo sudo` 判提权、`npm install` 归依赖安装的特征化 |
| `tools.CommandToolProviderTest` | 8 | bwrap 缺失 → `COMMAND_UNAVAILABLE`；违规命令拒绝；`writable_paths` 暴露宿主根拒绝；沙箱参数拼装 |
| `tools.HarnessToolRegistryTest` | 5 | 17 个工具 id 与顺序；无命令运行时跳过 bash；搜索工具的环境变量开关；重名与空 id 拒绝 |
| `tools.MemoryToolProviderTest` | 5 | 记忆增删查；`memory_search` 只拦严格空串 |
| `tools.TodoToolProviderTest` | 4 | todo 工具；非法 session 返回 `TODO_INVALID` |
| `tools.SendFileToolkitTest` | 7 | 发送文件；裸字符串相对路径报 `FORBIDDEN_PATH` |
| `tools.WebToolProviderTest` | 6 | SSRF 守卫（字面 IP、私网地址）；引擎顺序 |
| `tools.WorkspaceFilesTest` | 7 | 越界拒绝；符号链接拒绝；编辑歧义；租户根优先 |
| `rails.HarnessPermissionRailTest` | 8 | 内置策略加载（21 条 bash 规则）；违规直接拒；`ls` 放行；`rm` 中断；用户拒绝/批准；非拦截工具放行 |
| `rails.MultimodalImageRailTest` | 8 | 图片块计数；子类消息的图片块被原地移除；纯图片消息替换为占位文本 |
| `rails.ResumedToolEventsTest` | 4 | 审批恢复的订阅、发布、清理 |

### 5.2 关键手法

- **不触网**：`HarnessAgentFactory` 测试构建真实 `DeepAgent` 但不调 `ensureInitialized`，模型客户端测试只调纯函数 `buildRequestParams`。
- **Windows 上的 bwrap**：`ManagedCommandRuntime` 强依赖 `/usr/bin/bwrap`。测试写一个可执行的假文件让 `requireOpen` 放行，以覆盖后续校验层。
- **Runner 隔离**：`PooledCoreRunnerLifecycle.attach` 会调 `Runner.start()`，用 `mockStatic(Runner.class)` 隔离。
- **静态表隔离**：`ResumedToolEvents` 用静态 `ConcurrentHashMap`，每个测试用 UUID 作 session id。

### 5.3 验证通道

e2a 与 adapters-common 已 install（2026-12-18），`adapters-agentcore` 可直接走 Maven。全量测试：

```bash
mvn -B test -pl service/agent-service-adapters/agent-service-adapters-agentcore \
    -Dtest='com.openjiuwen.service.adapters.agentcore.harness.**.*Test'
```

结果：23 个测试类 168 用例全部通过。

备用通道（Maven 不可用时）：`javac --release 17 -Xlint:all` + JUnit Platform 启动器。
- classpath：core 仓 `core/target/classes`、本模块 `target/classes`、spec jar、Mockito 全套。
- 源列表：harness 全部源文件 + e2a 两个接缝接口源文件 + `LlmModelCatalog.java`。
- 结果：主源 39 文件 / 73 class / 0 错误 / agent 包 0 警告。

## 6. 风险

| 编号 | 风险 | 应对 |
|---|---|---|
| HR-1 | e2a 或 adapters-common 的 API 变动会使 harness 编译失败 | 接缝接口已冻结；两个模块已 install，后续改动由 Maven 增量编译暴露 |
| HR-2 | Windows 无法验证 bwrap 真实进程 | 校验层已覆盖；真实进程验证留 Linux |
| HR-3 | `bash` 工具依赖 server 装配 `ManagedCommandRuntime` | 已转 AgentServer 开发处理（spec H-3） |
| HR-4 | AgentServer 进程异常退出时，`ManagedCommandRuntime` 启动的命令进程不会被回收（不创建新进程组） | 见适配层设计 §7 的 O5，是否改为新进程组待吉烈决定（spec H-6） |
| HR-5 | `SensitiveDataFilter` 对 `token: Bearer <value>` 这类非 `authorization` 键后跟 scheme 的写法只掩掉 scheme 词 | 已知限制，保持现状（spec H-5）。修复需放宽所有键的值匹配，可能吞掉后续字段 |
