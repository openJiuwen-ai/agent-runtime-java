# adapters.agentcore.harness.agent

把提示词、工具、rail 与模型客户端装配成一个可运行的 Core `DeepAgent`，并提供接入 Agent Service 的处理方。

## 类

| Class | Description |
| --- | --- |
| [`HarnessAgentFactory`](agent/HarnessAgentFactory.md) | 装配入口。输入模型连接、工作区与选项，输出已装配的 `DeepAgent`。 |
| [`HarnessOptions`](agent/HarnessOptions.md) | 装配选项：额外 rail、MCP 服务器、技能目录、任务循环开关、迭代上限、超时。 |
| [`HistoryAwareCoreAgentHandler`](agent/HistoryAwareCoreAgentHandler.md) | 处理方：在首次处理某会话的请求时恢复历史消息，并保留同步续跑产生的中断。 |
| `HarnessOpenAiCompatibleModelClient` | 模型客户端：线上请求移除 `temperature` 与 `top_p`，对 `MiniMax-M` 系列启用 `reasoning_split`。provider 名 `HarnessOpenAI`。 |
| `ScopedAgentTool` | 工具包装：给 Core 资源 id 加实例作用域前缀，模型可见名不变。 |
| `PooledCoreRunnerLifecycle` | 池化场景下进程级 Core Runner 的生命周期所有者。 |

## 使用方式

```java
HarnessOptions options = HarnessOptions.builder().maxIterations(30).build();
try (DeepAgent agent = HarnessAgentFactory.build(modelDefinition, workspaceRoot, options)) {
    AgentHandler handler = new HistoryAwareCoreAgentHandler(agent);
    // 把 handler 注册到 Agent Service
}
```

`modelDefinition` 使用 `agent-service-adapters-common` 的 `LlmModelCatalog.ModelDefinition`，由 server 侧从配置解析并解密后传入。

## 默认值

| 选项 | 默认值 | 来源 |
| --- | --- | --- |
| `maxIterations` | 25 | 产品运行时的回退值 |
| `timeout` | 600 秒 | 产品运行时的回退值 |
| `taskLoop` | 开启 | — |

## 注意事项

- 默认装配不创建命令运行时，因此**不含 `bash` 工具**（一方工具 17 个）。需要命令工具时由调用方先创建 `ManagedCommandRuntime` 并通过工具上下文传入。
- 每次构建都分配独立的 Core 资源作用域（`harness.instance.<uuid>.`），多个 agent 实例共存时工具不会在进程级资源管理器里冲突。
- `SkillUseRail` 始终装配且技能发现始终开启，因此工具表中总会出现 Core 提供的 `skill_tool`。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/`
