# 167 E2A 协议层（agent-service-e2a）

## 身份信息

| 字段 | 内容 |
|---|---|
| 类型 | AR |
| ID | 167 |
| 所属组件 | `service/agent-service-e2a`（新建模块，runtime 仓 `feat-workswarm` 分支） |
| 上游追溯 | 《Java 接入 JiuwenSwarm E2A 协议层设计》v1.20（含勘误；工作区 `docs/java-kernel-integration-e2a-protocol-design.md`，个人资料库，不在仓内）；总设计 v3.4 决策 D3/D6、不变量 I8。现行契约已晋升到仓内：[E2A protocol dispatch](../../specs/e2a_protocol/S_01_e2a-protocol-dispatch.md) |
| 状态 | 已确认（接口命名 ChunkEventMapper / TokenEstimator、开放项 O3/O5 按默认处理，由吉烈于 2026-12-18 确认） |

## 背景与目标

- 背景与问题来源：Java AgentServer 需要以 gateway 的 E2A 协议接入 JiuwenSwarm。个人版走 WebSocket，企业版走 HTTP+SSE。runtime 仓没有 E2A 接入代码；私仓 `jiuwenswarm-java` 有实现，但与 agent-core 强耦合、含 team/skills/evolution 等一期不迁的部分。
- 目标：新增独立模块 `agent-service-e2a`，承载协议层；两种接入共用一个分发层；源码不依赖 agent-core，依赖 core 的类型通过两个接口外移到适配层。

## 范围 / 非范围

- 范围：报文模型与编解码（wire）、处理方接口与两个外移接口（bridge）、分发与在途管理（dispatch）、WebSocket 接入（ingress）、HTTP 与 SSE 接入（http）、单元测试与依赖规则检查。
- 非范围：处理方接口的实现（归 `agent-service-adapters-agentcore` 的 `agentcore.harness` 包）；会话存储；`ChunkEventMapper`/`TokenEstimator` 的实现；契约测试；`session.switch`；企业版专用路由头的业务处理。

## 需求条目

### FR-001 报文编解码
- Statement: 当 gateway 发来一帧请求时，协议层**应当**将其解码为 `E2AEnvelope`，兼容键（`channel_id`、`req_method`、旧版 `metadata`、`binding`、顶层 `payload`）在解码时归一；当协议层产生响应帧时，**应当**输出 gateway 可读的线格式，值为空的可选字段不输出。
- Acceptance:
  - Given 信封使用 `channel_id` 与 `req_method`；When 解码；Then 读到 `channel` 与 `method`
  - Given 响应帧的 `channel` 为空；When 编码；Then 输出不含 `channel` 键
- Priority: Must
- Source: 协议层设计 F1、§1.6 第 8 条
- Change Type: new
- Existing Behavior: N/A

### FR-002 握手帧
- Statement: 当 WebSocket 连接建立时，协议层**应当**立即发送 `connection.ack`，其 `payload` 含 `status=ready` 与 `readiness=AGENT_READY`。
- Acceptance:
  - Given 生成握手帧；When 解析为 JSON；Then `type=event`、`event=connection.ack`、`payload.readiness=AGENT_READY`
- Priority: Must
- Source: 协议层设计 F2、§1.6 第 4 条
- Change Type: new
- Existing Behavior: N/A

### FR-003 路由与兜底
- Statement: 当请求到达分发层时，分发层**应当**按方法名路由到处理方的对应方法；当方法名不在一期 8 个 RPC 内时，**应当**应答 `METHOD_NOT_FOUND`。
- Acceptance:
  - Given 方法为 `session.pin`；When 分发；Then 一帧错误，`details.code=METHOD_NOT_FOUND`
  - Given 方法为 `session.create`；When 分发；Then 一帧 `e2a.complete`
- Priority: Must
- Source: 协议层设计 F3、§5.6
- Change Type: new
- Existing Behavior: N/A

### FR-004 会话互斥
- Statement: 当同一会话已有在途 `chat.send` 时，若第二个 `chat.send` 到达，分发层**应当**应答 `SESSION_BUSY`；当在途请求结束（处理方关闭通道）后，**应当**接受该会话的下一个请求。
- Acceptance:
  - Given 会话 s1 有在途请求；When 再发 `chat.send` 到 s1；Then `SESSION_BUSY`，处理方未收到第二个通道
  - Given 处理方已关闭通道；When 再发 `chat.send` 到 s1；Then 处理方收到第二个通道
