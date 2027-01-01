# E2A 协议接入

AgentServer 实例通过 E2A 协议与 gateway 对话：gateway 把 WebUI 的操作翻译成一组命名方法，实例按方法名分发到处理器。本文说明协议的形状、实例如何接入，以及接入一个新方法要改哪几处。

## 1. 协议形状

一个请求是一个 JSON 信封，含 `method`、`params`、`session_id`、`request_id`、`user_id` 等，以及 gateway 的路由身份（`group_id`、`bot_id`、`gateway_id`）和来源协议标记。响应按帧 kind 区分：

| 帧 kind | 状态 | 携带 |
| --- | --- | --- |
| `e2a.complete` | `succeeded` | `body.result` |
| `e2a.chunk` | `in_progress` | `body.delta` |
| `e2a.error` | `failed` | `body.code` 固定为 `E2A.AGENT_ERROR`，业务码在 `body.details.code` |

无法解析的信封答 `E2A.INVALID_JSON`，响应 id 为 `invalid-json`。

## 2. 两种传输，一个分发器

WebSocket 入口与 HTTP 入口（前缀 `/api/v1`）都把请求整理成 `E2ARequestContext` 后交给同一个 `E2ADispatcher`。路由、未知方法的兜底、会话互斥与审批门禁因此对两种传输一致。HTTP 侧把路径与动词映射为方法名；`/api/v1` 下没有映射的路径答 gateway 的失败形状，而不是框架默认的 404。

## 3. 方法集

一期方法集 `E2AConstants.PHASE_ONE_METHODS` 共 39 个：

| 组 | 数量 | 方法 |
| --- | --- | --- |
| 会话与对话 | 8 | `session.create`、`session.list`、`session.get_metadata`、`session.rename`、`session.delete`、`history.get`、`chat.send`、`chat.interrupt` |
| 会话权限 | 2 | `session.permission.get`、`session.permission.set` |
| 设置页配置 | 7 | `config.get`、`locale.get_conf`、`models.list`、`models.get`、`models.upsert`、`config.validate_model`、`models.replace_all` |
| 工作区项目 | 9 | `project.list`、`project.info`、`project.get_sessions`、`project.pinned_sessions`、`project.create`、`project.rename`、`project.pin`、`project.remove`、`project.restore` |
| 权限配置 | 13 | `permissions.tools.get/set/update/update_user/delete`、`permissions.rules.get/create/update/delete`、`permissions.approval_overrides.get/delete`、`permissions.policy.get/set` |

分发器的 `switch` 另含 10 个企业版方法（`workspace.*` 五个、`agent_templates.*` 五个），以及个人版的 `memory.portal.open`，不在一期清单内。

`E2ARequestHandler` 对 6 个会话方法与 2 个流式方法（`history`、`chat`）要求必须实现，其余方法都有默认实现，默认答 `METHOD_NOT_FOUND`。嵌入方只实现自己服务的那部分即可；`AgentServerHandler` 覆写了全部。

## 3.1 个人记忆 Portal 与工具面

个人版提供 `memory.portal.open` 一元 RPC。Java 从 Python 个人记忆安装目录
`<install-home>/installs/<install-id>/token` 只读取得 token，再调用 `agent-memory` 的
`POST /portal/api/launch`（请求体 `{}`，`Origin` 为本地服务源，`Authorization: Bearer <token>`）。
成功后返回 `{"status":"ready","portal_url":"<loopback URL>"}`；缺少安装、token、服务不可用或返回非法
URL 时返回业务码 `portal_unavailable`。普通聊天不因 Portal 不可用而失败。

Java 不复制 Python Portal 页面、Provider Registry、安装状态机、存储或检索引擎。个人版 governed
`MemoryStore` 给模型暴露的兼容工具名为：

| 工具 | 作用 |
| --- | --- |
| `read_memory` | 按查询读取持久记忆 |
| `write_memory` | 直接写入持久记忆 |
| `edit_memory` | 替换唯一匹配的持久记忆文本 |
| `memory_search` | 搜索持久记忆 |
| `memory_get` | 按 `memory_id` 获取一条持久记忆 |
| `memory_add` | 直接添加上下文记忆 |

企业版只暴露 `memory_search` 与 `memory_add`，不会执行个人版工具别名。

## 4. 分发器在处理器之前执行的规则

