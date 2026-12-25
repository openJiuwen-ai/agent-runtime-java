# 167 AgentServer 实例设计（agent-service-server）

## 身份信息

| 字段 | 内容 |
|---|---|
| 类型 | AR |
| ID | 167 |
| 所属组件 | `service/agent-service-server` 模块（新增）；`agent-service-app` 与 harness 的增量改动 |
| 上游追溯 | [spec.md](spec.md)；《Java 内核接入 JiuwenSwarm：AgentServer 实例设计》v1.26；总设计 v3.6。仍约束后续工作的决策已晋升到仓内：[D_20261224_agentserver-permission-policy](../../designs/active/D_20261224_agentserver-permission-policy.md) |
| 状态 | 开发完成，待吉烈检视。12-24 追加安全能力后：server 420、e2a 108、adapters-agentcore 686 用例通过 |

## 1. 结构

### 1.1 三个包与依赖方向

```
bootstrap ──► agent, session
   │           e2a (E2ARequestHandler, E2AWireConfiguration 等装配入口)
   │           spec (ServeOrchestrator, AgentHandler, SessionStore 以外的 SPI/DTO)
   │           app (仅 @Import 其自动装配与 RestIngressSwitch 常量；不引用 controller/orchestrator 实现)
   │           harness.agent (HarnessLifecycleConfiguration, HistoryAwareCoreAgentHandler)
   │           harness.tools (ManagedCommandRuntime)
   ▼
agent ──────► session, spec, e2a.bridge, adapters.common, harness.agent/tools
   │
   ▼
session ────► 仅 JDK + Jackson
```

依赖只向下。`session` 包不依赖 Spring，`FileSessionStore` 可以脱离容器单独测试。server 源码对 agent-core 零引用；对适配层只引用 `agentcore.harness.*` 入口包。这两条由 `DependencyRuleTest` 以源码扫描方式约束。

### 1.2 请求到 Agent 的路径

```
gateway ──WebSocket──► e2a.E2ADispatcher ──► AgentServerHandler (E2ARequestHandler, 9 个 RPC)
                                                   │
                                                   │ chat.send：读会话 → 绑定模型 → 构建 ChatExecution
                                                   ▼
                                          spec.ServeOrchestrator (app 的 DefaultServeOrchestrator)
                                                   │  prepareTask / stream / completeTask(finally)
                                                   ▼
                                          RoutingAgentHandler (进程级，实现 spec.AgentHandler)
                                                   │  prepareTask：消费一次性模型绑定 → HarnessAgentFactory.build
                                                   │  completeTask：关闭 Agent
                                                   ▼
                                          HistoryAwareCoreAgentHandler (harness.agent) ──► Core Runner
```

`AgentServerHandler` 不直接持有 Agent。每个 `chat.send` 经 SDK 编排器进入 `RoutingAgentHandler`，由后者在该请求的生命周期内构建并释放 Agent。SDK 在 `finally` 中调用 `completeTask`，保证恰好释放一次。

### 1.3 会话目录布局

与 Python 侧 0.2.5 一致，根目录默认 `<gateway 数据目录>/agent/sessions-java/`：

```
<sessions-root>/
├── .locks/                 每会话一把文件锁
├── .create-tokens/         create_token → session_id 的幂等记录
└── <session_id>/
    ├── metadata.json       会话元数据，含 processing 标志（原子写入）
    ├── history.jsonl       对话历史（只追加）
    └── context-usage.json  上下文用量（可选）
```

`metadata.json` 携带 `processing` 标志。进程启动时 `AgentServerConfiguration.sessionStore()` 创建存储后立即调用 `resetProcessing()`，清掉上一进程遗留的标志；无法清理的会话 id 记 WARN，不阻断启动（R6、I4）。

### 1.4 配置与路径解析

| 项 | 来源（优先级从高到低） |
|---|---|
| 数据目录 | `openjiuwen.agent-server.paths.data-dir` → 环境变量 `AGENT_GATEWAY_DATA_DIR` → 旧名 `JIUWENSWARM_DATA_DIR` → `~/.jiuwenswarm` |
| 会话根目录 | `openjiuwen.agent-server.paths.sessions-dir` → `<数据目录>/agent/sessions-java` |
| 模型配置文件 | `openjiuwen.agent-server.paths.config-file` → `<数据目录>/config/config.yaml` |

