# 167 AgentServer 实例（agent-service-server）

## 身份信息

| 字段 | 内容 |
|---|---|
| 类型 | AR |
| ID | 167 |
| 所属组件 | `service/agent-service-server` 模块（新增，runtime 仓 `feat-workswarm` 分支） |
| 上游追溯 | 《Java 内核接入 JiuwenSwarm：AgentServer 实例设计》v1.26（工作区 `docs/java-kernel-integration-agentserver-design.md`，个人资料库，不在仓内）；总设计 v3.6 决策 D3、D9、D11、D13，不变量 I4、I5、I9。现行契约已晋升到仓内：[AgentServer request handling](../../specs/agentserver/S_01_request-handling.md)、[Permission layer composition](../../specs/harness_permissions/S_01_permission-layer-composition.md)、[Permission configuration RPCs](../../specs/harness_permissions/S_03_permission-configuration-rpcs.md) |
| 状态 | 开发完成待检视。12-24 追加安全能力（三层权限、审批四动作、13 个权限配置 RPC）后：server 25 个测试类 420 个用例通过；e2a 108、adapters-agentcore 686 无回退。本目录的 spec/design 正文停在 12-18 的范围，与现状的差异以上述仓内规约为准 |

## 背景与目标

实例把协议层和 Agent 适配层装到一起，并提供它们之外的剩余能力：进程入口、会话与历史的文件存储、9 个 RPC 的业务规则、模型配置读取。本记录覆盖实例模块本身，以及为接入实例而对 `agent-service-app` 和 harness 做的增量改动。

## 范围 / 非范围

**范围**

- 会话存储：`FileSessionStore` 及 8 个数据类型，目录布局与 Python 0.2.5 一致
- 模型配置读取：`YamlModelConfigReader`，读取 gateway 的 `config.yaml`；`DotEnv` 读取同级的 `.env`
- 处理方：`AgentServerHandler` 实现 `E2ARequestHandler` 的 9 个方法；`ChatExecution` 负责一轮对话的帧与落盘；`PendingInteraction` 表示挂起的审批
- 与 SDK 的接缝：`RoutingAgentHandler` 作为进程级处理方，按请求构建和释放 Agent；`LifecycleInterruptHandler` 把 SDK 的生命周期中断转给它
- 装配：`AgentServerConfiguration`、`AgentServerProperties`、`AgentServerApplication`
- SDK 的 REST 开关：13 个入口类条件装配；`RestIngressSwitch` 常量类
- harness 增量：`HarnessOptions.commandRuntime`、`ManagedCommandRuntime.hasActive`、`HarnessLifecycleConfiguration`
- e2a 增量：`E2AWireConfiguration` 拆分 WebSocket 注册器，消除循环依赖

**非范围**

- 团队、技能、演化、插件、缓存、定时、浏览器等子系统（实例设计 N4）
- `session.pin`、`session.fork`、`session.rewind`、`session.rebind_project`（N5）
- 写 `config.yaml` 或 `.env`（N2）
- SDK 的 REST 入口（N1：依赖 SDK，关闭其 REST 入口）

## 需求条目

### FR-001 会话存储

创建、查询、列表、重命名、删除；历史追加与分页；`processing` 标志读写；上下文用量保存；启动时重置 `processing`。元数据原子写入（I1），历史只追加（I2），计数与追加同锁（I3），路径不经过符号链接（I5）。

验收：`FileSessionStoreTest` 19 个用例；`AgentServerConfiguration.sessionStore` 在创建后调用 `resetProcessing()`，失败会话记 WARN。

### FR-002 模型配置读取

每次调用重读文件；内容未变才复用解析结果；占位符视为未配置；环境变量兜底，进程环境优先、gateway 的 `.env` 其次；按名称或别名选择，显式 `is_default` 优先；密钥在公开表示中脱敏（I6）。

验收：`YamlModelConfigReaderTest` 23 个用例；`DotEnvTest` 11 个用例。

### FR-003 处理方

`session.create` 的模式与令牌校验；会话归属（R9：所有者或请求者任一为空即放行，否则须相等）；`history.get` 分页、最新在前、`page_idx` 越界应答 `BAD_REQUEST`；`chat.send` 在模型未配置时应答 `MODEL_NOT_CONFIGURED` 且不启动执行（R5）；`chat.interrupt` 中断执行线程并终止该会话的前台命令。

验收：`AgentServerHandlerTest` 23 个用例。

### FR-004 与 SDK 的接缝

`RoutingAgentHandler` 实现 `AgentHandler` 的 `prepareTask` / `completeTask`：前者消费一次性模型绑定并构建 Agent，后者关闭 Agent。SDK 在 `finally` 中调用 `completeTask`，保证恰好释放一次。取消通过中断登记的执行线程传递；Agent 不在取消时关闭。SDK 的生命周期中断（关闭、A2A pause/terminate）经 `LifecycleInterruptHandler` 走同一机制。

验收：`RoutingAgentHandlerTest` 10 个用例；`LifecycleInterruptHandlerTest` 3 个用例；`AgentServerBootTest` 5 个用例。

### FR-005 路径解析

默认数据目录与 gateway 一致：`AGENT_GATEWAY_DATA_DIR`（旧名 `JIUWENSWARM_DATA_DIR`），未设置时 `~/.jiuwenswarm`。会话根目录和配置文件可分别覆盖。

验收：`AgentServerPropertiesTest` 5 个用例。

### FR-006 SDK 的 REST 开关

`openjiuwen.service.rest.enabled`，`matchIfMissing = true`。实例的 `application.yml` 设为 false，命令行参数可覆盖。

验收：app 模块 `RestIngressSwitchTest` 4 个用例（嵌套）；`AgentServerBootTest` 断言 SDK 的 4 个 REST 路径返回 404。

## 依赖规则

实例源码不引用 agent-core（R7、I7、A17）；对适配层只引用 harness 入口包。`DependencyRuleTest` 3 个用例同时约束这两点。进程级 Runner 的所有者由适配层的 `HarnessLifecycleConfiguration` 封装为 bean，实例通过 `@Import` 引入，避免引用注册器类型。

## 已知事项

- 企业版模型配置的来源未定（总设计开放项 O10）。
- 已提交的 e2a 模块（`4ddc72f8`）内有一处修复（`E2AWireConfiguration` 的循环依赖），落在已跟踪文件上，尚未提交。
- 端到端、契约测试、部署演练（验收项 A1 至 A22 中的端到端项）尚未执行，需要真实 gateway 与模型。
