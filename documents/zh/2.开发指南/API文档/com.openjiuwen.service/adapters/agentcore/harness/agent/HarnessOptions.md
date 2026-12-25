# com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions

## class HarnessOptions

```java
public final class HarnessOptions
```

`HarnessAgentFactory` 的装配选项。实例不可变：构造时复制所有列表。

## 方法

| Signature | Description |
| --- | --- |
| `static HarnessOptions defaults()` | 返回默认选项：任务循环开启，无额外 rail、MCP 服务器与技能目录。 |
| `static Builder builder()` | 创建以默认值起始的构建器。 |
| `List<Object> additionalRails()` | 追加到内置 rail 之后的 rail。 |
| `List<McpServerConfig> mcps()` | 要注册的 MCP 服务器配置。 |
| `List<String> skillDirectories()` | 技能搜索目录。 |
| `List<String> disabledSkills()` | Names of the skills hidden from the model. |
| `McpLease mcpLease()` | Connections of the MCP servers this agent may use; `McpLease.none()` by default. |
| `boolean isTaskLoopEnabled()` | invoke 与 stream 是否使用任务循环编排。 |
| `int maxIterations()` | 推理迭代上限。 |
| `Duration timeout()` | 模型请求超时。 |

## Builder

| Signature | Description |
| --- | --- |
| `Builder addRail(Object rail)` | 追加一个 rail。 |
| `Builder addMcp(McpServerConfig mcp)` | 追加一个 MCP 服务器。 |
| `Builder addSkillDirectory(String directory)` | 追加一个技能目录。 |
| `Builder disableSkills(Collection<String> names)` | Hides skills by name. |
| `Builder mcpLease(McpLease lease)` | Lets this agent alone use the servers of the lease. The caller owns the lease and closes it. Prefer it to `addMcp`, whose servers every harness agent of the process can see. |
| `Builder taskLoop(boolean enabled)` | 设置任务循环开关。 |
| `Builder maxIterations(int iterations)` | 设置迭代上限；必须为正，否则抛 `IllegalArgumentException`。 |
| `Builder timeout(Duration value)` | 设置超时；必须非空且为正，否则抛 `IllegalArgumentException`。 |
| `HarnessOptions build()` | 构建不可变选项。 |

## 默认值

| 选项 | 默认值 |
| --- | --- |
| `taskLoop` | `true` |
| `maxIterations` | `25` |
| `timeout` | `600` 秒 |