与 gateway 的 `paths.py` 保持同一规则，使 Java 实例与 gateway 共用同一份 `config.yaml`。空白环境变量视为未设置。

## 2. 决策

| 编号 | 决策 | 理由 | 由谁定 |
|---|---|---|---|
| SD-1 | 实例依赖 `agent-service-app`，复用其编排器、生命周期与 A2A 协议；用 REST 开关关闭其 REST 入口（N1） | 自建编排器会与 SDK 的取消、生命周期、A2A 逻辑重复；REST 路径与 E2A 共用端口会冲突 | 吉烈 2026-12-18 |
| SD-1a | REST 开关放在每个入口类的 `@ConditionalOnProperty` 上，而非组件扫描上 | controller 包内含被依赖的服务 bean，整体排除会让依赖方启动失败 | 本会话核实源码后决定 |
| SD-1b | 开关属性 `openjiuwen.service.rest.enabled`，`matchIfMissing = true` | 保持 app 既有的默认行为：不设属性的应用不受影响（v1.4 增量原则） | 本会话 |
| SD-2 | 实例的 `application.yml` 显式写 `openjiuwen.service.llm.model-selection-enabled: false` | 该属性是 app 既有开关，默认已关闭（无 `matchIfMissing`）。显式写出是为了表明意图：模型配置来自 gateway 的 `config.yaml`，不走 SDK 的 `LlmModelCatalog`。它不改变行为 | 本会话 |
| SD-3 | 取消通过中断 `ChatExecution` 登记的执行线程传递；Agent 不在取消时关闭 | 与 SDK 的线程模型一致；`completeTask` 负责释放 | 吉烈（前次会话） |
| SD-4 | `chat.interrupt` 除中断线程外，还调用 `ManagedCommandRuntime` 终止该会话的前台命令 | 否则 bash 工具启动的子进程在中断后继续运行 | 本会话 |
| SD-5 | 模型配置缓存按文件**内容**判定，不按 `(mtime, size)` | 等长且同毫秒的改写会命中旧缓存，违反 A11「改写后生效」 | 本会话（测试暴露） |
| SD-6 | `is_default` 只认显式标记；「无标记取第一条」只在 `select()` 兜底 | 原实现把首条隐式当默认，用户把后续模型设为默认时失效 | 本会话（测试暴露） |
| SD-7 | 默认数据目录对齐 gateway：`AGENT_GATEWAY_DATA_DIR` / `JIUWENSWARM_DATA_DIR` / `~/.jiuwenswarm` | 原自造 `~/.openjiuwen-agent` 与 `OPENJIUWEN_AGENT_SERVER_DATA_DIR`，与 gateway 不共用目录，`config.yaml` 读不到 | 本会话（测试暴露） |
| SD-8 | 进程级 Runner 的所有者 `PooledCoreRunnerLifecycle` 由适配层新增的 `HarnessLifecycleConfiguration` 封装为 bean，server 用 `@Import` 引入 | server 不得引用 `agentcore.external.ExternalSvcAdapterRegistrar`（v1.5 依赖规则）；依赖检查抓到越界后改为此结构 | 本会话（依赖检查暴露） |
| SD-9 | `FileSessionStore.create()` 的「已存在」判定与 `resetProcessing()` 的读写各放进同一把会话锁 | 缩小 create 与并发 rename 之间、读标志与写回之间的窗口。两处均无已知实际风险，属顺手收紧 | 本会话 |
| SD-10 | `history.get` 的帧序号由 handler 顺延写出，但真实链路中会被 dispatcher 的 `active.sequence()` 覆盖（`AtomicInteger(-1)` 起算） | 核实 dispatcher 源码后确认 handler 内序号无效；不在 handler 内另做编号，避免双重编号的误解 | 本会话 |
| SD-11 | 新增 `LifecycleInterruptHandler` 实现 `spec.AgentInterruptHandler`，把 SDK 的生命周期中断转给 `RoutingAgentHandler.interrupt()` | 不补则进程关闭、A2A pause/terminate 只能取消流，模型循环继续跑。SDK 用 `List<AgentInterruptHandler>` 收集所有 bean，`ActiveStreamInterruptor` 逐个调用且 try/catch 隔离，多一个实现不改变任何既有调用 | 吉烈 2026-12-19（授权自行评估） |
| SD-12 | 新增 `DotEnv` 读取 gateway 的 `<config 目录>/.env`，作为进程环境之后的第二来源 | 个人版把 API key 写进 `.env`，从不写 `config.yaml`（gateway `config.py:1108` 直接 `os.getenv("API_KEY")`）。Java 进程不继承 gateway 的环境，不读 `.env` 则个人版必然 `MODEL_NOT_CONFIGURED`。进程环境优先，因为它才是容器部署能控制的；`.env` 只补进程没拿到的值 | 吉烈 2026-12-19（授权自行评估） |
| SD-13 | app 的 13 个 REST 入口类把属性名字面量改为引用 `RestIngressSwitch` 常量 | 单一事实来源。`RestIngressSwitch` 此前无任何引用，改属性名会漏改入口类。常量类在 `app.config`，controller 已依赖该包，无循环 | 本会话 |

