# 167 AgentServer 实例执行计划

## 运行模式与门禁状态

- 运行模式: attended
- 组件根: `service/agent-service-server` 模块；增量改动在 `agent-service-app`、`agent-service-e2a`、`agent-service-adapters-agentcore` 的 `agentcore.harness`
- 工件根: `.agents/agent-docs/features/167-agentserver`（与 `167-harness`、`167-e2a-protocol` 并列，同属 issue 167）
- 长期文档根: `.agents/agent-docs`（spec → `specs/`，design 决策 → `designs/`，feature → `features/`，history → `DOCUMENT_HISTORY_INDEX.md`）；用户文档 → `documents/zh`
- 来源工件: spec.md、design.md（本目录）
- 设计文档（工作区根，不在仓内）: `C:/Workspaces/openjiuwen/docs/java-kernel-integration-agentserver-design.md` v1.7；`java-kernel-integration-phase1-design.md` v3.6

| 门禁 | 状态 | 轮次 | 评审记录 | 返工目标 | 人工确认 |
|---|---|---:|---|---|---|
| R1 spec 评审 | pending | 0 | 待吉烈评审 | devflow-specify | no |
| R2 design 评审 | pending | 0 | 待吉烈评审 | devflow-design | no |
| R3 test+code 评审 | pending | 0 | 待吉烈检视 | devflow-tdd | no |
| ship DoD | pending | 0 | 待提交后 | N/A | no |

## 恢复指引

上下文丢失后从本文件恢复：

1. 组件根、工件根见上；所有相对路径以仓库根 `C:/Workspaces/openjiuwen/java/fujiliefork/agent-runtime-java` 解析，分支 `feat-workswarm`。
2. 读 spec.md 取范围与已知事项，读 design.md 取决策、接缝、用例追踪表与风险。
3. 门禁全部 pending，代码与测试已完成、**未提交**：下一步是吉烈检视，不是继续写代码。
4. 提交纪律：**不得自行 commit**。吉烈明确通知「提交」后才 commit，且不 push。
5. 验证命令：`mvn -B -o test -pl service/agent-service-server -am`（**必须带 `-am`**：单模块构建会解析到本地仓库里不含 harness 的旧 jar）。最近一次结果：server 102/102，e2a 84/84，adapters-agentcore 472/472，app 1109/1109。
6. 待吉烈定夺的四件事见「风险与待确认」Q-1 ~ Q-4；在得到答复前不要改动相关代码。

## 计划边界

- 范围内：server 模块 21 个主源文件、9 个测试类 102 用例、`application.yml`；app 的 REST 开关（`RestIngressSwitch` + 13 个入口类注解引用常量 + `RestIngressSwitchTest`）；harness 增量（`HarnessOptions.commandRuntime`、`ManagedCommandRuntime.hasActive`、`HarnessLifecycleConfiguration`）；e2a 的 `E2AWireConfiguration` 循环依赖修复；两份设计文档升版；本目录三份记录。
- 范围外：团队、技能、演化、插件、缓存、定时、浏览器等子系统；`session.pin` / `fork` / `rewind` / `rebind_project`；写 `config.yaml`；SDK 的 REST 入口。
- **验证侧资产放在 gateway 仓**（不属本仓改动）：`st_test/testcases_gateway/java_rpc_probe.py`（南向线协议探针）与 `test_gateway_java_agentserver.py`（真实 gateway + Java 的对接 pytest 模块），见 T11。

## 任务拆解

### T1: 会话存储  [done]

- `FileSessionStore` 及 `SessionStore`、`SessionMetadata`、`HistoryRecord`、`HistoryPage`、`SessionPage`、`SessionCreateRequest`、`SessionCreateResult`、`SessionContextUsage` 8 个类型。
- 目录布局与 Python 0.2.5 一致；元数据原子写入、历史只追加、计数与追加同锁、路径不经过符号链接。
- 本轮收紧：`create()` 的已存在判定与 `resetProcessing()` 的读写各放进同一把会话锁（design SD-9）。
- 测试：`FileSessionStoreTest` 19 个。

### T2: 模型配置读取  [done]

- `YamlModelConfigReader`、`ModelProfile`、`ModelConfigException`。读 gateway 的 `config.yaml`。
- 本轮修复两个缺陷：缓存改为按内容判定（SD-5）；`is_default` 只认显式标记（SD-6）。
- 测试：`YamlModelConfigReaderTest` 19 个。

### T3: 处理方  [done]

