---
title: "Permission rail decisions"
author: fujilie
id: S_02_permission-rail-decisions
type: S
modules:
  - harness-permissions
files:
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRail.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactory.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/AgentServerConfiguration.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java
  - service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactoryTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PendingInteractionTest.java
  - service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java
---

# Permission rail decisions

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository). The classes this page describes are not committed yet; the source line will name the commit that adds them.

Every tool call of an agent built by the harness passes a permission rail before it runs. This page states which tools the rail intercepts, how it decides, what the user is asked and how an answer that asks to be remembered reaches the permission files. Where the policy comes from is specified in [Permission layer composition](S_01_permission-layer-composition.md).

## Interception

[`HarnessPermissionRail`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRail.java) registers a typed before-tool-call hook with the framework and intercepts three groups of tools: the shell tool `bash`, the external-script tool `run_external_script`, which is intercepted defensively and never registered, and every tool a policy names. The intercepted set is fixed when the rail is built. A tool that only a later policy names is not intercepted afterwards, so a policy provider must return a policy that names every tool any layer may restrict.

## Decision

The rail reads the policy for the conversation on every call. A policy provider, set through [`HarnessOptions.Builder.permissionPolicyFactory`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java), wins over the two other sources: the rail asks it for the policy with the conversation id of the call. Otherwise an external policy body replaces the built-in one, and without either the built-in `harness-permissions.yaml` applies.

| Policy | Outcome |
| --- | --- |
| `enabled` is not `true` | Every tool call runs without asking. A prohibited shell command is still refused. |
| The tool is at `deny`, or a shell rule matches a prohibited pattern | The call is refused without asking. |
| The tool is at `ask`, or a shell rule needs approval | The turn interrupts with an approval request. |
| The tool is at `allow`, or no rule matches | The call runs. |
| The tool is not named by the policy and is not the shell or external-script tool | The call runs; the rail does not intercept it. |

A session of the personal edition that chose the full-access profile runs with `enabled` set to `false`, whatever the layers say; the choice is the session's and nothing below it lifts it. [`AgentServerConfiguration.assemble`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/AgentServerConfiguration.java) applies that by wrapping the composed policy in the provider it hands to the factory.

## The approval request and the four actions

An approval interrupts the turn. [`PendingInteraction`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java) holds the interrupt while it waits and describes it to the gateway in the vocabulary of the reference implementation's `permission_options.py`:

| Action | Effect | Offered in |
| --- | --- | --- |
| `allow_once` | The call runs once; nothing is remembered. | Both editions |
| `session_allow` | The call runs and the tool is allowed for the rest of the conversation. | Both editions |
| `always_allow` | The call runs and the tool is allowed in every conversation. | Personal edition only |
| `reject` | The call is refused. | Both editions |

The request carries the digest of the tool arguments the user is asked about, computed the way the reference implementation computes it, so the user approves what the model actually sent. The list of file accesses the call would make is empty in this phase. [`E2ADispatcher.chat`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java) owns the gate: while an approval is pending, a `chat.send` that carries no `answers` list, or whose `source` does not end in `_interrupt`, is answered with `APPROVAL_PENDING` and never reaches the handler; a request that carries the answers resumes the paused turn. `chat.interrupt` drops the pending approval, so the next request is a plain message.

## Remembered decisions

The rail writes no file. When an allowing answer lets the resumed call through, it reports a `session_allow` or `always_allow` decision to the sink set through [`HarnessOptions.Builder.permissionDecisionSink`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java), with the conversation id and the tool name. The instance implements the sink: [`AgentServerConfiguration.remember`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/AgentServerConfiguration.java) writes a `session_allow` into the session layer of the conversation and an `always_allow` into the user layer. The sink never influences the decision. An exception it throws is logged and swallowed; the call was allowed, and a decision that could not be stored is asked for again next time.

The rail also writes the decision under the key `permission_remember` of the callback context, so a host that resumes the turn itself can read it there.

## Wiring

[`HarnessAgentFactory.defaultRails`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactory.java) adds the rails in a fixed order: the two prompt rails, the stream-event rail, `SysOperationRail`, `SkillUseRail`, `SecurityRail`, the AgentGuard rail unless its mode is `off`, and then the permission rail. An additional rail of a type already present is not added twice.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| The policy is disabled | Tool call at any level | The call runs | No interrupt |
| The tool is at `deny` | Tool call | The call is refused | No interrupt |
| The user answers `reject` or an alias | Resumed call | The call is refused | Nothing is remembered |
| The user answers `allow_once` | Resumed call | The call runs | Nothing is remembered |
| The user answers `session_allow` | Resumed call | The call runs; the session layer gains an `allow_tools` entry | The next call of the tool is not asked about |
| The user answers `always_allow` | Resumed call | The call runs; the user layer gains an `allow_tools` entry | The tool is allowed in every conversation |
| An approval is pending and `chat.send` carries no `answers` | Dispatch | `APPROVAL_PENDING` | The approval stays pending |
| An approval is pending and `chat.send` carries `answers` | Dispatch | The request reaches the handler and resumes the paused turn | The approval is consumed |
| An approval is pending and `chat.interrupt` arrives | Dispatch | The interrupt is accepted | The approval is dropped; the next `chat.send` is a plain message |
| The sink throws | Resumed call | The call runs; a WARN is logged | The decision is not stored |

## Implementation and regression checks

[`HarnessPermissionRail`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRail.java) · [`HarnessOptions`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java) · [`HarnessAgentFactory`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactory.java) · [`PendingInteraction`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java) · [`E2ADispatcher`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java) · [`AgentServerConfiguration`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/AgentServerConfiguration.java)

- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `aDisabledPolicyLetsEveryToolThroughWithoutAsking`
- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `aPolicyProviderIsAskedForThePolicyOfTheCallingConversation`
- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `theFourActionsResolveFromTheirAliases`
- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `sessionAllowLetsTheCallThroughAndReportsTheDecisionToBeRemembered`
- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `aFailingSinkDoesNotTurnAnAllowedCallIntoARefusedOne`
- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `theArgumentsDigestIsTheDigestOfTheReferenceImplementation`
- [`HarnessPermissionRailTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) · `aRememberedDecisionDoesNotOverrideAProhibitedCommand`
- [`HarnessAgentFactoryTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactoryTest.java) · `theAgentGuardRailFollowsTheSecurityRailAndPrecedesThePermissionRail`
- [`HarnessAgentFactoryTest`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessAgentFactoryTest.java) · `aPermissionPolicyProviderNamesTheToolsThePermissionRailIntercepts`
- [`PendingInteractionTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PendingInteractionTest.java) · `thePersonalEditionOffersTheFourActionsInTheVocabularyOfTheReferenceImplementation`
- [`PendingInteractionTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PendingInteractionTest.java) · `theEnterpriseEditionLeavesThePermanentChoiceOut`
- [`PendingInteractionTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PendingInteractionTest.java) · `anAnswerTheVocabularyDoesNotKnowRefusesTheCall`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_chatWithoutAnswersWhileApprovalPending_answersApprovalPending`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_chatWithAnswersWhileApprovalPending_reachesHandler`
- [`E2ADispatcherTest`](../../../../service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcherTest.java) · `dispatch_interruptDropsApproval_nextChatIsPlainRequest`

These tests drive the rail and the handler with constructed arguments and inspect the interrupt, the resumed call and what the sink received. They do not establish the outcome of an approval over the WebSocket transport against a running gateway; that path has not been exercised end to end on the Java instance yet.