- Priority: Must
- Source: 协议层设计 F4、§6 风险表
- Change Type: new
- Existing Behavior: N/A

### FR-005 中断
- Statement: 当 `chat.interrupt` 到达时，分发层**应当**把该会话的在途请求标记为已取消，丢弃挂起审批，调用处理方的 `interrupt`，并应答 `accepted=true`；`cancelled` 为是否存在在途请求。当处理方的 `interrupt` 返回失败时，**应当**透传失败。
- Acceptance:
  - Given 会话有在途请求；When `chat.interrupt`；Then `cancelled=true`，在途请求的 `cancelled` 标志为真，且处理方可经 `ResponseChannel.isCancelled()` 读到（见 IFC-001 Cancellation）
  - Given 处理方 `interrupt` 返回 `SESSION_NOT_FOUND`；When 分发；Then 错误帧 `details.code=SESSION_NOT_FOUND`
- Priority: Must
- Source: 协议层设计 F5
- Change Type: new
- Existing Behavior: N/A

### FR-006 挂起审批
- Statement: 当处理方发出 `chat.ask_user_question` 作为结束帧时，分发层**应当**登记挂起审批；此后不带 `answers` 的 `chat.send` **应当**应答 `APPROVAL_PENDING`，带 `answers` 且 `source` 为空或以 `_interrupt` 结尾的 `chat.send` **应当**到达处理方；`chat.interrupt` **应当**丢弃挂起审批。
- Acceptance:
  - Given 挂起审批；When 不带 `answers` 的 `chat.send`；Then `APPROVAL_PENDING`
  - Given 挂起审批；When 带 `answers` 的 `chat.send`；Then 到达处理方
  - Given 挂起审批；When `chat.interrupt` 后再发不带 `answers` 的 `chat.send`；Then 被接受
- Priority: Must
- Source: 协议层设计 F7、§4 状态表
- Change Type: new
- Existing Behavior: N/A

### FR-007 帧顺序
- Statement: 当一个 `chat.send` 产生多帧时，分发层**应当**保证帧按产生顺序写出，`sequence` 在该请求内从 0 递增。
- Acceptance:
  - Given 处理方依次发三帧；When 到达传输通道；Then `sequence` 为 0、1、2 且顺序不变
- Priority: Must
- Source: 协议层设计 D5
- Change Type: new
- Existing Behavior: N/A

### FR-008 处理方异常隔离
- Statement: 当处理方的 `chat` 抛出运行时异常时，分发层**应当**应答 `AGENT_EXECUTION_ERROR` 并释放会话，使后续请求可被接受。
- Acceptance:
  - Given 处理方首次 `chat` 抛异常；When 之后再次 `chat.send` 到同一会话；Then 到达处理方
- Priority: Must
- Source: 协议层设计 §5.6 错误码表
- Change Type: new
- Existing Behavior: N/A

### FR-009 HTTP 信封
- Statement: 当请求经 HTTP 到达时，协议层**应当**把响应帧编码为 gateway 约定的形状：流式帧为六字段 SSE 记录（`request_id`、`channel_id`、`payload`、`is_complete`、`metadata`、`sequence`，`payload` 为事件本身）；一元成功为 `{request_id, ok=true, data, metadata}`；业务错误为 200 + `{ok=false, error}`；请求体不可读为 400 + `E2A.INVALID_JSON`。
- Acceptance:
  - Given 中间帧；When 编码为 SSE 记录；Then 恰好六字段且 `payload` 为事件
  - Given 一元成功帧；When 编码；Then `data` 为业务结果，不含 `result` 包装
  - Given 业务错误帧；When 编码；Then `ok=false`，`error.details.code` 为业务码
- Priority: Must
- Source: 协议层设计 F8、§5.9
- Change Type: new
- Existing Behavior: N/A

### FR-010 推送订阅握手
- Statement: 当 gateway 订阅 `/api/v1/events/stream` 时，协议层**应当**立即发送 `{"event_type":"gateway.push_ready"}`，此后每 15 秒发送一行保活注释。
- Acceptance:
  - Given 生成握手帧；Then 文本为 `data: {"event_type":"gateway.push_ready"}\n\n`
- Priority: Must
- Source: 协议层设计 S8
- Change Type: new
- Existing Behavior: N/A

