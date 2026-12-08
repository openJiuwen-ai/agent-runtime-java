# 中间件对接（Redis）

本文说明 Agent Service 对接 Redis 的方式：`openjiuwen.service.middleware` 下的配置如何装配成 Redis 客户端、哪些组件使用它、如何替换客户端，并运行 `service/agent-service-demo/example/redis` 示例。自定义检查点后端和自定义 A2A TaskStore 见 [持久化存储扩展](持久化存储扩展.md)。

**前置阅读**：[Adapters 与 Handler](../Adapters与Handler.md)（Handler 启动时注册中间件的顺序）。

## 概述

`openjiuwen.service.middleware.checkpointer.type: redis` 时，Agent Service 创建一个 `RuntimeRedisClient`（`agent-service-spec` 定义的 Redis 命令接口），供两类使用方共享：

- **Checkpointer**：Agent 会话状态。运行时把 Redis 客户端写入 Agent Core 的 `RunnerConfig.checkpointerConfig`，由 Agent Core 的 Redis checkpointer 读写。
- **A2A TaskStore**：A2A Task 快照，实现为 `RedisTaskStore`。

**说明**：`openjiwen.service.middleware.checkpointer.type: redis` 配置后，Agent 会话状态写入 Redis：新启动的进程里 Redis checkpointer 正常生效，服务重启后同一 `conversation_id` 的上下文可恢复。历史上 agent-core-java 0.1.15 ~ 0.1.19 存在"Runner 类初始化覆盖全局配置"导致 Redis checkpointer 静默回落 InMemory 的缺陷，已由 core 修复（静态初始化采纳已写入的全局配置）与 runtime 修复（`startRunner()` 显式安装组装后的 `RunnerConfig`）共同修复；跨进程恢复的验证方式见下文"跨进程恢复验证"。

```text
openjiuwen.service.middleware
        │ checkpointer.type: redis
        ▼
RedisMiddlewareAutoConfiguration ──▶ RuntimeRedisClient（JedisPooled / JedisCluster 实现）
        │                               ├──▶ Core Redis checkpointer（RunnerConfig.checkpointerConfig）
        │                               └──▶ RedisTaskStore（A2A TaskStore）
        └── redis.<name>                standalone：host / port / database；cluster：nodes
```

## 配置

```yaml
openjiuwen:
  service:
    middleware:
      checkpointer:
        type: redis                # in_memory（默认）或 redis
        redis-ref: default         # 引用 redis.<name>
        ttl-seconds: 604800        # 会话状态与 A2A Task 快照的过期时间（秒）
      redis:
        default:
          type: standalone         # standalone（默认）或 cluster
          host: 127.0.0.1
          port: 6379
          database: 0
          timeout-ms: 3000
          encrypted-password: ""   # 经 CredentialDecryptor 解密，空表示无密码
```

| `checkpointer` 下的配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `type` | `in_memory` | `in_memory` 或 `redis` |
| `redis-ref` | `default` | 引用 `redis.<name>` 中的端点名，留空按 `default` 处理 |
| `ttl-seconds` | `604800` | 会话状态与 A2A Task 快照的过期时间，须大于 0 |

**说明**：受“概述”中的限制影响，`type: redis` 时 `ttl-seconds` 目前只作用于 A2A Task 快照。

| `redis.<name>` 下的配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `type` | `standalone` | `standalone` 或 `cluster` |
| `host` / `port` | 无 / `6379` | 单机地址，`standalone` 必须配置 `host` |
| `nodes` | 空 | Cluster 节点列表，格式为 `host:port`，`cluster` 至少配置一个 |
| `database` | `0` | 仅 `standalone` 生效，`cluster` 忽略 |
| `timeout-ms` | `3000` | 连接与读写超时 |
| `encrypted-password` | 空 | 经 `CredentialDecryptor` 解密；日志只输出是否配置 |

**说明**：示例连接的是未设密码的本机 Redis。生产环境应通过 `encrypted-password` 配置密码，并把 Redis 部署在只有服务节点可以访问的网络中。当前版本没有 TLS 配置项，默认客户端以明文连接 Redis。

