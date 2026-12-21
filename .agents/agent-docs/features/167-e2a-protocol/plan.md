# 167 执行计划

## 运行模式与门禁状态

- 运行模式: attended
- 组件根: `service/agent-service-e2a`
- 工件根: `.agents/agent-docs/features/167-e2a-protocol`（按吉烈指定，合并 DevFlow 工作目录与 `.agents` 归档目录）
- 长期文档根: `.agents/agent-docs`（spec → `specs/`，design 决策 → `designs/`，feature → `features/`，history → `DOCUMENT_HISTORY_INDEX.md`）；用户文档 → `documents/zh`
- 来源工件: spec.md、design.md（本目录）

| 门禁 | 状态 | 轮次 | 评审记录 | 返工目标 | 人工确认 |
|---|---|---:|---|---|---|
| R1 spec 评审 | pending | 0 | 待吉烈评审 | devflow-specify | no |
| R2 design 评审 | pending | 0 | 待吉烈评审 | devflow-design | no |
| R3 test+code 评审 | done | 1 | 吉烈 2026-12-18 代码检视通过（含 D-1 至 D-11 修复轮），通知提交 | devflow-tdd | yes |
| ship DoD | pending | 0 | 已提交未推送；待推送后按 T7 晋升 | N/A | no |

## 恢复指引

上下文丢失后从本文件恢复：

1. 组件根、工件根见上；所有相对路径以仓库根 `C:/Workspaces/openjiuwen/java/fujiliefork/agent-runtime-java` 解析。
2. 读 spec.md 取契约，读 design.md 取测试设计与已知局限。
3. 代码与测试已提交：`4ddc72f8`（分支 `feat-workswarm`，**未 push**，推送由吉烈自行完成）。R3 评审通过；R1、R2 仍待吉烈评审。下一步是 T7 晋升，不是继续写代码。
4. 提交纪律：**不得自行 commit**。吉烈明确通知「提交」后才 commit，且不 push。
5. 提交后执行 T7 的晋升步骤（T1-T6 已提交，commit hash 可用）。
6. 提交时未纳入的文件：`service/agent-service-e2a/e2a-cp.txt` 是本机 classpath 导出，属临时产物，不应入库，可删除。

## 计划边界

- 范围内：模块骨架、五个包的实现、84 个单元测试（功能用例 82 个 + 依赖规则检查 2 个）、设计记录。
- 范围外：处理方实现、`ChunkEventMapper`/`TokenEstimator` 实现、会话存储、契约测试、装配层 404 开关。
- 假设：适配层实现处理方时会在步骤之间轮询 `ResponseChannel.isCancelled()`，并在结束时调用 `close()`；取消标志已对处理方可见，但不强制其轮询。
- 阻塞项：无。

## 任务拆解

### T1: 模块骨架与 reactor 注册  [done]

- 文件: `service/agent-service-e2a/pom.xml`、`service/pom.xml`
- 证据: `mvn -o -pl service/agent-service-e2a test` 编译通过

### T2: wire 包  [done]

- 覆盖测试设计用例: TC-WIRE-01 至 TC-WIRE-21
- 覆盖需求: FR-001、FR-002
- 文件:
  - 实现: `src/main/java/com/openjiuwen/service/e2a/wire/{E2AConstants,E2AJson,E2AEnvelope,E2AResponse,WireCodec,WireValues,IdentityOrigin,package-info}.java`
  - 测试: `src/test/java/com/openjiuwen/service/e2a/wire/WireCodecTest.java`
- 证据: 21/21 通过；TC-WIRE-18 至 TC-WIRE-21 为 D-10（`binding` 迁移补齐）新增

### T3: bridge 包  [done]

- 覆盖测试设计用例: TC-BRIDGE-01 至 TC-BRIDGE-13
- 覆盖需求: FR-011
- 文件:
  - 实现: `src/main/java/com/openjiuwen/service/e2a/bridge/{E2ARequestContext,E2ARequestHandler,HandlerResult,ResponseChannel,ChunkEventMapper,TokenEstimator,ChunkText,E2AServeBridge}.java`
  - 测试: `src/test/java/com/openjiuwen/service/e2a/bridge/E2ARequestContextTest.java`
- 证据: 14/14 通过；D-2（两路径 params 不一致）在此修复

### T4: dispatch 包  [done]

- 覆盖测试设计用例: TC-DISP-01 至 TC-DISP-22、TC-SEND-01 至 TC-SEND-03
- 覆盖需求: FR-003 至 FR-008
- 文件:
  - 实现: `src/main/java/com/openjiuwen/service/e2a/dispatch/{E2ADispatcher,InFlightRegistry,OrderedStreamSender,E2ADispatchConfiguration}.java`
  - 测试: `src/test/java/com/openjiuwen/service/e2a/dispatch/{E2ADispatcherTest,OrderedStreamSenderTest}.java`
- 证据: 22/22 + 3/3 通过；D-1（审批事件读取位置）在此修复；TC-DISP-16 至 TC-DISP-22 与 TC-SEND-01 至 TC-SEND-03 为 D-4 至 D-9 新增（取消可见、失败不丢帧、中断回滚、history 兜底）

### T5: ingress 与 http 包  [done]

