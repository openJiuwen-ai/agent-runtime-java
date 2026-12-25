---
title: "Permission layer composition"
author: fujilie
id: S_01_permission-layer-composition
type: S
modules:
  - harness-permissions
files:
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java
---

# Permission layer composition

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository). The classes this page describes are not committed yet; the source line will name the commit that adds them.

The AgentServer decides every tool call under a policy composed from three documents. This page states where the documents live, how they compose, when a change to one of them takes effect and which writes are atomic. The decision itself — whether a tool call is allowed, asked about or refused — is made by the permission rail of the adapter and is specified in [Permission rail decisions](S_02_permission-rail-decisions.md).

## The three layers

| Layer | Source | Written by |
| --- | --- | --- |
| Global | The built-in `harness/harness-permissions.yaml` of the adapter, with the `permissions` section of the gateway's `config.yaml` over it, key by key | The settings page through `permissions.tools.update`, `permissions.tools.delete`, `permissions.rules.*`, `permissions.approval_overrides.delete` and `permissions.policy.set` |
| User | `user_permissions.yaml` beside `config.yaml` | `permissions.tools.set`, `permissions.tools.update_user`, and an `always_allow` decision the user asked to remember |
| Session | `session_permissions.yaml` inside the directory of the session | A `session_allow` decision the user asked to remember |

[`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) reads the three documents and keeps a one-entry cache per file, keyed by modification time and size. A layer is read again whenever its file has changed, so an edit through the settings page or by hand takes effect on the next tool call without a restart. A file that is missing, blank or unreadable counts as an empty layer; an unreadable file is logged at WARN and does not stop the agent.

## Composition rules

[`PermissionCompose.compose`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java) merges the three layers in the order global, user, session. The rules follow the reference implementation's `compose_host_effective_permissions`:

| Rule | Effect |
| --- | --- |
| A deny at the global or user layer is final | No layer below it lifts a deny. |
| A session or user `allow` relaxes an `ask` | A session `allow` relaxes a global or user `ask`; a user `allow` relaxes a global `ask`. |
| The session layer cannot tighten | Its `ask_tools`, `deny_tools` and `enabled` keys are dropped before composition, both when a policy is composed and when an overlay is merged into a stored session layer. |
| Rules and approval overrides | Concatenated in layer order. |
| File guard | Takes the paths of all three layers. |
| Net guard and shell guard | Composed from the global and the user layer only; a user entry never lifts a global deny. |
| The engine switch | A composed policy without a `true` `enabled` value is off. The key is read with the truthiness of the reference implementation, where `1` is true. |

A tool level may be written as a scalar (`bash: ask`) or as a wildcard entry (`'*': ask`); both are read as the same level. The composed policy carries `tools` and the three level lists `allow_tools`, `ask_tools` and `deny_tools` as mirrors of each other.

## Global layer over the built-in policy

The global layer is not the `permissions` section alone. [`PermissionLayers.overlayBase`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) puts the section over the built-in policy so that an installation whose `config.yaml` has no permission section keeps the shell rules of the built-in policy. A key of the section that names a whole value, such as `enabled` or `defaults`, replaces the base value. The keys that hold entries — `tools`, `rules`, `approval_overrides` and `file_guard` — take the entries of both, the section's over the base's; a rule or override the section names by `id` replaces the base entry of that id. A `null` value in the section removes the key from the base.

## Writes

Every write to a layer file takes the gateway's `config.lock`, held through [`ConfigFileLock.withLock`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java) on the directory of `config.yaml`, and replaces the file in one step: the new text goes to a temporary file beside the target and is moved over it with `ATOMIC_MOVE`, falling back to a plain move where the file system does not support the atomic one. A write that fails leaves the file as it was. The cache entry of the file is dropped after the write, so the next read sees the new document.

Three writes deserve a name:

| Operation | Behavior |
| --- | --- |
| `setUserToolLevel` | Keeps the tool in exactly one of the three level lists of the user layer and removes its entry from the `tools` map. |
| `updateUserToolLevel` at `ask` | In addition to the level change, removes what was remembered for the tool: the `allow_tools` entries of the user layer and of every session layer, and the approval overrides that name it. An override shared with other tools keeps its other names. |
| `mergeSessionOverlay` | Merges an overlay into a session layer and then removes `deny_tools`, `ask_tools` and `enabled` from the result, so a remembered decision never tightens the policy. |

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| No layer file exists | `effective` | A policy with `enabled: false` and no tool levels | Nothing is written |
| A layer file changes on disk | `effective` | The policy reflects the new document | The cache holds the new document |
| A layer file is unreadable | `effective` | That layer counts as empty | The file is left as it is; a WARN is logged |
| `permissions.tools.update_user` at `ask` for a tool with a remembered allow | `updateUserToolLevel` | The user layer is at `ask`; the session and user allows and the overrides naming the tool are gone; the answer carries the revoke counts | Each affected layer file is replaced atomically |
| The session id names a path outside the session root | `session` | `IllegalArgumentException` | No file is read or written |

## Implementation and regression checks

[`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) · [`PermissionCompose`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java) · [`ConfigFileLock`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java)

- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `withoutAConfigurationSectionTheGlobalLayerIsTheBasePolicy`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `aConfigurationSectionWinsOverTheBasePolicyForTheKeysItNames`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `aRuleOfTheSectionReplacesTheBaseRuleOfTheSameId`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `aLayerFileIsReadAgainAfterItChanged`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `mergingASessionOverlayNeverStoresAskOrDenyListsOrTheSwitch`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `droppingSessionAllowsTouchesOnlyTheSessionsThatRememberTheTool`
- [`PermissionLayersTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionLayersTest.java) · `aSessionIdThatWouldLeaveTheSessionRootIsRefused`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `aDenyOfTheGlobalOrUserLayerIsNeverLifted`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `aSessionAllowRelaxesAGlobalAsk`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `aSessionAskDoesNotTighten`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `aPolicyWithoutTheEnabledKeyIsOff`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `theNetGuardIsComposedFromTheGlobalAndUserLayerOnly`
- [`PermissionComposeTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionComposeTest.java) · `theFileGuardTakesThePathsOfAllThreeLayers`

These tests compose layers from maps and write layer files into a temporary directory. They establish the composition rules and the shape of the written files. They do not establish that the adapter's permission rail reads a composed policy the same way; [Permission rail decisions](S_02_permission-rail-decisions.md) names the tests that do.
