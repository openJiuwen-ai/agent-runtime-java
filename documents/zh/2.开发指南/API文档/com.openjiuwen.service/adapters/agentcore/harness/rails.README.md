# adapters.agentcore.harness.rails

挂在 Core `DeepAgent` 上的 rail：把产品行为插入模型请求与响应的处理链。

## 类

| Class | Description |
| --- | --- |
| `HarnessStreamEventRail` | 核心事件 rail：把 Core 的模型事件、工具调用、审批中断等转成流式事件，并维护会话状态。 |
| `HarnessPermissionRail` | 权限 rail：按策略判定工具调用，违规直接拒绝，需确认的调用中断等待审批；审批答案为四个动作之一，用户选择“记住”的决定经回调报给宿主。 |
| `HarnessAgentGuardMode`（`agent` 包） | AgentGuard rail 的运行模式 `off` / `observe` / `enforce`，见 [agent 包说明](agent.README.md)。 |
| `MultimodalImageRail` | 多模态图片 rail：处理消息中的图片内容块。 |
| `ResumedToolEvents` | 审批恢复时的请求级事件桥接。 |
| `ToolProgressContext` | 工具执行进度的上下文与回调接口。 |
| `ExtensionConfig` | Puts the enabled extension templates of an enterprise instance into the `run_context` of a turn (`extra.extension_config`) and reads them there. |
| `ExtensionConfigDebugRail` | Logs the names of the extension templates that reached a turn, never their configuration. Enterprise edition only, off unless `AGENT_EXTENSION_CONFIG_DEBUG_RAIL` is `1`, `true`, `yes` or `on`. |

## 权限策略

`HarnessPermissionRail` 有三个构造入口，对应策略的三个来源：

| 来源 | 构造 | 适用场景 |
| --- | --- | --- |
| 内置策略 | `HarnessPermissionRail(Path workspaceRoot)` | 不需要外部策略的嵌入方 |
| 策略快照 | `HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot)` | 企业版由 gateway 模板下发的策略 |
| 按会话取策略的提供方 | `HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot[, Consumer<RememberedPermission> sink])` | AgentServer 个人版：每次工具调用时由三层策略合成 |

内置策略从 classpath 资源 `harness/harness-permissions.yaml` 加载，由三部分组成：

- `tools`：每个工具的默认判定（allow / ask / deny）。只含 harness 自己的工具。
- bash shell 规则：按命令模式匹配，低风险放行，高风险需审批，敏感文件读取需审批。
- `file_guard`：文件访问守卫规则。

### 判定

| 策略 | 结果 |
| --- | --- |
| `enabled` 不是 `true` | 所有工具调用不再询问；被禁止的 shell 命令仍被拒绝 |
| 工具为 `deny`，或 shell 规则命中禁止模式 | 直接拒绝，不询问 |
| 工具为 `ask`，或 shell 规则需要审批 | 中断当前轮次，发出审批请求 |
| 工具为 `allow`，或没有规则命中 | 调用执行 |

rail 拦截 `bash`、`run_external_script`（防御性拦截，从不注册）以及策略点名的每一个工具。**拦截集合在 rail 创建时固定**：提供方在创建时以空会话号被调用一次，之后策略里新出现的工具不会被补拦，所以提供方返回的策略应包含任一层可能限制的全部工具。

### 审批的四个动作

审批请求发出后，模型循环中断，等待网关送回答案。答案经 `HarnessPermissionRail.resolveAction` 归一化为四个动作之一（大小写、空格、下划线与连字符不敏感，旧值 `approve` 等价于 `allow_once`）：

| 动作 | 含义 | 是否记住 |
| --- | --- | --- |
| `allow_once` | 本次放行 | 否 |
| `session_allow` | 本会话内该工具不再询问 | 是 |
| `always_allow` | 所有会话中该工具不再询问 | 是 |
| `reject` | 拒绝本次调用 | 否 |

审批请求携带工具参数的摘要（`permission_arguments_sha256`），与 Python 参照实现的算法逐位一致，用户审批的就是模型实际发出的参数。

### 记住的决定写到哪

**rail 自己不写任何文件。** 用户选择 `session_allow` 或 `always_allow` 时，rail 在放行恢复调用的那一刻，把决定报给 `HarnessOptions.Builder.permissionDecisionSink` 设置的回调，带上会话号与工具名。持有权限文件的宿主（AgentServer 实例）实现这个回调并落盘；回调抛出的异常只记日志、不影响已经放行的调用。三层策略的合成与文件布局见 `service/agent-service-server` 的 `agent` 包说明。

## 与 Core rail 的关系

`SecurityRail`、`SkillUseRail`、`SysOperationRail`、`AgentGuardRail` 由 `agent-core-java` 提供，本包不重复实现，只在装配时加入（见 `agent` 包）。内置 rail 的装配顺序固定：`RuntimePromptRail`、`ResponsePromptRail`、`HarnessStreamEventRail`、`SysOperationRail`、`SkillUseRail`、`SecurityRail`、`AgentGuardRail`（模式为 `off` 时不加）、`HarnessPermissionRail`，再追加选项里的额外 rail。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/`