- 覆盖测试设计用例: TC-HTTP-01 至 TC-HTTP-23
- 覆盖需求: FR-009、FR-010、FR-011
- 文件:
  - 实现: `src/main/java/com/openjiuwen/service/e2a/ingress/{E2AWireHandler,E2AWireConfiguration,E2AExecutors}.java`、`src/main/java/com/openjiuwen/service/e2a/http/{E2AHttpController,E2AHttpConfiguration,HttpFrames,UnaryChannel,SseChannel,SseKeepalive}.java`、`src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
  - 测试: `src/test/java/com/openjiuwen/service/e2a/http/{HttpFramesTest,SseKeepaliveTest,TransportEquivalenceTest}.java`
- 证据: 13/13 + 6/6 + 4/4 通过；D-3（结束帧形状）在此修复；`UnaryChannel` 由控制器内部类提取为独立类，改为结束帧优先；TC-HTTP-16 至 TC-HTTP-23 与 `SseKeepaliveTest` 6 个用例为 D-7（流式应答空闲保活）、D-8（history 记录聚合）、D-11（非流式丢身份）新增

### T6: 规约守卫  [done]

- 覆盖测试设计用例: TC-RULE-01、TC-RULE-02
- 覆盖需求: NFR-001
- 文件: `src/test/java/com/openjiuwen/service/e2a/DependencyRuleTest.java`
- 证据: 2/2 通过

### T7: 晋升到 .agents 长期文档与 documents/zh  [pending]

- 就绪条件: T1-T6 已提交，commit hash 可用
- 步骤:
  - [ ] `specs/query_ingress/S_04_e2a-protocol.md`：从 spec.md 晋升接口契约与错误码，Promoted From 指向 commit
  - [ ] `designs/active/D_<日期>_e2a-protocol-boundary.md`：登记 ASM-002（结束帧形状）、EXC-001（404 开关）、ASM-001（处理方外置）三项决策；链接 `designs/INDEX.md`
  - [ ] `features/e2a/F_<日期>_e2a-protocol.md`：feature 记录，front-matter 含 commit、issue 167、files
  - [ ] `features/INDEX.md`、`specs/INDEX.md`、`DOCUMENT_HISTORY_INDEX.md` 各加一行
  - [ ] `documents/zh/2.开发指南/E2A协议接入.md`：用户文档；`SUMMARY.md` 加链接
  - [ ] `documents/zh/2.开发指南/API文档/com.openjiuwen.service/e2a.README.md` 及各包 README
- 完成定义: 上述文件存在、链接可达、INDEX 各含本特性行

## 评审返工队列

| Finding | 来源评审 | 严重级 | 分类 | 返工目标 | 关联任务/文件 | 状态 | Resolution |
|---|---|---|---|---|---|---|---|
| （待 R1-R3 评审后填写） | | | | | | | |

## 风险与待确认

| ID | 风险 / 待确认项 | 是否阻塞 | 处理方式 |
|---|---|---|---|
| RK-1 | `SERVER_BUSY`（分发池饱和）不在设计错误码表内 | 否 | 待确认 gateway 对未知业务码的处理；必要时补入设计 |
| RK-2 | `disconnect` 只标记取消不释放。取消标志现已可经 `ResponseChannel.isCancelled()` 被处理方读取（D-4，TC-DISP-17/18），但释放仍依赖处理方在步骤之间轮询并在结束时调用 `close()`；处理方不轮询时，会话占用会残留到处理方自行返回 | 否 | 适配层实现时验证处理方确实轮询；若处理方不可靠则改为断连直接 `release` |
| RK-3 | 404 走异常处理器需装配层开关 | 否（本模块） | `agent-service-server` 装配时设置 |
| RK-4 | `X-Group-Id` 等路由头未记录到 `params` | 否 | 开放项 O7，待吉烈定夺 |
| RK-5 | 处理方接口方法名为暂定（O2） | 否 | 评审时可改 |
| RK-6 | 设计文档对 `history.get` 的表述曾自相矛盾：§5.6 写流式（每条记录一帧，末帧 `status=done`），§5.9 写 HTTP 非流式，§5.9 还误称 HTTP 侧"与 WebSocket 接入的处理一致"。**不属于本模块的待决项**（吉烈 2026-12-18 确认）：协议层对 gateway 的行为已确定，`GET /sessions/{session_id}/history` 恒为非流式应答；处理方（harness）无论写整包结果还是逐条 `history.message` 帧，协议层都能给出完整应答（后者由 `UnaryChannel` 聚合，D-8），写法由适配层自行决定 | 否 | **已回写**（吉烈 2026-12-18 授权）：设计文档 §5.6 改为"处理方流式写帧，WebSocket 逐帧转发、HTTP 聚合为非流式应答"，§5.9 修正了"与 WebSocket 一致"的错误表述。协议层代码不动 |

## 债务登记

| 项 | 发现于 | 去向 |
|---|---|---|
| 私仓 `E2ARequestDispatcher` 1926 行混合协议与业务，本模块按 D6 拆分后业务部分归适配层 | T4 设计 | 适配层工作项 |
| ~~`E2AHttpController.chat` 的非流式分支调用 `unary(...)`，而 `chat.send` 的处理方是流式签名（写通道），非流式时 `UnaryChannel` 只收首帧——需适配层在非流式时把全部结果放进一帧~~ **已解决**：`UnaryChannel` 改为结束帧优先（`finalFrame=true` 的帧优先，否则取最后一帧），非流式 `chat.send` 返回结束帧；适配层无需区分流式与非流式（TC-HTTP-13/14/15） | T5 | 已关闭 |
| `E2AWireHandler`、`E2AWireConfiguration` 两个 ingress 类无单元测试。握手与 `connection.ack`、池饱和 `SERVER_BUSY`、Spring 装配三处行为目前只靠源码走读与 `TransportEquivalenceTest` 的间接覆盖 | R3 检视（D-1 至 D-11 修复轮） | 待补：握手与 `SERVER_BUSY` 可用嵌入式容器或直接调用处理器方法补测；装配用例放 `agent-service-server` |
