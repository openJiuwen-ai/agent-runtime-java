# 167 Harness 组件（agentcore.harness）

## 身份信息

| 字段 | 内容 |
|---|---|
| 类型 | AR |
| ID | 167 |
| 所属组件 | `service/agent-service-adapters/agent-service-adapters-agentcore` 的 `agentcore.harness` 包（新增，runtime 仓 `feat-workswarm` 分支） |
| 上游追溯 | 《Java 内核接入 JiuwenSwarm：Agent 适配层设计》v1.9（工作区 `docs/java-kernel-integration-agentcore-harness-design.md`，个人资料库，不在仓内）；总设计 v3.4 决策 D3/D11、不变量 I8/I9。权限 rail 的现行契约已晋升到仓内：[Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) |
| 状态 | 开发完成待检视。12-24 追加 AgentGuardRail 接线、策略提供方与决定回调、`HarnessAgentGuardMode` 后：adapters-agentcore 72 个测试类 686 用例通过（12-18 基线为 23 类 168 例）。本目录的 spec/design 正文停在 12-18 的范围，权限相关行为以上述仓内规约为准 |

## 背景与目标

- 背景与问题来源：Java AgentServer 需要一个承载产品行为的 Agent 运行时。私仓 `jiuwenswarm-java` 有完整实现，但与 agent-core 强耦合，且含 team、skills、evolution、插件宿主等一期不迁的部分。runtime 仓的 `adapters-agentcore` 模块是唯一允许源码依赖 agent-core 的位置。
- 目标：在 `adapters-agentcore` 内新增 `agentcore.harness` 包，承载私仓 agents 资产的非 team 部分；实现协议层冻结的两个接缝接口；提供装配入口，由 server 模块传入模型连接与工作区即可构建可运行的 `DeepAgent`。
- 迁移纪律：忠实迁移私仓行为，不悄悄改行为。发现的既有缺陷用特征化测试记录，由吉烈定夺是否本期修复。

## 范围 / 非范围

- 范围：五个子包。
  - `event`：`ChunkEventMapper` 与 `TokenEstimator` 的实现、敏感信息过滤、工具显示名、todo 快照格式化。
  - `prompts`：产品系统提示词与运行时提示 rail。
  - `tools`：六组一方工具（工作区文件、发送文件、命令、网页、todo、记忆）及注册表、沙箱进程运行时。
  - `rails`：流式事件 rail、权限 rail、多模态图片 rail、审批恢复桥接、工具进度上下文。
  - `agent`：装配入口 `HarnessAgentFactory`、装配选项、模型客户端、带历史恢复的处理方、池化 Runner 生命周期。
  - 内置权限策略资源 `harness/harness-permissions.yaml`。
  - 每个子包配单元测试。
- 非范围：team 编排及其 rail；`UserHookRail`（读 `.claude` 钩子配置）；技能资产本身（`SkillUseRail` 由 core 提供，本包只装配）；Cordis 插件宿主与 `ModelServiceRegistry`；cron、浏览器、ACP、长期记忆后端；`ExternalScriptRunner`；会话存储；HTTP 与 WebSocket 接入（归 `agent-service-e2a`）；server 模块的 Spring 装配。

## 需求条目

### FR-001 接缝实现
- Statement: harness **应当**实现协议层冻结的 `bridge/ChunkEventMapper`（10 个方法）与 `bridge/TokenEstimator`，且不改变协议层接口签名。
- Acceptance:
  - Given 任意 core 流式 chunk；When 经 `HarnessChunkEventMapper` 映射；Then 产出协议层 `QueryChunk`，字段与协议层契约一致
  - Given 一段文本；When 经 `HarnessTokenEstimator` 估算；Then 返回非负 token 数
- Priority: Must
- Source: 适配层设计 F1；总设计 D11
- Change Type: new
- Existing Behavior: N/A

