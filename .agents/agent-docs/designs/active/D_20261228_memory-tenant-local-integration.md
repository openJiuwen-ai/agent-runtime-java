---
title: "Enterprise memory local integration: tenant scope and local orchestration"
author: gyx
id: D_20261228_memory-tenant-local-integration
type: D
modules:
  - memory
  - agentserver
  - deploy
status: active
---

# Enterprise memory local integration

This note records the concrete implementation decisions for tenant-scoped memory access and local orchestration
in the Java memory architecture. Kubernetes and production management-plane rollout are not part of this change.

## Boundary

The server owns request identity. `E2ARequestContext.TenantIdentity` is the only source of the tenant triple;
client JSON, tool arguments and model metadata cannot supply or overwrite it. The adapter owns the HTTP call to
`agent-memory`; it maps the checked identity to five-dimensional `scope`.

The common memory SPI remains protocol-neutral: `MemoryRequestContext` and `TenantMemoryOptions` are internal
carrier types, not new public API parameters.

## Runtime design

- `AgentServerHandler` materializes the checked request identity after `E2ARequestContext` authentication and
  attaches it as internal metadata for the turn.
- `EquippedAgentFactory` no longer duplicates identity into `HarnessOptions`; `RoutingAgentHandler` wraps the
  per-request handler with `TenantMemoryLifecycleHandler`, which injects prefetched `<memory-context>` and
  performs the completed-turn writeback.
- `TenantMemoryStorePool` keys stores by `org/space/user/agent`, refreshes `session` on each request, reuses
  the transport per stable tenant identity, and binds the trusted identity headers only to the entry's
  `Jiuwen2MemoryApi` transport.
- A request without a tenant identity keeps the configured personal/default store and static `scope-org/scope-user`;
  a personal installation attaches the Python installation's `org/space/user/agent` scope with an empty
  `session`, matching the JiuwenSwarm personal `memory.builtin.jiuwen.session_id` default so personal
  memories are shared across chat sessions. The trusted scope wins over request fields, and an empty
  trusted `session` is never replaced by a caller-supplied `session_id`.
- The governed provider exposes `memory_search` and `memory_add` to the harness. The server-scoped port
  replaces the built-in workspace `memory_search` card for a configured provider, while the remaining
  workspace file tools stay available. Tool arguments never carry tenant identity.
- `memory.portal.open` follows the Python Portal gate: when
  `memory.builtin.jiuwen.portal.enabled` is false, the Java server returns
  `{status: disabled, code: not_enabled}` without issuing a Portal URL; when no launcher is configured or the
  launcher fails, it returns the same non-fatal shape `{status: unavailable, code: portal_unavailable}`.
- Both `jiuwen2` and the explicit local `lite` provider use the same checked scope path. The provider is chosen
  by host configuration; the public MemoryAPI fields do not carry a `personal`/`enterprise` discriminator.
- Enterprise `EnterpriseAgentOptions.taskMemoryConfig()` reads the `task_memory_config` row from the Gateway DB.
  `TaskMemoryRailFactory` builds a `ContextEvolutionRail` and a `TaskMemoryToolProvider` bundle over the same
  `TaskMemoryService`, with the row's model, embedding, credential, algorithm, and instance-scoped `api_base`.
  The bundle registers the Python-compatible `experience_retrieve`, `experience_learn`, and
  `experience_clear` tools; none of their schemas accepts tenant, user, agent, or session identity.
  Learn/retrieve also use workspace-local `task-data.json` and gracefully return persisted state when
  summarization is unavailable. The configuration is not copied into request metadata; only a fingerprint is
  used to rebuild pooled agents when it changes.

## Lite design

The lite orchestrator adds a supervised `agent-memory` loopback process through
`tools/agent_memory_local.py`, which composes the upstream trusted EE entrypoint on an explicit loopback port.
It generates the service credential into private runtime state, exports `JIUWEN2_ENDPOINT` / `JIUWEN2_API_KEY`,
and forces an authenticated write/search/delete/isolation smoke before ready. The upstream
`config.example.yml` keeps `/app/agent-memory/data` as its container template default; the Java lite
orchestrator overrides `markdown_store.default.params.root` with
`run/data/agent-memory/data` through `--memory-data-root`, so the Markdown source and the SQLite shadow and
Dreaming files remain inside the Java deployment's `run/` directory without modifying the Python checkout.
The current upstream EE internal
verb set omits `delete`; the local wrapper adds that narrow test verb, while production rollout must carry the
equivalent fix in
the production entrypoint. The existing E2E framework gains the same isolated scope assertions. No Kubernetes
manifest is added here.

## Rollout and rollback

