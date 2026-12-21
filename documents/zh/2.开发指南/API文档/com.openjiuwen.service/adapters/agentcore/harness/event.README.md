# adapters.agentcore.harness.event

把 Core 的流式输出转成协议层可消费的 `QueryChunk`，并提供输出侧的过滤与格式化。

## 类

| Class | Description |
| --- | --- |
| `HarnessChunkEventMapper` | 实现 `agent-service-e2a` 的 `bridge.ChunkEventMapper`（10 个方法），把 Core 流式 chunk 映射为 `QueryChunk`。 |
| `HarnessTokenEstimator` | 实现 `bridge.TokenEstimator`，估算文本的 token 数。 |
| `SensitiveDataFilter` | 对输出做敏感信息过滤：密钥、凭据、内网地址等。 |
| `ToolDisplay` | 工具的显示名映射与 `call_goal` schema 注入。 |
| `TodoSnapshot` | todo 列表面向前端的格式化。 |

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/event/`
