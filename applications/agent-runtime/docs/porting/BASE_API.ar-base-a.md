# agent-runtime base layer (unit ar-base-a)

Package `com.openjiuwen.agentruntime` (root package). Ports of `agent_runtime/{__init__,config,errors,util,
spec_fields,logsetup,metrics,redis_lua_mode,cli}.py` plus the Spring wiring of the app.

## Configuration

| Class | Purpose | Main API |
|---|---|---|
| `Config` (`@Component("agentRuntimeKeyConfig")`) | config.py module functions | `SERVICE_PREFIX = "/api/session"`; instance: `userKeyPrefix()`, `smKeyPrefix()`, `rmKeyPrefix()`, `jobLockKey(name)`, `ownNamespace()`; static: `userKeyPrefix(UnaryOperator<String> env)`, `smKeyPrefix(String userPrefix)`, `rmKeyPrefix(String userPrefix)`, `jobLockKey(String userPrefix, String name)`, `ownNamespace(UnaryOperator<String> env)`; package-private env parsers `envInt/envFloat/envBool/envRedisLua/envScopeReindex/envDeployMode(env, name[, default])` |
| `AgentRuntimeConfig` (record, Spring bean) | AgentRuntimeConfig dataclass | components in camelCase (`mode()`, `kubeconfig()` nullable, `defaultNamespace()`, `deployMode()`, `sweepInterval()`, ..., `healthProbeTimeout()` double, `redisLua()` boolean, `rmScopeReindex()`, `eval*()`); `defaults()`, `builder()`, `toBuilder()`, `fromEnv()`, `fromEnv(UnaryOperator<String> env)` |

Key prefixes: `smKeyPrefix()` = `<user prefix>{session_manager}`, `rmKeyPrefix()` = `<user prefix>{resource_manager}`,
`jobLockKey(n)` = `<user prefix>{agent_runtime:job:n}`; user prefix = `OPENJIUWEN_SERVICE_REDIS_KEY_PREFIX` (stripped,
default empty).

## Errors

- `ErrorCode`: string constants `SCOPE_FULL, NO_POD_AVAILABLE, CONFIG_NOT_FOUND, VALIDATION, CONFIG_SYNC_BUSY,
  STATE_UNAVAILABLE, MAX_PODS_REACHED, DEPLOY_FAILED, PODS_STARTING_UP` (same simple name as the foundation
  `com.openjiuwen.runtime.service.ErrorCode`; use the FQN for the framework one).
