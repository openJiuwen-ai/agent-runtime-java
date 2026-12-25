# adapters.agentcore.enterprise.config.store

通过 JDBC 访问 gateway 主数据库，为企业配置、工作区配额和运行数据提供统一存储。支持 MySQL、PostgreSQL，以及与 Python gateway 共享文件的 SQLite。

## 类

| Class | Description |
| --- | --- |
| `GatewayDbSettings` | 从环境变量读取并规范化数据库类型、连接参数和 JDBC URL。 |
| `GatewayConnectionPool` | 有界 JDBC 连接池；按需建连、借出前验证、超时拒绝无限等待。 |
| `GatewayDataSource` | 把 `GatewayConnectionPool` 适配成 JDBC `DataSource`；`Connection.close()` 归还连接而不是关闭它。Agent Core 的检查点存储通过它访问网关库。 |
| `GatewayStore` | 企业配置读取接口；实现同时可作为 `GatewayAccess` 提供配额等数据访问。 |
| `JdbcGatewayStore` | 通用 JDBC 实现，解码 JSON 列并适配 SQLite 的布尔值和时间文本。 |

## SQLite 配置

Lite 版设置 `GATEWAY_DB_TYPE=sqlite`，并用 `GATEWAY_SQLITE_PATH` 指定与 Python gateway 共用的数据库文件。此类型不需要 host、user 或 database name，驱动依赖为 `org.xerial:sqlite-jdbc`。

- 空白、`:memory:` 或非法路径视为不可用。相对路径会按进程工作目录转为绝对路径并归一化；部署时应使用显式绝对路径，避免工作目录差异。
- JDBC URL 为 `jdbc:sqlite:<normalized-path>`。`toString()` 不输出网络数据库密码。
- 每个新连接设置 `busy_timeout=5000`、`foreign_keys=ON`、`synchronous=NORMAL`，并要求 `PRAGMA journal_mode=WAL` 返回 `wal`，否则连接失败。
- 使用 `JdbcGatewayStore.sqlite(pool)` 启用 SQLite 类型适配；普通构造器保持 MySQL、PostgreSQL 的既有行为。
- SQLite 的 `BOOLEAN` / `BIT` 读出统一为 `Boolean`，避免把 Python 写入的整数布尔值暴露为普通数字；JSON 文本仍按已有 JSON 列规则解码。
- SQLite 配额时间写成 Python/SQLAlchemy 兼容的 `YYYY-MM-DD HH:mm:ss` 风格文本；整分且零纳秒时补齐秒数。其他数据库保留 ISO 时间文本。

## 装配与失败行为

`EnterpriseConfiguration` 按版本和 `GatewayDbSettings` 创建连接池及对应的 `JdbcGatewayStore`。个人版仍使用 `GatewayAccess.NONE`，不打开数据库；企业版配置不可用时启动失败，不回退到个人版。装配日志输出脱敏的 settings，而不是完整 JDBC URL。

## 企业版的两个连接池

企业版对同一个网关库打开两个 `GatewayConnectionPool` 实例，各自独立计数：

- **配置读取池**：`gatewayAccess` 装配时创建，供 `JdbcGatewayStore` 读取企业配置、工作区配额等数据，默认最多 4 个连接（`GatewayConnectionPool.DEFAULT_MAX_CONNECTIONS`）。
- **检查点池**：`EnterpriseCheckpointStore` 打开时创建，经 `GatewayDataSource` 交给 Agent Core 的检查点存储，每个检查点操作占用一个连接，连接数由 `openjiuwen.agent-server.checkpoint-pool-size` 设置。

两个池不合并：检查点写入在每个对话轮次都会发生，与配置读取共用一个池时，一批写入可能占满连接并让配置读取等待到超时。规划网关库的最大连接数时，按两个池的连接数之和计算。

## 检查点类型的选择

`openjiuwen.service.middleware.checkpointer.type` 决定检查点写到哪里，AgentServer 的 `application.yml` 默认把它留空（`OPENJIUWEN_SERVICE_MIDDLEWARE_CHECKPOINTER_TYPE` 未设置时为空）：

- **留空**：由版本决定。个人版把检查点留在本进程；企业版在网关库可用时写入网关库的 `kv_store` 表，与 Python Pod 共享会话状态。
- **`redis`**：写入 `redis-ref` 指向的 Redis 连接，企业版同样保留这一选择。
- **`in_memory`**：检查点留在本进程，企业版也遵守这一设置，并在启动时记录一条警告，因为其他 Pod 看不到这些会话状态。

企业版的启动规则（网关库不可用、多 Pod 部署未配置数据库时启动失败等）见 `harness.enterprise.README.md`。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/enterprise/config/store/`