## 3. 与 SDK 的接缝

| 接缝 | SDK 侧 | 实例侧 | 说明 |
|---|---|---|---|
| 编排 | `spec.ServeOrchestrator`（app 实现） | `AgentServerHandler` 调用 | 一轮对话 = 一次 `serve`；取消由 SDK 的 `ActiveStreamInterruptor` 标记流 |
| Agent 生命周期 | `spec.AgentHandler.prepareTask` / `completeTask` | `RoutingAgentHandler` | `completeTask` 在 `finally` 中，恰好一次 |
| 进程级 Runner | `PooledCoreRunnerLifecycle`（harness） | `@Import(HarnessLifecycleConfiguration.class)` | server 不引用 registrar 类型 |
| REST 入口 | 13 个入口类的 `@ConditionalOnProperty` | `application.yml` 设 false | 可用命令行或环境变量 `OPENJIUWEN_SERVICE_REST_ENABLED` 覆盖 |
| 模型配置 | `LlmAutoConfiguration.llmModelCatalog`（默认关闭） | 不使用；读 gateway `config.yaml` 与同级 `.env` | 显式写 false 表明意图（SD-2）；`.env` 为个人版密钥来源（SD-12） |
| Agent 中断 | `spec.AgentInterruptHandler` SPI | `LifecycleInterruptHandler` → `RoutingAgentHandler.interrupt()` | 生命周期关闭与 A2A pause/terminate 经此到达 Agent（SD-11） |

## 4. 有意偏离与已修缺陷

### 4.1 相对实例设计文档

| 位置 | 设计文档 | 实现 | 类型 |
|---|---|---|---|
| REST 入口 | v1.6 及以前未说明 | 依赖 app 并关闭其 REST 入口 | 设计补全，已回写 v1.7 §5.10 |
| 数据目录 | 未写默认值来源 | 对齐 gateway 规则（SD-7） | 设计补全，已回写 v1.7 §3.4 |

### 4.2 开发中发现并修复的缺陷

| 编号 | 缺陷 | 修复 | 固化用例 |
|---|---|---|---|
| SB-1 | 默认数据目录自造规则，与 gateway 不对齐 | SD-7 | `AgentServerPropertiesTest` 5 个 |
| SB-2 | 配置缓存等长同毫秒改写失效 | SD-5 | `YamlModelConfigReaderTest.aRewriteOfTheSameSizeIsSeenEvenInTheSameMillisecond` |
| SB-3 | 首条模型隐式默认覆盖显式 `is_default` | SD-6 | `YamlModelConfigReaderTest` 默认模型相关 3 个 |
| SB-4 | 个人版密钥读不到：`.env` 未读取，而 gateway 从不把 API key 写进 `config.yaml` | SD-12 | `YamlModelConfigReaderTest` 的 `.env` 相关 4 个、`DotEnvTest` 11 个 |

## 5. 测试设计

### 5.1 分层

