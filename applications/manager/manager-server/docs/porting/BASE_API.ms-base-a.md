# manager-server base API (unit ms-base-a)

Ports of `manager_server/{__init__,app,main,start_services}.py`, `infrastructure/{config,db,dev_mode,cluster_id,logger,utils,common,resource_id}.py`, `infrastructure/errors/*` and `routers/{__init__,register,auth_guards,identity_proxy}.py`.
Root package: `com.openjiuwen.manager.server`.

## Settings (`infrastructure.Settings`, Spring `@Component`)

- Port of `config.py` `Settings` and the module singleton `settings`. Inject it; outside Spring use `Settings.fromEnv()` or `Settings.of(Map<String,String> envByName)` in tests.
- Same environment variable names and defaults as Python. An empty value means "use the default" (`env_ignore_empty`). An unparsable int, float or bool makes startup fail.
- Accessors come in two spellings: record style `restPort()`, `localDev()`, `workspaceQuotaEnabled()`, and JavaBean style `getRestPort()`, `isLocalDev()`. The Java name is the camelCase of the Python field, so `MANAGER_HEARTBEAT_SCAN_INTERVAL_SECONDS` becomes `managerHeartbeatScanIntervalSeconds()`.
- `host()` and `port()` are aliases of `restHost()` and `restPort()`.
- `serviceConfigFields()` returns a map for `Bootstrap.coerceConfig` (the fields Python `coerce_config` copies by name).
- Types: `str` maps to `String`, `int` to `int`, `float` to `double`, `bool` to `boolean`. `obs_secure` stays a `String`.
- `.env`: `application.yml` imports `./.env` and `../.env` as properties files. Real environment variables take precedence.

## Database

- A `DbHandler` Spring bean (`App#dbHandler`) is created from Settings by `Db.createDbHandler()`, then `initDatabase()` and `connect()` run. It is disconnected on shutdown. **Inject `DbHandler`.**
- Tables (`TableInit.initAllTables`) are created in `App.Lifespan.start()` (SmartLifecycle phase `App.LIFESPAN_PHASE` = `Integer.MIN_VALUE + 1000`). The database therefore must not be touched in constructors or `@PostConstruct`. Background loops should start as SmartLifecycle with the default phase or on `ApplicationReadyEvent`.
- `Db` (`@Component`) methods:
  - `getDbHandler()`: throws `IllegalStateException` before creation.
  - `createDbHandler()` / `createDbHandler(Settings)`.
  - `databaseConfigSummary()` / `databaseConfigSummary(Settings)` returns `Map<String,Object>`.
- Relative `MANAGER_SQLITE_PATH` resolves against the working directory (`user.dir`).
- Spring `DataSourceAutoConfiguration` is excluded.

## Redis

- `LettuceConnectionFactory` and `StringRedisTemplate` beans exist **only when `REDIS_URL` is set** and is not `none` or `disabled`. Python `build_redis_client` returns `None` in that case, which selects the lock-free branch.
- Inject them as `ObjectProvider<StringRedisTemplate>` or `Optional<StringRedisTemplate>`.
- Spring Boot's DataRedis auto-configurations are excluded.

## JSON

- Spring MVC uses the Jackson 2 `ObjectMapper` (`spring.http.converters.preferred-json-mapper=jackson2`). It is customized in `App#managerJacksonCustomizer` as follows:
  - SNAKE_CASE property names
  - unknown properties are ignored
  - dates are written as ISO strings, not timestamps
- Inject `com.fasterxml.jackson.databind.ObjectMapper` to get the same mapper.

## Errors (`infrastructure.errors`)

- `AppError(code[, statusCode][, Map params])` is a RuntimeException.
  - Methods: `code()`, `statusCode()` (default 400), `params()`, `message(locale)`, `toDetail(locale)`. The `getX()` spellings are aliases.
  - Python keyword arguments go in the params map: `new AppError(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, 409, Map.of("resource_id", rid))`.
- `ErrorCodes` holds the code constants. To add a code, add the constant there and its zh and en messages to `Catalog.MESSAGES`.
- `Catalog.formatErrorMessage(code, locale[, params])` falls back to en, then zh, then the code itself. A missing placeholder stays verbatim.
- `HttpException(status[, Object detail[, Map headers]])` is FastAPI `HTTPException`. A null detail becomes the reason phrase.
- Spring `ResponseStatusException` is rendered the same way, with the reason as the detail.
- `AppErrorModule` is the `@RestControllerAdvice` plus static helpers `normalizeLocale(String)` (returns `Optional`), `resolveLocale(request[, explicit])`, `DEFAULT_LOCALE` and `SUPPORTED`. It renders:
  - `AppError`: `{"detail": {code, message, ...params}}` with `statusCode`. The locale comes from `X-Language`, then `Accept-Language`, else `en`.
  - `HttpException` and `ResponseStatusException`: `{"detail": detail}` plus the exception headers.
  - Validation errors: 422 `{"detail": [{"type","loc","msg","input"}]}`. This covers `@Valid` bodies, method validation, missing query/header/cookie/part, type mismatch, unreadable or invalid JSON, and an `IllegalArgumentException` thrown inside a record constructor, which becomes `value_error` with msg `"Value error, <msg>"`.
  - 404 `{"detail":"Not Found"}` and 405 `{"detail":"Method Not Allowed"}`.
  - Any other exception: 500 `text/plain` `Internal Server Error`, from the last `HandlerExceptionResolver`. Other units' advices still handle their own exception types first, because this advice has no broad handler.

