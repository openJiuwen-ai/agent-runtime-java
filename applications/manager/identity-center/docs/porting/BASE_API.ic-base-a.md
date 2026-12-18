# identity-center base API: app, infrastructure, authorization client, deps (unit ic-base-a)

Ports `identity_center/__init__.py`, `app.py`, `main.py`, `infrastructure/*`, `core/authorization.py`,
`routers/register.py`, `routers/deps.py`, plus the FastAPI error rendering and Jackson configuration.
Root package: `com.openjiuwen.manager.identity`.

## Root package

### `IdentityCenter` (final) - __init__.py
- `String VERSION = "0.1.0"`.

### `App` (`@Configuration`, `SmartLifecycle` phase 0, `WebMvcConfigurer`) - app.py
- Lifespan `start()`: `Logger.configureLogging()` -> `dbHandler.initDatabase()` -> `connect()` ->
  `TableInit#initAllTables(handler)` -> `IdentityFederationService.create((SQLAlchemyHandler) handler, settings,
  clock)` (registered as singleton bean `"federationService"`) -> `Service#seedDefaults(handler)` ->
  `JwtKeys#loadSigningKey(handler)` -> startup log -> `new DirectoryAuthorizationClient(settings.managerBaseUrl())`.
- `stop()`: authorizer `close()`, federation `close()`, `dbHandler.disconnect()`.
- `app.state` accessors: `Optional<IdentityFederationService> federationService()`,
  `DirectoryAuthorizationClient directoryAuthorizer()` (throws `IllegalStateException` before startup),
  `DbHandler dbHandler()`.
- CORS on `/**`: all origins (patterns), methods, headers; credentials allowed.
- Constants `TITLE`, `DESCRIPTION`, `FEDERATION_SERVICE_BEAN`.

### `Main` - main.py
- `main(String[])` runs `IdentityCenterApplication`; host/port come from `server.address=${IDENTITY_REST_HOST:0.0.0.0}`
  and `server.port=${IDENTITY_REST_PORT:8770}` in `application.yml`.

### `HTTPException extends ResponseStatusException` - FastAPI `HTTPException`
- Constructors `(int status)`, `(int status, Object detail)`, `(int status, Object detail, Map<String,String> headers)`,
  `(int status, Object detail, Map<String,String> headers, Throwable cause)`.
- `detail` may be any JSON value (string, map, list); `null` -> reason phrase. `statusCode()`, `detail()`,
  `getHeaders()`, `static String phrase(int)`.
- **Convention:** routers raise `new HTTPException(404, "org not found")` for Python
  `HTTPException(status_code=404, detail="org not found")`. A plain Spring `ResponseStatusException(status, reason)`
  is rendered the same way (`{"detail": reason}`).

### `ExceptionHandlers` (`@RestControllerAdvice`, `@Order(LOWEST_PRECEDENCE)`)
- `ResponseStatusException`/`HTTPException` -> status + headers + `{"detail": ...}` (no body for 1xx/204/205/304).
- Validation (`MethodArgumentNotValidException`, `HandlerMethodValidationException`, `ConstraintViolationException`,
  missing query/header, type mismatch, unreadable/invalid JSON body, unsupported media type) -> 422
  `{"detail": [{"type","loc","msg","input","ctx"?}]}` with pydantic types/messages (`missing`/"Field required",
  `string_too_short`, `string_too_long`, `too_short`, `too_long`, `string_pattern_mismatch`, `greater_than_equal`,
  `less_than_equal`, `int_parsing`, `bool_parsing`, `string_type`, `json_invalid`, `value_error` with
  `ctx.error = {}`...). `loc` starts with `body`/`query`/`path`/`header`; field names are snake_case.
- Other Spring MVC `ErrorResponse` errors -> `{"detail": "<phrase>"}` (404 Not Found, 405 Method Not Allowed + Allow).
- Anything else -> 500 `text/plain` `Internal Server Error`.
- **Convention:** another `@RestControllerAdvice` in this app must declare a higher precedence (`@Order(0)`),
  otherwise the catch-all here may win. Controller-local `@ExceptionHandler` methods always win.

### `JacksonConfig` (`@Configuration`)
- `Jackson2ObjectMapperBuilderCustomizer`: `SNAKE_CASE`, `JavaTimeModule`, no timestamps, unknown properties
  ignored, numbers/booleans not coerced into String fields, `LocalDateTime`/`OffsetDateTime` written as Python
  `isoformat()` (`2026-12-18T10:20:30.123456`, `...+00:00`; fraction only when non-zero).
- `application.yml` sets `spring.http.converters.preferred-json-mapper: jackson2` (MVC uses this Jackson 2 mapper).

## `infrastructure`

### `Settings` (`@Component`) - config.py `Settings` + `settings`
- Record-style accessors, same env names/defaults: `restHost()`, `restPort()`, `managerBaseUrl()`
  (`MANAGER_WEB_PROXY_TARGET`), `dbType()`, `sqlitePath()`, `dbHost()`, `dbPort()`, `dbUser()`, `dbPassword()`,
  `dbName()`, `pgSchema()`, `jwtIssuer()`, `jwtAudience()`, `int accessTtlSeconds()`, `int refreshTtlSeconds()`,
  `ssoServerUrl()`, `ssoLoginClientId()`, `ssoTokenAudience()`, `federationConfigFile()` (nullable),
  `federationOidcIssuer()`, `federationOidcClientId()`, `federationOidcFlow()` (`server_code`|`browser_pkce`),
  `federationOidcSurface()` (`user` default, empty -> `user`), `federationOidcClientSecret()` (nullable, plain
  secret value), `federationOidcRedirectUri()`, `federationOidcCaBundle()` (nullable), `federationOidcAudience()`,
  `boolean federationOidcEnabled()`, `federationOidcConnectionId()` = "keycloak",
  `federationOidcOrganizationId()` = "federated-keycloak", `federationOidcName()` = "Keycloak",
  `boolean federationDemoEnabled()`, `federationPublicPathPrefix()`, `int federationRequestTtlSeconds()`,
  `int federationCodeTtlSeconds()`, `federationDemoAdminGroup()`, `boolean seedAdmin()`, `boolean seedUser1()`,
  `adminPassword()` / `user1Password()` (nullable), `host()`, `port()`.
