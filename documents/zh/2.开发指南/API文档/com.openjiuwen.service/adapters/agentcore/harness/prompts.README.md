# adapters.agentcore.harness.prompts

产品运行时的系统提示词与注入运行时信息的提示 rail。

## 类

| Class | Description |
| --- | --- |
| `HarnessPromptTemplates` | 产品系统提示词模板；`identityAndTaskExecution()` 返回装配 `DeepAgent` 所用的系统提示词。 |
| `RuntimePromptRail` | 在模型请求前注入运行时上下文（时间、环境等）的 rail。 |
| `ResponsePromptRail` | 注入响应规则分节的 rail。 |
| `RuntimePromptContext` | 运行时上下文的取值接口。 |
| `RuntimePromptContextRegistry` | `RuntimePromptContext` 的注册表。 |
| `PromptMessageSupport` | 提示消息拼装的辅助函数。 |

## 说明

提示词正文以及 `jiuwenswarm.runtime`、`jiuwenswarm.response` 这类分节名属于模型请求内容，保留原名，不做去产品化改名。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/prompts/`
