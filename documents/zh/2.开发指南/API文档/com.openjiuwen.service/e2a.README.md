# com.openjiuwen.service.e2a

`agent-service-e2a` 是 AgentServer 的协议模块，为 gateway 提供 WebSocket 与 `/api/v1` HTTP-SSE 接入。两种传输共用请求上下文、处理器接口和分发器，业务规则由 [server.agent](server/agent.README.md) 实现。

## 子包

| Package | Description |
| --- | --- |
| [`bridge`](e2a/bridge.README.md) | 传输无关的请求上下文、处理器接口与结果通道。 |
| [`dispatch`](e2a/dispatch.README.md) | RPC 路由、会话互斥、审批挂起与中断。 |
| [`http`](e2a/http.README.md) | gateway 的 HTTP 路由、SSE 编码与异步分发。 |
| `ingress` | WebSocket 接入、连接管理与有界执行器。 |
| `wire` | E2A 帧、错误码与 JSON 编解码。 |

## 模块边界

- 协议模块只依赖 `agent-service-spec`，不依赖 Agent Core 或 server 的业务实现。
- HTTP 与 WebSocket 只负责重建 `E2ARequestContext` 和编码响应，不重复实现会话业务规则。
- 本模块的 `/api/v1` 入口不同于 Agent Service 的 `/v1/query` REST 对话面；后者见 [HTTP 对话面](../../HTTP对话面.md)。

## 源码路径

`service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/`
