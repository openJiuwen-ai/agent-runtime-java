# com.openjiuwen.service.server.bootstrap

AgentServer 实例的 Spring Boot 入口、配置属性与装配。

## 类

| Class | Description |
| --- | --- |
| `AgentServerApplication` | 入口。扫描 `com.openjiuwen.service.server`，端口 8766。 |
| `AgentServerProperties` | 配置属性，前缀 `openjiuwen.agent-server`。 |
| `AgentServerConfiguration` | 装配：会话存储、命令运行时、处理方、协议层入口。 |

## AgentServerProperties

| Property | Default | Description |
| --- | --- | --- |
| `paths.data-dir` | 见下 | 数据目录。 |
| `paths.sessions-dir` | `<data-dir>/agent/sessions-java` | 会话根目录。 |
| `paths.config-file` | `<data-dir>/config/config.yaml` | 模型配置文件。 |

数据目录按以下顺序解析，与 gateway 一致：

1. `paths.data-dir`
2. 环境变量 `AGENT_GATEWAY_DATA_DIR`
3. 环境变量 `JIUWENSWARM_DATA_DIR`（旧名）
4. `~/.jiuwenswarm`

| 方法 | 返回 |
| --- | --- |
| `resolveDataDirectory()` | 数据目录 |
| `resolveSessionsDirectory()` | 会话根目录 |
| `resolveConfigFile()` | 模型配置文件路径 |

## AgentServerConfiguration

| Bean | 说明 |
| --- | --- |
| `sessionStore` | `FileSessionStore`。创建后立即调用 `resetProcessing()`，清掉上一进程遗留的标志；无法清理的会话 id 记 WARN。 |
| `modelConfigReader` | `YamlModelConfigReader`，读取 `paths.config-file`，并以它同级的 `.env` 作为环境变量的第二来源。 |
| `managedCommandRuntime` | `ManagedCommandRuntime`，供 `bash` 工具使用；工作区为 `<data-dir>/workspace`。进程退出时关闭。 |
| `routingAgentHandler` | `RoutingAgentHandler`，进程级处理方。每个请求构建的 Agent 共享命令运行时，技能目录见 [Skills and MCP servers](../../../开发与扩展/skills-and-mcp.md)。 |
| `skillStores`, `skillRequestHandler` | Skill store of each request and the `skills.*` methods. |
| `mcpConnections`, `mcpRequestHandler` | Owner of all MCP connections of the process and the `mcp.*` methods. It closes after the turns and before the Runner. |
| `lifecycleInterruptHandler` | `LifecycleInterruptHandler`，让 SDK 的生命周期关闭与 A2A pause/terminate 能中断正在运行的 Agent。 |
| `permissionLayers` | `PermissionLayers`，个人版的三层权限策略：内置策略加 `config.yaml` 的 `permissions` 段、同目录的用户层、各会话目录下的会话层。企业版没有这些层，它的策略来自 gateway 的权限模板。 |
| `permissionRequestHandler` | `PermissionRequestHandler`，十三个权限配置 RPC 的处理器；企业版下 `permissions.policy.set` 答 `FORBIDDEN`。 |
| `routingAgentHandler` 的装配 | 个人版给每个 agent 设置按会话取策略的提供方和记住决定的回调；企业版按请求绑定的权限模板设置策略，并以会话是否选择“完全访问”决定权限引擎开关。 |
| `agentServerHandler` | `AgentServerHandler`，注册到协议层。它的存在即开启协议层。 |

每个 bean 都带 `@ConditionalOnMissingBean`，嵌入方可以提供自己的实现替换。

类上 `@Import(HarnessLifecycleConfiguration.class)`，由适配层提供进程级 Core Runner 的生命周期 bean。

## Agent Service SDK 的 REST 开关

实例依赖 `agent-service-app` 并复用其编排器、生命周期与 A2A 协议，但通过属性 `openjiuwen.service.rest.enabled` 关闭它的 REST 入口。该开关的默认值是 `true`，只有显式设为 `false` 的应用才受影响；需要时可用命令行参数或环境变量 `OPENJIUWEN_SERVICE_REST_ENABLED=true` 重新打开。

## 源码路径

`service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/`