## Auth (`routers`)

- `CurrentUser(surface, userId, isAdmin=false, groups, displayName)` is a record. A handler parameter of this type is resolved from the `Authorization` header.
- `AuthGuards` (`@Component`) methods:
  - `getCurrentUser(String authorizationHeader)` raises 401 `unauthorized` (with `WWW-Authenticate: Bearer`), 503 `authentication service unavailable`, or 401 `login required`.
  - `requireUserSurface(user)` and `requireManagerSurface(user)` raise 403 `user session required` / 403 `manager session required`.
  - `requireAdmin(user)` raises 403 `admin required`.
  - `requirePermission(user, permissionId)` raises 403 `permission required: <id>`.
  - `hasPermission(user, permissionId)` returns a boolean.
  - All of these return the user. Results are memoized per HTTP request.
- `Register` also applies the Python route-tree dependencies to `/api/v1/**` in an interceptor, which runs before the handler and its `@ModelAttribute` guards:
  - `DELETE /api/v1/user-console/active-cluster`: public.
  - `/api/v1/user-console/**`: user surface.
  - `/api/v1/authz/**`, `/api/v1/approvals/**`, and `/api/v1/instances/{id}/(workspace-quota|team-quota|team-swarmflow)/**`: logged-in user only. These routes check their own permissions.
  - Everything else under `/api/v1`: manager surface plus platform admin.
- Routers map their full external path (for example `@RequestMapping("/api/v1/instances")`). `Register` adds no prefixes.
- `Register` serves `GET /`, `/api/health`, `/api/dev-mode` and `/api/manager-ws/status`. It defines the constants `INSTANCES_PREFIX` and `API_V1_PREFIX`.
- `IdentityProxy` handles `/idp/v1/{auth|orgs|users}/**`. It relays to `MANAGER_WEB_IDP_TARGET/v1/...` through `HttpRelay`.

## Utilities (`infrastructure`)

- `Utils`, all static:
  - `utcNow()` and `utcNow(Clock)` return an `OffsetDateTime` in UTC.
  - `isoDatetime(Object)` returns a Python isoformat string ending in `Z`. A naive `LocalDateTime` is treated as UTC; null returns null.
  - `formatTs(Object)`, `newUuid4()`, `stripOptional(String)`, `pyIsoformat(OffsetDateTime)`.
- `Common`, all static:
  - `validateRoutingId`, `coerceRoutingId`, `coerceRoutingIdOptional`.
  - `resolveOrderBy(sortBy, sortOrder, Collection allowed[, List<Map.Entry<String,Boolean>> defaults])` returns `List<Map.Entry<String,Boolean>>`, which is the `DbHandler.listRecords` orderBy type.
  - Constants `DEFAULT_TEMPLATE_ORDER_BY` and `DEFAULT_POLICY_ORDER_BY`.
- `ResourceId`: `normalizeOptionalResourceId(Object)` and `isValidResourceId(String)` (static), plus the constants `RESOURCE_ID_PATTERN` and `RESOURCE_ID_MAX_LENGTH`.
- `ClusterId` (`@Component`): `validateClusterId(DbHandler, String)`. Python `ValueError` becomes `IllegalArgumentException`.
- `DevMode` (`@Component`): `offlineDevEnabled()`. Throws `IllegalStateException` for an invalid offline setup.
- `Logger`: `configureLogging()` (a no-op) and `getLogger(name)`, which returns an SLF4J logger.
- Python `ValueError` maps to `IllegalArgumentException` throughout. Python `RuntimeError` maps to `IllegalStateException`.

## Lifecycle (`App.Lifespan`)

`configureLogging` → offline-dev warning → `TableInit.initAllTables` → `SharedViews.initializeUserAccess` → `SignProvider.setManagerSigningKey(Keys.getOrCreateManagerSigningKey)` → start Redis → `HeartbeatScanner.start(handler, redisOrNull)`.

Other components start themselves:

- The deployment service runs its defaults sync and executor on `ApplicationReadyEvent`.
- `ApprovalExpirer` is a SmartLifecycle with the default phase.

## Launcher

- `Main.main` starts Spring. `App` binds the server to `MANAGER_REST_HOST:MANAGER_REST_PORT`.
- `StartServices.main [all|manager|web]` spawns child JVMs, managed by `ProcessGroupRunner`.
  - The UI entry class is `com.openjiuwen.manager.web.ManagerWeb`.
  - The UI dist directory is `../manager-web/frontend/dist`.
