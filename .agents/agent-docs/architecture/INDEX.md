# Java module boundaries

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

The Maven reactor root for code is the [service POM](../../../service/pom.xml). The root POM manages versions only. Dependency direction is one-way: `spec` → `adapters` → `app`. A controller never calls an Agent Core `Runner`; it delegates to a `ServeOrchestrator`.

```mermaid
flowchart TD
    EXT["Agent Core and vendor SDKs"] --> AC["adapters-agentcore"]
    EXT --> CM["adapters-common"]
    SPEC["spec"] --> CM
    SPEC --> AC
    CM --> AC
    SPEC --> APP["app"]
    CM --> APP
    AC --> DEMO["demo and example apps"]
    APP --> DEMO
```

The arrows show Maven dependencies declared in each module's POM. `app` does not depend on `adapters-agentcore`; an application that wants the Agent Core handler adds that adapter itself. The [architecture rules](../../../.claude/rules/architecture.md) list the forbidden edges.

The AgentServer instance adds two modules to the picture. `agent-service-e2a` depends on `spec` only: it encodes and routes the E2A protocol and never imports agent-core, which its `DependencyRuleTest` enforces. `agent-service-server` depends on `app` and on `adapters-agentcore`; it is the one place that may build `HarnessOptions`, so it owns the wiring between the protocol, the SDK orchestrator and the permission rail. Neither module is reachable from `app`, `adapters-common` or `spec`.

```mermaid
flowchart TD
    SPEC["spec"] --> E2A["agent-service-e2a"]
    SPEC --> APP["app"]
    CM["adapters-common"] --> APP
    AC["adapters-agentcore"] --> SERVER["agent-service-server"]
    APP --> SERVER
    E2A --> SERVER
```

| Area | Production package | Read next |
| --- | --- | --- |
| Service contracts | [`spec / com.openjiuwen.service.spec`](../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec) | [Query request validation](../specs/query_ingress/S_01_query-request-validation.md) |
| Query ingress | [`app / com.openjiuwen.service.app.controller`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller) | [Metadata construction and header filtering](../specs/query_ingress/S_02_metadata-and-header-filtering.md) |
| Security | [`app / com.openjiuwen.service.app.security`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security) | [Authorization material assembly](../specs/security/S_01_authorization-request-assembly.md) |
| Lifecycle | [`app / com.openjiuwen.service.app.lifecycle`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/lifecycle) | [Model configuration resolution](../specs/lifecycle/S_01_model-configuration.md) |
| Agent Core binding | [`adapters-agentcore / com.openjiuwen.service.adapters.agentcore`](../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore) | [Agent Core dependency](../../../documents/zh/2.开发指南/Agent%20Core%20依赖.md) |
| Middleware and external calls | [`adapters-common / com.openjiuwen.service.adapters.common`](../../../service/agent-service-adapters/agent-service-adapters-common/src/main/java/com/openjiuwen/service/adapters/common) | [External services](../../../documents/zh/2.开发指南/开发与扩展/外部服务.md) |
| E2A protocol | [`agent-service-e2a / com.openjiuwen.service.e2a`](../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a) | [E2A protocol dispatch](../specs/e2a_protocol/S_01_e2a-protocol-dispatch.md) |
| AgentServer instance | [`agent-service-server / com.openjiuwen.service.server`](../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server) | [AgentServer request handling](../specs/agentserver/S_01_request-handling.md) |
| Tool-call permissions | [`agent-service-server / com.openjiuwen.service.server.agent`](../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent) and [`adapters-agentcore / ...harness.rails`](../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails) | [Tool-call permissions](harness-permissions/overview.md) |

## Follow an execution

- [Query ingress](query-ingress/overview.md) traces one request from the controller through validation to the handler, and names where a 400 is produced.
- [Security](security/overview.md) traces the authorization aspect around an annotated controller method and states what an authorizer receives.
- [Tool-call permissions](harness-permissions/overview.md) follows a tool call through the permission rail and states where a remembered approval is written.

## Mapping conventions

[MODULES.yaml](MODULES.yaml) lists the logical topics. [DOCUMENT_MODULE_MAP.yaml](DOCUMENT_MODULE_MAP.yaml) maps specification directories under `agent-docs` to their primary Java roots. These are starting points. A specification's `files` field records all of its concrete implementation and test paths, including cross-module references.

Browse [all specifications](../specs/INDEX.md) or the [documentation guide](../INDEX.md).