- `Errors`: `HTTP_STATUS_MAP`, `DEFAULT_RETRY_AFTER = 1`, `registerCodes()` (idempotent; called by
  `AgentRuntimeWiring`'s constructor).
- `AgentRuntimeError extends FrameworkError`: `retryAfter()` (Integer, nullable), `retryAfterOptional()`,
  `code()`, `message()`. Constructors `(message)`, `(message, Integer retryAfter)`.
- Subclasses (each with `(message)`, `(message, Integer retryAfter)`, `(message, Integer retryAfter, Throwable
  cause)`): `ScopeFull, NoPodAvailable, ConfigNotFound, InvalidParams, ConfigSyncBusy, StateUnavailable,
  MaxPodsReached, DeployFailed, PodsStartingUp`.
- `DeployFailed` also carries the dynamic Python attributes: `setPodId/podId()`, `setNamespace/namespace()`
  (default `""`).

## Utilities

- `Util` (static): `nowTs()` / `nowTs(Clock)` (long epoch seconds), `utcNow()` / `utcNow(Clock)` (naive UTC
  `LocalDateTime`, micros), `asUtcNaive(LocalDateTime|OffsetDateTime|ZonedDateTime|Instant)`,
  `parseDatetime(Object[, String field])` -> `Optional<LocalDateTime>` (throws `IllegalArgumentException` with the
  Python message), `keyUnsafe(Object)`, `fingerprint(Map<String, ?>)` (byte-identical to Python
  `json.dumps(sort_keys=True, ensure_ascii=False, default=str)` + md5[:16]; verified against Python),
  `s(Object)`, `toInt(Object)`, `toInt(Object, int)`, `toLong(Object, long)`.
- `SpecFields` (static): `DEPLOY_FIELDS`, `DEPLOY_VER_FIELDS`, `POLICY_FIELDS` (`List<String>`),
  `deployFingerprint(Map<String, ?> spec)` (uses foundation `Containers.normalizePodSpec`; never mutates input;
  verified against Python).
- `RedisLuaMode` (static, process-wide): `setDefault(boolean)`, `getDefault()` -> `Optional<Boolean>` (empty =
  Lua), `clearDefault()`.
- `Version.VERSION = "0.1.0"`.

## Logging / metrics

- `Logsetup`: `setRequestLogContext(Map<String, ?> fields)` -> `Logsetup.Token`, `resetRequestLogContext(Token)`,
  `currentLogTail()`, `installRequestContext()`, `configureLogging()`, `configureLogging(String level)`. The tail
  is also in MDC key `Logsetup.REQUEST_TAIL_MDC_KEY` ("request_tail"); the wrapped Logback encoders append
  `" | <tail>"`.
- `MetricsRegistry` (thread-safe, NOT declared as a bean here; main.py owner should declare one bean): ctor `()` or
  `(int latencyWindow, int errorCapacity, Clock)`; `observeRequest(endpoint, ok, errorCode, durationMs, requestId,
  sessionId, detail)`, `observeRequest(endpoint, ok, errorCode, durationMs)`, `snapshot()` -> `Map`,
  `recentErrors()` / `recentErrors(int limit)`, `startedAt()`.
- `Metrics`: constants `LATENCY_WINDOW, ERROR_CAPACITY, DETAIL_MAX, SLOW_REQUEST_MS`; `percentile(List<Double>,
  double)` (package-private); `requestMetricsMiddleware(MetricsRegistry)` -> `Metrics.Middleware` with
  `ResponseEnvelope apply(String instanceId, Envelope<?> env, Supplier<ResponseEnvelope> next)`. Controllers of
  the envelope endpoints should run their dispatch through it.

## Spring wiring (beans provided by this unit - do not declare duplicates)

`AgentRuntimeWiring` (`@Configuration`): `ServiceConfig`, `AgentRuntimeConfig`, `Clock` (UTC),
`LettuceConnectionFactory` (from `Bootstrap.buildRedisClient`), `StringRedisTemplate`, `DbHandler` (UNCONNECTED:
the lifecycle owner calls `initDatabase()` / `connect()` on start, `disconnect()` on stop, as Python's system
context does). Local mode: SQLite at `AGENT_RUNTIME_SQLITE_PATH` (default `./agent_runtime_local.db`); server
mode: MySQL/PostgreSQL/SQLite from `OPENJIUWEN_SERVICE_DB_*`, startup fails without a DB. Not provided: the K8s /
subprocess pod client, `MetricsRegistry`.

`AgentRuntimeJacksonConfig`: Jackson 2 `SNAKE_CASE`, ignore unknown properties, JavaTimeModule, ISO dates.
application.yml selects Jackson 2 for HTTP (`spring.http.converters.preferred-json-mapper: jackson2`).

`AgentRuntimeErrorAdvice` (`@RestControllerAdvice`, lowest precedence): `FrameworkError` -> error envelope with
`Errors.httpStatusFor(code)` status (`retry_after` from `AgentRuntimeError`); other exceptions -> `internal` 500
envelope; validation -> FastAPI 422 `{"detail": [...]}`; unknown route 404 / 405 / `ResponseStatusException` ->
`{"detail": ...}`. Controllers should call `AgentRuntimeErrorAdvice.bindEnvelope(request, env)` after parsing the
request envelope so error bodies echo `type` / `metadata`; otherwise the `_error_json` fallback
(`type=""`, `metadata={"request_id": ""}`) is used.

## Entry point

`Cli.main(List<String> argv)` (Python cli.main): `--mode local|server` (required), `--env-file`, `--host`,
`--port`. Publishes values as JVM system properties (dotenv values never override existing variables), disables
Spring Boot's logging system, runs `Logsetup.configureLogging()`, validates config, starts the Spring app.
`AgentRuntimeApplication.main(String[])` delegates to it when arguments are given. `Cli.lookupEnv(name)` = system
property, then OS env.

## Conventions

- Read settings through the Spring `Environment` (`environment::getProperty` as `UnaryOperator<String>`), not
  `System.getenv`, so `.env` imports and CLI overrides are honoured.
- `server.address` / `server.port` come from `OPENJIUWEN_SERVICE_HOST` / `OPENJIUWEN_SERVICE_PORT` (default
  8091). `DataSourceAutoConfiguration` is excluded (the DbHandler owns its pool).
