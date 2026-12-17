---
title: "Query request validation"
author: fujilie
id: S_01_query-request-validation
type: S
modules:
  - query-ingress
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java
  - service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/dto/QueryRequest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryWebFluxIntegrationTest.java
---

# Query request validation

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java), GitCode, 2026 (code repository).

A query request reaches the agent only when it names a conversation and carries at least one message. Both the Servlet and the reactive controller use the same check, so the outcome does not depend on the stack.

## Scope and entry point

[`QueryIngressSupport.validateAndBuild`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java) normalizes the body first, so the `message` shorthand becomes an entry in `messages`. It then checks `conversation_id` and `messages`, in that order, and only then copies tenant headers and builds a `ServeRequest`. The body type is [`QueryRequest`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/dto/QueryRequest.java).

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| `conversation_id` and a message are present | `validateAndBuild` | A valid result with a `ServeRequest` | No handler has been called |
| `conversation_id` is missing or blank | `validateAndBuild` | Status 400 with `conversation_id is required` | No handler has been called |
| Both `message` and `messages` are missing or empty | `validateAndBuild` | Status 400 with `message or messages is required` | No handler has been called |

The error body is a JSON object with a `type` field set to `error` and an `error` field holding the message. It carries no `code` field. A rejected request is safe to retry after the body is corrected because nothing has been executed.

The second check runs after normalization. A request that supplies only `message` therefore passes, and a request with an empty `messages` array is rejected instead of reaching the agent.

## Implementation and regression checks

[`QueryIngressSupport`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java) · [`QueryRequest`](../../../../service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/dto/QueryRequest.java)

- [`QueryIngressSupportValidationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java) · `missingMessageAndMessagesReturnsBadRequest`
- [`QueryIngressSupportValidationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java) · `emptyMessagesReturnsBadRequest`
- [`QueryIngressSupportValidationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java) · `messageShorthandAlonePassesValidation`
- [`QueryIngressSupportValidationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java) · `messagesPresentPassesValidation`
- [`QueryMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · `missingConversationIdReturnsBadRequest`
- [`QueryMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · `blankConversationIdReturnsBadRequestBody`
- [`QueryMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · `emptyMessageListReturnsBadRequest`
- [`QueryMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · `missingMessagesReturnsBadRequest`
- [`QueryMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · `emptyMessagesReturnsBadRequest`
- [`QueryWebFluxIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryWebFluxIntegrationTest.java) · `missingConversationIdReturnsBadRequestBody`
- [`QueryWebFluxIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryWebFluxIntegrationTest.java) · `missingMessagesReturnsBadRequestBody`

The unit tests call the validation method directly and observe the returned result. The integration tests start a server with a test handler and assert the HTTP status and body, which establishes that the controller returns the rejected result to a caller on both stacks. None of these tests uses a real model. The unit test class covers the message check only; the `conversation_id` check is established by the integration tests listed here.
