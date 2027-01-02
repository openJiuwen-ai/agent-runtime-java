---
title: "AgentServer request handling"
author: fujilie
id: S_01_request-handling
type: S
modules:
  - agentserver
files:
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/AgentServerHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ChatExecution.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/RoutingAgentHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigRequestHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ProjectRequestHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/session/FileSessionStore.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/session/SessionMetadata.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/E2AEnterpriseFlowTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ConfigRequestHandlerTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ProjectRequestHandlerTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/session/FileSessionStoreTest.java
---

# AgentServer request handling

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository).

The AgentServer is the Java process behind the gateway: it owns the sessions of the personal edition and, with the enterprise adapters, the tenant-scoped sessions of the enterprise edition. This page states the rules a request meets after the dispatcher lets it through: who may see a session, how a chat turn runs and ends, how the session permission profile is changed and how the configuration and project RPCs are delegated. The session rules the dispatcher enforces before a handler runs are specified in [E2A protocol dispatch](../e2a_protocol/S_01_e2a-protocol-dispatch.md).

## Handlers and delegation

[`AgentServerHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/AgentServerHandler.java) implements the session, chat and history RPCs itself. It delegates the seven configuration RPCs to [`ConfigRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigRequestHandler.java), the nine project RPCs to [`ProjectRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ProjectRequestHandler.java) and the thirteen permission configuration RPCs to the permission handler, each through a private delegate that answers `METHOD_NOT_FOUND` when the wiring left the handler out. An embedder that provides no handler for a group therefore gets `METHOD_NOT_FOUND` for that group and the rest of the protocol unchanged.

## Session ownership and tenant isolation

A session records the user that created it. The owner of a session is empty, or the requesting user is empty, the request is let through; when both are present they must be equal. Rename, delete and history apply the same rule. In the enterprise edition the session store is rooted at a tenant key derived from the group, the bot and the user of the request, so two tenants that share a user identifier never see each other's directories.

## A chat turn

[`ChatExecution`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ChatExecution.java) runs one turn: it sends the frames, persists the turn, maintains the `processing` flag of the session and records how the turn ended — complete, failed or paused on an approval. [`RoutingAgentHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/RoutingAgentHandler.java) lends each request an agent and releases it when the request ends.

| Precondition | Outcome |
| --- | --- |
| The model is not configured | `MODEL_NOT_CONFIGURED`; no execution starts |
| The message carries no content | `BAD_REQUEST` |
| The session is processing or waits for an approval | The dispatcher answers `SESSION_BUSY` or `APPROVAL_PENDING` before the handler runs |
| The orchestrator throws | The turn ends with an error frame and the `processing` flag is cleared |

The end of processing is announced right before the final frame. Only the end event of a turn that leaves `is_processing=false` carries the execution-state version of the session, and the version grows with every turn of that session.

## The session permission profile

Each session carries a permission selection: a profile and a revision. [`AgentServerHandler.getSessionPermission`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/AgentServerHandler.java) answers the selection, or `default` with a `null` revision when the session has none; a read never writes. The selection takes effect when the agent of the next chat turn is assembled, so it must not change while a turn runs or waits for an approval.

| Precondition | Method | Outcome |
| --- | --- | --- |
| The session does not exist | Either | `NOT_FOUND`; the WebUI reads this code, not `SESSION_NOT_FOUND`, to learn that a session was removed |
| The envelope and the parameters name different sessions, or the channel is not `web` | Either | `BAD_REQUEST` |
| `profile` is not one of the known profiles | `set` | `BAD_REQUEST` |
| `profile` is `automatic` | `set` | `MODE_NOT_IMPLEMENTED`; agent-core has no way to approve a tool automatically |
| `revision` is present but not an integer | `set` | `PERMISSION_CONFLICT` |
| The session is processing or waits for an approval | `set` | `SESSION_BUSY` |
| The revision is not the one the session has | `set` | `PERMISSION_CONFLICT`; the comparison and the write happen under one lock on the session |

## Configuration and project RPCs

The configuration RPCs read and write the gateway's `config.yaml` under `config.lock`, keep every line outside the edited entry byte for byte and replace the file atomically. `models.get` answers an unknown id with `NOT_FOUND` and a missing id with `BAD_REQUEST`. `config.validate_model` probes the configured endpoint with the submitted values and masks the key in a failed probe.

The project RPCs keep the project registry of the workspace. The default projects of the code and ask modes are generated and never stored; they refuse rename, pin and remove. `project.create` answers a missing directory with `PROJECT_DIR_MISSING`; a conflict with an existing project of the same work mode is `CONFLICT`; restoring a visible project is a conflict as well.

## Personal memory Portal