| 层 | 对象 | 手段 | 用例数 |
|---|---|---|---:|
| 隔离协作 | `FileSessionStore` | `@TempDir`，8 线程并发创建 | 19 |
| 隔离协作 | `YamlModelConfigReader` | `@TempDir`，注入环境变量函数与 `DotEnv` | 23 |
| 隔离协作 | `DotEnv` | `@TempDir` | 11 |
| 协作隔离 | `AgentServerHandler` | `RecordingOrchestrator`（模拟 SDK 编排器）+ `RecordingChannel` | 23 |
| 协作隔离 | `RoutingAgentHandler` | 模拟 `HarnessAgentFactory` 输入与生命周期 | 10 |
| 协作隔离 | `LifecycleInterruptHandler` | 往 `runners` 表登记阻塞线程，验证被中断 | 3 |
| 纯函数 | `AgentServerProperties` | 注入环境变量函数 | 5 |
| 真实装配 | `AgentServerApplication` | `@SpringBootTest`，断言 E2A 端点在、SDK REST 端点 404、钩子被 SDK 收集 | 5 |
| 架构约束 | server 源码 | 源码扫描 | 3 |

合计 9 个测试类 102 个用例。

### 5.2 用例追踪表

用例编号 `TC-<包>-<序号>`，对应测试方法名见右列。

**session 包（19 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-SESS-01 | 创建会话 | 生成 `<root>/<id>/`，含 `metadata.json`、`history.jsonl` | `FileSessionStoreTest.createsTheSessionDirectoryLayout` |
| TC-SESS-02 | 同一 `create_token` 创建两次 | 第二次返回同一 id，不抛 | `FileSessionStoreTest.createTokenIsIdempotent` |
| TC-SESS-03 | 8 个线程用同一 token 并发创建 | 全部得到同一 id，目录只有一个 | `FileSessionStoreTest.concurrentCreatesWithOneTokenYieldOneSession` |
| TC-SESS-04 | 创建请求为 null 或缺字段 | 抛 `IllegalArgumentException` | `FileSessionStoreTest.rejectsAnInvalidCreateRequest` |
| TC-SESS-05 | session_id 含非法字符 | 抛 `IllegalArgumentException` | `FileSessionStoreTest.rejectsAMalformedSessionId` |
| TC-SESS-06 | 重命名后读回，再删除 | 标题已更新；删除后读作不存在 | `FileSessionStoreTest.renameAndDeleteRoundTrip` |
| TC-SESS-07 | 追加历史后读计数 | 计数与行数一致（I3） | `FileSessionStoreTest.appendsHistoryAndKeepsTheCounterInStep` |
| TC-SESS-08 | 追加历史 | 文件只增长，已有行不变（I2） | `FileSessionStoreTest.historyIsAppendOnly` |
| TC-SESS-09 | 分页读历史 | 最新在前 | `FileSessionStoreTest.pagesTheHistoryNewestFirst` |
| TC-SESS-10 | `recentHistory(n)` | 至多 n 条，保持时间顺序 | `FileSessionStoreTest.recentHistoryIsCappedAndKeepsChronologicalOrder` |
| TC-SESS-11 | 列表 | 最近活动在前，分页生效 | `FileSessionStoreTest.listsSessionsNewestActivityFirstAndPages` |
| TC-SESS-12 | 某会话 `metadata.json` 损坏 | 列表跳过该会话，不抛 | `FileSessionStoreTest.skipsADamagedMetadataFile` |
| TC-SESS-13 | `history.jsonl` 末行残缺 | 读历史跳过残行 | `FileSessionStoreTest.skipsATruncatedLineAtTheEndOfTheHistory` |
| TC-SESS-14 | 会话带 `processing=true`，调用 `resetProcessing()` | 标志清零 | `FileSessionStoreTest.resetsProcessingAtStartup` |
| TC-SESS-15 | 某会话目录不可写，调用 `resetProcessing()` | 返回该 id，不抛 | `FileSessionStoreTest.resetProcessingReportsSessionsItCouldNotReset` |
| TC-SESS-16 | 会话目录内是文件级符号链接 | 读作不存在；写被拒绝；链接目标不变（I5） | `FileSessionStoreTest.neverWritesThroughASymbolicLink` |
| TC-SESS-17 | 会话根本身是目录级符号链接 | 抛 `IllegalArgumentException`（I5）；Windows 无权限时跳过 | `FileSessionStoreTest.refusesASymbolicLinkAsTheSessionDirectory` |
| TC-SESS-18 | 保存上下文用量后读回 | 数值一致 | `FileSessionStoreTest.savesTheContextUsage` |
| TC-SESS-19 | 根目录不可创建 | 抛异常 | `FileSessionStoreTest.failsWhenTheRootCannotBeCreated` |

