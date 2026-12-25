# com.openjiuwen.service.server.agent

实现 E2A 协议层的业务规则：会话、对话、历史、权限与模型选择由 `AgentServerHandler` 自己处理，配置、项目与权限配置三组 RPC 分别委托给专用处理器；读取模型配置，并把请求接到 Agent Service SDK。协议层的分发清单有 39 个一期方法；分发器另路由 15 个不在一期清单内的方法：`chat.user_answer`、`chat.resume`、`session.selection.set`、`skills.list`、`mcp.list`，以及 10 个企业版工作区与智能体模板方法。`AgentServerHandler` 覆写协议层接口的全部 53 个方法（`history.get` 与 `chat.send` 是流式方法，单独处理）。

## 类

| Class | Description |
| --- | --- |
| `AgentServerHandler` | 实现 `E2ARequestHandler`：会话的创建、列表、查询、重命名、删除，历史读取，中断，对话。 |
| `ChatExecution` | 一轮对话的执行：发送帧、落盘、维护 `processing` 标志。 |
| `PendingInteraction` | 一次挂起的审批。 |
| `RoutingAgentHandler` | 实现 `AgentHandler`，作为进程级处理方接入 SDK 编排器；每个请求构建并释放一个 Agent。 |
| `LifecycleInterruptHandler` | 实现 `AgentInterruptHandler`，把 SDK 的生命周期中断（服务关闭、A2A pause/terminate）转给 `RoutingAgentHandler`。 |
| `YamlModelConfigReader` | 读取 gateway 的 `config.yaml`，解析模型档案。 |
| `DotEnv` | 读取 gateway 的 `.env`，个人版的 API key 存放处。 |
| `ModelProfile` | 一个模型档案：名称、别名、地址、密钥、是否默认。 |
| `ModelConfigException` | 配置文件缺失或格式错误时抛出。 |
| `ConfigRequestHandler` | 七个设置页配置 RPC（`config.get`、`locale.get_conf`、`models.list`、`models.get`、`models.upsert`、`config.validate_model`、`models.replace_all`），读写 gateway 的 `config.yaml`。 |
| `ConfigFileWriter`、`ConfigFileEditor`、`ConfigFileLock`、`YamlScalars` | 配置文件的写入支撑：只替换目标条目、保留其余每一行；`config.lock` 是与 gateway 共用的文件锁。 |
| `ProjectRequestHandler` | 九个工作区项目 RPC（`project.*`），含两个不落盘的默认项目。 |
| `PermissionLayers` | 三层权限策略的读取、合成与持久化：全局层（内置策略 + `config.yaml` 的 `permissions` 段）、用户层 `user_permissions.yaml`、会话层 `session_permissions.yaml`。文件变更后下一次判定即生效。 |
| `PermissionCompose` | 三层合成为有效策略的规则，与 Python 参照实现的 `compose_host_effective_permissions` 逐条对应。 |
| `PermissionRequestHandler` | 十三个权限配置 RPC（`permissions.*`），读写 `config.yaml` 的 `permissions` 段与用户层文件。 |
| `PermissionSectionWriter` | 把 `permissions` 段作为文本块整体替换，文件其余部分逐字节不变。 |
| `ConfigWriteException` | 配置文件无法安全改写时抛出。 |
| `TenantKey` | 企业版的租户键：由 group、bot、user 三元组导出，决定会话目录的根。 |
| `CommandRuntimeRegistry`、`CommandScopedAgentHandler`、`PooledAgentHandler` | 命令运行时的进程级登记与按会话回收；池化 agent 的借用包装。 |

## AgentServerHandler

