---
title: "Authorization material assembly"
author: fujilie
id: S_01_authorization-request-assembly
type: S
modules:
  - security
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestResolver.java
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilder.java
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/ResourceAuthorizationAspect.java
  - service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizedResource.java
  - service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizationRequest.java
  - service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/FineGrainedAuthorizer.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderHandlerArgsTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestResolverBodyIdTest.java
---

# Authorization material assembly

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilder.java), GitCode, 2026 (code repository).

Before an annotated controller method runs, the runtime collects the material an authorizer may need and passes it as one request. The runtime does not decide whether a request is allowed. It passes what the join point exposes and leaves the decision to the application-provided authorizer.

## Scope and entry point

[`ResourceAuthorizationAspect`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/ResourceAuthorizationAspect.java) wraps methods annotated with [`@AuthorizedResource`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizedResource.java). It calls [`AuthorizationRequestResolver.resolve`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestResolver.java), hands the resulting [`AuthorizationRequest`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizationRequest.java) to a [`FineGrainedAuthorizer`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/FineGrainedAuthorizer.java) and lets the method run only on approval. The aspect is created only when both `openjiuwen.service.security.enabled` and `openjiuwen.service.security.auth.enabled` are `true`.

[`AuthorizationRequestBuilder`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilder.java) fills the request with the resource and action from the annotation, the subject, space and tenant headers, and an extensions map.

## Extensions passed to the authorizer

| Key | Present when | Value |
| --- | --- | --- |
| `resource.id` | The matched path contains a `sessionId` variable | The path variable |
| `resource.id` | The annotation declares `resourceIdProperty` and the body carries that property | The property read from a DTO getter or parsed from a raw JSON body; a snake-case key is accepted |
| `http.args` | The controller method has at least one argument other than a servlet request or response | A map from argument position to the argument value |

A `resource.id` taken from the path wins over one taken from the body. For `http.args`, an `HttpHeaders` argument is converted to a plain multi-value map and servlet request and response objects are omitted. Other arguments are passed as they are, and a `null` argument keeps its position with a `null` value.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| A session endpoint with a path variable | `resolve` | `resource.id` holds the path variable | The authorizer decides |
| A body carries the declared property | `resolve` | `resource.id` holds the body value | The authorizer decides |
| The body lacks the property, is malformed JSON or the getter is not a string | `resolve` | No `resource.id` from the body; the request continues | The authorizer decides |
| The method takes no handler arguments | `resolve` | No `http.args` entry | The authorizer decides |
| The authorizer denies | `authorize` | `AuthorizationDeniedException`; the method does not run | No handler side effect |

Extraction failure does not stop a request. When a declared body property cannot be read, the authorizer receives a request without that `resource.id`. An authorizer that requires the ID for this endpoint must treat its absence as a denial; the runtime does not add that check.

The headers in `http.args` are a complete copy and are not filtered. This differs from [Metadata construction and header filtering](../query_ingress/S_02_metadata-and-header-filtering.md), which removes credential headers before metadata reaches the agent context. An authorizer can therefore read a credential from `http.args`, and an authorizer must not forward that map into logs or model input.

## Implementation and regression checks

[`AuthorizationRequestResolver`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestResolver.java) · [`AuthorizationRequestBuilder`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilder.java) · [`ResourceAuthorizationAspect`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/ResourceAuthorizationAspect.java) · [`AuthorizedResource`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizedResource.java) · [`AuthorizationRequest`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizationRequest.java) · [`FineGrainedAuthorizer`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/FineGrainedAuthorizer.java)

- [`AuthorizationRequestBuilderBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java) · `dtoBodyInjectsResourceIdExtension`
- [`AuthorizationRequestBuilderBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java) · `rawJsonBodyInjectsSnakeCaseResourceIdExtension`
- [`AuthorizationRequestBuilderBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java) · `blankPropertyKeepsPathExtensionsOnly`
- [`AuthorizationRequestBuilderBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java) · `malformedJsonBodyKeepsEmptyExtensions`
- [`AuthorizationRequestBuilderBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java) · `pathExtractedIdWinsOverBodyValue`
- [`AuthorizationRequestBuilderHandlerArgsTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderHandlerArgsTest.java) · `joinPointArgumentsAreSnapshottedPositionally`
- [`AuthorizationRequestBuilderHandlerArgsTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderHandlerArgsTest.java) · `servletContainerObjectsAreOmitted`
- [`AuthorizationRequestBuilderHandlerArgsTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderHandlerArgsTest.java) · `nullArgumentKeepsItsPosition`
- [`AuthorizationRequestBuilderHandlerArgsTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderHandlerArgsTest.java) · `headersArgumentIsDefensivelyCopied`
- [`AuthorizationRequestResolverBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestResolverBodyIdTest.java) · `reactiveBodyCarriedConversationIdResolvesExtension`
- [`AuthorizationRequestResolverBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestResolverBodyIdTest.java) · `reactiveBlankPropertyKeepsResourceIdAbsent`

These unit tests call the builder and resolver with constructed arguments and inspect the returned request. They establish which extensions are present and how values are shaped. They do not establish the outcome of a denial over HTTP; the [security example](../../../../service/agent-service-demo/example/security/README.md) runs that path against a deployed server. For the reset endpoint specifically, see [Reset conversation](../query_ingress/S_03_reset-conversation.md).
