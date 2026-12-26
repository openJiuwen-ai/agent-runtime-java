---
title: "Permission policy of the AgentServer: three layers, a stateless rail and a section writer"
author: fujilie
id: D_20261224_agentserver-permission-policy
type: D
modules:
  - harness-permissions
status: active
issue: 167
---

# Permission policy of the AgentServer: three layers, a stateless rail and a section writer

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository). Decision source: the instance design `java-kernel-integration-agentserver-design.md` v1.26 and the adapter design v1.9, kept in the personal library of the author until issue #167 is promoted. This note records the decision and its evidence; the current contracts are [Permission layer composition](../../specs/harness_permissions/S_01_permission-layer-composition.md), [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) and [Permission configuration RPCs](../../specs/harness_permissions/S_03_permission-configuration-rpcs.md).

## Problem and existing behavior

The gateway's settings page and its WebUI let a user set a tool at `allow`, `ask` or `deny`, review and remove remembered approvals, and pick a permission profile per session. Before this change the Java instance had a permission rail that applied one read-only built-in policy: the settings page could not change anything, an approval offered only `approve` and `reject`, and a remembered decision could not be stored. The reference implementation, in Python, keeps the policy in three documents and composes them per tool call.

The change crosses three boundaries: the adapter that owns the rail, the instance that owns the files, and the protocol layer that routes the settings RPCs.

## Options and choice

| Candidate | Caller-visible effect | Compatibility and operational cost | Evidence |
| --- | --- | --- | --- |
| Keep the built-in policy read-only | The settings page changes nothing on Java | None; the gap to the reference implementation stays | [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) |
| Give the rail the files and let it read them | The rail decides and persists | The adapter learns the layout of the gateway's configuration directory; an embedder that wants another storage must fork the rail | Rejected: it couples `adapters-agentcore` to the gateway's files |
| A policy provider per tool call, a sink for remembered decisions, the files owned by the instance | The settings page takes effect on the next call without a restart | One `Function` and one `Consumer` on `HarnessOptions`; the instance must keep the files readable by the reference implementation | Selected; see below |

Three decisions follow from the selected option.

### D1. The policy is read at the moment of the decision, not when the agent is built

[`HarnessOptions.Builder.permissionPolicyFactory`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java) hands the rail a provider it calls on every tool call with the conversation id. The alternative, a policy snapshot taken when the agent is built, would make every edit through the settings page a rebuild; for the pooled agents of the enterprise edition it would also fix the policy of a slot to the first conversation that used it. The cost is that the intercepted set of tools is fixed when the rail is built, so the provider must return a policy that names every tool any layer may restrict. [`HarnessPermissionRailTest.aPolicyProviderIsAskedForThePolicyOfTheCallingConversation`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) demonstrates the call per conversation.

### D2. The rail writes no file; the instance persists a remembered decision through a sink

The two remembered actions, `session_allow` and `always_allow`, are reported to [`HarnessOptions.Builder.permissionDecisionSink`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/agent/HarnessOptions.java) at the moment the resumed call is let through. The alternative, writing the decision into the callback context and letting the instance read it when the turn ends, would lose it when the turn is interrupted between the approval and its end. The sink never influences the decision and its failure is logged, not propagated: the user has already been allowed, and a decision that could not be stored is asked for again. [`HarnessPermissionRailTest.aFailingSinkDoesNotTurnAnAllowedCallIntoARefusedOne`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRailTest.java) demonstrates the isolation.

### D3. The global layer is the built-in policy with the `permissions` section over it, and the section is replaced as text

The gateway's `config.yaml` has no `permissions` section until the WebUI writes one. Had the global layer been the section alone, every installation would have lost the shell rules of the built-in policy. [`PermissionLayers.overlayBase`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) therefore puts the section over the base, merging the keys that hold entries and replacing the others.

The section is written through [`PermissionSectionWriter`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionSectionWriter.java), which replaces the lines of the section and keeps every other line byte for byte, rather than by loading the document into a node tree and dumping it. The gateway edits the same file with its own tools and keeps comments and key order; a dump would reorder keys, drop comments and change quoting under the gateway's hand. The writer refuses a document it cannot edit safely — not a mapping, an anchor or alias in the section, entries written in flow style — and leaves the file as it was. [`PermissionSectionWriterTest.theSectionIsReplacedAndEveryLineOutsideItStays`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) and `aSectionWithAnAnchorIsRefused` demonstrate both sides.

Two facts found while testing are part of this decision. The gateway's own configuration file writes an empty section as `permissions: {}`; the writer treats that form as an empty section and replaces only the key line, instead of refusing it as flow style. And a list item must be rendered with its content indented two spaces past the dash; rendering the later keys of a mapping item at the dash's column produces YAML that does not reload.

## State and ownership

| State | Owner | Lifetime |
| --- | --- | --- |
| The three layer documents and their one-entry caches | `PermissionLayers`, one instance per session root | The process |
| `config.lock` | `ConfigFileLock`, on the directory of `config.yaml` | Held for one write; never while a model runs |
| A pending approval | `PendingInteraction` in the instance, registered in `InFlightRegistry` of the protocol layer | From the interrupt to the answer, the interrupt or the end of the turn |
| The intercepted set of tools | `HarnessPermissionRail`, one rail per agent | The agent |

A duplicate write — the same level set twice, the same rule created twice — is answered with the current state or refused with `BAD_REQUEST`; it never produces a second entry. A write that fails part-way leaves the file as it was, because the new text is moved over the old file in one step.

## Verification and rollout

The decision is implemented on the branch; the three contracts name their regression methods. Three paths are not exercised end to end on the Java instance yet and are recorded as open:

1. An approval answered over the WebSocket transport against a running gateway.
2. The settings page of the gateway rendering the answers of the thirteen permission RPCs in a browser.
3. The enterprise edition, which does not write permissions: its policy comes from the permissions template of the gateway and `permissions.policy.set` answers `FORBIDDEN`. The other twelve methods do not reach the AgentServer of the enterprise edition; that routing is the gateway's and was not verified from Java.

A rollback to the built-in policy alone needs no migration: the layer files are ignored when no provider is set, and a `config.yaml` with a `permissions` section is read by the gateway the same way as before.

Related and still open: the Python reference implementation guards tool calls further with a net guard, a command guard, a delete counter and a host guard under `agent_shield.tool_permission`. The Java harness has the file guard of agent-core and the `AgentGuardRail`; porting the other guards is a separate decision and is not made here.