### FR-011 两种接入等价
- Statement: 当同一请求分别经 WebSocket 与 HTTP 到达时，两种接入还原出的请求上下文**应当**在方法名、业务参数、会话标识、用户、入口名、流式标志上一致；处理方不感知请求来自哪种接入。
- Acceptance:
  - Given 同一 `chat.send` 的两种形态；When 分别构造上下文；Then 上述字段全部相等
  - Given 两种形态都缺用户标识；When 构造；Then `userId` 均为 `anonymous`
- Priority: Must
- Source: 协议层设计 R10、总设计不变量 I8
- Change Type: new
- Existing Behavior: N/A

### NFR-001 依赖规则
- 类别: 可维护性
- QAS:
  - Stimulus Source: 开发者修改协议层源码
  - Stimulus: 新增对 agent-core 类型的 import
  - Environment: 任意
  - Response: 单元测试失败
  - Response Measure: `DependencyRuleTest` 两个用例均失败并指出文件与行号
- Acceptance: Given 源码 import `com.openjiuwen.agentcore.*`；When 运行测试；Then `scan_mainSources_noAgentCoreImport` 失败
- Source: 总设计 D3、协议层设计 R8
- Change Type: new
- Existing Behavior: N/A

### CON-001 线程池规约
- 协议层内全部线程池为显式 `ThreadPoolExecutor` + 有界队列 + 命名守护线程 + 显式拒绝策略（仓库 X.CON.06）。私仓的 `Executors` 工厂用法不迁入。

### CON-002 命名纪律
- 模块名、包名不含 swarm（吉烈确立）。

### ASM-001 处理方由适配层提供
- 协议层只定义 `E2ARequestHandler` 接口，不提供实现。`E2ADispatchConfiguration` 以 `@ConditionalOnBean(E2ARequestHandler)` 装配；无处理方时不注册任何 bean。

### ASM-002 事件结束帧形状
- 事件作为结束帧（`chat.final`、`chat.ask_user_question`、`runtime.accepted`）一律 `e2a.complete` + `body.result` 放事件本身；中间帧为 `e2a.chunk` + `body.delta`。依据：私仓 `GatewayNormalize.e2aResponseFromAgentChunk`。

### EXC-001 404 异常开关
- `E2AHttpController.unknownPath` 依赖 Spring Boot 抛 `NoResourceFoundException`，需在装配层设置 `spring.mvc.throw-exception-if-no-handler-found=true` 并禁用静态资源映射。本模块不设置。

## 接口候选契约

### IFC-001 E2ARequestHandler
- Provider: `agent-service-adapters-agentcore`（`agentcore.harness` 包）
- Consumer: `E2ADispatcher`
- Operation: 8 个方法对应一期 8 个 RPC；`chat` 与 `history` 接收 `ResponseChannel` 并自行写帧、自行调用 `close()`；其余返回 `HandlerResult`
- Inputs: `E2ARequestContext`（method、params、sessionId、requestId、userId、channel、stream、metadata）
- Outputs: 经 `ResponseChannel` 写出的 `E2AResponse` 帧，或 `HandlerResult`
- Error Semantics: `HandlerResult.fail(code, message)` 的 code 放入错误帧 `body.details.code`
- Sync/Async: 一元方法在调用线程同步执行；`chat` 可同步或异步写帧，但必须在结束前恰好调用一次 `close()`
- Cancellation: 在途请求被 `chat.interrupt` 或连接断开标记取消后，`ResponseChannel.isCancelled()` 返回 `true`；流式处理方应在步骤之间轮询该方法，收到 `true` 后停止产出并调用 `close()`。处理方的 `interrupt` 返回失败时标志回滚为 `false`。对端已断开时后续写帧被静默丢弃，处理方不会收到异常，因此必须以 `isCancelled()` 而非写入异常作为停止依据
- Compatibility: 方法名为暂定（设计开放项 O2）
- Covers: FR-003 至 FR-008

### IFC-002 ChunkEventMapper
- Provider: 适配层
- Consumer: 协议层与适配层的 chat 执行体
- Operation: 把编排结果映射为可见事件；累计文本、推理、工具事件；生成 `chat.error`、`context.usage`、`chat.final`
- Covers: 协议层设计 §5.7

### IFC-003 TokenEstimator
- Provider: 适配层
- Consumer: 适配层 chat 执行体
- Operation: 估算 `ServeRequest` 的 token 数，供 `ChunkEventMapper.setEstimatedTokens`
- Covers: 协议层设计 §5.8（`ContextUtils.estimateTokens` 外移）
