# com.openjiuwen.service.server.agent

实现 E2A 协议层的会话、对话、权限与模型选择 RPC 业务规则，读取模型配置，并把请求接到 Agent Service SDK。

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
| `getSessionPermission` | `session.permission.get` | 返回权限档位与修订号；未选择时返回 `default` 和 `revision=null`，不落盘。 |
| `setSessionPermission` | `session.permission.set` | 按修订号更新权限档位；并发冲突、运行中修改和不支持的档位分别返回对应错误。 |
| `setSessionSelection` | `session.selection.set` | 校验并保存下一轮对话使用的单模型；运行中或等待审批时返回 `SESSION_BUSY`。 |
| `chat` | `chat.send`、`chat.user_answer`、`chat.resume` | 模型未配置时应答 `MODEL_NOT_CONFIGURED`，不启动执行；否则把请求交给 SDK 编排器；匹配的审批答复恢复挂起执行。 |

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

## 源码路径

`service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/`
