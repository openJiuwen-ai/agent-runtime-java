# adapters.agentcore.harness.tools

Agent 可直接调用的一方工具，以及工具注册表和沙箱命令运行时。提供七组工具。

## 工具组

| Provider id | 工具 | 说明 |
| --- | --- | --- |
| `harness.workspace` | `echo`、`list_files`、`read_file`、`write_file`、`edit_file` | 工作区内受限的 UTF-8 文件操作，拒绝越界路径与符号链接。 |
| `harness.send_file` | `send_file_to_user` | 把工作区内的文件发送给用户。 |
| `harness.skill_package` | `package_skill` | Validates a drafted skill and packages it as `<name>.skill` in the workspace. It does not install the skill. |
| `harness.command` | `bash`、`process_status`、`process_stop` | 在 bubblewrap 沙箱内执行命令，并管理后台进程；仅在上下文提供 `ManagedCommandRuntime` 时注册。 |
| `harness.web` | `web_fetch_webpage`、`web_free_search` | 抓取公开网页与免费搜索，带 SSRF 守卫。`web_free_search` 仅在环境变量 `FREE_SEARCH_DDG_ENABLED` 未设为 `false` 时注册。 |
| `harness.todo` | `todo_create`、`todo_list`、`todo_get`、`todo_modify` | 按会话隔离的任务列表。 |
| `harness.memory` | `memory_search`、`memory_get`、`write_memory`、`edit_memory`、`read_memory` | 按会话隔离的持久记忆，heredoc 两段写入。 |

## 支撑类

| Class | Description |
| --- | --- |
| `HarnessToolRegistry` | 工具注册表；`defaults()` 按固定顺序注册七组 provider，`build(context)` 产出工具实例。 |
| `HarnessToolContext` | 构建工具所需的上下文：工作区根、进程环境、命令运行时。 |
| `HarnessToolProvider` | 工具 provider 的 SPI。 |
| `ManagedCommandRuntime` | 沙箱进程的所有者：校验命令、拼装 bwrap 参数、管理输入输出与超时。 |
| `CommandRiskClassifier` | 命令风险分级（提权、脚本执行、依赖安装等）。 |
| `WorkspaceFiles` | 工作区文件操作的底层实现。 |
| `SendFileToolkit` | 发送文件的底层实现。 |
| `FreeSearchFallback` | 免费搜索的后备引擎链（DuckDuckGo → Jina → Bing）。 |
| `ToolSupport` | provider 共用的参数校验与错误结构。 |
| `ToolResourcePolicy` | 工具的资源策略。 |
| `HarnessJson` | harness 内共用的 Jackson `ObjectMapper` 与序列化辅助。 |

## 平台限制

`ManagedCommandRuntime` 强依赖 Linux 的 `/usr/bin/bwrap`。在非 Linux 平台上，命令工具不可用；注册表会在没有命令运行时时跳过 `harness.command`。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/tools/`