| 方法 | 对应 RPC | 规则 |
| --- | --- | --- |
| `createSession` | `session.create` | 需要模式与 `create_token`；同一令牌幂等；记录请求用户。企业租户优先从绑定模板解析 `model_name` 并保存真实模型名，模板未命中再回退 `config.yaml`；未配置时拒绝。 |
| `listSessions` | `session.list` | 分页，返回总数；只能看到自己的会话。 |
| `getSession` | `session.get_metadata` | 不存在时 `SESSION_NOT_FOUND`。 |
| `renameSession` | `session.rename` | 只能改自己的会话。 |
| `deleteSession` | `session.delete` | 只能删自己的会话。 |
| `history` | `history.get` | 支持页码和游标两种读取方式；每条记录一帧，最新在前；非法参数或游标返回对应错误。 |
| `interrupt` | `chat.interrupt` | 中断该会话的执行线程，并终止其前台命令；返回 `accepted`、`cancelled` 与中断结果。 |
| `getSessionPermission` | `session.permission.get` | 返回权限档位与修订号；未选择时返回 `default` 和 `revision=null`，不落盘。。会话不存在答 `NOT_FOUND`，WebUI 以此识别会话已删除 |
| `setSessionPermission` | `session.permission.set` | 按修订号更新权限档位；并发冲突、运行中修改和不支持的档位分别返回对应错误。 |
| `setSessionSelection` | `session.selection.set` | 校验并保存下一轮对话使用的单模型；运行中或等待审批时返回 `SESSION_BUSY`。 |
| `chat` | `chat.send`、`chat.user_answer`、`chat.resume` | 模型未配置时应答 `MODEL_NOT_CONFIGURED`，不启动执行；否则把请求交给 SDK 编排器；匹配的审批答复恢复挂起执行。 |
| `getConfig` 等七个 | `config.*`、`locale.get_conf`、`models.*` | 委托 `ConfigRequestHandler`；未装配时答 `METHOD_NOT_FOUND`。 |
| `listProjects` 等九个 | `project.*` | 委托 `ProjectRequestHandler`；未装配时答 `METHOD_NOT_FOUND`。 |
| `getPermissionTools` 等十三个 | `permissions.*` | 委托 `PermissionRequestHandler`；未装配时答 `METHOD_NOT_FOUND`。 |

### 中断意图

`chat.interrupt` 的 `intent` 为 `supplement` 时表示补充消息后切换任务，其他值或缺省值均按 `cancel` 处理。两种意图执行相同的中断流程，响应包含 `event_type=chat.interrupt_result`、`accepted=true`、`success=true`、`cancelled`、`session_id` 和规范化后的 `intent`；没有正在执行的任务也是正常结果，此时 `cancelled=false`。

### 权限与模型选择

- 权限 RPC 仅接受 `web` 频道，且 envelope 与 `params` 中的 `session_id` 必须同时存在并一致。`automatic` 档位返回 `MODE_NOT_IMPLEMENTED`；修订号不匹配返回 `PERMISSION_CONFLICT`。
- 模型选择请求使用 `model_selection={type:"model", id:"..."}`，`type` 缺省为 `model`；不支持模型组。企业租户按“绑定模板 → `config.yaml`”解析，个人版只读 `config.yaml`，未知名称返回 `MODEL_NOT_CONFIGURED`。
- 权限或模型在对话运行中、等待审批时都不可修改，避免同一轮执行使用两套配置。模型选择成功响应回显原始 `model_selection`，并附解析后的 `model`；新模型从下一轮对话开始生效。
- 自定义 `SessionStore` 需要覆写权限和模型更新方法，才能支持对应 RPC。

### 对话文本提取

`query`、`content` 是对话文本的优先来源；两者为空时，可读取 OpenAI 风格 `messages` 数组中最后一条 `role=user` 消息。字符串形式的 `content` 直接使用；块数组只提取 `type=text` 的 `text`，多个文本块用换行连接。已存储历史仍由 handler 加载，客户端传入的 `messages` 不替代持久化历史。

### 会话归属

会话的 owner 为空或请求的 user 为空时放行；两者都非空时必须相等。

### 帧序号

handler 写出的帧序号在真实链路中会被协议层分发器覆盖，由分发器统一从 0 编号。

## 会话权限 profile 与三层策略的关系

`session.permission.set` 改的是**会话自己的选择**，不是三层策略里的任何一层。两者的关系是：个人版的每个 agent 在装配时拿到一个按会话取策略的提供方，每次工具调用时由 `PermissionLayers.effective(sessionId)` 合成三层；会话选择了“完全访问”时，提供方在合成的结果上把 `enabled` 置为 `false`——这个选择属于会话，下层的任何条目都不能把它再抬起来。profile 在下一轮对话装配 agent 时生效，所以正在处理或等待审批的会话不允许改它。

## 审批

工具调用需要确认时，当前轮次中断，`PendingInteraction` 挂起这次审批并向网关描述四个选项（个人版四项，企业版不含“永久记住”）。网关送回的答案经适配层 `HarnessPermissionRail.resolveAction` 归一化为 `allow_once`、`session_allow`、`always_allow`、`reject` 之一。用户选择记住的决定由适配层的 rail 在放行那一刻报给宿主设置的回调，宿主把它写进对应的层：`session_allow` 写会话层，`always_allow` 写用户层。

