# 167 E2A 协议层 测试设计与实现记录

> 工作项：[issue #167](https://gitcode.com/openJiuwen/agent-runtime-java/issues/167) · 组件：`service/agent-service-e2a` · 上游设计：`docs/java-kernel-integration-e2a-protocol-design.md` v1.20（工作区资料库）
>
> 状态：**代码与单元测试已完成，未提交**。按提交纪律，commit hash 与 Git 证据在提交后补入；本文件中的路径均为仓库相对路径。

## 1. 范围与来源

| 项 | 内容 |
|---|---|
| 被测组件 | `service/agent-service-e2a`（五个包：wire / bridge / dispatch / ingress / http） |
| 上游设计的测试要求 | 协议层设计 §6.2「验证方式」：单元测试（错误帧形状、`chat.delta` 扁平化、`METHOD_NOT_FOUND` 兜底）、依赖规则检查、两种接入等价性 |
| 本记录覆盖 | 单元测试 84 个，分布在 8 个测试类（功能用例 82 个 + 依赖规则检查 2 个）；不含契约测试（需 Python 调测环境，另一会话负责） |
| 运行命令 | `mvn -o -pl service/agent-service-e2a test` |

### 1.1 不在单元测试范围、需在契约测试或装配阶段验证的事项

| 事项 | 原因 | 去向 |
|---|---|---|
| `connection.ack` 经真实 WebSocket 到达 gateway | 单元测试只验证帧的 JSON 形状，不建立 socket | 契约测试（替换官方 `stub_agent_server`） |
| HTTP 404 走 `@ExceptionHandler(NoResourceFoundException)` | 需 Spring Boot 设置 `spring.mvc.throw-exception-if-no-handler-found=true` 且禁用静态资源映射，否则未匹配路径由容器直接 404 而响应体不是 gateway 形状 | `agent-service-server` 装配时设置；装配验证 |
| SSE 保活注释每 15 秒一次 | 需真实 `SseEmitter` 与时间推进 | 契约测试 |
| `X-Group-Id` 等路由头记录到 `params` | 设计 §5.9 标注「处理方不使用」，一期未实现 | 开放项 O7，待吉烈定夺 |

## 2. 测试层次与选择理由

| 层次 | 用途 | 本组件采用 |
|---|---|---|
| 纯函数单元测试 | wire 编解码、HTTP 帧编码、文本提取、请求转换 | 是，无 mock |
| 带可编程协作者的单元测试 | 分发器路由、会话规则、审批挂起 | 是，用手写 `ScriptedHandler` 与 `RecordingChannel`，不用 Mockito mock（协作者行为需要脚本化，mock 表达力不足） |
| 规约守卫测试 | 依赖规则（源码不得 import agent-core） | 是，扫描源码文件 |
| 两种接入等价性 | 同一请求经 WS 与 HTTP 还原出的上下文一致（R10） | 是，对比两个工厂的输出 |
| Spring 切片测试（`@WebMvcTest`） | 控制器绑定 | **未做**：控制器逻辑已抽到包可见的 `context(...)` 静态方法，等价性测试覆盖了它；剩余的注解绑定需装配阶段验证 |
| 契约测试 | 与 gateway 官方替身对照 | **未做**，见 §1.1 |

## 3. 测试设计表

用例编号 `TC-<包>-<序号>`。每个用例的 Given/When/Then 在测试方法内以注释分段；本表给出触发条件、预期与对应方法。

### 3.1 wire 包（`WireCodecTest`，21 个）

| 用例 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-WIRE-01 | 生成握手帧 | `type=event`、`event=connection.ack`、`payload.status=ready`、`payload.readiness=AGENT_READY` | `encodeConnectionAck_noArgs_carriesReadinessPayload` |
| TC-WIRE-02 | 信封使用兼容键 `channel_id`/`req_method` | 读到规范字段 `channel`/`method`；`protocol_version` 缺省 `1.0` | `decodeEnvelope_compatibilityKeys_readsCanonicalField` |
| TC-WIRE-03 | 信封含旧版 `metadata` 与 `binding` | `metadata` 并入 `channel_context`；`binding` 记为 `provenance.migrated_from_binding` | `decodeEnvelope_legacyMetadataAndBinding_mergesIntoContext` |
| TC-WIRE-04 | 信封同时含 `params` 与顶层 `payload` | `payload` 的非空键并入 `params`，不覆盖已有键 | `decodeEnvelope_payloadObject_mergesIntoParams` |
| TC-WIRE-05 | 文本不是 JSON | 抛 `IllegalArgumentException` | `decodeEnvelope_notJson_throwsIllegalArgument` |
| TC-WIRE-06 | 一元成功帧 | `response_kind=e2a.complete`、`status=succeeded`、`is_final=true`、`body.result` 为业务结果、`identity_origin=agent` | `complete_result_putsResultInBodyAndOmitsNulls` |
| TC-WIRE-07 | `chat.delta` 正文片段 | `delta_kind=text`、`delta` 为文本、`source_chunk_type` 透传、`rid`/`member_name` 等身份键提升到 body | `chunk_chatDelta_flattensToTextKindAndLiftsIdentity` |
| TC-WIRE-08 | `chat.delta` 且 `source_chunk_type=llm_reasoning` | `delta_kind=reasoning` | `chunk_reasoningDelta_flattensToReasoningKind` |
| TC-WIRE-09 | 非 delta 事件（`chat.tool_call`） | `delta_kind=custom`、整个事件放 `body.delta` | `chunk_otherEvent_keepsCustomKindWithWholeEvent` |
| TC-WIRE-10 | 业务错误 | `response_kind=e2a.error`、`body.code=E2A.AGENT_ERROR`、`body.details.code` 为业务码 | `error_businessCode_placesCodeAtBodyDetails` |
| TC-WIRE-11 | JSON 解析失败帧 | `response_id=invalid-json`、`body.code=E2A.INVALID_JSON` | `invalidJson_any_usesInvalidJsonResponseId` |
| TC-WIRE-12 | 编码一元帧 | 单行 JSON、字段顺序以 `protocol_version`、`response_id` 开头、`channel` 为空时不输出 | `encode_response_keepsSingleLineAndFieldOrder` |
| TC-WIRE-13 | 真值转换 | `"false"` 为真（非空字符串）、`""` 为假、`0` 为假、`null` 取默认（Python 语义） | `truthy_pythonSemantics_followsPythonTruthiness` |
| TC-WIRE-14 | 数字时间戳 | 按_epoch 秒_ 转 ISO-8601：`1700000000` → `2023-11-14T22:13:20Z` | `timestamp_epochSeconds_formatsIsoUtc` |
| TC-WIRE-15 | `identity_origin` 未知值 | 回退到给定默认 | `fromRaw_unknownValue_fallsBackToGiven` |
| TC-WIRE-16 | 可选字段全空 | `toMap` 不输出 `request_id`/`session_id`/`channel`/`user_id`/`timestamp`/`provenance`/`channel_context` | `toMap_emptyOptionalFields_omitsThem` |
| TC-WIRE-17 | `params.messages` 为列表 | 列表值原样保留 | `fromMap_listParams_keepsListValues` |
| TC-WIRE-18 | `binding` 为 `{"value": ...}` 对象 | 取 `value` 作为迁移值，不保留对象 | `decodeEnvelope_bindingWrappedInValue_readsTheValue` |
| TC-WIRE-19 | `provenance.source_protocol=e2a` 且 `binding=acp` | `source_protocol` 修正为 `acp` | `decodeEnvelope_bindingFromAcp_correctsSourceProtocol` |
| TC-WIRE-20 | `provenance.source_protocol=e2a` 且 `binding=internal` | `source_protocol` 保持 `e2a`，迁移值保留 | `decodeEnvelope_bindingInternal_keepsSourceProtocol` |
| TC-WIRE-21 | `provenance` 已含 `migrated_from_binding` | 不重复迁移，`source_protocol` 不变 | `decodeEnvelope_provenanceAlreadyMigrated_leavesItAlone` |

### 3.2 bridge 包（`E2ARequestContextTest`，13 个）

| 用例 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-BRIDGE-01 | 信封无 `user_id` | `userId=anonymous` | `fromEnvelope_missingUser_becomesAnonymous` |
| TC-BRIDGE-02 | `params` 含 `mode`/`model_name`/`query` | `mode`/`model_name` 复制进 metadata，`query` 不复制；metadata 含 `request_id`、`channel_id` | `fromEnvelope_routingKeys_copiedIntoMetadata` |
| TC-BRIDGE-03 | 构造时 `params`/`metadata` 为 null | 替换为空集合 | `constructor_nullCollections_replacedByEmpty` |
| TC-BRIDGE-04 | `params.query` 为文本 | 转为一条 `role=user` 的消息；`conversationId`/`userId`/`tenantId`/`stream` 映射正确 | `toServeRequest_queryText_becomesUserMessage` |
| TC-BRIDGE-05 | `params.messages` 为消息列表 | 原样保留 | `toServeRequest_messageList_keptVerbatim` |
| TC-BRIDGE-06 | 无 `query` 也无 `messages` | 补一条空内容的 user 消息 | `toServeRequest_noQuery_providesEmptyUserMessage` |
| TC-BRIDGE-07 | 无 `query` 但有 `content` | 用 `content` | `toServeRequest_contentFallback_usedWhenQueryAbsent` |
| TC-BRIDGE-08 | chunk 为 String | 原样返回 | `extract_stringData_returnedVerbatim` |
| TC-BRIDGE-09 | chunk `type=tool_call` | 返回空（工具流量不算文本） | `extract_toolChunk_returnsEmpty` |
| TC-BRIDGE-10 | chunk 文本在 `payload` 下 | 读嵌套文本 | `extract_nestedPayload_readsNestedText` |
| TC-BRIDGE-11 | chunk 文本在两层 `output` 下 | 递归解包 | `extract_outputEnvelope_unwrapsOutput` |
| TC-BRIDGE-12 | 直接 `content` 与嵌套 `payload.text` 同时存在 | 直接内容优先 | `extract_directContent_preferredOverNested` |
| TC-BRIDGE-13 | `HandlerResult.fail` | `isSuccess=false`，`code`/`message` 可读 | `fail_businessCode_exposesCodeAndMessage` |

### 3.3 dispatch 包（`E2ADispatcherTest`，22 个）

| 用例 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-DISP-01 | 未知方法 | 一帧 `e2a.error`，`details.code=METHOD_NOT_FOUND`，通道关闭 | `dispatch_unknownMethod_answersMethodNotFound` |
| TC-DISP-02 | 一元方法成功 | 一帧 `e2a.complete`，`body.result` 为处理方结果 | `dispatch_unarySuccess_answersCompleteWithResult` |
| TC-DISP-03 | 处理方返回失败 | `e2a.error`，`details.code` 为处理方业务码 | `dispatch_handlerFailure_answersErrorWithBusinessCode` |
| TC-DISP-04 | `history.get` | 处理方写的帧到达通道，通道关闭 | `dispatch_historyStream_writesFramesAndCloses` |
| TC-DISP-05 | `chat.send` 无 `session_id` | `BAD_REQUEST`，处理方未被调用 | `dispatch_chatWithoutSessionId_answersBadRequest` |
| TC-DISP-06 | 同一会话第二个 `chat.send` | `SESSION_BUSY`，处理方只收到一个通道 | `dispatch_secondChatOnBusySession_answersSessionBusy` |
| TC-DISP-07 | 处理方关闭通道后再次 `chat.send` | 被接受，处理方收到第二个通道 | `dispatch_chatAfterClose_acceptsNextRequest` |
| TC-DISP-08 | 处理方 `chat` 抛异常 | 一帧 `AGENT_EXECUTION_ERROR`；会话释放，下一请求到达处理方 | `dispatch_chatHandlerThrows_answersErrorAndReleasesSession` |
| TC-DISP-09 | 有在途请求时 `chat.interrupt` | 结果 `accepted=true`、`cancelled=true` | `dispatch_interruptWithActiveRequest_marksCancelledAndAnswers` |
| TC-DISP-10 | 处理方 `interrupt` 返回失败 | 失败被透传 | `dispatch_interruptHandlerFails_relaysFailure` |
| TC-DISP-11 | 挂起审批期间发不带 `answers` 的 `chat.send` | `APPROVAL_PENDING` | `dispatch_chatWithoutAnswersWhileApprovalPending_answersApprovalPending` |
| TC-DISP-12 | 挂起审批期间发带 `answers` 的 `chat.send` | 到达处理方 | `dispatch_chatWithAnswersWhileApprovalPending_reachesHandler` |
| TC-DISP-13 | 挂起审批期间 `chat.interrupt` | 审批丢弃；之后不带 `answers` 的 `chat.send` 被接受 | `dispatch_interruptDropsApproval_nextChatIsPlainRequest` |
| TC-DISP-14 | `answers` 存在但 `source` 不以 `_interrupt` 结尾 | 不视为审批答复 | `isApprovalAnswer_sourceNotInterrupt_isFalse` |
| TC-DISP-15 | `shutdown` 后再分发 | 一帧 `e2a.error` | `shutdown_thenDispatch_answersError` |
| TC-DISP-16 | 有在途请求时 `chat.interrupt`，处理方返回失败 | 取消标志复位，在途请求的 `isCancelled()` 为 false | `dispatch_interruptHandlerFails_keepsRequestRunning` |
| TC-DISP-17 | 有在途请求时 `chat.interrupt` 成功 | 在途请求的 `isCancelled()` 为 true | `dispatch_interruptWithActiveRequest_handlerSeesCancellation` |
| TC-DISP-18 | 连接关闭（`disconnect`） | 该连接上在途请求的 `isCancelled()` 为 true | `dispatch_disconnect_handlerSeesCancellation` |
| TC-DISP-19 | 处理方先发一帧再抛异常 | 错误帧的序号紧接已发帧，且为结束帧 | `dispatch_chatHandlerFailsAfterFrames_answersErrorWithNextSequence` |
| TC-DISP-20 | `history.get` 处理方写帧后返回、未关闭通道 | 传输通道被关闭 | `dispatch_historyHandlerForgetsClose_closesTransport` |
| TC-DISP-21 | `history.get` 处理方抛异常 | 一帧 `AGENT_EXECUTION_ERROR`，传输通道被关闭 | `dispatch_historyHandlerThrows_answersErrorAndCloses` |
| TC-DISP-22 | `chat.send` 处理方发结束帧但未关闭通道，随后同会话再来请求 | 第二个请求被拒为 `SESSION_BUSY`（关闭由处理方负责） | `dispatch_chatHandlerForgetsClose_sessionStaysBusy` |

### 3.3.1 发送队列（`OrderedStreamSenderTest`，3 个）

| 用例 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-SEND-01 | 4 个生产者并发提交共 240 帧（低于队列容量 256） | 每帧恰好写出一次；每个生产者的帧保持提交顺序 | `execute_framesFromSeveralThreads_writtenOnceEachAndInOrder` |
| TC-SEND-02 | 某个动作抛异常时队列里已有后续动作 | 后续动作仍被执行 | `execute_actionThrows_keepsLaterFrames` |
| TC-SEND-03 | 队列已满时再提交 | 抛出 `RejectedExecutionException` | `execute_queueFull_throwsRejectedExecution` |

### 3.4 http 包（`HttpFramesTest` 13 个 + `SseKeepaliveTest` 6 个 + `TransportEquivalenceTest` 4 个）

| 用例 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-HTTP-01 | 推送订阅握手 | `data: {"event_type":"gateway.push_ready"}\n\n` | `pushReady_noArgs_isGatewayPushReadyEvent` |
| TC-HTTP-02 | 中间帧编码为 SSE 记录 | 恰好六字段：`request_id`/`channel_id`/`payload`/`is_complete`/`metadata`/`sequence`；`payload` 为事件本身 | `sse_chunkFrame_hasSixFieldsAndPayloadIsEvent` |
| TC-HTTP-03 | 结束帧 | `is_complete=true`，`payload` 为结束事件 | `sse_finalFrame_payloadIsClosingEventAndComplete` |
| TC-HTTP-04 | `chat.delta` 帧 | `payload` 为文本字符串而非信封 | `sse_textDelta_payloadIsTextNotEnvelope` |
| TC-HTTP-05 | 文本含换行 | 帧为 `data: ` + 单行 JSON + `\n\n`，JSON 内换行已转义 | `sse_any_isSingleLine` |
| TC-HTTP-06 | 一元成功体 | `ok=true`、`data` 为业务结果（不再包 `result`）、含 `metadata`、无 `error` | `ok_successFrame_hasOkTrueAndBareData` |
| TC-HTTP-07 | 业务失败体 | `ok=false`、`error.code=E2A.AGENT_ERROR`、`error.details.code` 为业务码 | `failure_errorFrame_hasOkFalseAndErrorWithBusinessCode` |
| TC-HTTP-08 | 请求体不可读 | `ok=false`、`error` 存在 | `invalidJson_any_hasInvalidJsonCode` |
| TC-HTTP-09 | 同一 `chat.send` 经 WS 与 HTTP | `method`/`params`/`sessionId`/`requestId`/`userId`/`channel`/`stream` 全部相等 | `context_sameChatRequest_matchesWebSocketContext` |
| TC-HTTP-10 | 两路径都缺身份 | `userId` 均为 `anonymous`；HTTP 路径补 `requestId`，WS 路径由 ingress 补 | `context_missingIdentity_matchesWebSocketDefaults` |
| TC-HTTP-11 | 路径 `session_id` 与请求体不同 | 路径值优先，且写入 `params.session_id` | `context_pathSessionId_overridesBody` |
| TC-HTTP-12 | 无 `X-Channel-Id` | `channel=web` | `context_missingChannel_defaultsToWeb` |
| TC-HTTP-13 | `UnaryChannel` 先收中间帧、再收结束帧 | `response()` 返回结束帧（`finalFrame=true`，`body.result` 为结束事件） | `send_intermediateThenTerminal_returnsTerminal` |
| TC-HTTP-14 | `UnaryChannel` 只收到无结束标记的帧 | `response()` 返回最后一帧 | `send_noTerminalFlag_returnsLastFrame` |
| TC-HTTP-15 | `UnaryChannel` 未收到任何帧 | `response()` 返回 null | `response_nothingWritten_returnsNull` |
| TC-HTTP-16 | `history.get` 非流式，处理方发 `history.message` 帧后发结束帧 | 记录聚合进结束帧的 `result.messages`，结束帧自身字段保留 | `send_recordFramesWithCollectionOn_mergedIntoTerminalResult` |
| TC-HTTP-17 | 默认构造的 `UnaryChannel` 收到中间帧 | 中间帧不进入应答（仅 `history.get` 启用聚合） | `send_recordFramesWithCollectionOff_areNotCollected` |
| TC-HTTP-18 | 流空闲若干个周期 | 每个周期写一行保活注释 | `start_streamStaysIdle_writesCommentEachPeriod` |
| TC-HTTP-19 | 每个周期结束前都有帧写出 | 不写保活注释 | `touch_framesArriveBeforePeriod_writesNoComment` |
| TC-HTTP-20 | 流停止后 | 不再写保活注释 | `stop_afterStop_writesNoFurtherComment` |
| TC-HTTP-21 | 计时器即将触发时流停止 | 不重新武装 | `stop_timerAboutToFire_doesNotRearm` |
| TC-HTTP-22 | `start` 调用两次后停止 | 只有一个计时器，停止后全部取消 | `start_calledTwiceThenStop_writesNoComment` |
| TC-HTTP-23 | 停止后再 `start` | 不写保活注释 | `start_afterStop_writesNoComment` |

### 3.5 规约守卫（`DependencyRuleTest`，2 个）

| 用例 | 触发条件 | 预期 | 测试方法 |
|---|---|---|---|
| TC-RULE-01 | 扫描 `src/main/java` 全部源文件 | 无 `import com.openjiuwen.(agentcore|agent.core|harness|swarm)` | `scan_mainSources_noAgentCoreImport` |
| TC-RULE-02 | 扫描全部 import | 只引用 `java.*`、`jakarta.*`、`org.slf4j.*`、`org.springframework.*`、Jackson、`service.e2a.*`、`service.spec.*` | `scan_mainSources_onlyAllowedImports` |

## 4. 测试实现中发现并修复的缺陷

单元测试与代码检视不是事后补的——以下问题由二者暴露，均已在实现中修复：

| 编号 | 现象 | 根因 | 修复 | 覆盖用例 |
|---|---|---|---|---|
| D-1 | 挂起审批期间，不带 `answers` 的 `chat.send` 未被拒绝 | 审批结束帧的事件在 `body.result` 内，实现却读 `body.event_type`（该键只存在于中间帧） | `isApprovalRequest` 改读 `body.result` 内的事件类型 | TC-DISP-11/12/13 |
| D-2 | 同一请求经 WS 与 HTTP 到达处理方时 `params` 不同 | WS 路径的 `session_id` 只在上下文顶层，HTTP 路径还写入了 `params` | `fromEnvelope` 也把 `session_id` 写入 `params`（`putIfAbsent`） | TC-HTTP-09 |
| D-3 | 事件作为结束帧的形状 | 曾考虑新增 `event()` 工厂把事件放 `body.delta`；对照私仓 `GatewayNormalize.e2aResponseFromAgentChunk` 后确认：结束帧一律 `e2a.complete` + `body.result` | 删除 `event()` 工厂；类注释写明规则 | TC-WIRE-06、TC-HTTP-03 |
| D-4 | 取消对处理方不可见 | `Active.cancelled` 只有写入、没有读取方；`ResponseChannel` 没有查询取消的方法，中断和断连都不能让执行停下 | `ResponseChannel` 增加 `isCancelled()`（默认 false），`StreamChannel` 实现为读取消标志 | TC-DISP-17/18 |
| D-5 | 一次写帧失败会丢弃同请求后续所有帧 | `OrderedStreamSender.drain` 在动作抛异常时清空队列并退出，结束帧随之丢失 | 失败动作只记录日志，继续处理后续动作 | TC-SEND-02 |
| D-6 | 中断被处理方拒绝后，请求仍处于已取消状态 | `interrupt` 先置取消标志再调用处理方，处理方失败时不回滚 | 处理方失败时把取消标志复位 | TC-DISP-16 |
| D-7 | 流式应答缺少空闲保活 | 设计 §3.5 要求 10 秒无帧时写保活注释，原 `HttpChannel` 没有 | 新增 `SseKeepalive` 与 `SseChannel`，每个流式应答一个空闲计时器 | TC-HTTP-18~23 |
| D-8 | HTTP 非流式 `history.get` 丢失历史记录 | 处理方是流式签名，`UnaryChannel` 只保留结束帧，`history.message` 帧被丢弃 | `UnaryChannel` 增加记录聚合，`history.get` 启用 | TC-HTTP-16/17 |
| D-9 | `history.get` 处理方返回但未关闭通道时，传输层一直等待 | `dispatch` 直接调用处理方，没有兜底关闭 | 处理方返回后关闭通道；处理方抛异常由外层兜底 | TC-DISP-20/21 |
| D-10 | 旧版 `binding` 字段迁移不完整 | 只做了字符串化；参考实现还会解包 `{value: ...}` 并据此修正 `source_protocol` | 按 `jiuwenswarm_xiaoyi_security` 的 `common/e2a/models.py` 补齐 | TC-WIRE-18~21 |
| D-11 | 非流式 `chat.send` 丢失用户与渠道身份 | `chat()` 的非流式分支调用 `unary(...)` 时未传 `X-User-Id`、`X-Channel-Id` | 流式与非流式共用同一请求上下文 | 代码检视发现，无独立用例 |

## 5. 已知局限

| 局限 | 影响 | 建议 |
|---|---|---|
| `E2ADispatcher.disconnect` 只标记取消、不主动释放 | 处理方可通过 `ResponseChannel.isCancelled()` 得知取消并自行结束；若处理方不轮询，会话登记在断连后残留 | 适配层实现处理方时在执行步骤之间轮询 `isCancelled()`；可在二期改为断连时直接 `release` |
| `InFlightRegistry.PendingApproval.toolCallIds` 一期为空列表 | 分发器不需要工具调用 id；resume 结果由处理方自行消费 | 适配层如需 id，可从 `interruptData` 取 |
| 等价性测试只对比上下文字段 | 未验证两条路径的**帧输出**等价（WS 写 `E2AResponse.toMap()`，HTTP 写六字段信封，本来就是两种形状） | 由契约测试分别对照两种形状 |
| `SERVER_BUSY` 码在分发池饱和时使用 | 不在设计 §5.6 的错误码表内 | 已收进 `E2AConstants.CODE_SERVER_BUSY`；是否补入设计仍待吉烈确认（RK-1） |
| 设计文档对 `history.get` 的表述曾自相矛盾（§5.6 写流式，§5.9 写非流式并误称与 WebSocket 一致） | 不影响协议层：对 gateway 恒为非流式应答；处理方写整包结果或逐条 `history.message` 帧都能得到完整应答（后者由 `UnaryChannel` 聚合，D-8），写法由适配层决定 | 已回写设计文档 §5.6、§5.9（吉烈 2026-12-18 授权）；协议层代码不动（RK-6） |
| `E2AWireHandler`、`E2AHttpController` 没有单元测试 | 握手、分发池饱和、按 `Accept` 分流、400/404 处理器未覆盖 | 契约测试与装配验证覆盖 |

## 6. 恢复与后续

| 事项 | 状态 |
|---|---|
| 单元测试 | 完成，84/84 通过，连续 3 次复跑结果一致（`mvn -o -pl service/agent-service-e2a test`；嵌套类用例计入其外层类，按 surefire XML 的 `<testcase>` 计数） |
| 契约测试 | 待 Python 调测环境就绪 |
| 装配验证（`agent-service-server` 设 404 异常开关） | 待实例模块开发 |
| 提交 | 待吉烈检视后通知 |
