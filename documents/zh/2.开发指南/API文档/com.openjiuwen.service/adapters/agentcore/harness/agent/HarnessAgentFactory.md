# com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessAgentFactory

## class HarnessAgentFactory

```java
public final class HarnessAgentFactory
```

装配入口。输入模型连接、工作区目录与装配选项，产出一个已完成装配的 Core `DeepAgent`。工具类，不可实例化。

## 方法

| Signature | Description |
| --- | --- |
| `static DeepAgent build(ModelDefinition model, Path workspaceRoot)` | 用默认选项装配。 |
| `static DeepAgent build(ModelDefinition model, Path workspaceRoot, HarnessOptions options)` | 用显式选项装配；工具集为一方工具全集。 |
| `static DeepAgent build(ModelDefinition model, Path workspaceRoot, HarnessOptions options, List<Object> tools)` | 用显式工具列表装配，供嵌入方与测试使用。 |
| `static void ensureModelProviderRegistered()` | 向 Agent Core 注册 harness 的模型客户端 provider；可重复调用。 |
| `static AgentHandler buildHandler(ModelDefinition model, Path workspaceRoot, HarnessOptions options, PooledCoreRunnerLifecycle lifecycle)` | 装配并包成池所有的 `AgentHandler`，恢复持久化的历史；供不能接触 agent-core 类型的嵌入方（如 AgentServer 实例）使用。 |

## 参数

| 参数 | 说明 |
| --- | --- |
| `model` | 模型连接，取 `agent-service-adapters-common` 的 `LlmModelCatalog.ModelDefinition`。不得为空。 |
| `workspaceRoot` | Agent 的工作区目录。会转换为绝对路径并规范化。不得为空。 |
| `options` | 装配选项，见 [HarnessOptions](HarnessOptions.md)。 |
| `tools` | 显式工具列表；每个 `Tool` 实例都会被包装成带实例作用域的 `ScopedAgentTool`。 |

## 装配内容

每次构建都会：

1. 按产品顺序装配内置 rail：`RuntimePromptRail`、`ResponsePromptRail`、`HarnessStreamEventRail`、`SysOperationRail`、`SkillUseRail`、`SecurityRail`、`AgentGuardRail`（`agentGuardMode` 为 `off` 时不加），再是 `HarnessPermissionRail`，最后追加选项里的额外 rail（与已有 rail 同类型的跳过）。每个 agent 有自己的 `AgentGuardRail` 实例，因为该 rail 按会话保存已见过的脚本和密钥；`web_free_search` 被加入它的出站工具表，使带密钥的搜索也会被检查。
2. 把一方工具包装为带 `harness.instance.<uuid>.` 前缀的 Core 资源 id，模型可见名不变。
3. 调用 Core `HarnessFactory.createDeepAgent` 创建 `DeepAgent`。
4. 通过 `DeepAgent.registerHarnessTool` 把工具回填到 AbilityManager，保证模型发出的工具调用能被分发。

## 注意

- 返回的 `DeepAgent` 持有资源，调用方应负责关闭（`DeepAgent` 实现了 `AutoCloseable`）。
- 构建时不发起模型请求；模型客户端只在首次推理时建立连接。
- 默认装配不含 `bash` 工具，原因见 [agent 包说明](../agent.README.md)。
