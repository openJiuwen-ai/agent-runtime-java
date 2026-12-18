# Porting guide: Python applications → Java

This reactor holds Java ports of the Python applications in
[openJiuwen/agent-runtime](https://gitcode.com/openJiuwen/agent-runtime) (branch `develop`,
code repository, unverified against a tagged release). The Python source is checked out
read-only at `../../reference/agent-runtime-py` (relative to this file), i.e.
`/Users/anton/Documents/Claude/openjiuwen-java-port/reference/agent-runtime-py`.

The goal is **behavioural parity**: same HTTP paths, methods, status codes, JSON field
names, error codes, Redis keys, Lua scripts, DB table and column names, environment
variable names and defaults. A deployment of the Python service must be replaceable by
the Java one without changing the frontend, the database or the configuration.

## Modules

| Java module (dir) | Python source | Root package | Port |
|---|---|---|---|
| `runtime-foundation` | `foundation/openjiuwen_runtime/foundation/**`, the parts of `service/openjiuwen_runtime/service/**` the apps import | `com.openjiuwen.runtime.foundation` (foundation) / `com.openjiuwen.runtime.service` (service framework pieces) | library |
| `agent-runtime` | `applications/agent_runtime/src/agent_runtime` | `com.openjiuwen.agentruntime` | 8091 |
| `manager/identity-center` | `applications/manager/identity_center/src/identity_center` | `com.openjiuwen.manager.identity` | 8770 |
| `manager/manager-server` | `applications/manager/manager_server/src/manager_server` | `com.openjiuwen.manager.server` | 8765 (+ WS 8766) |
| `manager/manager-web` | `applications/manager/manager_web` (copied unchanged to `frontend/`) + `manager_server/manager_web.py` | `com.openjiuwen.manager.web` | 5273 |

Only `runtime-foundation` may be a dependency of the apps. Apps never depend on each other.

## Deterministic name mapping (so parallel porters can reference each other)

1. **Packages.** A Python package path maps to a Java package under the module's root
   package with underscores removed and all lower case:
   `manager_server/core/application_config/` → `com.openjiuwen.manager.server.core.applicationconfig`.
   `agent_runtime/session_manager/` → `com.openjiuwen.agentruntime.sessionmanager`.
   Modules that sit directly in the top package (`agent_runtime/config.py`) map to the root
   package (`com.openjiuwen.agentruntime`).
2. **Python classes** keep their names (`class InstanceRow` → `InstanceRow`), as top-level
   Java types in the mapped package. Leading underscores are dropped
   (`_Cache` → `Cache`, package-private).
3. **Module-level functions and constants** of `foo_bar.py` go into one Java class named
   after the module in PascalCase: `instance_service.py` → `InstanceService`. If that name
   clashes with a Python class of the same module, append `Module`
   (`InstanceServiceModule`).
   - Functions that do I/O or read settings (DB, Redis, HTTP, K8s, filesystem, `settings`,
     `get_db_handler()`) become **instance methods** of that class, which is a Spring bean
     (`@Component`/`@Service`, constructor injection only).
   - Pure functions (parsing, validation, formatting, constants) become **`public static`**
     methods/fields of that class (the class is then `final` with a private constructor if
     it has no instance methods).
   - Function names: `snake_case` → `camelCase`; private `_helper` → `private` method.
4. **Pydantic models / dataclasses / TypedDicts** → Java `record`s (or small final classes
   when mutability is required) with the same class name. Component names are camelCase;
   every app configures Jackson with `PropertyNamingStrategies.SNAKE_CASE`, so
   `clusterId` serialises as `cluster_id`. If the Python wire name is not the snake_case of
   the Java name (aliases, camelCase JSON, reserved words), put `@JsonProperty("wire_name")`
   on the component. Preserve `None` handling: if Python omits `None` fields
   (`exclude_none`) use `@JsonInclude(NON_NULL)`; otherwise keep nulls.
   Validation (`Field(max_length=…)`, validators) → Jakarta Bean Validation annotations or
   explicit checks that raise the same error code/message as Python.
5. **Enums** keep their names; when the wire value differs from the constant name, add a
   `@JsonValue` string value.
6. **Dict-shaped data** (DB rows, free-form JSON config blobs) stays as
   `Map<String, Object>` / `List<Map<String, Object>>` or Jackson `JsonNode` — do not invent
   typed classes for free-form payloads; it breaks parity on unknown keys.

## Framework mapping