- `AgentServerHandler`（实现 `E2ARequestHandler` 的 9 个 RPC）、`ChatExecution`、`PendingInteraction`。
- 业务规则：`session.create` 校验、会话归属（R9）、`history.get` 分页、模型未配置时应答 `MODEL_NOT_CONFIGURED` 且不启动执行（R5）、`chat.interrupt` 中断线程并终止前台命令（SD-4）。
- 测试：`AgentServerHandlerTest` 23 个。

### T4: 与 SDK 的接缝  [done]

- `RoutingAgentHandler` 实现 `spec.AgentHandler` 的 `prepareTask` / `completeTask`；一次性模型绑定；按会话登记执行线程。
- 测试：`RoutingAgentHandlerTest` 10 个。

### T5: 路径解析与装配  [done]

- `AgentServerProperties`、`AgentServerConfiguration`、`AgentServerApplication`、`application.yml`。
- 本轮修复：默认数据目录对齐 gateway 规则（SD-7）。测试 `AgentServerPropertiesTest` 5 个。

### T6: SDK 的 REST 开关  [done]

- app 模块新增 `config/RestIngressSwitch`；13 个入口类加 `@ConditionalOnProperty(openjiuwen.service.rest.enabled, matchIfMissing=true)`。
- server 的 `application.yml` 设 `openjiuwen.service.rest.enabled=false`，并显式写 `llm.model-selection-enabled=false`（SD-2，表明意图）。
- 测试：app 的 `RestIngressSwitchTest` 4 个（嵌套）；server 的 `AgentServerBootTest.sdkRestIngressIsOff`。

### T7: 启动重置、依赖检查与 harness 封装  [done]

- `AgentServerConfiguration.sessionStore()` 创建后调用 `resetProcessing()`（R6、I4）。
- harness 新增 `agent/HarnessLifecycleConfiguration`，把 `PooledCoreRunnerLifecycle` 封装为 bean；server 通过 `@Import` 引入，不再引用 `agentcore.external`（SD-8）。
- 测试：`DependencyRuleTest` 3 个。

### T7a: 生命周期中断钩子与 `.env` 读取  [done]

- 吉烈 2026-12-19 授权自行评估后一并完成。
- 新增 `agent/LifecycleInterruptHandler`（SD-11）：SDK 的生命周期关闭与 A2A pause/terminate 经此中断 Agent 的执行线程。
- 新增 `agent/DotEnv`（SD-12）：读取 `config.yaml` 同级的 `.env`；`YamlModelConfigReader` 新增三参构造器，进程环境优先、`.env` 其次。个人版的 API key 只存于 `.env`，不读则必然 `MODEL_NOT_CONFIGURED`。
- app 的 13 处属性名字面量改为引用 `RestIngressSwitch` 常量（SD-13）。
- 测试：`DotEnvTest` 11 个、`LifecycleInterruptHandlerTest` 3 个、`YamlModelConfigReaderTest` 增 4 个、`AgentServerBootTest` 增 1 个。

### T8: 设计文档回写与升版  [done]

- 实例设计 v1.6 → v1.7：N1、§3.2、§3.4、§5.2、新增 §5.10、§1.6 第 10/11 条、§6.2、附 C。
- 总设计 v3.5 → v3.6：§3.3 的 `agent-service-app` 行由「零改动」改为「增量修改」，附 E。
- **尚未同步到云端资料库**（前几版同步过）。

### T9: 工作项记录  [done]

- 本目录 spec.md、design.md、plan.md。

### T10: 晋升到 .agents 长期文档与 documents/zh  [pending]

- 须待 commit hash 可用后执行（`features/INDEX.md` 以 commit 日期为锚）。
- spec → `specs/INDEX.md`；design 决策 SD-1 ~ SD-10 → `designs/INDEX.md`；feature → `features/INDEX.md` 与 `DOCUMENT_HISTORY_INDEX.md`。`167-harness`、`167-e2a-protocol` 同样尚未登记，三者一起处理。
- `documents/zh`：在 `com.openjiuwen.service.README.md` 的模块表加 `server` 行；新增 `com.openjiuwen.service/server.README.md` 及 `agent`、`session`、`bootstrap` 三个包的 README；`com.openjiuwen.service.README.md` 的源码路径树加 `agent-service-server`；`app/config.README.md` 的类型表加 `RestIngressSwitch`；`SUMMARY.md` 加对应条目。

### T11: 真实链路验证（打包启动 / 南向 RPC / gateway 对接）  [done]