| 前置条件 | 方法 | 结果 |
| --- | --- | --- |
| 服务正在关闭 | 任意 | `AGENT_EXECUTION_ERROR` |
| `session_id` 缺失 | `chat.send`、`chat.interrupt` | `BAD_REQUEST` |
| 会话有进行中的对话流 | `chat.send` | `SESSION_BUSY` |
| 会话在等待审批，请求不带 `answers`，或 `source` 不以 `_interrupt` 结尾 | `chat.send` | `APPROVAL_PENDING` |
| 请求带 `answers` 且有挂起的审批 | `chat.send` | 作为恢复请求到达处理器 |
| 处理器拒绝中断 | `chat.interrupt` | 处理器的码；已打的取消标记被清除，请求继续运行 |
| 处理器接受中断 | `chat.interrupt` | 挂起的审批被丢弃；应答含 `accepted` 与 `cancelled` |

流式帧经 `OrderedStreamSender` 写出，保持处理器写出的顺序并从 0 重新编号；处理器自己写的序号会被覆盖。

## 5. 接入一个新方法

以加入 `permissions.rules.get` 为例，需要改四处，缺一处都会落到 `METHOD_NOT_FOUND`：

1. **`E2AConstants.PHASE_ONE_METHODS`**：加入方法名，并更新其 Javadoc 里的分组计数。
2. **`E2ARequestHandler`**：加一个 `default` 方法，Javadoc 写明参数、返回与错误码。
3. **`E2ADispatcher.dispatch`**：在 `switch` 里加 `case "x.y" -> unary(channel, request, handler.xxx(request));`。
4. **`AgentServerHandler`**：覆写该方法，经对应的私有委托（`viaConfig`、`viaProject`、`viaPermission`）转给处理器；处理器为 `null` 时委托答 `METHOD_NOT_FOUND`。

测试侧：`E2ADispatcherTest` 的 `ScriptedHandler` 与表驱动的 `PHASE_ONE_UNARY_RPC` 各加一项，路由与“未覆写答 `METHOD_NOT_FOUND`”两条用例自动覆盖；处理器的行为写在它自己的测试类里。

## 6. 错误码

| 码 | 含义 |
| --- | --- |
| `METHOD_NOT_FOUND` | 方法不在路由集合内，或处理器未覆写 |
| `BAD_REQUEST` | 参数缺失或非法 |
| `SESSION_NOT_FOUND` / `NOT_FOUND` | 会话或目标不存在；会话权限 RPC 用 `NOT_FOUND`，WebUI 靠它识别会话已删除 |
| `SESSION_BUSY` | 会话有进行中的对话流，或会话正在处理、等待审批时不允许改权限 profile |
| `APPROVAL_PENDING` | 会话在等待审批，而请求不是答案 |
| `PERMISSION_CONFLICT` | `session.permission.set` 的版本号不符 |
| `CONFLICT` / `FORBIDDEN` | 项目冲突 / 目标不可修改；企业版下 `permissions.policy.set` |
| `MODE_NOT_IMPLEMENTED` | 不支持的档位，如 `automatic` |
| `INVALID_PARAMS` / `BUILTIN_READONLY` | 权限策略请求含未知字段或非法值 / 试图改写内置条目 |
| `MODEL_NOT_CONFIGURED` / `MODEL_SELECTION_NOT_FOUND` / `LLM_ERROR` | 模型未配置 / `model_id` 不存在 / 模型探测失败 |
| `PROJECT_DIR_MISSING` | 新项目应占有的目录不存在 |
| `INTERNAL_ERROR` / `AGENT_EXECUTION_ERROR` / `AGENT_STREAM_ERROR` | 处理器内部错误 / 执行异常 / `chat.error` 事件 |
| `SERVER_BUSY` | 入口线程池饱和 |

## 7. 延伸阅读

- [.agents 规约：E2A protocol dispatch](../../../.agents/agent-docs/specs/e2a_protocol/S_01_e2a-protocol-dispatch.md)
- [.agents 规约：AgentServer request handling](../../../.agents/agent-docs/specs/agentserver/S_01_request-handling.md)
- [API 文档：server.agent](API文档/com.openjiuwen.service/server/agent.README.md)
- [安全加固 §9：工具调用权限](开发与扩展/安全加固.md#9-agentserver-的工具调用权限)
