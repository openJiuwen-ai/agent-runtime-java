# adapters.agentcore.harness

`com.openjiuwen.service.adapters.agentcore.harness` 承载 AgentServer 运行 Agent 所需的产品行为：提示词、一方工具、权限与流式 rail，以及把这些装配成 Core `DeepAgent` 的入口。它是本模块中唯一实现 `agent-service-e2a` 两个接缝接口的位置。

## 子包

| Package | Description |
| --- | --- |
| [`event`](harness/event.README.md) | 把 Core 流式 chunk 映射为协议层 `QueryChunk`，估算 token，过滤敏感信息。 |
| [`prompts`](harness/prompts.README.md) | 产品系统提示词与运行时提示 rail。 |
| [`tools`](harness/tools.README.md) | 七组一方工具、工具注册表与沙箱命令运行时。 |
| [`rails`](harness/rails.README.md) | 流式事件、权限、多模态图片三个 rail，以及审批恢复桥接。 |
| `skill` | Reads, validates, unpacks and packs skill packages. |
| `mcp` | Process-wide MCP connections, lent to one agent for one turn. |
| `file` | Signed download tokens for the files the agent sends. |
| [`agent`](harness/agent.README.md) | 装配入口 `HarnessAgentFactory`、带历史恢复的处理方、池化 Runner 生命周期。 |
| [`enterprise`](harness/enterprise.README.md) | 版本开关、企业能力装配、租户工作区与 gateway 数据访问接口。 |

## 装配链路

```text
server 模块
  -> HarnessAgentFactory.build(ModelDefinition, workspaceRoot, HarnessOptions)
      -> HarnessToolRegistry.defaults().build(HarnessToolContext)      一方工具
      -> DeepAgentConfig  rails = [RuntimePrompt, ResponsePrompt, StreamEvent,
                                  SysOperation, SkillUse, Security, Permission, SystemPromptRefresh]
      -> HarnessFactory.createDeepAgent(card, config, workspace)       Core
      -> DeepAgent.registerHarnessTool(tool)                           回填 AbilityManager
  -> HistoryAwareCoreAgentHandler(agent)                               处理方
  -> 协议层通过 ChunkEventMapper / TokenEstimator 接缝取用 event 包的实现
```

## 依赖规则

- 可以依赖：`agent-core-java`、`agent-service-spec`、`agent-service-adapters-common`、本模块的 `agentfw` 与 `external` 包。
- 不得依赖：`agent-service-app`、`agent-service-e2a` 的实现类（只实现其 `bridge` 接口）、`agent-service-server`。
- 命名纪律：类名、包名、provider id、tool id 不含 swarm；提示词正文与与 Python 侧共享的状态键保留原名。

## 内置权限策略

`src/main/resources/harness/harness-permissions.yaml` 是一期只读的内置策略，`HarnessPermissionRail` 从 classpath 加载。内容为产品默认权限规则的最小集：tools 段只含一期工具，另含 21 条 bash shell 规则与文件访问守卫规则。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/`
