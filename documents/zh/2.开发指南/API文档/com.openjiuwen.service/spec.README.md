# com.openjiuwen.service.spec

**agent-service-spec** 模块：纯 Java 契约层，**无** Spring 依赖。被 `app` 与 `adapters` 共同依赖。

## 包结构

| 子包 | 内容 |
| --- | --- |
| `spec.paths` | `AgentServicePaths`（REST 路径）、`A2AServicePaths`（A2A 路径） |
| `spec.dto` | `QueryRequest`、`QueryResponse`、`QueryChunk`、`HealthResponse`、`ResetConversationRequest/Response`、`ServeRequest` |
| `spec.spi` | `AgentHandler`、`ServeOrchestrator`、`QueryStreamObserver` |
| `spec.lifecycle` | `AgentInitHook`、`AgentShutdownHook`、`AgentInterruptHandler`、`AgentReadiness`、`AgentServiceIdentity` 等 |
| `spec.security` | 入站/出站安全契约：`TlsMaterial`、`FineGrainedAuthorizer`、`@AuthorizedResource`、`ExternalAuthenticator`、`AuthMaterial` 等 |

## 安全 SPI（`spec.security`）

| 类型 | 用途 |
| --- | --- |
| `TlsMaterial` | TLS keystore/truststore 材料（入站 #24 与出站 #25 `ref: global` 共用） |
| `FineGrainedAuthorizer` | 入站细粒度鉴权 SPI；`authorize(AuthorizationRequest)` → `AuthorizationResult` |
| `@AuthorizedResource` | Controller 方法标注 `resource` / `action` / `resourceIdProperty`（body 携带资源 ID 的属性名，声明后注入 `extensions["resource.id"]`，Issue #151） |
| `AuthorizationRequest` / `AuthorizationResult` | 鉴权请求与允许/拒绝结果；extensions 携带 `resource.id`（路径/body 提取）与 `http.args`（join point 全参数快照，Issue #151） |
| `ExternalAuthenticator` | 出站鉴权 SPI；`authenticate(ExternalTargetRef, ExternalAuthConfig)` → `AuthMaterial` |
| `AuthMaterial` | 出站 HTTP headers / query 叠加物 |
| `ExternalTargetRef` / `ExternalAuthConfig` | 出站目标与 auth 配置快照 |
| `ExternalAuthenticationException` | 出站鉴权失败 |

详见 [安全加固](../../开发与扩展/安全加固.md)。

## SPI 要点

### AgentHandler

执行后端适配入口。实现类位于 `agent-service-adapters-*` 或业务 `@Bean`。

```java
public interface AgentHandler {
    QueryResponse query(ServeRequest request);
    void streamQuery(ServeRequest request, QueryStreamObserver observer);
    void clearSession(String conversationId);
    // start() / stop() omitted for brevity
}
```

### ServeOrchestrator

编排入口；默认实现 `DefaultServeOrchestrator`（`agent-service-app`）。A2A 激活时 `A2AEnabledServeOrchestrator` 替代。

- `query(ServeRequest)` 聚合非流式结果
- `streamQuery(ServeRequest, QueryStreamObserver)` 流式回调
- `cancelActive(String conversationId)` 取消活动流
- `resetConversation(String conversationId)` 取消+清理会话

### QueryStreamObserver

流式回调：`onNext(QueryChunk)`、`onError`、`onComplete`、`isCancelled`。

## DTO 要点

### QueryRequest

对外 HTTP 请求体；`normalizeMessages()` 将 `message` 简写转为 `messages` 列表。

```java
public class QueryRequest {
    List<Map<String, Object>> messages;
    String conversationId;
    String userId;
    String spaceId;
    String tenantId;
    boolean stream;
    String message;  // shorthand → normalized to messages
}
```

### ServeRequest

编排层内部对象；由 Controller 从 `QueryRequest` 或 A2A Protocol Adapter 构建。

```java
public class ServeRequest {
    String conversationId;
    List<Map<String, Object>> messages;
    String userId;
    String spaceId;
    String tenantId;
    boolean stream;
    Map<String, Object> metadata;  // ★ 协议元数据透传（A2A params.metadata / REST headers+body）
}
```

### A2AServicePaths

A2A 专用路径常量：

```java
public static final String WELL_KNOWN_AGENT_CARD = "/.well-known/agent-card.json";
public static final String A2A_JSONRPC = "/a2a/";
public static final String A2A_WELL_KNOWN_CARD = "/a2a/.well-known/agent-card.json";
```

## A2A 中断机制

Agent 触发 A2A Tool 调用时，AgentHandler 产生 `a2a_interrupt` 类型的 `QueryChunk`：

```java
new QueryChunk("a2a_interrupt", Map.of(
    "agentName", "hotel-agent",
    "interruptRequest", Map.of("message", "...")
));
```

Orchestrator 检测到此 chunk 后调远端 Agent，根据结果决定 resume 或关闭 SSE。详细流程见 [A2A 开发指导](../../A2A/开发指导.md)。

## HealthResponse

`process_up`、`agent_loaded` 与 Python `AgentApp` 探针语义对齐。

## Maven 坐标

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-service-spec</artifactId>
    <version>0.1.1.post1</version>
</dependency>
```

## 源码路径

`service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/`

## 可信输入轮扩展

宿主可注册一个 Spring `ServeInputBoundaryFactory` Bean。Runtime 在可执行请求完成准备后为这条输入创建一个进程内 `ServeInputBoundary`，通过 `ServeRequest.getInputTurnContext()` 向同轮续跑传递。该字段不参与序列化、反序列化或日志输出。每条排队后实际执行的新用户输入都会单独调用工厂。后台回调和未获准入的请求不创建轮次。

`ServeInputBoundary.finish` 接收 `COMPLETED`、`WAITING_INPUT`、`FAILED` 或 `CANCELLED`。A2A 由现有任务发射器确认结果，或由运行时接受等待并取得下一条已排队输入后结算。客户端断流不产生执行取消。监听器负责按业务需要持久化，扩展不改变现有 HTTP、SSE 或 A2A 协议结构。
