# com.openjiuwen.service.server

`com.openjiuwen.service.server` 是 AgentServer 实例：把 E2A 协议层（`agent-service-e2a`）与 Agent 适配层（`agentcore.harness`）装到一起，对外提供 gateway 的 WebSocket / HTTP-SSE 接入，对内用文件保存会话与历史、从 gateway 的 `config.yaml` 读取模型配置。

## 子包

| Package | Description |
| --- | --- |
| [`session`](server/session.README.md) | 会话与历史的文件存储。 |
| [`agent`](server/agent.README.md) | 会话、对话、权限与模型选择 RPC 的业务规则、模型配置读取、与 Agent Service SDK 的接缝。 |
| `skill` | Skill store and the `skills.*` methods. See [Skills and MCP servers](../../开发与扩展/skills-and-mcp.md). |
| `mcp` | MCP definitions, credentials and the `mcp.*` methods. |
| `extension` | Directories of a request, and the skills and MCP servers of one turn. |
| [`bootstrap`](server/bootstrap.README.md) | Spring Boot 入口、配置属性与装配。 |

## 请求路径

```text
gateway ──WebSocket / HTTP SSE──► agent-service-e2a 的分发器
                                      │
                                      ▼
                              AgentServerHandler        会话、对话、权限与模型选择 RPC 的业务规则
                                      │ chat.send
                                      ▼
                              ServeOrchestrator          agent-service-app 的编排器
                                      │ prepareTask / completeTask
                                      ▼
                              RoutingAgentHandler        每个请求构建并释放一个 Agent
                                      │
                                      ▼
                              harness.HistoryAwareCoreAgentHandler ──► Core Runner
```

实例依赖 `agent-service-app` 并复用其编排器、生命周期与 A2A 协议，但通过 REST 开关关闭它的 REST 入口，避免与 E2A 入口争用端口。

## 配置

前缀 `openjiuwen.agent-server`。

| Property | Default | Description |
| --- | --- | --- |
| `paths.data-dir` | 见下 | 数据目录。会话与模型配置的默认位置都以它为根。 |
| `paths.sessions-dir` | `<data-dir>/agent/sessions-java` | 会话根目录。 |
| `paths.config-file` | `<data-dir>/config/config.yaml` | 模型配置文件，与 gateway 共用。 |

数据目录下还有由实例自己使用的子目录 `workspace/`（Agent 的工作区）；技能与 MCP 的目录见 [Skills and MCP servers](../../开发与扩展/skills-and-mcp.md)。 |

数据目录的解析顺序与 gateway 一致：`paths.data-dir` → 环境变量 `AGENT_GATEWAY_DATA_DIR` → 旧名 `JIUWENSWARM_DATA_DIR` → `~/.jiuwenswarm`。空白的环境变量视为未设置。
实例自带的 `application.yml` 另外设置：

| Property | Value | Description |
| --- | --- | --- |
| `server.port` | `8766` | E2A 的 WebSocket 与 HTTP 入口端口。8766 是 gateway 为 AgentServer HTTP 入口设定的默认端口，也是企业版部署模板中主容器 `sse` 端口的取值。 |
| `openjiuwen.service.rest.enabled` | `false` | 关闭 Agent Service SDK 的 REST 入口。 |
| `openjiuwen.service.llm.model-selection-enabled` | `false` | 模型配置不走 SDK 的 `LlmModelCatalog`，改读 gateway 的 `config.yaml`。 |

## 依赖规则

- 实例源码不引用 `agent-core-java` 的任何包。
- 对适配层只引用 `agentcore.harness.*` 入口包。
- 以上两条由 `DependencyRuleTest` 以源码扫描方式约束。

## 源码路径

`service/agent-service-server/src/main/java/com/openjiuwen/service/server/`