- 2026-12-19 完成，对应总设计 M5 的前置验证，验收项 A10（与 gateway 契约一致）。
- **打包与启动**：`mvn package -DskipTests` 打出 137 MB 可执行 jar；`java -jar` 真实启动 2.8 秒；`GET /api/v1/health` → `{"ok":true}`；SDK 的 `/health` → 404（REST 开关关闭生效）。Windows 上 bwrap 不阻断启动（`ManagedCommandRuntime.requireOpen()` 只在执行命令时检查）。
- **南向 9 个 RPC**（`java_rpc_probe.py`，用 gateway **生产客户端** `WebSocketConnection` 驱动，线形状与真实 gateway 一致）：12/12 通过。覆盖 8 个 RPC + `METHOD_NOT_FOUND` 兜底，另加 `create_token` 幂等、非 agent 模式拒绝、删除后 `SESSION_NOT_FOUND`。`chat.send` 在无模型时正确回 `MODEL_NOT_CONFIGURED`。
- **gateway 对接**（`test_gateway_java_agentserver.py`，真实 gateway 子进程南向指向 Java）：7/7 通过。握手、会话生命周期、`history.get`、`chat.send` 业务错误转 `chat.error`、`chat.interrupt`、未知方法、删除后消失。
- **探针踩过的三个参数坑**（均为探针错、Java 对，已按 gateway 源码修正）：`mode` 是会话类型（`agent`），工作模式是独立字段 `work_mode`；`page_idx` 从 1 起（gateway `_history_params` 默认 1）；`chat.send` 的用户文本在 `params.query` 或 `params.content`，不在 `messages`（gateway `inbound.py` 把 `content` 复制为 `query`）。`session_id` 由 gateway 放在**信封顶层**（`message_to_e2a`），Java 读 `envelope.sessionId()` 正确。
- **两处测试侧非问题**：`st_test` 的 `GatewayWsClient` 按 `id` 关联、只认 `chat.final`/`chat.error` 终态，对 E2A 南向与 `history.message` 均不适用，故探针改用生产客户端、对接用例对 `history.get` 改读原始帧。本机 pytest 退出阶段有 `[safe-delete]` 钩子错误，导致 `PASSED` 后 exit=1，既有契约用例同样如此，不影响判定。

### T12: 模拟模型下的回复链路、企业版 HTTP 入口与模型故障传播  [done]

