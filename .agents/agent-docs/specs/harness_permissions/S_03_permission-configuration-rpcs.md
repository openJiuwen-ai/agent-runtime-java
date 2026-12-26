---
title: "Permission configuration RPCs"
author: fujilie
id: S_03_permission-configuration-rpcs
type: S
modules:
  - harness-permissions
files:
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionRequestHandler.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionSectionWriter.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java
  - service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestHandler.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java
  - service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/E2AConstants.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java
  - service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java
---

# Permission configuration RPCs

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository). The classes this page describes are not committed yet; the source line will name the commit that adds them.

The settings page reads and writes the permission policy through thirteen RPCs. This page states what each one reads, what each one writes, which parameters are required and which error codes a refusal carries. The composition of the three layers is specified in [Permission layer composition](S_01_permission-layer-composition.md).

## What is read and what is written

[`PermissionRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionRequestHandler.java) answers all thirteen. The global layer has two parts, the built-in policy and the `permissions` section of `config.yaml`; the RPCs read and write the section only, never the built-in base.

| Method | Reads | Writes |
| --- | --- | --- |
| `permissions.tools.get` | The global and user layers composed | Nothing |
| `permissions.tools.set` | Nothing | The three level lists of the user layer, replaced as a whole |
| `permissions.tools.update` | Nothing | One tool level merged into the `tools` map of the section |
| `permissions.tools.update_user` | Nothing | One tool level in the user layer; at `ask` also revokes what was remembered |
| `permissions.tools.delete` | Nothing | One tool removed from the `tools` map of the section |
| `permissions.rules.get` | The `rules` of the section | Nothing |
| `permissions.rules.create` | Nothing | One rule appended to the section |
| `permissions.rules.update` | Nothing | One rule of the section patched |
| `permissions.rules.delete` | Nothing | One rule removed from the section |
| `permissions.approval_overrides.get` | The `approval_overrides` of the section | Nothing |
| `permissions.approval_overrides.delete` | Nothing | One override removed from the section |
| `permissions.policy.get` | The global layer, as a policy view | Nothing |
| `permissions.policy.set` | Nothing | The submitted sections of the section, replaced as a whole |

The parameters `user_id`, `group_id`, `bot_id`, `gateway_id` and `session_id` are the gateway's routing identity and are ignored by every method; `permissions.policy.get` answers `INVALID_PARAMS` when it receives any other field.

## Required parameters and refusals

| Method | Required | Refusal |
| --- | --- | --- |
| `permissions.tools.set` | `tools`, an object of tool to level | `BAD_REQUEST` when `params` or `tools` is not an object; a level that is none of the three is skipped |
| `permissions.tools.update` | `tool` or `name`, `level` | `BAD_REQUEST` when either is missing or the level is not allowed |
| `permissions.tools.update_user` | `tool` or `name`, `level` | `BAD_REQUEST` when either is missing or the level is not allowed |
| `permissions.tools.delete` | `tool` or `name` | `NOT_FOUND` when the section does not name the tool |
| `permissions.rules.create` | `rule` with `tools` and `pattern` | `BAD_REQUEST` when the id exists, `tools` is empty or `pattern` is blank |
| `permissions.rules.update` | `id`, `patch` | `NOT_FOUND` when no rule has the id |
| `permissions.rules.delete` | `id` | `NOT_FOUND` when no rule has the id |
| `permissions.approval_overrides.delete` | `id` | `NOT_FOUND` when no override has the id |
| `permissions.policy.get` | Nothing | `INVALID_PARAMS` when a business field is present |
| `permissions.policy.set` | At least one of `tools`, `defaults`, `rules`, `file_guard`, `net_guard` | `INVALID_PARAMS` for an unknown field or an invalid value; `BUILTIN_READONLY` when a rule or path carries a `layer` key; `FORBIDDEN` in the enterprise edition |

`permissions.tools.update` answers the whole `tools` map of the section after the merge, so a caller learns the levels of the tools that were already there. `permissions.tools.update_user` answers the tool, its level, the level the global and user layers compose to, and the three revoke counts `user_allow`, `session_allow` and `approval_overrides`.

## Writing the section without touching the rest of the file

`config.yaml` holds the model configuration beside the `permissions` section, and the gateway reads and writes that file with its own tools. [`PermissionSectionWriter.replace`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionSectionWriter.java) replaces the section as a block of text and keeps every other line byte for byte.

| Document | Result |
| --- | --- |
| The section is present in block style | The lines of the section are replaced; a comment block that follows it stays with the next top-level key |
| The document has no section | The section is appended after a blank line |
| The section is `permissions: {}` | Only the key line is replaced; this is the form the gateway's own configuration file uses |
| The replacement is empty | The key is kept with an empty mapping |
| The file uses `\r\n` | The line ending is kept |
| The document is not a mapping, the section carries an anchor or alias, or the section has entries written in flow style | The write is refused and the file is left as it was |

Keys are written in insertion order. An empty mapping is written as `{}`, an empty list as `[]`, and a key whose value is `null` is written without a value. A key or value that YAML would read as another type, such as `*` or `ask`, is quoted. A list item is written with its content indented two spaces past the dash.

Every write to the section holds the gateway's `config.lock` through [`ConfigFileLock.withLock`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java), re-reads the file under the lock, replaces the section, writes the result to a temporary file beside `config.yaml` and moves it over the original with `ATOMIC_MOVE`. A refusal leaves the file as it was. After a write the handler calls [`PermissionLayers.invalidate`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java), so the next decision reads the new section.

## The policy view

[`PermissionRequestHandler.readPolicy`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionRequestHandler.java) splits the global layer into the writable parts as they are stored and the read-only floors. Java keeps no package of built-in rules, paths or URLs outside agent-core, so `builtin_rules`, `builtin_paths` and `builtin_urls` are always empty and a submitted item that carries a `layer` key is refused with `BUILTIN_READONLY`. Levels are displayed in lower case; `file_guard.defaults` is filled with `ask` on every axis when the section names none; `net_guard.defaults` is `allow` when the section names none.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| The file has no `permissions` section | Any write to the section | The section is appended | Every line outside the section is unchanged |
| A write is refused under the lock | Any write to the section | The refusal code | The file is byte for byte as it was |
| A write succeeds | Any write to the section | The policy view or the tool map | The cache of the global layer is empty |
| The enterprise edition | `permissions.policy.set` | `FORBIDDEN` | Nothing is written |
| Two writes overlap | Any two | Both see the file as the other left it | The file holds both changes |

## Implementation and regression checks

[`PermissionRequestHandler`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionRequestHandler.java) · [`PermissionSectionWriter`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionSectionWriter.java) · [`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) · [`PermissionCompose`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionCompose.java) · [`ConfigFileLock`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/ConfigFileLock.java) · [`E2ARequestHandler`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/bridge/E2ARequestHandler.java) · [`E2ADispatcher`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/E2ADispatcher.java) · [`E2AConstants`](../../../../service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/wire/E2AConstants.java)

- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `toolsGetComposesTheGlobalAndUserLayers`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `toolsUpdateMergesOneLevelIntoTheFileAndAnswersTheWholeMap`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `toolsUpdateUserAtAskRevokesWhatWasRememberedForTheTool`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `rulesCreateWithAnIdThatExistsIsABadRequest`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `rulesUpdateOfAnUnknownRuleIsNotFound`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `policyGetAnswersTheWritablePartsAndEmptyFloors`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `policyGetIgnoresTheRoutingIdentityOfTheGateway`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `policySetWithABuiltinRuleIsBuiltinReadOnly`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `policySetInTheEnterpriseEditionIsForbidden`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `aWriteOutsideTheSectionLeavesTheOtherLinesOfTheFileAlone`
- [`PermissionRequestHandlerTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionRequestHandlerTest.java) · `aWriteInvalidatesTheCachedGlobalLayer`
- [`PermissionSectionWriterTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) · `theSectionIsReplacedAndEveryLineOutsideItStays`
- [`PermissionSectionWriterTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) · `anEmptySectionHasOnlyItsKeyLineReplaced`
- [`PermissionSectionWriterTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) · `rulesRenderAsBlockStyleItemsAndReloadAsTheSameMaps`
- [`PermissionSectionWriterTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) · `aCarriageReturnLineEndingIsKept`
- [`PermissionSectionWriterTest`](../../../../service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/PermissionSectionWriterTest.java) · `aSectionWithAnAnchorIsRefused`

These tests write a `config.yaml` into a temporary directory and call the handler with constructed requests. They establish what each method writes and that the rest of the file survives. They do not establish that the settings page of the gateway renders the answers correctly; that path has not been exercised in a browser against the Java instance yet.
