---
title: "Reset conversation"
author: fujilie
id: S_03_reset-conversation
type: S
modules:
  - query-ingress
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupport.java
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetConversationMvcController.java
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/DefaultServeOrchestrator.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupportTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/ResetConversationMvcIntegrationTest.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/orchestrator/DefaultServeOrchestratorResetTest.java
---

# Reset conversation

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupport.java), GitCode, 2026 (code repository).

A reset request ends any active stream for a conversation and asks the handler to clear the stored state of that conversation. Resetting a conversation that was never used succeeds.

## Scope and entry point

Both reset mappings in [`ResetConversationMvcController`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetConversationMvcController.java) are annotated with `@AuthorizedResource` and declare `conversationId` as the resource ID property. [`ResetIngressSupport`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupport.java) validates the body. The controller then calls `resetConversation` on [`DefaultServeOrchestrator`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/DefaultServeOrchestrator.java), which cancels the active stream first and calls `clearSession` on the handler second.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| A known `conversation_id` | `POST` to the reset endpoint | Status 200 | The stream is cancelled and the handler state is cleared |
| A `conversation_id` that was never used | `POST` to the reset endpoint | Status 200 | No change |
| `conversation_id` is missing or blank | `POST` to the reset endpoint | Status 400 with `conversation_id is required` | The handler is not called |
| The agent is not ready | `POST` to the reset endpoint | Status 503 | The handler is not called |

Cancelling the stream before clearing the session keeps an in-flight response from writing into state that is being removed. A reset is safe to repeat: a second call for the same conversation finds no active stream and clears an already empty session.

## Implementation and regression checks

[`ResetIngressSupport`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupport.java) · [`ResetConversationMvcController`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/reset/ResetConversationMvcController.java) · [`DefaultServeOrchestrator`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/DefaultServeOrchestrator.java)

- [`ResetIngressSupportTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupportTest.java) · `validConversationId`
- [`ResetIngressSupportTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/reset/ResetIngressSupportTest.java) · `missingOrBlankConversationId`
- [`ResetConversationMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/ResetConversationMvcIntegrationTest.java) · `resetClearsMultiTurnContextForSameConversationId`
- [`ResetConversationMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/ResetConversationMvcIntegrationTest.java) · `blankConversationIdReturns400WithErrorBody`
- [`ResetConversationMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/ResetConversationMvcIntegrationTest.java) · `resetUnknownConversationIdReturnsOk`
- [`ResetConversationMvcIntegrationTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/it/ResetConversationMvcIntegrationTest.java) · `resetReturns503WhenAgentNotReady`
- [`DefaultServeOrchestratorResetTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/orchestrator/DefaultServeOrchestratorResetTest.java) · `resetConversationCancelsBeforeClearSession`

The orchestrator test uses a handler double and records the order of the two calls, which establishes the cancellation-before-clear rule. The integration tests start a server with a test handler; they show the HTTP outcome but not what a production handler removes from its own store. How an authorizer evaluates the request is a separate contract, see [Authorization material assembly](../security/S_01_authorization-request-assembly.md).