- 2026-12-19 完成，对应总设计 M5 的模型侧验证与企业版 M6 的入口验证。三块内容：模拟模型端到端回复（A2 的无密钥替代）、企业版 HTTP+SSE 入口（A19/A20）、模型不可达时的错误传播（A21）。验证资产在 gateway 仓 `st_test/testcases_gateway/`：`java_http_probe.py`（HTTP 入口 31 项）、`java_model_failure_probe.py`（故障传播 16 项）、`test_gateway_java_agentserver.py`（经 gateway 契约 9 例 + 1 按设计跳过）；mock 模型服务 `testcases_support/mock_model_server.py` 新增 `POST /__control` 控制端点（`fail` / `fail_stream` / `clear` / `status`），独立运行时可切换故障。
- **先修掉的一个阻断缺陷（workspace 不匹配）**：`ManagedCommandRuntime` 是 `final` 类且绑定单一目录，原装配把它做成进程级单例 `<data>/workspace`，而每请求 Agent 的 workspace 是 `<data>/workspace/projects/<sessionId>`，`CommandToolProvider` 的 equals 校验必败，`chat.send` 无法建立。修法：adapters 层 `HarnessOptions` 新增 `commandRuntimeFactory`（与既有 `commandRuntime` 互斥，既有 API 不动），server 层新增 `CommandRuntimeRegistry`（按 workspace 引用计数、`cancelActive(sessionId)` 转发、关机 `close()`）与 `CommandScopedAgentHandler`（随 Agent `stop()` 释放）。单测：`CommandRuntimeRegistryTest` 7 例、`HarnessAgentFactoryTest` +3、`HarnessOptionsTest` +2。
- **模拟模型回复链路**（`ST_JAVA_MODEL_MOCK=1`）：直连 `chat.send` 8 帧（6 delta + `context.usage` + `chat.final`）；mock 收到 `stream=True`、`Bearer mock-key`、`messages` 含 system+user、**`tools=24`**（bash 已注册，证明 workspace 修复生效）；多轮时第二轮 `messages=4`（历史经 `HistoryAwareCoreAgentHandler.restoreHistory` 带入）；持久化正确（`history.jsonl` 4 条、`message_count=4`）；经真实 gateway 8 PASSED/1 SKIPPED。
- **`history.get` 应答形状**（协议层 v1.7 已更正，此处为实测确认）：每条消息一帧 `history.message`（含 `role`/`content`/`page_idx`/`total_pages`），最后再发一帧 `history.message status:done`；**没有 `messages` 数组**。经 gateway 返回**最新在前**（倒序），与前端向上翻页一致；直连 Java 的 `history.jsonl` 是正序。
- **企业版 HTTP+SSE 入口**（`java_http_probe.py` 31/31）：`/health`、`session.create`（回显 `X-Request-Id`、`X-User-Id`→`user_id`、幂等）、list、get、PATCH rename、`events/stream`（首帧 `gateway.push_ready`）、缺失会话/缺文本的业务错误、聚合与流式 `chat/completions`、history、interrupt、delete、404 兜底，以及"前缀外路径保持框架 404"的反向检查。探针暴露并修复 **5 个真实缺陷**：
  - **A 双 `data:` 前缀**：`pushReady()` 自带前缀，`SseEmitter.send` 再加一层。改为返回纯 JSON。
  - **B 身份头丢失**：只有 `chat()` 绑定了 `X-User-Id`/`X-Channel-Id`/`X-Request-Id`，其余 7 个端点未绑定（既有 `TransportEquivalenceTest` 只测静态 `context()`，Spring 绑定层从未被覆盖）。补齐三头并统一走 7 参 `unary`。
  - **D 聚合应答时序**：非流式 `chat/completions` 在 `dispatch()` 返回后立即读应答，而帧经 `OrderedStreamSender` 异步送达，立即失败（会话不存在等）会答成 `no answer`。`UnaryChannel` 加 `CountDownLatch`，controller 等 `close()`（上限 10 分钟）。
  - **E 业务码未提升**：HTTP 业务错误的 `error.code` 恒为 `E2A.AGENT_ERROR`。gateway 的 HTTP 客户端读 `error.code` 优先（`http_sse.py`），而 WebSocket 路径无条件取 `body.details`——两条路径的读取位置不同。`HttpFrames.failure` 把业务码提升到 `error.code`，帧体留 `details`。
  - **F 未映射路径的 404 兜底是死代码**：controller 内的 `@ExceptionHandler(NoResourceFoundException)` 永远不会被调用——该异常由静态资源 handler 在**未选中任何 controller** 时抛出，而 controller 内的 `@ExceptionHandler` 只在已选中 controller 方法后才查找（已从 spring-webmvc 7.0.8 字节码核实：`ExceptionHandlerExceptionResolver.getExceptionHandlerMethod` 在 `handlerMethod == null` 时直接跳到 advice 分支）。改用全局 `E2AHttpUnknownPathAdvice`，按路径前缀分流：`/api/v1/**` 返回 gateway 失败形状，其余路径抛回原异常、保持框架默认 404（server 进程同时装了 app 的 REST 端点，不能全局接管）。另发现 `NoResourceFoundException.getResourcePath()` 在真机恒为 `null`（`ResourceHttpRequestHandler` 以 `(method, path, null)` 构造），advice 改读 `request.getRequestURI()`。
- **模型故障传播**（`java_model_failure_probe.py` 16/16；不可达场景单独验证）：mock 回 HTTP 500 → 直连 5.5 s 内 `['chat.error','chat.final']`，码 `AGENT_STREAM_ERROR`，说明含模型原因；流中途错误帧 → 保留已到文本后 `chat.error`；**连接拒绝**（停掉 mock）→ 5.5 s 内 `chat.error`（`transport failure at send_request: ConnectException`），进程存活；三种情形会话均离开 processing 状态，模型恢复后下一轮成功。修复 **1 个真实缺陷**：
  - **G 聚合应答吞掉失败**：`UnaryChannel` 只认 `finalFrame()`，而失败流是 `chat.error`（非终态事件）+ `chat.final`（终态）——流式形状。聚合取终态帧得到 `chat.final`，答 `ok=true` + 空 `content`，调用方会把"模型挂了"误判为"回复为空"。修法：`UnaryChannel` 记录首个 `chat.error` 事件帧，`response()` 改写为错误应答（码取事件 `code`，缺省 `AGENT_STREAM_ERROR`）。只影响 HTTP 聚合路径，WebSocket 逐帧转发不变。
