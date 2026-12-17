# Service behavior specifications

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Start from the behavior a caller can observe. Each entry links to its Java implementation and names regression methods in the owning Maven module. IDs are local to a topic directory. Use the directory and the full filename when comparing repositories. The contracts here apply only to the Java service; behavior inside Agent Core is specified in agent-core-java.

| Topic | Primary Java package | Example |
| --- | --- | --- |
| [Query ingress](query_ingress/S_01_query-request-validation.md) | [`com.openjiuwen.service.app.controller`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller) | [query](../../../service/agent-service-demo/example/query/README.md) |
| [Security](security/S_01_authorization-request-assembly.md) | [`com.openjiuwen.service.app.security`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security) | [security](../../../service/agent-service-demo/example/security/README.md) |
| [Lifecycle](lifecycle/S_01_model-configuration.md) | [`com.openjiuwen.service.app.config`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/config) | [query](../../../service/agent-service-demo/example/query/README.md) |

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

See [architecture and module boundaries](../architecture/INDEX.md) or return to the [documentation guide](../INDEX.md).
