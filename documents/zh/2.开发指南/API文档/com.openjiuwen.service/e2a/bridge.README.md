# com.openjiuwen.service.e2a.bridge

定义协议层与业务处理器之间的传输无关接缝。HTTP 和 WebSocket 请求都转换为 `E2ARequestContext`，因此同一处理器可以同时服务两种入口。

## 主要类型

| Class | Description |
| --- | --- |
| `E2ARequestContext` | RPC 名、参数、会话与请求 id、用户、频道、流式标志、企业元数据和租户身份。 |
| `E2ARequestHandler` | 会话、对话、历史、中断、权限、模型选择及扩展 RPC 的处理器接口。 |
| `HandlerResult` | 单帧 RPC 的成功结果或业务错误。 |
| `ResponseChannel` | 流式帧发送、关闭与取消状态。 |
| `E2AServeBridge` | E2A 对话请求与 SDK `ServeRequest` 的转换。 |
| `ChunkEventMapper`、`TokenEstimator` | 由 Agent 适配层实现的协议事件映射和 token 估算接缝。 |

## E2ARequestHandler

- 基础的会话与对话方法由实现类提供；权限、模型选择、配置、项目、工作区等扩展方法具有默认实现。
- `setSessionSelection` 处理 `session.selection.set`，从 `model_selection` 读取并保存下一轮对话使用的模型。未覆写时返回 `METHOD_NOT_FOUND`，不影响只实现基础 RPC 的处理器。
- `getSessionPermission` / `setSessionPermission` 处理权限档位读取和按修订号更新，未覆写时同样返回 `METHOD_NOT_FOUND`。
- 单帧方法返回 `HandlerResult`；`chat` 与 `history` 自行写入事件和终止帧，因为帧数量与顺序取决于执行过程。

## 源码路径

`service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/`
