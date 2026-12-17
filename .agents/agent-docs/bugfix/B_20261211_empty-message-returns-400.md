---
title: A request without a message failed with 500 instead of 400
author: fujilie
id: B_20261211_empty-message-returns-400
type: B
modules:
  - query-ingress
commit: 4a865158ecbc891a3611467bf178eebbe4dce4aa
issue: https://gitcode.com/openJiuwen/agent-runtime-java/issues/157
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryWebFluxIntegrationTest.java
---

# A request without a message failed with 500 instead of 400

> Change · openJiuwen contributors, [4a865158e](https://gitcode.com/openJiuwen/agent-runtime-java/commit/4a865158ecbc891a3611467bf178eebbe4dce4aa), GitCode, 2026-12-11 (code repository).

A query request must carry a message. When both `message` and `messages` were missing, the service accepted the request and failed while executing it, returning a server error. The request is now rejected with status 400 before the handler is called.

## Reproduction and cause

Send `POST /v1/query` with a JSON object body that has a `conversation_id` and neither `message` nor `messages`. The expected result is a client error that names the missing field. The observed result was status 500 with an agent execution failure. Over SSE the response was a 200 status carrying an error event.

Validation checked only `conversation_id`. Normalization turned the absent message into an empty message list and left it in place, so the request passed validation and reached the agent. The agent received no user input and threw an exception, which the ingress reported as a failure of the agent.

## Correction and regression

Validation now rejects a request whose message list is empty after normalization. The message follows the existing shape for a rejected request. [Query request validation](../specs/query_ingress/S_01_query-request-validation.md) holds the current contract.

[`QueryIngressSupport`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java) · [`QueryIngressSupportValidationTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java) · [`QueryMvcIntegrationTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · [`QueryWebFluxIntegrationTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryWebFluxIntegrationTest.java)

- [`QueryIngressSupportValidationTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportValidationTest.java) · `missingMessageAndMessagesReturnsBadRequest`
- [`QueryMvcIntegrationTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryMvcIntegrationTest.java) · `emptyMessageListReturnsBadRequest`
- [`QueryWebFluxIntegrationTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/QueryWebFluxIntegrationTest.java) · `missingMessagesReturnsBadRequestBody`

One existing test asserted the previous behavior: an empty message list produced a successful turn. It was rewritten to expect status 400. A caller that relied on an empty request reaching the agent now receives a 400 response instead.
