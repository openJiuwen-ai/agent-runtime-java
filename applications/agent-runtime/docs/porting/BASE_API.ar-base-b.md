# agent-runtime base API (unit ar-base-b)

Java ports of `agent_runtime/{containers,mounts,link_binding_state,link_mtls}.py`,
`session_manager/{models,memory_keys,container_spec}.py` and `resource_manager/models.py`.

## Config-contract compatibility shims (`com.openjiuwen.agentruntime`)

| Class | Python | Purpose |
|---|---|---|
| `Containers` | `containers.py` | Static delegates + constants of `foundation.configcontract.Containers`. `Containers.installErrorFactory()` switches the shared validation error to `InvalidParams` (Python `set_error_factory(InvalidParams)` at import). It also runs in the static initialiser of `Containers`, `Mounts` and `sessionmanager.ContainerSpec`. **App wiring should call `Containers.installErrorFactory()` once at startup**, because code that calls the foundation classes directly never loads the shim. |
| `Mounts` | `mounts.py` | Static delegates of `foundation.configcontract.Mounts` (`canonical*Mounts`, `normalizeMounts`, `findMountPathConflicts`, `validateAgentMounts`, `checkResourceName`). |
| `sessionmanager.ContainerSpec` | `session_manager/container_spec.py` | Static delegates + constants of `foundation.configcontract.ContainerSpec` (`parseContainerSpec`, `canonicalVolumes`, `fuseMounts`, `buildCanonical`, `volumesToColumn`, `volumesFromColumn`, `containerRowFromSpec`, `containerSpecFromRow`, `SERVICE_CONFIG_CONTAINER_TABLE_DEF`, ...). |

The shims are optional: callers may use the foundation classes directly.

## Link mTLS

- `LinkMtls`: module constants (`AGENTSERVER_SECRET_ENV`, `AGENTSERVER_HEADLESS_SERVICE_ENV`,
  `CLUSTER_DOMAIN_ENV`, `AGENTSERVER_MOUNT_DIR_ENV`, `DEFAULT_*`).
- `LinkMTLSConfig` (record: `mode, profile, caFile, certFile, keyFile, identity, agentserverSecret,
  headlessService, clusterDomain, mountDir`). Not a Spring bean; build with
  `LinkMTLSConfig.fromEnv()` / `fromEnv(Function<String,String> env)` or `new LinkMTLSConfig(LinkMTLSMode)`.
  - `String resolveEndpoint(String url, String role)`
  - `Map<String,Object> clientKwargs(String role)` (key `transport` -> foundation `PinnedAsyncTransport`)
  - `void authorizeRequest(Map<String,Object> scope, Map<String,String> headers)` and
    `void authorizeRequest(HttpServletRequest)` (builds scope from the decoded path and the
    `jakarta.servlet.request.X509Certificate` attribute). The 403 body
    `{"ok":false,"error_code":"LINK_BINDING_MISMATCH","error_message":...}` belongs to the main/app filter.
  - `boolean enforced()`, `Optional<SSLContext> clientSslContext()`, `Map<String,Object> uvicornSslKwargs()`,
    `Map<String,String> bindingHeaders()`, `Map<String,Object> routeMetadata()`,
    `void validateIncoming(Map)`, `void requireSecureUrl(String url, String label)`,
    `String agentserverUrl(String podId, String namespace, int port, String path, String podIp)`,
    `Map<String,String> agentserverEnv()`, `String certFingerprint()`, `LinkMTLSConfig withIdentity(...)`.
  - Errors are `com.openjiuwen.runtime.foundation.security.LinkProfileError` (Python `LinkMTLSError`).
- `LinkBindingState` (`@Component`, needs a `Clock` bean): constants `LINK_BINDING_STATE_TABLE`,
  `LOCAL_SERVICE_ROLE`, `PROTOCOL_VERSION`, `LINK_BINDING_STATE_TABLE_DEF` (register with `initTable`);
  `Optional<Map<String,Object>> syncLocalLinkBindingState(DbHandler db, LinkMTLSConfig config)`.
  SQL errors from the managed-state probe surface as Spring `UncategorizedSQLException`.

## Session manager

- `sessionmanager.Template` (record, 24 components in the Python dataclass order; the compact constructor is
  `__post_init__`). Helpers: `Template.FIELDS`, `Template.withDefaults(id)`, `Template.fromKwargs(Map)`
  (= `Template(**kwargs)`; unknown key -> `IllegalArgumentException`; `null` for an int field keeps its default),
  `Object get(String snakeName)` (= `getattr`), `Map<String,Object> toMap()`, derived `agentImage()`, `ssePort()`,
  `healthPath()`, `containerName()`, `maxPods()`, `deploySubset()`, `deployVer()`, `poolConfig()`.
  `deploySubset`/`deployVer` use `SpecFields.DEPLOY_VER_FIELDS` and `SpecFields.deployFingerprint(Map)` (ar-base-a).
- `sessionmanager.MemoryKeys` (`@Component`, `Environment`): `void ensureMemoryKey(groupId, botId, userId)`;
  talks to the Unix socket in `JIUWEN_MEMORY_ISSUER_SOCKET` with a 3 s overall timeout, never throws.

## Resource manager

- `resourcemanager.Models`: `DEAD_POD_STATUSES`, `POD_LABEL_KEY`, `POD_LABEL_VALUE`, `POD_LABEL_SELECTOR`.
- `resourcemanager.PodDeployInfo(podId, namespace, podIp, hostIp, nodeName, publishedPort)` + 3-arg ctor.
- `resourcemanager.PodInfo(podId, namespace, phase, ready, podIp, labels, reason)` + 4-arg ctor.