| Python | Java |
|---|---|
| FastAPI `APIRouter(prefix=…)` + handlers | Spring MVC `@RestController` with identical paths (class named after the router module by rule 3: `instance_routers.py` → `InstanceRouters`) |
| `Depends(...)` auth guards | `HandlerMethodArgumentResolver` / interceptor / explicit guard bean call at the top of the handler — same checks, same error |
| `async def` / `await` | plain blocking code (Spring MVC). No reactive types. |
| `asyncio.create_task`, background loops | `ScheduledExecutorService`/`ThreadPoolExecutor` created explicitly with bounded queue and named threads (never `Executors.new*`), started/stopped by `SmartLifecycle` or `@PostConstruct/@PreDestroy` |
| `asyncio.gather` | `CompletableFuture` on an explicit bounded executor |
| `asyncio.Lock` | `ReentrantLock` |
| `httpx` | Spring `RestClient` (or `java.net.http.HttpClient` for streaming/mTLS); keep the same timeouts |
| `redis.asyncio` + Lua | Spring Data Redis `StringRedisTemplate` (Lettuce). Lua scripts are copied **verbatim** into `src/main/resources/lua/<name>.lua` and run with `DefaultRedisScript`. Same key names/prefixes. |
| `DBHandler` (`foundation/db`) | `com.openjiuwen.runtime.foundation.db.DbHandler` (Map-based, same method names in camelCase: `create`, `get`, `update`, `delete`, `listRecords`, `countRecords`, `initTable`, …) on Spring `JdbcTemplate`; `TableDefinition`/`ColumnDefinition`/`IndexDefinition` ported 1:1 in the same package. Tables are created at startup from the same definitions (same names, types, lengths, indexes). |
| `settings = Settings()` (env vars) | one `@Component` settings class with the **same env var names and defaults**, read through Spring `Environment` (`env.getProperty("MANAGER_REST_PORT", "8765")`), so the existing `.env` files keep working. `.env` loading: `spring.config.import=optional:file:.env[.properties]` in `application.yml`. |
| `logging` / `structlog` | SLF4J `private static final Logger LOG = LoggerFactory.getLogger(X.class);` |
| `HTTPException(status, detail)` / app error classes | exception classes ported 1:1 + one `@RestControllerAdvice` per app that renders **exactly** the Python JSON error body and status |
| `cryptography`, `jwt` (PyJWT) | JCA + BouncyCastle (`bcpkix-jdk18on`), Nimbus JOSE+JWT |
| `openpyxl` | Apache POI (`poi-ooxml`) |
| `kubernetes` client / raw K8s REST | mirror what Python does: if Python calls the K8s REST API with httpx, use `RestClient`/`HttpClient` the same way; if it uses the official client, use fabric8 `kubernetes-client` |
| `subprocess` | `ProcessBuilder` with timeouts, never a shell string |
| `time.time()` / `datetime.utcnow()` | `java.time.Clock` injected (default `Clock.systemUTC()`) so tests can control time |

## Code rules (from `../.claude/rules/`, enforced)

- Java 17, no Lombok, Jackson 2 (`com.fasterxml.jackson`), SLF4J, constructor injection.
- Every file starts with the license header used by the skeleton
  (`Copyright (c) 2026 openJiuwen. All rights reserved.` / Apache 2.0).
- **All comments, Javadoc, log messages and docs are in English.** Translate the Chinese
  comments of the Python source; keep their meaning (they often explain invariants).
- Public types and methods get Javadoc. First line of each class Javadoc names the Python
  origin: `Port of manager_server/core/instance/instance_service.py.`
- No empty catch blocks, no `catch (Exception)` unless at a top-level boundary with a
  comment saying why (mirrors a Python `except Exception`); keep the cause when rethrowing.
- No literal `return null` where an `Optional` or empty collection fits.
- No TODO/FIXME. If something cannot be ported (e.g. needs a library we do not have), write
  the closest faithful implementation and report it in your structured output.
- Line width ≤ 120, 4-space indent, explicit imports.

## Checking your work while others write in parallel

Never run `mvn` in a module other agents are editing (it shares `target/`). Use:

```bash
cd /Users/anton/Documents/Claude/openjiuwen-java-port/agent-runtime-java/applications
tools/javac-check.sh <module-dir> <path-filter>
# e.g. tools/javac-check.sh manager/manager-server core/template
```

It compiles the whole module into a private temp dir and prints only diagnostics in files
whose path contains `<path-filter>`. Errors that come from a class another agent has not
written yet ("cannot find symbol" for a class that the name mapping predicts) are expected;
leave them and list the assumption in your output. Fix all other errors in your files.

## Tests

Run tests without Maven (parallel-safe, private output dir):

```bash
tools/junit-run.sh <module-dir> '<class-name regex>'   # e.g. tools/junit-run.sh agent-runtime '.*sessionmanager.*Test'
```

JUnit 5 + AssertJ + Mockito (`spring-boot-starter-test`). Redis: `jedis-mock`
(`com.github.fppt.jedismock.RedisServer`, supports Lua and WATCH/MULTI) on a random port.
DB: SQLite temp file or H2. Test names follow `method_scenario_expected` with
Given/When/Then comments. Port the Python unit tests that cover the same behaviour; skip
e2e/system tests that need a real cluster.