Enable local integration with the existing lite Java implementation switch. `MEMORY_PROVIDER` selects `jiuwen2` (the
default
external service) or `lite` (the in-process server path); the lite path deliberately skips the external
agent-memory process and service smoke while retaining the checked tenant resolver and `/healthz`-equivalent
application health. Rollback stops and removes the memory PID and stops propagating `JIUWEN2_*`; no persisted
schema is changed by this design. Production deployment is intentionally deferred.

## Verification evidence (2026-12-28)

- Runtime adapter direction: `HarnessAgentFactoryTest`, `MemoryStoreMemoryProviderToolTest`,
  `ScopedMemoryToolProviderTest`, `LiteMemoryStoreTest`, `TaskMemoryRailFactoryTest`, and
  `MemoryAdaptersAutoConfigurationTest` pass with 75 tests in the latest combined run. The R2.4 follow-up adds
  `TaskMemoryToolProviderTest` and `EnterpriseConfigurationTest`, with the focused four-class adapter run
  passing 29 tests and the focused `EquippedAgentFactoryTest` run passing 10 tests. They cover real
  `DeepAgent` construction, a single `memory_search` card when the governed provider is configured, stable
  provider schemas, checked-scope tool execution, lite selection, task-memory rail creation, and instance-scoped
  `api_base` handoff. `TaskMemoryToolProviderTest` also overrides `addMemory` and `summarize` with no-op test
  implementations so it verifies `task-data.json` persistence and retrieval without creating files under the
  adapter module.
- Runtime server direction: the latest focused run covers `AgentServerHandlerTest`, `EquippedAgentFactoryTest`,
  `PooledTurnFactoryTest`, and `TenantMemoryLifecycleHandlerTest`; the latest expanded adapter/server run has
  75 adapter tests and 84 server tests passing. `PooledTurnFactoryTest` verifies that a task-memory configuration change
  rebuilds the pooled agent before the variant is selected.
- Personal memory alignment verification: `AgentServerHandlerTest` covers the personal Portal ready/disabled/
  unavailable branches and verifies that two chat sessions share the same personal scope with an empty
  `session`; `MemoryStoreMemoryProviderTest` verifies that a client-supplied `session_id` cannot replace that
  trusted empty session on personal recall.
- Final focused regression after the personal-scope and Portal fixes: the expanded `agent-service` selection
  passed with 160 server tests, 0 failures/errors/skips; `MemoryStoreMemoryProviderTest` passed 16 tests.
- The latest adapter/server focused verification passed 75 adapter tests and 84 server tests, all with zero
  failures, errors or skips. The task-tool test's no-op `addMemory`/`summarize` overrides leave no generated
  `memories/` directory in the adapter module.
- Transport safety: `Jiuwen2MemoryStoreTest` and `GovernedMem0ApiTest` cover redaction of Bearer/Token
  credentials in failed responses and sanitization of a credential echoed by a successful agent-memory
  response. The test is a boundary check, not a claim that every downstream log sink has been audited.
- Task-memory credential boundary: `EnterpriseConfigurationTest` proves that the task-memory row is copied
  before decryption, decrypted with `CredentialSceneType.TASK_MEMORY_API_KEY`, and returned without mutating the
  Gateway row. This closes the Java-side scene selection check, while K8s Secret delivery and all process/log
  sinks remain production-rollout work.
- The lite scripts retain their local trusted-wrapper smoke and shell/Python syntax checks; the complete
  `./deploy.sh init` cold start passed with the six dev venvs, agent-memory trusted server, seed, WS
  `chat.final`, and the 10-case E2E suite.
- The latest lite checks passed `bash -n` and Python `py_compile` for the changed scripts. The Codex-lite host switch
  `MEMORY_PROVIDER=jiuwen2|lite` is covered by the scripts and the adapter selection tests.

## Open items

- `task_memory_config` is a Python `jiuwenswarm` task/experience-memory configuration (manager DB, Gateway
  push, `TaskMemoryService`/`ContextEvolutionRail`/experience tools). It is not the `agent-memory /v1` HTTP
  connection configuration. The Java AgentServer already reads the row, attaches the rail, registers the three
  experience tools over the shared service, persists task experience to workspace `task-data.json`, and
  decrypts the task credential with its explicit scene. R2.4 remains partial because the management-plane
  publication/rollout, full Python parity audit for every experience-tool edge case, and production isolation
  evidence are still open. The management-plane publication itself is production-rollout scope and must not be described
  as a
  delivered Java capability.
- R2.5 has explicit Java-side credential-boundary tests, but the production K8s Secret, child-process
  environment, and all log/dump sinks remain production-rollout audit work. Transport redaction of Bearer/Token errors
  and
  successful echoes is covered; it is not evidence that every downstream sink has been audited.