**agent 包：`YamlModelConfigReaderTest`（19 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-CFG-01 | 配置文件缺失 | 不产出模型 | `aMissingFileYieldsNoModel` |
| TC-CFG-02 | YAML 格式错误 | 报告错误 | `aMalformedFileIsReported` |
| TC-CFG-03 | `defaults` 为列表 | 读出多个档案 | `readsProfilesFromTheDefaultsList` |
| TC-CFG-04 | `defaults` 为单值 | 读出一个档案 | `readsASingleDefaultEntry` |
| TC-CFG-05 | `api_base` 是占位符域名 | 视为未配置 | `placeholdersAreTreatedAsNotConfigured` |
| TC-CFG-06 | 档案不完整 | 未配置、不选中 | `anIncompleteProfileIsNotConfiguredAndNotSelected` |
| TC-CFG-07 | 按名称或别名选择 | 命中；有显式默认时优先默认（SD-6） | `resolvesByNameAndByAliasPreferringTheDefaultEntry` |
| TC-CFG-08 | 无 `is_default` 标记 | 第一条为默认 | `theFirstEntryIsTheDefaultWhenNoEntryIsFlagged` |
| TC-CFG-09 | 无默认标记 | 第一条已配置的档案生效 | `withoutADefaultFlagTheFirstConfiguredEntryIsActive` |
| TC-CFG-10 | 值含 `${VAR}` | 从环境变量填充 | `environmentVariablesFillMissingFields` |
| TC-CFG-11 | 值含 `${VAR:-fallback}`，或使用旧变量名 | 回退到默认值或旧名 | `placeholdersFallBackToTheirDefaultAndToTheFormerVariableNames` |
| TC-CFG-12 | 档案只给环境变量名 | 仅凭环境变量描述模型 | `environmentVariablesAloneDescribeAModel` |
| TC-CFG-13 | 改写配置后再读 | 读到新内容（A11） | `aChangedFileTakesEffectWithoutARestart` |
| TC-CFG-14 | 把配置改坏后再读 | 错误浮现，不返回旧缓存 | `aMalformedRewriteSurfacesOnTheNextRead` |
| TC-CFG-15 | 内容未变再读 | 复用解析结果 | `theSameContentIsServedFromTheCache` |
| TC-CFG-16 | 等长且同毫秒的改写 | 读到新内容（SD-5） | `aRewriteOfTheSameSizeIsSeenEvenInTheSameMillisecond` |
| TC-CFG-17 | 读公开表示 | API key 脱敏（I6） | `theApiKeyIsMaskedInPublicRepresentations` |
| TC-CFG-18 | API key 为空串 | 公开为空串 | `anEmptyApiKeyIsPublishedAsEmpty` |
| TC-CFG-19 | 档案缺名称、地址、密钥 | 不产出模型 | `aProfileWithoutNameBaseAndKeyIsNotMeaningful` |
| TC-CFG-20 | `config.yaml` 无密钥，`.env` 有 `API_KEY` | 模型已配置，密钥来自 `.env`（SD-12） | `theGatewayEnvFileSuppliesTheKeyThePersonalEditionNeverPutsInConfigYaml` |
| TC-CFG-21 | 占位符引用 `.env` 里的变量；`config.yaml` 缺失 | 占位符被展开；仅凭 `.env` 描述出一个模型 | `theGatewayEnvFileExpandsPlaceholdersAndFillsTheEnvironmentOnlyModel` |
| TC-CFG-22 | 进程环境与 `.env` 同名 | 进程环境优先 | `theProcessEnvironmentWinsOverTheEnvFile` |
| TC-CFG-23 | 改写 `.env` 后再读 | 读到新密钥（A11） | `aKeySavedToTheEnvFileTakesEffectWithoutARestart` |

