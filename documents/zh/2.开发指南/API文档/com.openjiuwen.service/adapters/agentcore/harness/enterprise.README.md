# adapters.agentcore.harness.enterprise

装配 AgentServer 的企业能力，包括版本开关、企业配置源、租户工作区与身份、模型模板和 gateway 数据访问。

## 数据存储装配

`EnterpriseConfiguration` 根据版本配置创建相应能力：

- 个人版返回 `GatewayAccess.NONE` 和 `EnterpriseAgentOptions.EMPTY`，不打开 gateway 数据库，本地配置保持不变。
- 企业版从环境变量读取 `GatewayDbSettings`，支持 MySQL、PostgreSQL 和 SQLite；配置不可用时启动失败，不静默回退到个人版。
- SQLite 通过 `JdbcGatewayStore.sqlite(pool)` 创建带类型适配的存储，网络数据库使用普通 `JdbcGatewayStore`。
- 企业配置源面向 `GatewayStore` 接口装配，不再依赖具体 JDBC 类型；如果当前 `GatewayAccess` 不能提供 `GatewayStore`，装配直接失败。

具体环境变量、SQLite 连接参数和类型转换见 [enterprise.config.store](../enterprise/config/store.README.md)。

## 会话检查点

`EnterpriseConfiguration` 在启动时决定会话检查点的存放位置（`EnterpriseCheckpointStore`）：

- 个人版：检查点留在本进程。
- 企业版，网关库可用：检查点写入网关库的 `kv_store` 表，与 Python Pod 共享会话状态。检查点使用自己的连接池，见 [enterprise.config.store](../enterprise/config/store.README.md)。
- 企业版，指明了数据库但不可用，例如指定了 MySQL 却没有 `GATEWAY_DB_HOST`：启动失败。
- 企业版，部署模式为 `active-standby` 或 `distributed`（`openjiuwen.agent-server.deployment-mode`）但没有配置数据库：启动失败，避免某个 Pod 悄悄改用本地存储而丢失其他 Pod 的会话。
- 企业版，完全没有配置数据库，例如 Lite 模式或不连接网关的启动方式：检查点留在本进程，并记录一条警告。

`checkpointer.type` 留空时由以上规则决定；显式配置 `in_memory` 或 `redis` 时以配置为准，见 [enterprise.config.store](../enterprise/config/store.README.md)。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/enterprise/`
