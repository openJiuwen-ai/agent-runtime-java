# adapters.agentcore.harness.rails

挂在 Core `DeepAgent` 上的 rail：把产品行为插入模型请求与响应的处理链。

## 类

| Class | Description |
| --- | --- |
| `HarnessStreamEventRail` | 核心事件 rail：把 Core 的模型事件、工具调用、审批中断等转成流式事件，并维护会话状态。 |
| `HarnessPermissionRail` | 权限 rail：按内置策略判定工具调用，违规直接拒绝，需确认的命令中断等待审批。 |
| `MultimodalImageRail` | 多模态图片 rail：处理消息中的图片内容块。 |
| `ResumedToolEvents` | 审批恢复时的请求级事件桥接。 |
| `ToolProgressContext` | 工具执行进度的上下文与回调接口。 |

## 权限策略

`HarnessPermissionRail` 从 classpath 资源 `harness/harness-permissions.yaml` 加载内置策略。策略由三部分组成：

- `tools`：每个工具的默认判定（allow / ask / deny）。一期只含 harness 自己的工具。
- bash shell 规则：按命令模式匹配，低风险放行，高风险需审批，敏感文件读取需审批。
- `file_guard`：文件访问守卫规则。

一期策略只读。运行时修改与持久化不在本期范围。

## 与 Core rail 的关系

`SecurityRail`、`SkillUseRail`、`SysOperationRail` 由 `agent-core-java` 提供，本包不重复实现，只在装配时加入（见 `agent` 包）。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/`