**agent 包：`DotEnvTest`（11 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-DOTENV-01 | `KEY=value` 行 | 读出对应值 | `readsPlainAssignments` |
| TC-DOTENV-02 | 注释、空行、无等号的行 | 跳过 | `skipsCommentsBlankLinesAndLinesWithoutAnAssignment` |
| TC-DOTENV-03 | 单引号或双引号包裹的值；未闭合的引号 | 去掉成对引号；未闭合的原样保留 | `stripsSingleAndDoubleQuotes` |
| TC-DOTENV-04 | `export` 前缀、等号两侧空格 | 正确解析 | `acceptsExportPrefixAndSurroundingSpaces` |
| TC-DOTENV-05 | 值内含 `#` | 原样保留（密钥可能含 `#`） | `keepsInlineHashBecauseGatewayValuesMayContainIt` |
| TC-DOTENV-06 | 同名键出现两次 | 后者覆盖前者 | `aLaterDuplicateWins` |
| TC-DOTENV-07 | 文件缺失 | 空环境，不抛 | `aMissingFileIsAnEmptyEnvironment` |
| TC-DOTENV-08 | 查询不存在的键 | 空串 | `anUnknownKeyIsEmpty` |
| TC-DOTENV-09 | 改写文件后再查 | 读到新值 | `aChangeTakesEffectOnTheNextLookup` |
| TC-DOTENV-10 | 等长且同毫秒的改写 | 读到新值（SD-5 的同类保证） | `aSameSizeRewriteInTheSameMillisecondIsSeen` |
| TC-DOTENV-11 | 修改返回的 map | 抛 `UnsupportedOperationException` | `valuesAreCopiedSoLaterLookupsCannotBeAffected` |

**agent 包：`LifecycleInterruptHandlerTest`（3 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-LIFECYCLE-01 | 会话有线程在跑，收到 `LIFECYCLE_SHUTDOWN` | 该线程被中断并结束 | `interruptsTheThreadThatRunsTheConversation` |
| TC-LIFECYCLE-02 | 四种 `InterruptReason` 各一次 | 都能中断（不按原因过滤） | `everyReasonReachesTheAgent` |
| TC-LIFECYCLE-03 | 会话没有线程在跑 | 不抛 | `anIdleConversationIsLeftAlone` |

**agent 包：`AgentServerHandlerTest`（23 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-HANDLER-01 | `session.create` 模式不受支持 | `BAD_REQUEST` | `createSessionRejectsUnsupportedModes` |
| TC-HANDLER-02 | `session.create` 缺 `create_token` | `BAD_REQUEST` | `createSessionRequiresACreateToken` |
| TC-HANDLER-03 | 指定未配置的模型 | 拒绝 | `createSessionRejectsAModelThatIsNotConfigured` |
| TC-HANDLER-04 | 未指定模型 | 使用当前默认模型 | `createSessionUsesTheActiveModelWhenNoneIsNamed` |
| TC-HANDLER-05 | 无任何模型配置 | 创建仍成功（延迟到 `chat.send` 再拒绝，R5） | `createSessionStillWorksWhenNoModelIsConfigured` |
| TC-HANDLER-06 | 同一 token 重复创建 | 幂等 | `createSessionIsIdempotentForOneToken` |
| TC-HANDLER-07 | 请求带用户标识 | 记到会话归属 | `createSessionRecordsTheRequestingUser` |
| TC-HANDLER-08 | 列表分页 | 分页生效并报告总数 | `listSessionsAppliesPagingAndReportsTheTotal` |
| TC-HANDLER-09 | 另一用户查列表 | 看不到他人会话（R9） | `sessionsAreInvisibleToAnotherUser` |
| TC-HANDLER-10 | get / rename / delete 不存在的会话 | `SESSION_NOT_FOUND` | `getRenameAndDeleteReportAMissingSession` |
| TC-HANDLER-11 | 重命名 | 标题落盘 | `renameSessionStoresTheTitle` |
| TC-HANDLER-12 | 删除 | 列表中不再出现 | `deleteSessionRemovesItFromTheListing` |
| TC-HANDLER-13 | 用户改名或删除他人会话 | 拒绝（R9） | `aUserCannotRenameOrDeleteAnotherUsersSession` |
| TC-HANDLER-14 | `history.get` | 每条记录一帧、最新在前、末尾收尾帧 | `historySendsOneFramePerRecordNewestFirstAndAClosingFrame` |
| TC-HANDLER-15 | `history.get` 的 `page_idx` 非法 | `BAD_REQUEST` | `historyReportsAnInvalidPage` |
| TC-HANDLER-16 | 未知会话的 `history.get` | 拒绝 | `historyOfAnUnknownSessionIsRejected` |
| TC-HANDLER-17 | 模型未配置时 `chat.send` | `MODEL_NOT_CONFIGURED`，不启动执行（R5） | `chatAnswersModelNotConfiguredWithoutStartingTheTurn` |
| TC-HANDLER-18 | 消息无内容 | 拒绝 | `chatRejectsAMessageWithoutContent` |
| TC-HANDLER-19 | `chat.send` | 用户消息与回复落盘，`processing` 先置位后清除 | `chatPersistsTheTurnAroundTheOrchestrator` |
| TC-HANDLER-20 | 会话已有历史 | 历史喂入请求 | `chatFeedsThePreviousTurnsIntoTheRequest` |
| TC-HANDLER-21 | 编排器抛异常 | 本轮结束，`processing` 清除 | `aFailureOfTheOrchestratorEndsTheTurnAndClearsTheProcessingFlag` |
| TC-HANDLER-22 | 中断不存在的会话 | `SESSION_NOT_FOUND` | `interruptReportsAMissingSession` |
| TC-HANDLER-23 | 中断 | `accepted=true`；`cancelled` 反映是否有执行 | `interruptIsAcceptedAndReportsWhetherSomethingWasRunning` |

