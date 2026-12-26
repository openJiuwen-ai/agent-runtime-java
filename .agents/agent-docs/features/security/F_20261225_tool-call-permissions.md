---
title: Tool calls pass through three permission layers, four approval actions and thirteen policy RPCs
author: fujilie
id: F_20261225_tool-call-permissions
type: F
modules:
  - harness-permissions
  - e2a-protocol
  - agentserver
commit: 2490bf1d7ead8254f263505a0a10ccb4f9ded435
issue: https://gitcode.com/openJiuwen/agent-runtime-java/issues/167
files:
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentGuardMode.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactory.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRail.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestHandler.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/E2AConstants.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/AgentServerHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ChatExecution.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileEditor.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionRequestHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionSectionWriter.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/YamlScalars.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/AgentServerConfiguration.java
---

# Tool calls pass through three permission layers, four approval actions and thirteen policy RPCs

> Change · openJiuwen contributors, [2490bf1d7](https://gitcode.com/openJiuwen/agent-runtime-java/commit/2490bf1d7ead8254f263505a0a10ccb4f9ded435), GitCode, 2026-12-25 (code repository).

A tool call was checked against one policy that the process read once. An approval offered yes or no, and a user could not change any level without editing a file by hand. A call is now judged against global, user and session layers, an approval offers four actions, and the settings page reads and writes the layers through thirteen RPCs.

## Capability and caller

`HarnessPermissionRail` decides every call of the tools it intercepts. The decision comes from `PermissionLayers.effective`, which composes the built-in base policy, the `permissions` section of `config.yaml`, the user file beside it and the session file of the conversation. A deny of the global or user layer is never lifted. A call that needs confirmation interrupts the turn; `PendingInteraction.visibleEvent` publishes the four actions, and the answer is resolved to `allow_once`, `session_allow`, `always_allow` or `reject`. A remembered choice reaches the host through `HarnessOptions.permissionDecisionSink` when the rail lets the call pass. `AgentGuardRail` joins the built-in rails in `HarnessAgentFactory.defaultRails`; `HarnessAgentGuardMode` reads `AGENT_GUARD_MODE` and defaults to `enforce`. The E2A dispatcher routes the thirteen `permissions.*` methods and refuses a chat request that arrives while an approval is pending unless it carries answers.

## Evidence and limits

The current contracts are [Permission layer composition](../../specs/harness_permissions/S_01_permission-layer-composition.md), [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md), [Permission configuration RPCs](../../specs/harness_permissions/S_03_permission-configuration-rpcs.md), [E2A protocol dispatch](../../specs/e2a_protocol/S_01_e2a-protocol-dispatch.md) and [AgentServer request handling](../../specs/agentserver/S_01_request-handling.md). The choice among the designs is recorded in [AgentServer permission policy](../../designs/active/D_20261224_agentserver-permission-policy.md). They list every regression method.

[`HarnessPermissionRail`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRail.java) · [`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) · [`PermissionCompose`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java) · [`PermissionRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionRequestHandler.java) · [`PendingInteraction`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java) · [`E2ADispatcher`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java)

- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `railInterceptsBashAndEveryConfiguredTool` · `prohibitedShellCommandIsRejectedWithoutAsking` · `shellCommandNeedingApprovalInterruptsWithARiskContext`
- [`HarnessAgentFactoryTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactoryTest.java) · `wiresTheBuiltInRailsInProductOrder`
- [`HarnessAgentGuardModeTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentGuardModeTest.java) · `anUnsetOrUnreadableEnvironmentVariableMeansEnforce` · `theOffModeSwitchesEveryDefenseOff`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `aConfigurationSectionWinsOverTheBasePolicyForTheKeysItNames` · `aRuleOfTheSectionReplacesTheBaseRuleOfTheSameId`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `aDenyOfTheGlobalOrUserLayerIsNeverLifted` · `aSessionAllowRelaxesAGlobalAsk`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `toolsUpdateMergesOneLevelIntoTheFileAndAnswersTheWholeMap` · `toolsUpdateWithALevelThatIsNotAllowedIsABadRequestAndChangesNothing`
- [`PermissionSectionWriterTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) · `theSectionIsReplacedAndEveryLineOutsideItStays` · `rulesRenderAsBlockStyleItemsAndReloadAsTheSameMaps`
- [`PendingInteractionTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PendingInteractionTest.java) · `thePersonalEditionOffersTheFourActionsInTheVocabularyOfTheReferenceImplementation` · `anAnswerTheVocabularyDoesNotKnowRefusesTheCall`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_sessionPermission_reachesTheHandlerInsteadOfMethodNotFound`

The unit tests hand the rail a policy and a call and inspect the decision, the event and the files that result. The approval path over WebSocket and the settings page in a browser were not exercised end to end for this change. The rail does not write a file; a host that ignores `permissionDecisionSink` loses the remembered choice when the turn ends. The global layer keeps `bash: ask` from the base policy when `config.yaml` has no `permissions` section, which differs from the reference implementation on purpose. The enterprise edition does not write permissions: `permissions.policy.set` answers `FORBIDDEN`, and the other twelve methods do not reach the AgentServer of the enterprise edition.

[More history](../../DOCUMENT_HISTORY_INDEX.md)