Redis Cluster 使用命名端点，`redis-ref` 指向该端点。`cluster` 不会从 `host` / `port` 推导节点：

```yaml
openjiuwen:
  service:
    middleware:
      checkpointer:
        type: redis
        redis-ref: cluster
      redis:
        cluster:
          type: cluster
          nodes:
            - 10.10.1.11:6379
            - 10.10.1.12:6379
          timeout-ms: 3000
          encrypted-password: ""
```

配置有误时应用启动失败，日志中的异常信息如下：

| 配置错误 | 异常信息 |
| --- | --- |
| `redis-ref` 指向未配置的端点 | `openjiuwen.service.middleware.redis.<name> is required for redis middleware` |
| `standalone` 未配置 `host` | `openjiuwen.service.middleware.redis.<name>.host is required when type=standalone` |
| `cluster` 未配置 `nodes` | `openjiuwen.service.middleware.redis.<name>.nodes is required when type=cluster` |
| `type` 不是 `standalone` 或 `cluster` | `Unsupported openjiuwen.service.middleware.redis endpoint type: <type> (supported: standalone, cluster)` |
| `ttl-seconds` 不大于 0 | 属性绑定失败：`Failed to bind properties under 'openjiuwen.service.middleware.checkpointer'` |

## 装配过程

1. `RedisMiddlewareAutoConfiguration`（`agent-service-adapters-common`）：`checkpointer.type` 为 `redis` 且应用没有提供 `RuntimeRedisClient` Bean 时，按 `redis-ref` 解析端点，创建 `JedisPooledRuntimeRedisClient`（`standalone`）或 `JedisClusterRuntimeRedisClient`（`cluster`）。
2. `RedisDatasourceDiagnostics`：启动日志输出 `Runtime Redis datasource selected: …`，包含客户端实现类和脱敏后的连接摘要。
3. `MiddlewareAdaptersAutoConfiguration`（`agent-service-adapters-agentcore`）：创建 `DefaultMiddlewareAdapterRegistrar`，把配置转换为 Core `RunnerConfig.checkpointerConfig`：`type` 为 `redis`，`connection.redis_client` 为上一步的客户端，`ttl.default_ttl` 为 `ttl-seconds` 换算的分钟数。
4. `JiuwenCoreAgentHandler.start()`：经 `startRunner()` 重新应用该配置，然后执行 `Runner.start()`。
5. `A2AAutoConfiguration`（`agent-service-app`）：`TaskStore` 替换为 `WriteThrottlingTaskStore(RedisTaskStore)`，Redis 键前缀为 `a2a:task:`。写入合并规则见 [A2A 开发指导](../A2A/开发指导.md#task-持久化)。

## 替换 Redis 客户端

应用提供 `RuntimeRedisClient` Bean 时，默认的 Jedis 客户端不再创建，Checkpointer 配置中的 `connection.redis_client` 和 A2A `TaskStore` 都使用该 Bean。`service/agent-service-demo/example/redis-inmemory` 用进程内实现演示替换后的效果：

```java
@AutoConfiguration(before = RedisMiddlewareAutoConfiguration.class)
public class InMemoryRedisStorageAutoConfiguration {

    @Bean
    public RuntimeRedisClient runtimeRedisClient() {
        return new InMemoryRuntimeRedisClient();
    }
}
```

该类注册在插件的 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 中；`before` 保证它先于 `RedisMiddlewareAutoConfiguration` 装配。插件需要实现 `RuntimeRedisClient` 的全部命令，无法实现的命令抛出 `UnsupportedOperationException`。

在 `service` 目录下先构建插件，再把插件的 `target/classes` 加入 classpath 启动 `example/redis`：

```bash
mvn -pl agent-service-demo/example/redis-inmemory -am package
mvn -pl agent-service-demo/example/redis -am spring-boot:run \
  -Dspring-boot.run.additional-classpath-elements=agent-service-demo/example/redis-inmemory/target/classes
```

启动日志中的客户端实现类变为 `InMemoryRuntimeRedisClient`，此时不需要 Redis：

```text
Runtime Redis datasource selected: redis-ref=default, endpoint-type=standalone, RuntimeRedisClient=com.openjiuwen.service.demo.example.redis.inmemory.InMemoryRuntimeRedisClient, ttl-seconds=604800, ref=default, type=standalone, host=127.0.0.1, port=6379, database=0, timeoutMs=3000, passwordConfigured=false
```

去掉 `additional-classpath-elements` 参数重新启动，恢复为默认的 Jedis 客户端。插件实现与测试见 [示例 README](../../../../service/agent-service-demo/example/redis-inmemory/README.md)。

## 示例

`service/agent-service-demo/example/redis` 是对接 Redis 的可运行示例：`ReActAgent` 经 `JiuwenCoreAgentHandler` 运行，监听 8091 端口，`checkpointer.type` 为 `redis`。完整说明见 [示例 README](../../../../service/agent-service-demo/example/redis/README.md)。

### 示例代码

`RedisDemoApplication.java`：

```java
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.app")
public class RedisDemoApplication {
    private static final String AGENT_ID = "demo-redis-agent";

    public static void main(String[] args) {
        SpringApplication.run(RedisDemoApplication.class, args);
    }

    @Bean
    AgentHandler agentHandler(LlmConfigResolver llmConfigResolver,
        ObjectProvider<ExternalSvcAdapterRegistrar> externalSvcAdapterRegistrarProvider,
        RunBudgetWiring runBudgetWiring) {
        ResolvedLlmConfig llmConfig = llmConfigResolver.resolveRequired();
        ReActAgent agent = ExampleReActAgentFactory.build(AGENT_ID, "Demo Redis Agent",
            "ReAct agent for Redis Checkpointer demo", llmConfig, runBudgetWiring);
        return new JiuwenCoreAgentHandler(agent,
            externalSvcAdapterRegistrarProvider.getIfAvailable(ExternalSvcAdapterRegistrar::noop));
    }
}
```

Agent 和 Handler 的写法与不使用 Redis 时相同，Redis 只通过配置接入。`application.yml` 通过 `spring.config.import` 依次加载共享配置和本模块配置：

```yaml
spring:
  application:
    name: demo-redis-agent-service
  config:
    import:
      - optional:classpath:application-base.yml
      - optional:classpath:application-base_local.yml
      - optional:classpath:application-redis-checkpointer.yml
```

`application-redis-checkpointer.yml` 最后加载，覆盖共享配置中的端口和 `checkpointer.type`：

```yaml
server:
  port: 8091

openjiuwen:
  service:
    middleware:
      checkpointer:
        type: redis
        redis-ref: default
        ttl-seconds: 604800
```

Redis 地址在共享配置 `example/config/application-base.yml` 的 `openjiuwen.service.middleware.redis.default` 下。

### 运行示例

需要 JDK 17 及以上、Maven 和可访问的 Redis（默认 `127.0.0.1:6379`，`redis-cli -h 127.0.0.1 -p 6379 ping` 返回 `PONG`）。模型通过环境变量 `OPENJIUWEN_SERVICE_LLM_API_KEY`、`OPENJIUWEN_SERVICE_LLM_API_BASE`、`OPENJIUWEN_SERVICE_LLM_MODEL_NAME` 配置，其它配置方式见示例 README。

在 `service` 目录下启动：

```bash
mvn -pl agent-service-demo/example/redis -am spring-boot:run
```

启动日志中出现下面一行，说明已按配置创建 Redis 客户端：

```text
Runtime Redis datasource selected: redis-ref=default, endpoint-type=standalone, RuntimeRedisClient=com.openjiuwen.service.adapters.common.middleware.redis.JedisPooledRuntimeRedisClient, ttl-seconds=604800, ref=default, type=standalone, host=127.0.0.1, port=6379, database=0, timeoutMs=3000, passwordConfigured=false
```

Redis 不可访问时服务仍能启动并通过健康检查，但每次 `/v1/query` 返回 HTTP 500，响应体中的 `code` 为 `AGENT_EXECUTION_FAILED`，日志中的异常为 `TaskPersistenceException: Redis get failed`。

### 调用

```bash
curl -sS http://localhost:8091/health
```

```json
{"status":"healthy","app":"demo-redis-agent-service","version":"0.1.6","process_up":true,"agent_loaded":true}
```

`app` 为 `demo-redis-agent-service` 表示连接的是本示例（8091），而不是默认示例（8090）。

非流式多轮对话：

```bash
bash agent-service-demo/example/redis/smoke-redis.sh
```

```text
[1] GET /health (demo-redis-agent-service on 8091)
PASS GET /health

[2] Round 1: store a fact in Core Session (conversation_id=redis-demo-c1)
PASS round 1 (Core path on redis module)

[3] Round 2: recall the fact (same conversation_id, Redis checkpointer)
PASS round 2 recalls context (multi-turn / checkpointer)

Redis example smoke checks passed against http://localhost:8091
```

输出省略了脚本最后关于跨进程恢复的提示行。两个脚本的 PASS 行都带有 `checkpointer` 字样，表示脚本在 `checkpointer.type: redis` 的配置下运行；第二轮能回忆出第一轮的内容，说明 Redis checkpointer 已在当前进程生效。流式多轮对话：

```bash
bash agent-service-demo/example/redis/smoke-redis-stream.sh
```

```text
[1] GET /health (demo-redis-agent-service on 8091)
PASS GET /health

[2] Round 1 (stream): store code name (conversation_id=redis-stream-c1, code=REDIS-STREAM-42)
PASS round 1 stream (Core SSE path on redis module, 290 chars aggregated)

[3] Round 2 (stream): recall code name (Redis checkpointer + SSE)
PASS round 2 stream recalls context via SSE (multi-turn / checkpointer)

Redis streaming smoke checks passed against http://localhost:8091
```

**跨进程恢复验证**：停掉并重启示例进程，再用同一 `conversation_id` 重跑第二轮，模型仍能回忆出第一轮内容，即验证 Redis 会话持久化生效（smoke 脚本结尾的提示行描述的就是该验证方式）。

<details>
<summary>历史缺陷记录（已修复）：Runner 类初始化覆盖全局配置</summary>

agent-core-java 0.1.15 ~ 0.1.19 曾存在缺陷：`JiuwenCoreAgentHandler.startRunner()` 先把配置写入 `RunnerConfig.getRunnerConfig()`，随后 `Runner.start()` 首次触发 `Runner` 类初始化，静态初始化把全局 `RunnerConfig` 重置为默认值，`checkpointerConfig` 变为空，会话改由进程内的 `InMemoryCheckpointer` 保存——新启动的进程里 Redis checkpointer 不生效，Redis 中不出现会话状态键，服务重启后同一 `conversation_id` 的上下文无法恢复（A2A TaskStore 读写 Redis 不受影响）。

修复采取双侧合围：

- **core 侧**：`Runner` 静态初始化改为采纳已写入的全局配置（`RunnerConfig.adoptGlobalOrDefault()`），不再无条件覆盖；
- **runtime 侧**：`startRunner()` 在触碰 `Runner` 类之前，从 runtime 自有的 `DEFAULT_RUNNER_CONFIG.copy()` 基座组装配置，经 `Runner.setConfig(...)` 显式安装——配置安装不再依赖全局配置槽的写入时序。

升级到包含双侧修复的版本后，`checkpointer.type: redis` 的会话状态持久化即恢复正常。
</details>

## 延伸阅读

- [持久化存储扩展](持久化存储扩展.md)
- [A2A 开发指导](../A2A/开发指导.md)
- [Adapters 与 Handler](../Adapters与Handler.md)
- [middleware.redis API 文档](../API文档/com.openjiuwen.service/adapters/common/middleware/redis.README.md)
- [Redis 示例 README](../../../../service/agent-service-demo/example/redis/README.md)