**agent 包：`RoutingAgentHandlerTest`（10 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-ROUTE-01 | 任务正常完成 | 关闭 Agent | `releasesTheAgentWhenTheTaskCompletes` |
| TC-ROUTE-02 | 请求失败 | 仍关闭 Agent | `releasesTheAgentWhenTheRequestFails` |
| TC-ROUTE-03 | 同一会话的第二个请求 | 拒绝 | `refusesASecondRequestOnTheSameConversation` |
| TC-ROUTE-04 | 请求的模型未绑定 | 拒绝 | `refusesARequestWhoseModelWasNotBound` |
| TC-ROUTE-05 | 模型绑定用第二次 | 拒绝（一次性） | `aBindingIsSingleUse` |
| TC-ROUTE-06 | 令牌为空或不属于该会话 | 忽略 | `ignoresAForeignOrEmptyToken` |
| TC-ROUTE-07 | 请求缺会话 id | 拒绝 | `requiresTheConversationId` |
| TC-ROUTE-08 | 中断正在执行的会话 | 该执行线程被中断（SD-3） | `interruptsTheThreadThatRunsTheConversation` |
| TC-ROUTE-09 | 中断无执行的会话 | 返回 false | `interruptReportsFalseWhenNothingRuns` |
| TC-ROUTE-10 | 流结束 | 忘记该会话的 Runner 记录 | `theRunnerIsForgottenOnceTheStreamEnds` |

**bootstrap 与架构（12 个）**