### FR-002 一方工具
- Statement: `HarnessToolRegistry.defaults()` **应当**按固定顺序注册六组工具 provider，provider id 以 `harness.` 为前缀；命令工具**应当**仅在存在命令运行时时注册。
- Acceptance:
  - Given 默认注册表与无命令运行时的上下文；When 构建工具；Then 产出 17 个工具且不含 `bash`
  - Given 两个 provider 声明同一 id；When 注册；Then 抛出 `IllegalArgumentException`
- Priority: Must
- Source: 适配层设计 F3；一期工具为 11 组中的 6 组
- Change Type: new
- Existing Behavior: N/A

### FR-003 命令风险分级与沙箱
- Statement: 命令工具**应当**先用 `CommandRiskClassifier` 对命令分级，再交由 `ManagedCommandRuntime` 在 bubblewrap 沙箱内执行；风险分类器**应当**保持私仓的保守边界（含空白分隔的提权词也判为提权）。
- Acceptance:
  - Given `echo sudo`；When 分类；Then 判为提权
  - Given `npm install`；When 分类；Then 归为依赖安装而非脚本执行
  - Given bwrap 缺失；When 执行命令；Then 返回 `COMMAND_UNAVAILABLE`
  - Given `writable_paths` 含宿主根；When 构造沙箱参数；Then 拒绝
- Priority: Must
- Source: 适配层设计 F3；私仓行为特征化
- Change Type: new
- Existing Behavior: N/A

### FR-004 内置权限策略
- Statement: `HarnessPermissionRail` **应当**从 classpath 资源 `harness/harness-permissions.yaml` 加载内置策略；违规命令**应当**直接拒绝，需确认的命令**应当**中断等待审批。
- Acceptance:
  - Given 默认构造的 rail；When 加载策略；Then tools 段仅含一期工具、bash shell 规则 21 条
  - Given `ls`；When 判定；Then 放行
  - Given `rm -rf /`；When 判定；Then 中断
- Priority: Must
- Source: 吉烈决策"内置默认规则"（2026-12-18）；适配层设计 F4
- Change Type: new
- Existing Behavior: N/A

### FR-005 装配入口
- Statement: `HarnessAgentFactory.build(ModelDefinition, Path, HarnessOptions)` **应当**构建一个 `DeepAgent`，按产品顺序装配内置 rail，把一方工具注册到 AbilityManager，并给每个实例分配私有的 Core 资源作用域。
- Acceptance:
  - Given 默认选项；When 构建；Then rail 顺序为 RuntimePrompt → ResponsePrompt → StreamEvent → SysOperation → SkillUse → Security → Permission
  - Given 连续构建两个 agent；When 读取工具的 Core 资源 id；Then 二者不同且均以 `harness.instance.` 开头
  - Given 额外传入一个与内置 rail 同类型的 rail；When 构建；Then 不重复装配
- Priority: Must
- Source: 吉烈决策"复用 ModelDefinition"（2026-12-18）；适配层设计 F6
- Change Type: new
- Existing Behavior: N/A

### FR-006 模型客户端
- Statement: `HarnessOpenAiCompatibleModelClient` **应当**在线上请求中移除 `temperature` 与 `top_p`，并对 `MiniMax-M` 系列启用 `reasoning_split`；其余参数**应当**原样透传。
- Acceptance:
  - Given 任意模型；When 构造请求；Then 不含 `temperature` 与 `top_p`
  - Given `MiniMax-M2`；When 构造请求；Then `reasoning_split=true`
  - Given `MiniMax-Text`；When 构造请求；Then 不含 `reasoning_split`
- Priority: Must
- Source: 吉烈决策"迁入并去掉误导 WARN"（2026-12-18）
- Change Type: new
- Existing Behavior: N/A

### FR-007 历史恢复与审批续跑
- Statement: `HistoryAwareCoreAgentHandler` **应当**在首次处理某会话的请求时把请求携带的历史消息写入 Core 上下文（不含当前轮）；同步续跑返回中断时**应当**把中断状态作为流式输出保留。
- Acceptance:
  - Given 请求含 3 条历史 + 1 条当前消息；When 处理；Then 写入 3 条
  - Given Core 已有该会话上下文；When 处理；Then 不重复写入
  - Given 续跑结果 `result_type=interrupt` 且 state 非空；When 转为流式输出；Then 输出即 state 列表
