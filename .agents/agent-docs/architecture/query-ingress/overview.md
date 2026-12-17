# Follow a query request

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

The Servlet controller [`QueryMvcController`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryMvcController.java) and the reactive controller [`QueryWebFluxController`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryWebFluxController.java) share the validation in [`QueryIngressSupport`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java). Both then delegate to a `ServeOrchestrator`. The controller decides whether a request is well formed. It does not decide what the agent does.

```mermaid
flowchart LR
    REQ["POST /v1/query"] --> VAL["QueryIngressSupport.validateAndBuild"]
    VAL -->|"400 error object"| REJ["Rejected response"]
    VAL -->|"ServeRequest"| ORCH["ServeOrchestrator"]
    ORCH --> HANDLER["AgentHandler"]
    HANDLER --> RESP["QueryResponse or QueryChunk stream"]
```

## Three owners to identify

| Owner | Lifetime | Failure to probe |
| --- | --- | --- |
| Controller and validation helpers | Per request, stateless | A missing field accepted here reaches the agent and fails as a server error. |
| Orchestrator | Application singleton | A second call on the same conversation while a stream is active. |
| Handler | Application singleton, state per conversation | A cleared conversation that still returns earlier context. |

A validation failure returns a JSON object with `type` and `error` fields and no `code` field. See [Query request validation](../../specs/query_ingress/S_01_query-request-validation.md) for the exact messages and the order in which they are produced.

## Trace a rejection

1. Start with the request body. The fields `conversation_id` and `message` or `messages` are checked before any handler is called.
2. For a rejected header, follow [Metadata construction and header filtering](../../specs/query_ingress/S_02_metadata-and-header-filtering.md) and compare the lower-cased name against the excluded set.
3. For an authorized endpoint, continue to [Authorization material assembly](../../specs/security/S_01_authorization-request-assembly.md) and inspect the extensions an authorizer receives.

The [HTTP conversation guide](../../../../documents/zh/2.开发指南/HTTP对话面.md) describes the same endpoints for service developers.