- Tests: `Settings.of(Map<String,String> env)` or `new Settings(UnaryOperator<String> lookup)`.
- Invalid int/bool/literal values throw `IllegalStateException` at construction (pydantic `ValidationError`).

### `Config` (final) - config.py module names
- `LOGIN_SURFACE_MANAGER`, `LOGIN_SURFACE_USER`, `Set<String> LOGIN_SURFACES`, `FEDERATION_OIDC_FLOWS`,
  `static boolean isLoginSurface(Object)`, `static List<Path> resolveEnvFiles(Path managerDir)`.

### `Db` (`@Configuration`) - db.py
- Bean `dbHandler` of type `SQLAlchemyHandler` (inject as `DbHandler` or `SQLAlchemyHandler`); no Spring destroy
  method (App disconnects it).
- `DbHandler getDbHandler()` (throws `IllegalStateException` "Database handler is not initialized; call
  create_db_handler first."), `SQLAlchemyHandler createDbHandler()` / `createDbHandler(Settings)`,
  `Map<String,Object> databaseConfigSummary()` / `(Settings)`.
- Relative `IDENTITY_SQLITE_PATH` resolves against the working directory (Python: the identity_center app dir).

### `Logger` (final) - logger.py
- `static void configureLogging()` (startup step; Logback is configured by Boot), `static org.slf4j.Logger
  getLogger(String name)`.

### `Utils` (final) - utils.py
- `IDENTITY_ID_MAX_LENGTH = 64`, `IDENTITY_ID_PATTERN_STR = "^[A-Za-z0-9_-]+$"`, `Pattern IDENTITY_ID_PATTERN`.
- `OffsetDateTime utcNow()` / `utcNow(Clock)` (UTC, microsecond precision).
- `String isoDatetime(Object dt)`: null -> null; LocalDateTime (naive = UTC), OffsetDateTime, ZonedDateTime, Instant,
  Date -> `2026-12-18T10:20:30[.ffffff]Z`.
- `newId()`, `newUuid4()`, `String stripOptional(String)` (blank -> null),
  `validateIdentityId(String)` / `validateIdentityId(String, String field)` -> `IllegalArgumentException` with the
  Python messages.

## `core`

### `DirectoryAuthorizationClient` - authorization.py
- `new DirectoryAuthorizationClient(String managerBaseUrl)` / `(String, java.net.http.HttpClient)`.
- `boolean isDirectoryAdmin(String token, String userId)`: `GET <base>/api/v1/authz/me` with Bearer token, 3 s,
  no proxy, no redirects. 401 -> `AuthorizationSessionInvalidError`; 403 -> false; other non-2xx, transport errors,
  timeouts, invalid body (`code` must be 200, `data.user_id` string, `data.is_platform_admin` boolean), subject
  mismatch, or blank base URL -> `AuthorizationUnavailableError`.
- `close()`.
- `AuthorizationUnavailableError`, `AuthorizationSessionInvalidError` extend `RuntimeException`.

## `routers`

### `Register` (final) - register.py
- `V1_PREFIX = "/v1"`, `AUTH_PREFIX = "/v1/auth"`, `FEDERATION_PREFIX = "/v1/auth/federation"`,
  `ORGS_PREFIX = "/v1/orgs"`, `USERS_PREFIX = "/v1/users"`, tag constants. Controllers carry these full paths.

### `Deps` (`@Component`) - deps.py
- `TOKEN_URL = "v1/auth/token"`, `WEB_SURFACE_HEADER = "X-Jiuwen-Web-Surface"`.
- `static String oauth2Scheme(HttpServletRequest)`: 401 `Not authenticated` + `WWW-Authenticate: Bearer`.
- `static HTTPException credentialsException()` / `(Throwable)`: 401 `invalid or expired token` + Bearer challenge.
- `static String loginSurface(HttpServletRequest)` / `(HttpServletRequest, String requested)`: nullable result
  (Python `LoginSurface | None`); 403 `login surface mismatch`.
  Use `Optional.ofNullable(Deps.loginSurface(request, surface)).orElse("manager")` for `... or "manager"`.
- `Map<String,Object> getCurrentClaims(HttpServletRequest)` / `(request, token)`: decodes with
  `Tokens#decodeAccessToken`, `PyJWTError` -> 401; surface must be manager/user (401); header check (403).
- `Map<String,Object> requireAdmin(HttpServletRequest)` / `(request, claims, token)`: 403 `admin required`,
  401 for unknown/inactive user or rejected session, 503 `authorization service unavailable`.
- Both results are cached on the request (attributes `CLAIMS_ATTRIBUTE`, `ADMIN_CLAIMS_ATTRIBUTE`), like FastAPI's
  per-request dependency cache.