- **经 gateway 的故障传播**（新增契约用例）：Java 的 `chat.error` 被 gateway 作为终态转发给前端，含模型原因。**gateway 行为记录**：gateway 在 `chat.error` 之后仍转发失败轮的 `chat.final` 与 `task.global_running` 归零帧（它要把 running 计数复位）；ST 客户端在下一请求时会误把该 `chat.final` 当作新请求的终态，用例须先排空残留帧（`_drain`）。Java 直连无此现象。
- **app 模块偶发失败**：`SessionManageEndpointIntegrationTest.concurrentResumeIssuesExactlyOneContinuation` 文件未改、单跑 9/9、复跑 1109 全绿，判定 flaky，与本次改动无关。
- **六模块全量**：spec 63 / common 93 / e2a 96 / adapters-agentcore 477 / app 1109 / server 109，全绿。

## 评审返工队列

| 编号 | 来源 | 内容 | 状态 |
|---|---|---|---|
| — | — | 尚无评审意见 | — |

## 风险与待确认

| 编号 | 事项 | 需要谁 | 状态 |
|---|---|---|---|
| Q-1 | `AgentInterruptHandler` 是否补注册 | 吉烈 | **已关闭**（2026-12-19）：吉烈授权自行评估；评估为无副作用，已补（T7a） |
| Q-2 | `.env` 读取是否需要 | 吉烈 | **已关闭**（2026-12-19）：评估为个人版必需，已实现（T7a） |
| Q-3 | e2a 已提交模块内的修复与 app 的 REST 开关、adapters 的 workspace 修复，是否各自独立 commit | 吉烈 | **待检视时决定**。建议拆为四个：① server（新模块 + `CommandRuntimeRegistry`/`CommandScopedAgentHandler`）；② app 的 REST 开关；③ e2a 的 HTTP 入口修复（A/B/D/E/F 共 5 处 + 新增 `E2AHttpUnknownPathAdvice` + `UnaryChannel` 对失败流的处理 G）；④ adapters-agentcore 的 `commandRuntimeFactory`（`HarnessOptions`/`HarnessAgentFactory`） |
| Q-4 | 本轮修复的 4 个缺陷（design SB-1 ~ SB-4）与 2 处锁窗口收紧（SD-9）是否接受 | 吉烈 | **待检视** |
| Q-5 | 设计文档 v1.7 / v3.6 同步到云端资料库 | 吉烈 | 待本地检视通过后进行；实例设计需再升一版以关闭 O3 |
| Q-6 | `E2ARequestContext.fromEnvelope` 对 `session_id` 只做信封→`params` 的单向复制：`session_id` **仅在** `params` 里时（无 gateway 的直连调用）所有会话级 RPC 回 `SESSION_NOT_FOUND`。gateway 主路径总是把 `session_id` 放信封顶层（`message_to_e2a`），**一期链路不受影响**。该类的 Javadoc 写「handler 从一处读取」、并定义了 `SESSION_ID_KEY` 常量，与单向实现不一致 | 吉烈 | **待检视时定夺**。两种处置：① 保持现状，只修正 Javadoc；② 在 `fromEnvelope` 补反向复制（`params.session_id` → `sessionId`）。②属行为变更，需确认企业版 HTTP 入口的信封构造是否已填 `sessionId`，故未自行改动 |

## 债务登记

| 编号 | 债务 | 计划 |
|---|---|---|
| D-1 | ~~`RestIngressSwitch` 常量类无引用~~ | **已关闭**（2026-12-19）：字面量改为引用常量，SD-13 |
| D-2 | ~~Javadoc "eight/nine RPCs" 不一致~~ | **撤回**（2026-12-19）：核实后并非瑕疵。`E2ARequestHandler` 接口确为 8 个方法（`chat.send` 经 `E2AServeBridge` 桥接到编排器，handler 不直接实现），`PHASE_ONE_METHODS` 也是 8 个方法名，第 9 行契约是 `METHOD_NOT_FOUND` 兜底。原文准确 |
| D-3 | ~~端到端、契约测试、部署演练未执行（design SR-4）~~ | **大部分关闭**（2026-12-19）：打包启动、南向 9 RPC、真实 gateway 对接（T11）；模拟模型下的流式回复、企业版 HTTP+SSE 入口、模型故障传播（T12）均已完成。**剩余**：**真实模型**下的流式回复（A2，待吉烈配 API Key；模拟模型只验证了链路，不覆盖真实模型的分片行为）、切换说明与运维演练 |
| D-4 | `service/agent-service-e2a/e2a-cp.txt` 是本机 classpath 导出，属临时产物 | 未入库（未跟踪）；可删除，不要 `git add` |
