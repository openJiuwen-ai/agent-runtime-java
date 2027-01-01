---
title: "E2A protocol dispatch"
author: fujilie
id: S_01_e2a-protocol-dispatch
type: S
modules:
  - e2a-protocol
files:
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/InFlightRegistry.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/OrderedStreamSender.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/E2AConstants.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/WireCodec.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestHandler.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestContext.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/http/E2AHttpController.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/OrderedStreamSenderTest.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/wire/WireCodecTest.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/http/TransportEquivalenceTest.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/http/E2AHttpUnknownPathAdviceTest.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/DependencyRuleTest.java
---

# E2A protocol dispatch

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository).

The gateway talks to the AgentServer through the E2A protocol: a JSON envelope per request, a response kind per frame and a set of named methods. This page states which methods the Java instance routes, how a request reaches its handler on both transports, the session rules the dispatcher enforces before a handler runs and the shape of an error. What a handler does with a request is specified in [AgentServer request handling](../agentserver/S_01_request-handling.md) and [Permission configuration RPCs](../harness_permissions/S_03_permission-configuration-rpcs.md).

## Method set

[`E2AConstants.PHASE_ONE_METHODS`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/E2AConstants.java) names the 39 methods of phase one: eight session and chat RPCs, two session permission RPCs, seven configuration RPCs of the settings page, nine project RPCs of the workspace and thirteen permission configuration RPCs of the settings page.

[`E2ADispatcher.dispatch`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java) routes ten further methods — `workspace.tree`, `workspace.usage`, `workspace.preview`, `workspace.entries.delete`, `workspace.download` and the five `agent_templates.*` methods — that belong to the enterprise workspace and are not part of the phase one set. It also routes the personal-edition `memory.portal.open` unary RPC. They are listed here so that a count of the switch does not disagree with the constant; their behavior is outside this page.

[`E2ARequestHandler`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestHandler.java) declares one method per RPC. The six session methods — create, list, get, rename, delete and interrupt — are abstract, because an instance without them would not be an AgentServer; `history` and `chat` are streaming methods with a channel parameter and are abstract as well. Every other method has a default that answers `METHOD_NOT_FOUND`, so an embedder implements only the RPCs it serves. The AgentServer overrides all of them.

## Two transports, one dispatcher

The WebSocket ingress and [`E2AHttpController`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/http/E2AHttpController.java), mounted under `/api/v1`, both build an [`E2ARequestContext`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestContext.java) from the request and call the same dispatcher. The controller maps a path and an HTTP verb to a method name; the context built from a path carries the same fields as the context built from a WebSocket envelope. A path under `/api/v1` that matches no mapping is answered with the gateway's failure shape rather than the framework's default 404.

| Frame kind | Status | Body |
| --- | --- | --- |
| `e2a.complete` | `succeeded` | `result` |
| `e2a.chunk` | `in_progress` | `delta` |
| `e2a.error` | `failed` | `code` is always `E2A.AGENT_ERROR`; the business code is in `details.code` |

An envelope that cannot be parsed is answered with `E2A.INVALID_JSON` and the response id `invalid-json`.

## Session rules enforced before a handler runs

The dispatcher owns the in-flight bookkeeping through [`InFlightRegistry`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/InFlightRegistry.java). The rules are the same for both transports.

| Precondition | Method | Outcome |
| --- | --- | --- |
| The server is shutting down | Any | `AGENT_EXECUTION_ERROR`; the handler is not called |
| `session_id` is missing or blank | `chat.send`, `chat.interrupt` | `BAD_REQUEST`; the handler is not called |
| The session has an active chat stream | `chat.send` | `SESSION_BUSY` |
| The session waits for an approval and the request carries no `answers` list, or its `source` does not end in `_interrupt` | `chat.send` | `APPROVAL_PENDING`; the approval stays pending |
| The request carries `answers` while an approval is pending | `chat.send` | The request is registered as a resume and reaches the handler |
| The handler refuses an interrupt | `chat.interrupt` | The handler's code and message; a cancellation mark set on the active request is cleared, so the request keeps running |
| The handler accepts an interrupt | `chat.interrupt` | The pending approval is dropped; the answer carries `accepted` and `cancelled` |
| `memory.portal.open` reaches a handler without a personal Portal launcher | Unary | `portal_unavailable` |
| A unary handler throws | Unary | `AGENT_EXECUTION_ERROR` with the exception message |
| The handler returns without closing a history stream | `history.get` | The channel is closed by the dispatcher |

