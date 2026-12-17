---
title: Authorizers receive body identifiers and handler arguments
author: fujilie
id: F_20261210_authorizer-handler-arguments
type: F
modules:
  - security
commit: 144625b4ab7bd6723d9c4e466e20db93be785507
issue: https://gitcode.com/openJiuwen/agent-runtime-java/issues/151
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilder.java
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestResolver.java
  - service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizedResource.java
  - service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/paths/AgentServicePaths.java
---

# Authorizers receive body identifiers and handler arguments

> Change · openJiuwen contributors, [144625b4a](https://gitcode.com/openJiuwen/agent-runtime-java/commit/144625b4ab7bd6723d9c4e466e20db93be785507), GitCode, 2026-12-10 (code repository).

An authorizer deciding a reset or query request could see only the subject and the resource name. It can now read the target conversation and every argument of the controller method. The runtime passes this material without interpreting it.

## Capability and caller

An endpoint annotated with `@AuthorizedResource(resourceIdProperty = "conversationId")` exposes the body's conversation ID to the authorizer under `resource.id`. Every annotated endpoint additionally exposes the controller method arguments under `http.args`. No configuration enables or disables either extension; both are present whenever the described material exists.

## Evidence and limits

[Authorization material assembly](../../specs/security/S_01_authorization-request-assembly.md) holds the current contract and lists the regression methods.

[`AuthorizationRequestBuilder`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilder.java) · [`AuthorizationRequestResolver`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/AuthorizationRequestResolver.java) · [`AuthorizedResource`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/AuthorizedResource.java) · [`AgentServicePaths`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/paths/AgentServicePaths.java)

- [`AuthorizationRequestBuilderBodyIdTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderBodyIdTest.java) · `dtoBodyInjectsResourceIdExtension`
- [`AuthorizationRequestBuilderHandlerArgsTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/security/AuthorizationRequestBuilderHandlerArgsTest.java) · `joinPointArgumentsAreSnapshottedPositionally`

The unit tests construct join point arguments by hand and inspect the built request. An authorizer that needs to reject a request because its resource ID is missing must add that check itself; extraction failure does not stop the request. The `http.args` keys are argument positions unless the module is compiled with `-parameters`. The headers inside `http.args` are not filtered.

[More history](../../DOCUMENT_HISTORY_INDEX.md)
