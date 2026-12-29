# com.openjiuwen.service.adapters.agentcore.harness.agent.HistoryAwareCoreAgentHandler

## class HistoryAwareCoreAgentHandler

```java
public final class HistoryAwareCoreAgentHandler
    extends com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler
```

把已装配的 Core `DeepAgent` 接到 Agent Service 的 `AgentHandler` SPI，并在其上增加两项行为：

- **历史恢复**：首次处理某会话的请求时，把请求携带的历史消息写入 Core 上下文（不含当前轮），使续聊从已有对话继续。
- **中断保留**：同步续跑返回中断时，把中断状态作为流式输出保留，供审批恢复桥接消费。

## 构造器

| Signature | Description |
| --- | --- |
| `HistoryAwareCoreAgentHandler(DeepAgent agent)` | 不注册外部服务。 |
| `HistoryAwareCoreAgentHandler(DeepAgent agent, ExternalSvcAdapterRegistrar registrar)` | 使用显式的外部服务注册器。 |
| `HistoryAwareCoreAgentHandler(DeepAgent agent, PooledCoreRunnerLifecycle lifecycle)` | 由池化生命周期托管进程级 Runner；本处理方只释放自己的 agent 与工具。 |
| `HistoryAwareCoreAgentHandler(DeepAgent agent, PooledCoreRunnerLifecycle lifecycle, Supplier<List<Map<String, Object>>> extensionConfig)` | The same for an agent whose rails can read the extension templates of its instance. The source is asked before every turn. |

## 方法

| Signature | Description |
| --- | --- |
| `QueryResponse query(ServeRequest request)` | 先恢复历史，再同步处理请求。 |
| `void streamQuery(ServeRequest request, QueryStreamObserver observer)` | 先恢复历史，再流式处理请求。 |
| `void stop()` | 幂等关闭：释放 agent 并调用父类关闭逻辑。 |

## 历史恢复的触发条件

同时满足以下条件才会写入历史：

1. 请求带非空 `conversationId`。
2. 请求的 `messages` 至少有两条。
3. 请求的 `metadata` 不含 `runtime.remoteToolResults`。
4. Core 中该会话的上下文为空。

若 Core 尚无该会话的上下文，会先创建再写入。`messages` 的最后一条视为当前轮，不写入。

## 注意

构造时会校验 `agent.reactAgent()` 是否为 Core `ReActAgent`；历史恢复阶段若不是，抛 `IllegalStateException`。
