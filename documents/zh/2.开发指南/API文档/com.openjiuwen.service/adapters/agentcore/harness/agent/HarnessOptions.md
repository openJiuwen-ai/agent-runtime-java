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
| `ManagedCommandRuntime commandRuntime()` | 执行 shell 命令的运行时；为 `null` 时不注册命令工具。 |
| `Function<Path, ManagedCommandRuntime> commandRuntimeFactory()` | 按工作区创建命令运行时的工厂；与 `commandRuntime()` 互斥。 |
| `boolean isPermissionPolicyEnabled()` | 内置 agent 的权限引擎是否开启，默认 `true`。关闭后所有工具调用不再询问。 |
| `Map<String, Object> permissionPolicyBody()` | 替换内置策略的外部策略体；为 `null` 时用内置策略。 |
| `Function<String, Map<String, Object>> permissionPolicyFactory()` | 按会话号给出有效策略的提供方；非 `null` 时优先于上面两个来源，rail 在**每次工具调用**时调用它。 |
| `String agentGuardMode()` | AgentGuard rail 的运行模式：`off`、`observe` 或 `enforce`。默认取环境变量 `AGENT_GUARD_MODE`，未设置或无法识别时为 `enforce`。 |
| `Consumer<RememberedPermission> permissionDecisionSink()` | 接收用户要求记住的审批决定的回调；为 `null` 表示不接收。 |
| `Supplier<List<Map<String, Object>>> extensionConfig()` | Source of the extension templates of the instance, asked before every turn. |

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
| `Builder commandRuntime(ManagedCommandRuntime runtime)` | 设置固定的命令运行时；运行时归调用方所有，工厂从不关闭它。 |
| `Builder commandRuntimeFactory(Function<Path, ManagedCommandRuntime> factory)` | 设置按工作区创建运行时的工厂；不能与 `commandRuntime` 同时设置。 |
| `Builder permissionPolicy(boolean enabled)` | 设置权限引擎开关。 |
| `Builder externalPermissionPolicy(Map<String, Object> body)` | 设置替换内置策略的外部策略体，形如内置的 `harness-permissions.yaml`；`enabled` 键不是 `true` 时引擎关闭。 |
| `Builder permissionPolicyFactory(Function<String, Map<String, Object>> factory)` | 设置按会话取策略的提供方；设置后内置策略与 `externalPermissionPolicy` 均不再生效。 |
| `Builder agentGuardMode(String mode)` | 设置 AgentGuard 模式；未知值在构建选项时即抛 `IllegalArgumentException`，而不是被 rail 当作 `enforce`。 |
| `Builder permissionDecisionSink(Consumer<RememberedPermission> sink)` | 设置接收被记住决定的回调。 |
| `Builder extensionConfig(Supplier<List<Map<String, Object>>> source)` | Sets the source of the extension templates. The rails find the enabled ones with `ExtensionConfig.of(ctx.getValues())`. |
| `Builder addMcpServers(String ownerScope, List<Map<String, Object>> entries)` | 把配置源给出的 `mcp.servers[]` 条目（如企业版绑定的 MCP 模板）注册进来；不可用的条目跳过并告警。 |
| `HarnessOptions build()` | 构建不可变选项。 |

## 默认值

| 选项 | 默认值 |
| --- | --- |
| `taskLoop` | `true` |
| `maxIterations` | `25` |
| `timeout` | `600` 秒 |
| `permissionPolicy` | `true` |
| `agentGuardMode` | 环境变量 `AGENT_GUARD_MODE`，缺省 `enforce` |
| `permissionPolicyFactory`、`permissionDecisionSink` | `null` |
| `extensionConfig` | No templates |

## RememberedPermission

```java
public record RememberedPermission(String sessionId, String action, String toolName)
```

用户要求记住的一次审批决定：`action` 为 `session_allow`（本会话内记住）或 `always_allow`（所有会话记住）；`sessionId` 是给出审批的会话，请求不带会话号时可为 `null` 或空。

## 三种策略来源的优先级

装配时按下面的顺序选择，只取第一个命中的：

1. `permissionPolicyFactory` 非空：rail 每次工具调用时向它要当前会话的策略。
2. `permissionPolicyBody` 非空：用它替换内置策略；若同时 `permissionPolicy(false)`，则把该策略体的 `enabled` 置为 `false`。
3. 其余情况：用内置策略；`permissionPolicy(false)` 时同样以 `enabled: false` 应用。

