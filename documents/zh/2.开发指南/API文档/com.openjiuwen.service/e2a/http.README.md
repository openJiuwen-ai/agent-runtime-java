# com.openjiuwen.service.e2a.http

实现企业版 gateway 的 HTTP 与 SSE 入口。控制器把 HTTP 请求转换为 `E2ARequestContext`，再交给与 WebSocket 共用的 `E2ADispatcher`；不在传输层重复实现会话业务规则。

## 路由映射

统一前缀为 `/api/v1`。本次相关映射如下：

| HTTP 路由 | RPC | 说明 |
| --- | --- | --- |
| `POST /sessions/{session_id}/actions/interrupt` | `chat.interrupt` | 中断会话执行。 |
| `POST /chat/{session_id}/actions/interrupt` | `chat.interrupt` | gateway `rest_map` 使用的中断路径，与上一别名行为相同。 |
| `POST /sessions/{session_id}/actions/selection` | `session.selection.set` | 保存会话的单模型选择。 |
| `POST /chat/{session_id}/actions/answer` | `chat.user_answer` | 提交审批答复或继续对话。 |
| `POST /chat/resume` | `chat.resume` | 恢复匹配的挂起执行。 |
| `POST /chat/completions` | `chat.send` | 发起对话；按 `Accept` 选择聚合响应或 SSE。 |
| `GET /sessions/{session_id}/history/stream` | `history.get` | 以 SSE 返回历史记录，支持 `limit`、`cursor`、`page_idx` 查询参数。 |
| `GET /events/stream` | 推送订阅 | 发送 `gateway.push_ready` 握手帧并保持连接。 |

路径中的 `session_id` 同时写入 envelope 和 `params`，并覆盖请求体中的同名字段。`X-User-Id`、`X-Group-Id`、`X-Bot-Id` 构成租户身份，其他企业请求头按 Python kernel 的键名放入 metadata。缺少用户或频道请求头时分别使用匿名用户和 `web` 频道，缺少请求 id 时自动生成。

权限 RPC 当前通过分发器和 WebSocket 提供；此控制器没有额外的 HTTP 权限端点。

## 流式响应

- 只有 `Accept` 包含 `text/event-stream` 时，对话请求才使用 SSE；其他情况聚合为单个 HTTP JSON 响应。
- `E2AHttpConfiguration` 注册独立的 4 线程 HTTP 分发池，与 WebSocket 池隔离。控制器先返回 `SseEmitter`，再异步执行分发，避免响应帧在 servlet 线程中被缓冲到执行结束。
- 分发池拒绝任务时返回 `SERVER_BUSY`；分发过程发生运行时异常时返回 `INTERNAL_ERROR`。保留的双参数控制器构造器使用调用线程执行，主要供既有测试和直接调用使用。
- SSE 记录包含 `request_id`、`channel_id`、`payload`、`is_complete`、`metadata` 和 `sequence`。文本与 reasoning delta 的 `payload` 保留事件对象，将内部 `delta` 转为 `content` 并移除 `delta_kind`，不再只发送裸文本。
- 单帧成功响应使用 `ok=true` 和 `data`；业务失败以 HTTP 200 返回 `ok=false`，并把业务错误码提升到 `error.code`。请求体无法解析时返回 HTTP 400，前缀下未映射的路径返回 HTTP 404。

## 源码路径

`service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/http/`
