# Follow a tool call through the permission policy

> Source · openJiuwen contributors, [agent-runtime-java @ be82dfb9](https://gitcode.com/fujilie/agent-runtime-java/tree/be82dfb9), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e558](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

A tool call the model emits reaches [`HarnessPermissionRail`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/rails/HarnessPermissionRail.java) before it runs. The rail asks a policy provider for the policy of the conversation and decides from it; the provider of the AgentServer is composed from three files by [`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java).

```mermaid
flowchart LR
    M["Model emits a tool call"] --> R["HarnessPermissionRail"]
    P["PermissionLayers.effective(session)"] --> R
    G["Global: built-in policy + config.yaml"] --> P
    U["User: user_permissions.yaml"] --> P
    S["Session: session_permissions.yaml"] --> P
    R -->|"allow or no rule"| RUN["Tool runs"]
    R -->|"deny or prohibited command"| REF["Call refused"]
    R -->|"ask"| ASK["Turn interrupts; approval request"]
    ASK -->|"allow_once, session_allow, always_allow"| RUN
    ASK -->|"reject"| REF
    RUN -->|"session_allow or always_allow"| SINK["permissionDecisionSink"]
    SINK --> U
    SINK --> S
```

## Boundaries

| Responsibility | Owner | Maven module | Must not |
| --- | --- | --- | --- |
| Decide a call, resolve the approval answer, report a remembered decision | `HarnessPermissionRail`, `HarnessOptions` | `agent-service-adapters-agentcore` | Write a file |
| Compose the policy from the three layers, persist a layer | `PermissionLayers`, `PermissionCompose` | `agent-service-server` | Depend on agent-core |
| Read and write the `permissions` section of `config.yaml` | `PermissionRequestHandler`, `PermissionSectionWriter` | `agent-service-server` | Touch a line outside the section |
| Own `config.lock` | `ConfigFileLock` | `agent-service-server` | Hold it while a model runs |
| Wire the provider and the sink into the options | `AgentServerConfiguration` | `agent-service-server` | Store a policy itself |

The arrow from `agent-service-server` to `agent-service-adapters-agentcore` is a declared Maven dependency: the server builds `HarnessOptions` and reads `HarnessPermissionRail.builtInPermissions()`. The arrow in the other direction does not exist; the adapter reports a remembered decision through a `Consumer` it was handed and never learns where the files are. The dependency tests of both modules keep that direction, see [E2A protocol dispatch](../../specs/e2a_protocol/S_01_e2a-protocol-dispatch.md).

## Sequence and state

1. The model emits a call to `bash`. The rail is asked first; it reads the policy for the conversation id of the callback context, which [`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java) composes from the three layers, each read from its cache unless its file has changed.
2. The shell rules of the policy match a pattern that needs approval. The rail interrupts the turn with a request that carries the digest of the arguments; [`PendingInteraction`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PendingInteraction.java) holds the interrupt and describes the four actions to the gateway.
3. The gateway sends the answer in a `chat.send` that carries `answers`. The dispatcher resumes the paused turn; the rail resolves the answer and lets the call through.
4. For `session_allow` or `always_allow` the rail reports the decision to the sink at the moment the call is let through. [`AgentServerConfiguration.remember`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/bootstrap/AgentServerConfiguration.java) writes it into the session or the user layer under `config.lock`, replacing the file atomically. A failure is logged and swallowed; the call was allowed, and the user is asked again next time.
5. The next call of the same tool composes the policy again, finds the `allow` entry and does not ask.

A call interrupted by `chat.interrupt` instead: the dispatcher accepts the interrupt, drops the pending approval and interrupts the execution thread. The approval is gone; the next `chat.send` is a plain message and the tool is asked about again.

## Checks

- [Permission layer composition](../../specs/harness_permissions/S_01_permission-layer-composition.md) names the tests of the composition rules and of the atomic writes.
- [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) names the tests of the four actions, the digest and the sink.
- [Permission configuration RPCs](../../specs/harness_permissions/S_03_permission-configuration-rpcs.md) names the tests of the section writer.

These are unit tests against temporary directories and a scripted model. Not exercised end to end on the Java instance yet: an approval over the WebSocket transport against a running gateway, and the settings page of the gateway rendering the answers of the thirteen RPCs in a browser.
