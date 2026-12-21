# Follow an authorization check

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

A controller method annotated with [`@AuthorizedResource`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizedResource.java) is wrapped by [`ResourceAuthorizationAspect`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/ResourceAuthorizationAspect.java). The aspect builds an [`AuthorizationRequest`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizationRequest.java) from the join point, passes it to the configured [`FineGrainedAuthorizer`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/FineGrainedAuthorizer.java) and lets the method run only on approval.

```mermaid
flowchart LR
    M["Annotated controller method"] --> RES["AuthorizationRequestResolver"]
    RES --> REQ["AuthorizationRequest with extensions"]
    REQ --> AUTHZ["FineGrainedAuthorizer"]
    AUTHZ -->|"allow"| RUN["Method proceeds"]
    AUTHZ -->|"deny"| DENIED["AuthorizationDeniedException"]
```

## Two responsibilities to keep apart

| Responsibility | Owner | What it must not do |
| --- | --- | --- |
| Collect material | Runtime aspect and resolver | Decide whether a request is allowed. |
| Decide | Application-provided authorizer | Rely on a field the runtime does not guarantee to supply. |

The runtime passes what the join point exposes and does not classify it. When a declared body property cannot be extracted, the request continues without a `resource.id` extension. An authorizer that requires that ID must reject its absence itself. See [Authorization material assembly](../../specs/security/S_01_authorization-request-assembly.md) for the extension keys and the fail-open boundary.

## Trace a denial

1. Confirm the endpoint carries the annotation and that both `openjiuwen.service.security.enabled` and `openjiuwen.service.security.auth.enabled` are `true`. [`AuthAutoConfiguration`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/autoconfigure/AuthAutoConfiguration.java) creates the aspect only when both properties match.
2. Inspect the extensions the resolver produced for the actual argument types of that controller method.
3. Read the authorizer's decision path for the missing key that caused the denial.

The [security example](../../../../service/agent-service-demo/example/security/README.md) shows a deployment with a custom authorizer.