- Priority: Must
- Source: 适配层设计 F7；吉烈决策"原样迁入"（2026-12-18）
- Change Type: new
- Existing Behavior: N/A

## 依赖规则

- `agentcore.harness` 源码可以依赖 agent-core、`agent-service-spec`、`adapters-common`、本模块的 `agentfw`/`external` 包。
- `agentcore.harness` 源码不得依赖 `agent-service-app`、`agent-service-e2a` 的实现类（只实现其 `bridge` 接口）、`agent-service-server`。
- 命名纪律：类名、包名、provider id、tool id 不含 swarm；提示词正文与与 Python 侧共享的状态键保留原名。

## 已知事项

| 编号 | 事项 | 现状 |
|---|---|---|
| H-1 | 私仓 `SensitiveDataFilter` 对 `Authorization: Bearer <token>` 掩码失效 | **已修复**（吉烈 2026-12-18 决定）。通用键值规则不再匹配 `authorization`，改由专用规则整体掩码（含 scheme）；4 个正向测试固化 |
| H-2 | 私仓 `MultimodalImageRail` 用 `getDeclaredMethod("setContent")` 反射改写子类消息，必然抛 `NoSuchMethodException` 并被吞掉，图片块从不真正剥离 | **已修复**（吉烈 2026-12-18 决定）。直接调用 `BaseMessage.setContent`；3 个正向测试固化 |
| H-3 | 一期默认装配不含 `bash` 工具 | 由 server 装配 `ManagedCommandRuntime` 后出现。吉烈 2026-12-18 决定：server 侧创建时机随 AgentServer 开发一并处理，本组件不再跟踪 |
| H-4 | Windows 上无法验证 bwrap 沙箱的真实进程生命周期 | 测试用可执行假 bwrap 覆盖校验层；真实进程验证留 Linux |
| H-5 | `SensitiveDataFilter` 的已知限制：`token: Bearer <value>` 这类**非 `authorization` 键后跟 scheme** 的写法，只掩掉 scheme 词 | 不在 H-1 范围。修复它需要放宽所有键的值匹配，可能把后续字段吞进掩码；保持现状，登记备查 |
| H-6 | `ManagedCommandRuntime` 不创建新的进程组：AgentServer 进程异常退出时，已启动的命令进程不会被回收 | 见适配层设计 §7 的 O5。是否改为新进程组，待吉烈决定 |
| H-7 | **`todo.updated` 事件内容与工具状态不一致**。`HarnessStreamEventRail.getTodoTool()` 反射解析出 `<workspacePath>/todo` 并用 core 的 `TodoTool` 读取；`TodoToolProvider` 却写入 `<workspaceRoot>/.todos`。两处根目录与布局不同，事件永远反映不了工具的真实待办 | 私仓同样如此（继承缺陷）。待吉烈定夺是否本期修复 |
| H-8 | **装配入口返回 agent-core 类型**。`HarnessAgentFactory.build` 三个公开方法都返回 `DeepAgent`，`HistoryAwareCoreAgentHandler` 构造器也接收 `DeepAgent`。按 v1.5 依赖规则，server 源码不得引用 agent-core，无法写出把二者连起来的代码。违反适配层设计的不变量 I2 | 需在 AgentServer 开发前解决：由 harness 提供返回 `AgentHandler`（spec 类型）的组合入口 |
| H-9 | **请求结束后的资源回收没有交接点**。`HarnessAgentFactory` 不创建 `ManagedCommandRuntime`；`HistoryAwareCoreAgentHandler.stop()` 只在 server 显式调用时关闭 Agent。父类 `streamQuery` 不在 `finally` 中关闭 Agent | 与 H-3 同属 AgentServer 装配职责。server 必须用三参构造器（托管模式）并在每请求结束时调用 `stop()`，否则命令进程与 Core 资源持续累积 |