## 三层策略

| 层 | 来源 | 谁写它 |
| --- | --- | --- |
| 全局 | 内置 `harness-permissions.yaml` + `config.yaml` 的 `permissions` 段按键覆盖 | 设置页的 `permissions.tools.update`、`tools.delete`、`rules.*`、`approval_overrides.delete`、`policy.set` |
| 用户 | `config.yaml` 同目录的 `user_permissions.yaml` | `permissions.tools.set`、`tools.update_user`，以及 `always_allow` 的决定 |
| 会话 | 会话目录下的 `session_permissions.yaml` | `session_allow` 的决定 |

合成规则：全局层或用户层的 `deny` 不能被下层解除；会话或用户的 `allow` 可以放宽一个 `ask`；**会话层不能收紧**——它的 `ask_tools`、`deny_tools` 和 `enabled` 在合成前被丢弃。规则与审批覆盖按层序拼接；文件守卫取三层的路径；网络守卫与 shell 守卫只由全局层和用户层合成。没有 `enabled: true` 的策略视为关闭。

每次写入都持有 `config.lock`，并以原子替换落盘；写失败时文件保持原样。

## RoutingAgentHandler

| 方法 | 说明 |
| --- | --- |
| `prepareTask(ServeRequest)` | 消费该会话的一次性模型绑定，构建 Agent；同一会话的第二个请求被拒绝；绑定只能用一次。 |
| `completeTask(Optional)` | 关闭 Agent。SDK 在 `finally` 中调用，恰好一次。 |
| `interrupt` | 按会话 id 找到执行线程并中断；无执行时返回 false。 |

取消通过中断执行线程传递，Agent 不在取消时关闭，由 `completeTask` 释放。

## YamlModelConfigReader

- 每次调用重读文件；内容未变才复用解析结果，因此改写配置无需重启。
- `api_base` 为 `example.com`、`example.org`、`example.net` 时视为未配置。
- 值中的 `${VAR}` 与 `${VAR:-default}` 从环境变量填充。
- 环境变量的来源有两个，进程环境优先，其次是 `config.yaml` 同级的 `.env`。
- 按名称或别名选择档案；显式 `is_default` 优先；没有任何标记时取第一条可用的。
- 公开表示中的 API key 脱敏。

## DotEnv

gateway 的个人版不把 API key 写进 `config.yaml`：用户在设置面板保存密钥时，gateway 把它写到 `<config 目录>/.env`，并在自己启动时加载进进程环境。Java 实例是另一个进程，不继承那份环境，所以由 `DotEnv` 直接读这个文件。

支持的行格式：`KEY=value`、`#` 注释、空行、`export KEY=value`、值两侧成对的单引号或双引号。值按字面读取：不展开值内的变量引用，不剥离行尾的 `#` 注释（密钥可能含 `#`）。文件缺失视为空环境。

## LifecycleInterruptHandler

SDK 在两种 E2A 协议看不到的情况下会取消正在进行的流：服务关闭时排空活动流，以及 A2A 的 pause / terminate 操作。取消流只是让帧不再发给客户端，模型循环会继续运行；这个钩子让循环停下——SDK 取消流后会通知所有 `AgentInterruptHandler`，它把中断转给 `RoutingAgentHandler.interrupt()`。

经 E2A 协议的 `chat.interrupt` 不经过这里，由 `AgentServerHandler` 直接调用 `RoutingAgentHandler`；两条路径共用同一机制，入口不同。

## 注意事项

- `DotEnv` 不展开值内的变量引用，也不支持多行值。gateway 写入的密钥不含这些形式。
- 权限配置的十三个 RPC 只在个人版的 WebSocket 传输上到达 AgentServer。企业版不写权限：`permissions.policy.set` 答 `FORBIDDEN`，其余十二个方法不会到达企业版的 AgentServer。
- `permissions.tools.update` 改写的是文件的 `permissions` 段，不含内置基底；`permissions.tools.update_user` 在设为 `ask` 时撤销的是用户层与会话层里记住的放行和点名的审批覆盖，`config.yaml` 的 `permissions` 段不受它影响。

## 源码路径

`service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/`
