# Service behavior specifications

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Start from the behavior a caller can observe. Each entry links to its Java implementation and names regression methods in the owning Maven module. IDs are local to a topic directory. Use the directory and the full filename when comparing repositories. The contracts here apply only to the Java service; behavior inside Agent Core is specified in agent-core-java.

| Topic | Primary Java package | Example |
| --- | --- | --- |
| [Query ingress](query_ingress/S_01_query-request-validation.md) | [`com.openjiuwen.service.app.controller`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller) | [query](../../../service/agent-service-demo/example/query/README.md) |
| [Security](security/S_01_authorization-request-assembly.md) | [`com.openjiuwen.service.app.security`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security) | [security](../../../service/agent-service-demo/example/security/README.md) |
| [Lifecycle](lifecycle/S_01_model-configuration.md) | [`com.openjiuwen.service.app.config`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/config) | [query](../../../service/agent-service-demo/example/query/README.md) |
| [E2A protocol](e2a_protocol/S_01_e2a-protocol-dispatch.md) | [`com.openjiuwen.service.e2a`](../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a) | [AgentServer request handling](agentserver/S_01_request-handling.md) |
| [AgentServer](agentserver/S_01_request-handling.md) | [`com.openjiuwen.service.server`](../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server) | [E2A protocol dispatch](e2a_protocol/S_01_e2a-protocol-dispatch.md) |
| [Harness permissions](harness_permissions/S_01_permission-layer-composition.md) | [`com.openjiuwen.service.server.agent`](../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent) | [Architecture: tool-call permissions](../architecture/harness-permissions/overview.md) |

## Query ingress

Request validation, metadata construction and the reset endpoint. The controllers parse transport payloads and delegate to a `ServeOrchestrator`.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Query request validation](query_ingress/S_01_query-request-validation.md) | `QueryIngressSupport` | `agent-service-app` |
| 02 | [Metadata construction and header filtering](query_ingress/S_02_metadata-and-header-filtering.md) | `QueryIngressSupport` | `agent-service-app` |
| 03 | [Reset conversation](query_ingress/S_03_reset-conversation.md) | `ResetIngressSupport` | `agent-service-app` |

## Security

Authorization material, authorizer decision points, external authentication and TLS.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Authorization material assembly](security/S_01_authorization-request-assembly.md) | `AuthorizationRequestResolver` | `agent-service-app` |

## Lifecycle

Startup validation, handler readiness, shutdown and stream interruption.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Model configuration resolution](lifecycle/S_01_model-configuration.md) | `LlmConfigResolver` | `agent-service-app` |

## E2A protocol

The wire protocol between the gateway and the AgentServer: method set, frame kinds, the session rules enforced before a handler runs and the equivalence of the two transports.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [E2A protocol dispatch](e2a_protocol/S_01_e2a-protocol-dispatch.md) | `E2ADispatcher` | `agent-service-e2a` |

## AgentServer

The AgentServer instance behind the gateway: session ownership, chat turns, the session permission profile and the configuration and project RPCs.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [AgentServer request handling](agentserver/S_01_request-handling.md) | `AgentServerHandler` | `agent-service-server` |

## Harness permissions

The policy a tool call is decided under: the three permission layers and their composition, the decisions of the permission rail and the approval actions, and the permission configuration RPCs of the settings page.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Permission layer composition](harness_permissions/S_01_permission-layer-composition.md) | `PermissionLayers` | `agent-service-server` |
| 02 | [Permission rail decisions](harness_permissions/S_02_permission-rail-decisions.md) | `HarnessPermissionRail` | `agent-service-adapters-agentcore`, `agent-service-server`, `agent-service-e2a` |
| 03 | [Permission configuration RPCs](harness_permissions/S_03_permission-configuration-rpcs.md) | `PermissionRequestHandler` | `agent-service-server` |

See [architecture and module boundaries](../architecture/INDEX.md) or return to the [documentation guide](../INDEX.md).