| 编号 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-BOOT-01 | 不设任何值 | `~/.jiuwenswarm` | `AgentServerPropertiesTest.defaultsToTheGatewayDataDirectory` |
| TC-BOOT-02 | 设任一数据目录环境变量 | 采用（新名优先） | `AgentServerPropertiesTest.readsTheGatewayDataDirectoryFromEitherEnvironmentVariable` |
| TC-BOOT-03 | 变量为空白 | 视为未设置 | `AgentServerPropertiesTest.aBlankEnvironmentVariableIsIgnored` |
| TC-BOOT-04 | 配置与环境变量同时存在 | 配置优先 | `AgentServerPropertiesTest.theConfiguredDirectoryWinsOverTheEnvironment` |
| TC-BOOT-05 | 分别覆盖会话根目录与配置文件 | 各自生效 | `AgentServerPropertiesTest.theSessionRootAndTheConfigFileCanBeOverriddenSeparately` |
| TC-BOOT-06 | 启动应用 | 编排器是 SDK 的那一个（SD-1） | `AgentServerBootTest.orchestratorIsTheSdkOne` |
| TC-BOOT-07 | 启动应用 | 唯一的 `AgentHandler` 是 `RoutingAgentHandler` | `AgentServerBootTest.theOnlyAgentHandlerIsTheRoutingHandler` |
| TC-BOOT-08 | 启动应用 | SDK 的钩子集合里有 `LifecycleInterruptHandler`（SD-11） | `AgentServerBootTest.theLifecycleInterruptHookIsCollectedByTheSdk` |
| TC-BOOT-09 | 启动应用 | SDK 的 4 个 REST 路径返回 404（SD-1） | `AgentServerBootTest.sdkRestIngressIsOff` |
| TC-BOOT-10 | 启动应用 | E2A 入口可用 | `AgentServerBootTest.e2aIngressIsUp` |
| TC-DEP-01 | 扫描 server 源码 | 不 import agent-core 的 10 个根包 | `DependencyRuleTest.scan_mainSources_noAgentCoreImport` |
| TC-DEP-02 | 扫描 server 源码 | 对 `adapters.agentcore.` 只 import `harness.` | `DependencyRuleTest.scan_mainSources_onlyHarnessEntryPointsOfTheAdapter` |
| TC-DEP-03 | 扫描 server 源码 | 只 import 白名单内的包 | `DependencyRuleTest.scan_mainSources_onlyDeclaredDependencies` |

### 5.3 关键手法

- **不触网、不调模型**：`AgentServerHandlerTest` 用 `RecordingOrchestrator` 替代 SDK 编排器，`chat.send` 不真正启动执行。
- **业务码的位置**：E2A 错误帧外层 `body.code` 固定为 `E2A.AGENT_ERROR`，业务码在 `body.details.code`；测试辅助方法 `businessCode(frame)` 读取后者。`chat.delta` 以外的 custom chunk 事件在 `body.delta` 而非 `body.result`。
- **环境变量注入**：`AgentServerProperties` 与 `YamlModelConfigReader` 接受 `Function<String,String>` 形式的环境变量源，测试不修改进程环境。
- **`@TempDir` 的时机**：字段在构造器之后注入，不能在字段初始化里用；改为 `configFile()` 方法按需拼路径。
- **符号链接**：Windows 上创建符号链接需要权限，无权限时用 `Assumptions` 跳过。
- **依赖检查**：`DependencyRuleTest` 读取 `src/main/java` 源文件扫描 import。曾用「植入一个越界 import」验证检查有效——植入后 server 模块编译失败（classpath 无 agent-core），比检查本身更强；植入文件已恢复。

## 6. 风险

| 编号 | 风险 | 应对 |
|---|---|---|
| SR-1 | ~~`AgentInterruptHandler` 未注册~~ | **已关闭**（2026-12-19）：新增 `LifecycleInterruptHandler`，SD-11。`TC-LIFECYCLE-01~03`、`TC-BOOT-08` |
| SR-2 | ~~`.env` 读取未实现~~ | **已关闭**（2026-12-19）：新增 `DotEnv`，SD-12。`TC-DOTENV-01~11`、`TC-CFG-20~23`。实例设计 O3 随之关闭 |
| SR-3 | `E2AWireConfiguration` 的循环依赖修复落在**已提交**的 e2a 模块内，尚未提交 | 建议作为独立 commit 提交，便于回溯。待吉烈检视时决定 |
| SR-4 | 端到端、契约测试、部署演练未执行（A1~A22 中的端到端项） | 需要真实 gateway 与模型，另开任务 |
| SR-5 | ~~`RestIngressSwitch` 常量类无引用~~ | **已关闭**（2026-12-19）：13 处字面量改为引用常量，SD-13。app 模块 1109 用例无回退 |
| SR-7 | `DotEnv` 不展开值内的变量引用（如 `A=${B}`），不支持多行值 | gateway 写入的密钥不含这些形式。若日后需要，再按 python-dotenv 语义补 |
| SR-8 | `DotEnv` 对 `KEY=value # comment` 不剥离行尾注释 | 刻意保留：密钥可能含 `#`，剥离会损坏密钥。与 python-dotenv 的差异已知 |