`memory.portal.open` is a personal-edition RPC. The handler reads the
installation token already stored by the Python personal memory owner at
`<install-home>/installs/<install-id>/token`, then calls the existing
`agent-memory` `POST /portal/api/launch` endpoint with `Origin` set to the
loopback service origin and `Authorization: Bearer <token>`. When the
read-only `installs/<install-id>/install.json` record contains a project and
agent, the request carries the Python-owned `write_target` with that `space`,
`agent`, and an empty `session`; otherwise it sends `{}`. It returns
`{"status":"ready","url":"..."}` only when the
service answers 200 and the returned URL is loopback HTTP(S). A missing
installation, missing token, rejected launch, non-loopback URL, timeout, or
launcher that is not configured degrades to `portal_unavailable`; ordinary
chat turns are not failed by Portal availability.

The Java side does not copy the Python Portal page, provider registry,
installation state machine, storage, or retrieval engine. Those remain owned
by Python `agent-memory`; Java only exposes the launch boundary.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| A request names a session of another user | Any session RPC | `SESSION_NOT_FOUND` | The session is unchanged |
| A turn ends, by completion, failure or an approval pause | Chat | A closing frame; the end event carries the version | `processing` is false; the turn is persisted |
| A request of a tenant arrives with no stored tenant directory | Any | The directory is created on the first request | Later requests of the tenant reuse it |
| A session is deleted while a command runs | `session.delete` | The runtime state of the session is released | The session is gone from the listing even when the runtime cannot release it |
| `memory.portal.open` succeeds | Personal Portal launch | `status=ready` with a loopback `url` | No Portal state is created in the Java process |
| `memory.portal.open` cannot launch | Personal Portal launch | `portal_unavailable` | The turn and session state are unaffected |

## Implementation and regression checks

[`AgentServerHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/AgentServerHandler.java) · [`ChatExecution`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ChatExecution.java) · [`PendingInteraction`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java) · [`RoutingAgentHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/RoutingAgentHandler.java) · [`ConfigRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigRequestHandler.java) · [`ProjectRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ProjectRequestHandler.java) · [`FileSessionStore`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/session/FileSessionStore.java) · [`SessionMetadata`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/session/SessionMetadata.java)

- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `sessionsAreInvisibleToAnotherUser`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `tenantDirectoriesAreIsolatedEvenWhenUsersShareOneIdentifier`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `chatAnswersModelNotConfiguredWithoutStartingTheTurn`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `theEndOfProcessingCarriesAVersionThatGrowsWithEveryTurnOfTheSession`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `permissionSetRefusesARevisionThatDoesNotMatch`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `permissionSetRefusesTheAutomaticProfile`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `permissionSetRefusesWhileTheSessionIsProcessing`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `permissionMethodsAnswerNotFoundForAMissingSession`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `chatCarriesThePermissionProfileIntoTheServeRequest`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `openMemoryPortalReturnsReadyWhenThePythonMemoryServiceAcceptsTheLaunch`
- [`AgentServerHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java) · `openMemoryPortalDegradesWhenTheLauncherIsAbsentOrUnavailable`
- [`E2AEnterpriseFlowTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/E2AEnterpriseFlowTest.java) · `theTenantWorkspaceFlowGoesThroughTheWholeChain`
- [`E2AEnterpriseFlowTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/E2AEnterpriseFlowTest.java) · `sessionsOfOneTenantAreInvisibleToAnother`
- [`ConfigRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ConfigRequestHandlerTest.java) · `replaceAllKeepsEveryUntouchedLine`
- [`ConfigRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ConfigRequestHandlerTest.java) · `twoConcurrentSavesBothSucceedAndLeaveAValidFile`
- [`ConfigRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ConfigRequestHandlerTest.java) · `upsertNeverWritesTheReadOnlyFieldsTheDialogSendsBack`
- [`ProjectRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ProjectRequestHandlerTest.java) · `defaultProjectsRefuseRenamePinAndRemove`
- [`ProjectRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ProjectRequestHandlerTest.java) · `createAnswersMissingDirectoryWithProjectDirMissing`
- [`ProjectRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/ProjectRequestHandlerTest.java) · `restoreOfAVisibleProjectIsAConflict`
- [`FileSessionStoreTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/session/FileSessionStoreTest.java) · `aStaleRevisionIsRefusedAndNothingIsWritten`
- [`FileSessionStoreTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/session/FileSessionStoreTest.java) · `concurrentSetsWithOneRevisionYieldOneWinner`

These tests run the handlers against a session store and a configuration file in a temporary directory, with a scripted orchestrator in place of a model. They establish the rules a request meets and the shape of what is persisted. They do not establish the outcome of a turn against a live model, nor the behavior the WebUI shows for each error code; neither path has been exercised end to end on the Java instance yet.