Streamed frames are written through [`OrderedStreamSender`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/OrderedStreamSender.java), which keeps the order of the frames the handler wrote and numbers them from 0. A handler's own sequence numbers are overwritten.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| A method outside every routed set | Dispatch | `METHOD_NOT_FOUND` | No in-flight entry |
| A method the handler does not override | Dispatch | `METHOD_NOT_FOUND` | No in-flight entry |
| A second `chat.send` on a busy session | Dispatch | `SESSION_BUSY` | The first stream continues |
| The stream is cancelled while a handler is running | Dispatch | The handler sees the cancellation through the channel | The stream is closed and the session released |
| The handler closes the channel and then throws | Dispatch | The failure is logged and not sent | The session is released |

A stream that ended, by completion, failure or an approval pause, releases its session; a session whose stream was never closed would keep answering `SESSION_BUSY`.

## Implementation and regression checks

[`E2ADispatcher`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java) · [`InFlightRegistry`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/InFlightRegistry.java) · [`OrderedStreamSender`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/OrderedStreamSender.java) · [`E2AConstants`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/E2AConstants.java) · [`WireCodec`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/WireCodec.java) · [`E2ARequestHandler`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestHandler.java) · [`E2ARequestContext`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestContext.java) · [`E2AHttpController`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/http/E2AHttpController.java)

- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_unknownMethod_answersMethodNotFound`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_unarySuccess_answersCompleteWithResult`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_memoryPortalOpen_reachesTheHandlerAsAUnaryRpc`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_secondChatOnBusySession_answersSessionBusy`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_chatWithoutAnswersWhileApprovalPending_answersApprovalPending`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_chatWithAnswersWhileApprovalPending_reachesHandler`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_interruptHandlerFails_keepsRequestRunning`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_interruptDropsApproval_nextChatIsPlainRequest`
- [`OrderedStreamSenderTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/OrderedStreamSenderTest.java) · `execute_framesFromSeveralThreads_writtenOnceEachAndInOrder`
- [`OrderedStreamSenderTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/OrderedStreamSenderTest.java) · `execute_actionThrows_keepsLaterFrames`
- [`WireCodecTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/wire/WireCodecTest.java) · `error_businessCode_placesCodeAtBodyDetails`
- [`WireCodecTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/wire/WireCodecTest.java) · `invalidJson_any_usesInvalidJsonResponseId`
- [`WireCodecTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/wire/WireCodecTest.java) · `truthy_pythonSemantics_followsPythonTruthiness`
- [`TransportEquivalenceTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/http/TransportEquivalenceTest.java) · `context_sameChatRequest_matchesWebSocketContext`
- [`TransportEquivalenceTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/http/TransportEquivalenceTest.java) · `context_pathSessionId_overridesBody`
- [`E2AHttpUnknownPathAdviceTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/http/E2AHttpUnknownPathAdviceTest.java) · `anUnmappedPathUnderThePrefixAnswersTheGatewayFailureShape`
- [`DependencyRuleTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/DependencyRuleTest.java) · `scan_mainSources_noAgentCoreImport`
- [`DependencyRuleTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/DependencyRuleTest.java) · `scan_mainSources_onlyAllowedImports`

These tests drive the dispatcher, the codec and the controller with constructed contexts and inspect the frames that come out. They establish routing, the session rules and the equivalence of the two contexts. They do not establish the behavior against a running gateway over a WebSocket; that path has not been exercised end to end on the Java instance yet.
